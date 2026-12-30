package com.wechat.ferry.control.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.ferry.control.command.RobotControlCommand;
import com.wechat.ferry.control.command.RobotControlCommandRepository;
import com.wechat.ferry.control.command.ControlCommandException;
import com.wechat.ferry.control.config.ControlProtocolProperties;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.control.protocol.ControlEnvelope;
import com.wechat.ferry.control.protocol.ControlEnvelopeCodec;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * v1 双向文件传输服务。
 *
 * <p>服务端上传图片到客户端时作为发送方；客户端回传截图时服务端作为接收方并生成 fileId。</p>
 */
@Service
@Slf4j
public class RobotControlFileService {

    private static final int METADATA_MAX_BYTES = 4096;
    private static final int DEFAULT_SEND_CHUNK_BYTES = 256 * 1024;
    private static final int ACK_BATCH_CHUNKS = 4;
    private static final String LOGIN_QR_PURPOSE = "LOGIN_QR";
    private static final byte[] PNG_SIGNATURE = new byte[]{
        (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a
    };
    private static final Set<String> ALLOWED_PURPOSES = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("LOGIN_QR", "SCREENSHOT", "GENERIC")));

    private final RobotControlConnectionRegistry connectionRegistry;
    private final ControlEnvelopeCodec codec;
    private final ControlProtocolProperties properties;
    private final RobotControlFileRepository repository;
    private final RobotControlCommandRepository commandRepository;
    private final ObjectMapper objectMapper;
    private final Path resumeDirectory;
    private final Path fileDirectory;
    private final Object transferLock = new Object();
    private final ConcurrentHashMap<String, IncomingTransfer> incomingTransfers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, OutgoingTransfer> outgoingTransfers = new ConcurrentHashMap<>();

    public RobotControlFileService(RobotControlConnectionRegistry connectionRegistry,
                                   ControlEnvelopeCodec codec,
                                   ControlProtocolProperties properties,
                                   RobotControlFileRepository repository,
                                   RobotControlCommandRepository commandRepository,
                                   ObjectMapper objectMapper) {
        this.connectionRegistry = connectionRegistry;
        this.codec = codec;
        this.properties = properties;
        this.repository = repository;
        this.commandRepository = commandRepository;
        this.objectMapper = objectMapper;
        Path root = Paths.get(properties.getFileStorageDir()).toAbsolutePath().normalize();
        this.resumeDirectory = root.resolve("resume");
        this.fileDirectory = root.resolve("files");
        try {
            Files.createDirectories(resumeDirectory);
            Files.createDirectories(fileDirectory);
        } catch (IOException e) {
            throw new IllegalStateException("无法初始化控制协议文件存储目录: " + root, e);
        }
    }

    /**
     * 上传文件到客户端并返回客户端签发的 fileId，供 SEND_IMAGE 等命令使用。
     */
    public FileTransferResult sendFileToClient(String clientId, String fileName, String mimeType,
                                               byte[] data, String relatedCommandId) {
        RobotControlConnection connection = connectionRegistry.getActiveReadyConnection(clientId);
        if (connection == null) {
            throw new ControlCommandException("CLIENT_BUSY", "客户端不在线或尚未完成注册", true);
        }
        String normalizedFileName = validateFileName(fileName);
        validateMimeType(mimeType);
        if (!connection.getCapabilities().contains("file.transfer")) {
            throw new ControlCommandException("UNSUPPORTED_COMMAND", "客户端未协商 file.transfer 能力", false);
        }
        if (data == null || data.length == 0) {
            throw new ControlCommandException("INVALID_FILE", "文件内容不能为空", false);
        }
        if (data.length > properties.getMaxFileSizeBytes()) {
            throw new ControlCommandException("FILE_TOO_LARGE", "文件超过大小限制", false);
        }

        String transferId = UUID.randomUUID().toString();
        String clientKey = transferKey(clientId, transferId);
        String sha256 = sha256(data);
        int proposedChunkSize = Math.min(DEFAULT_SEND_CHUNK_BYTES, properties.getMaxChunkSizeBytes());
        OutgoingTransfer transfer = new OutgoingTransfer(
            clientId, transferId, normalizedFileName, mimeType, data, sha256, proposedChunkSize
        );
        outgoingTransfers.put(clientKey, transfer);

        try {
            ensureTransferLimit(clientId);
            Map<String, Object> beginPayload = new LinkedHashMap<>();
            beginPayload.put("clientId", clientId);
            beginPayload.put("transferId", transferId);
            beginPayload.put("destination", "client");
            beginPayload.put("purpose", "WECHAT_MEDIA");
            beginPayload.put("relatedCommandId", relatedCommandId);
            beginPayload.put("fileName", normalizedFileName);
            beginPayload.put("mimeType", mimeType);
            beginPayload.put("sizeBytes", data.length);
            beginPayload.put("sha256", sha256);
            beginPayload.put("chunkSizeBytes", proposedChunkSize);

            ControlEnvelope beginEnvelope = codec.create("FILE_BEGIN", beginPayload, null);
            transfer.beginMessageId = beginEnvelope.getMessageId();
            if (!sendEnvelope(connection, beginEnvelope)) {
                throw new ControlCommandException("FILE_TRANSFER_ABORTED", "发送 FILE_BEGIN 失败", true);
            }
            Map<String, Object> ready = transfer.readyFuture.get(
                properties.getFileTransferTimeoutMs(), TimeUnit.MILLISECONDS
            );
            if (!Boolean.TRUE.equals(ready.get("accepted"))) {
                throw new ControlCommandException(
                    stringValue(ready, "code", "FILE_TRANSFER_ABORTED"),
                    stringValue(ready, "message", "客户端拒绝文件传输"),
                    true
                );
            }
            long chunkSize = longValue(ready.get("chunkSizeBytes"), proposedChunkSize);
            if (chunkSize <= 0 || chunkSize > properties.getMaxChunkSizeBytes()) {
                throw new ControlCommandException("INVALID_FILE", "客户端返回的 chunkSizeBytes 非法", false);
            }
            transfer.chunkSizeBytes = (int) chunkSize;
            long offset = Math.max(0L, longValue(ready.get("resumeOffset"), 0L));
            transfer.ackOffset = offset;
            if (offset > data.length) {
                throw new ControlCommandException("INVALID_FILE", "客户端返回的 resumeOffset 越界", false);
            }

            long deadline = System.currentTimeMillis() + properties.getFileTransferTimeoutMs();
            while (offset < data.length) {
                ensureBeforeDeadline(deadline);
                long batchEnd = Math.min(
                    offset + (long) ACK_BATCH_CHUNKS * transfer.chunkSizeBytes,
                    data.length
                );
                transfer.ackTarget = batchEnd;
                transfer.ackFuture = new CompletableFuture<>();
                long sentEnd = offset;
                while (sentEnd < batchEnd) {
                    int length = (int) Math.min(transfer.chunkSizeBytes, data.length - sentEnd);
                    int chunkIndex = (int) (sentEnd / transfer.chunkSizeBytes);
                    sendBinaryChunk(connection, clientId, transferId, chunkIndex, sentEnd,
                        data, (int) sentEnd, length);
                    sentEnd += length;
                }

                try {
                    offset = transfer.ackFuture.get(properties.getFileAckTimeoutMs(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    offset = transfer.ackOffset;
                }
                if (offset < sentEnd) {
                    log.debug("Retrying file chunks from offset={}: clientId={}, transferId={}",
                        offset, clientId, transferId);
                }
            }

            Map<String, Object> completePayload = new LinkedHashMap<>();
            completePayload.put("clientId", clientId);
            completePayload.put("transferId", transferId);
            completePayload.put("sizeBytes", data.length);
            completePayload.put("sha256", sha256);
            ControlEnvelope completeEnvelope = codec.create("FILE_COMPLETE", completePayload, null);
            transfer.completeMessageId = completeEnvelope.getMessageId();
            if (!sendEnvelope(connection, completeEnvelope)) {
                throw new ControlCommandException("FILE_TRANSFER_ABORTED", "发送 FILE_COMPLETE 失败", true);
            }
            Map<String, Object> result = transfer.resultFuture.get(
                properties.getFileTransferTimeoutMs(), TimeUnit.MILLISECONDS
            );
            if (!Boolean.TRUE.equals(result.get("success"))) {
                throw new ControlCommandException(
                    stringValue(result, "code", "FILE_TRANSFER_ABORTED"),
                    stringValue(result, "message", "客户端文件校验失败"),
                    true
                );
            }
            return new FileTransferResult(
                transferId,
                stringValue(result, "fileId", ""),
                normalizedFileName,
                mimeType,
                data.length,
                sha256,
                stringValue(result, "expiresAt", "")
            );
        } catch (TimeoutException e) {
            throw new ControlCommandException("FILE_TRANSFER_ABORTED", "文件传输超时", true);
        } catch (ExecutionException e) {
            throw new ControlCommandException("FILE_TRANSFER_ABORTED", "文件传输失败: " + e.getCause(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ControlCommandException("FILE_TRANSFER_ABORTED", "文件传输被中断", true);
        } finally {
            outgoingTransfers.remove(clientKey, transfer);
        }
    }

    public void handleEnvelope(RobotControlConnection connection, ControlEnvelope envelope) {
        if (!connectionRegistry.isCurrentReadyConnection(connection)) {
            log.warn("Ignoring file protocol message from inactive connection: clientId={}, type={}",
                connection.getClientId(), envelope.getType());
            return;
        }
        switch (envelope.getType()) {
            case "FILE_BEGIN":
                handleIncomingBegin(connection, envelope);
                break;
            case "FILE_READY":
                handleOutgoingReady(connection, envelope);
                break;
            case "FILE_CHUNK_ACK":
                handleOutgoingChunkAck(connection, envelope);
                break;
            case "FILE_COMPLETE":
                handleIncomingComplete(connection, envelope);
                break;
            case "FILE_RESULT":
                handleOutgoingResult(connection, envelope);
                break;
            case "FILE_CANCEL":
                handleCancel(connection, envelope);
                break;
            default:
                sendError(connection, envelope.getMessageId(), "UNKNOWN_MESSAGE_TYPE",
                    "未知文件消息类型: " + envelope.getType(), false);
        }
    }

    public void handleBinaryFrame(RobotControlConnection connection, BinaryMessage message) {
        if (!connectionRegistry.isCurrentReadyConnection(connection)) {
            return;
        }
        ByteBuffer buffer = message.getPayload().duplicate();
        if (buffer.remaining() < 4) {
            sendError(connection, null, "INVALID_FILE", "文件分块缺少 metadataLength", false);
            return;
        }
        int metadataLength = buffer.getInt();
        if (metadataLength <= 0 || metadataLength > METADATA_MAX_BYTES || buffer.remaining() < metadataLength) {
            sendError(connection, null, "INVALID_FILE", "文件分块 metadataLength 非法", false);
            return;
        }

        byte[] metadataBytes = new byte[metadataLength];
        buffer.get(metadataBytes);
        JsonNode metadata;
        try {
            metadata = objectMapper.readTree(metadataBytes);
        } catch (IOException e) {
            sendError(connection, null, "INVALID_JSON", "文件分块 metadata 不是合法 JSON", false);
            return;
        }
        if (metadata.path("protocolVersion").asInt(-1) != ControlEnvelope.PROTOCOL_VERSION
            || !connection.getClientId().equals(metadata.path("clientId").asText())
            || !ControlEnvelopeCodec.isUuid(metadata.path("transferId").asText())) {
            sendError(connection, null, "INVALID_FILE", "文件分块 metadata 无效", false);
            return;
        }

        String transferId = metadata.path("transferId").asText();
        long chunkIndex = metadata.path("chunkIndex").asLong(-1);
        long offset = metadata.path("offset").asLong(-1);
        byte[] payload = new byte[buffer.remaining()];
        buffer.get(payload);

        String key = transferKey(connection.getClientId(), transferId);
        synchronized (transferLock) {
            IncomingTransfer transfer = incomingTransfers.get(key);
            if (transfer == null || !"receiving".equals(transfer.status)) {
                log.debug("Ignoring file chunk for unknown or terminal transfer: {}", key);
                return;
            }
            transfer.touch(now());
            long expectedOffset = chunkIndex * transfer.chunkSizeBytes;
            long expectedLength = Math.min(transfer.chunkSizeBytes, transfer.sizeBytes - offset);
            if (chunkIndex < 0 || offset < 0 || expectedOffset != offset
                || payload.length == 0 || offset >= transfer.sizeBytes
                || expectedLength != payload.length) {
                sendChunkAck(connection, transfer);
                return;
            }
            if (offset < transfer.receivedBytes) {
                sendChunkAck(connection, transfer);
                return;
            }
            if (offset > transfer.receivedBytes) {
                sendChunkAck(connection, transfer);
                return;
            }
            try {
                transfer.output.seek(transfer.receivedBytes);
                transfer.output.write(payload);
                transfer.receivedBytes += payload.length;
                transfer.unackedChunks++;
                if (transfer.receivedBytes == transfer.sizeBytes || transfer.unackedChunks >= ACK_BATCH_CHUNKS) {
                    sendChunkAck(connection, transfer);
                }
            } catch (IOException e) {
                failIncoming(connection, transfer, "FILE_TRANSFER_ABORTED", "写入临时文件失败", null);
            }
        }
    }

    public DownloadedFile loadFile(String fileId) {
        RobotControlFile file = repository.findById(fileId)
            .orElseThrow(() -> new ControlCommandException("FILE_NOT_FOUND", "文件不存在", false));
        Instant now = now();
        if (!file.getExpiresAt().isAfter(now)) {
            deleteStoredFile(file);
            repository.deleteById(fileId);
            throw new ControlCommandException("FILE_EXPIRED", "文件已过期", false);
        }
        Path path = fileDirectory.resolve(file.getStorageFileName()).normalize();
        if (!path.startsWith(fileDirectory) || !Files.isRegularFile(path)) {
            throw new ControlCommandException("FILE_NOT_FOUND", "文件内容不存在", false);
        }
        return new DownloadedFile(file, path);
    }

    @Scheduled(fixedDelayString = "${wechat.ferry.control.file-cleanup-check-ms:30000}")
    public void cleanupExpiredFiles() {
        Instant now = now();
        synchronized (transferLock) {
            incomingTransfers.entrySet().removeIf(entry -> {
                IncomingTransfer transfer = entry.getValue();
                if ("receiving".equals(transfer.status)
                    && now.toEpochMilli() - transfer.lastActivityAt > properties.getTransferResumeTtlMs()) {
                    closeQuietly(transfer);
                    deleteQuietly(transfer.tempFile);
                    transfer.status = "expired";
                    return true;
                }
                if (!"receiving".equals(transfer.status)
                    && transfer.terminalAt > 0
                    && now.toEpochMilli() - transfer.terminalAt > properties.getTransferResumeTtlMs()) {
                    return true;
                }
                return false;
            });
        }
        outgoingTransfers.entrySet().removeIf(entry -> {
            OutgoingTransfer transfer = entry.getValue();
            return transfer.expiresAt <= System.currentTimeMillis();
        });
        try {
            List<RobotControlFile> expiredFiles = repository.findByExpiresAtBefore(now);
            for (RobotControlFile file : expiredFiles) {
                deleteStoredFile(file);
                repository.deleteById(file.getFileId());
            }
        } catch (DataAccessException e) {
            log.debug("Unable to clean expired robot control files: {}", e.getMessage());
        }
    }

    private void handleIncomingBegin(RobotControlConnection connection, ControlEnvelope envelope) {
        Map<String, Object> payload = envelope.getPayload();
        String clientId = stringValue(payload, "clientId", "");
        String transferId = stringValue(payload, "transferId", "");
        String destination = stringValue(payload, "destination", "");
        String purpose = stringValue(payload, "purpose", "");
        String relatedCommandId = stringValue(payload, "relatedCommandId", "");
        String fileName = stringValue(payload, "fileName", "");
        String mimeType = stringValue(payload, "mimeType", "");
        String sha256 = stringValue(payload, "sha256", "");
        long sizeBytes = longValue(payload.get("sizeBytes"), -1L);
        long proposedChunkSize = longValue(payload.get("chunkSizeBytes"), -1L);

        if (sizeBytes > properties.getMaxFileSizeBytes()) {
            sendFileReadyRejected(connection, envelope, clientId, transferId, "FILE_TOO_LARGE", "文件超过大小限制");
            return;
        }
        if (LOGIN_QR_PURPOSE.equals(purpose) && sizeBytes > properties.getMaxLoginQrFileBytes()) {
            sendFileReadyRejected(connection, envelope, clientId, transferId,
                "FILE_TOO_LARGE", "登录窗口图片超过大小限制");
            return;
        }
        if (!connection.getClientId().equals(clientId)
            || !ControlEnvelopeCodec.isUuid(transferId)
            || !"server".equals(destination)
            || !ALLOWED_PURPOSES.contains(purpose)
            || !isValidSha256(sha256)
            || proposedChunkSize <= 0
            || proposedChunkSize > properties.getMaxChunkSizeBytes()
            || sizeBytes <= 0) {
            sendFileReadyRejected(connection, envelope, clientId, transferId, "INVALID_FILE", "FILE_BEGIN 元数据无效");
            return;
        }
        if (!isSafeFileName(fileName)) {
            sendFileReadyRejected(connection, envelope, clientId, transferId, "INVALID_FILE", "文件名不合法");
            return;
        }
        if (StringUtils.isBlank(mimeType) || mimeType.length() > 128) {
            sendFileReadyRejected(connection, envelope, clientId, transferId, "INVALID_FILE", "mimeType 无效");
            return;
        }
        if (StringUtils.isNotBlank(relatedCommandId) && !ControlEnvelopeCodec.isUuid(relatedCommandId)) {
            sendFileReadyRejected(connection, envelope, clientId, transferId, "INVALID_FILE", "relatedCommandId 无效");
            return;
        }
        if (LOGIN_QR_PURPOSE.equals(purpose)
            && (!"image/png".equalsIgnoreCase(mimeType)
                || !fileName.toLowerCase(Locale.ROOT).endsWith(".png")
                || !isLoginQrCommand(clientId, relatedCommandId))) {
            sendFileReadyRejected(connection, envelope, clientId, transferId, "INVALID_FILE",
                "LOGIN_QR 必须由 GET_LOGIN_QR 命令产生并回传 PNG 图片");
            return;
        }

        String key = transferKey(clientId, transferId);
        synchronized (transferLock) {
            IncomingTransfer existing = incomingTransfers.get(key);
            if (existing != null) {
                if ("receiving".equals(existing.status)
                    && now().toEpochMilli() - existing.lastActivityAt > properties.getTransferResumeTtlMs()) {
                    failIncoming(connection, existing, "TRANSFER_EXPIRED", "文件传输续传期限已过", envelope.getMessageId());
                    return;
                }
                if (!existing.matches(clientId, transferId, purpose, relatedCommandId, fileName, mimeType,
                    sizeBytes, sha256, proposedChunkSize)) {
                    sendFileReadyRejected(connection, envelope, clientId, transferId, "TRANSFER_METADATA_CONFLICT",
                        "同一 transferId 的冻结元数据不一致");
                    return;
                }
                if (!"receiving".equals(existing.status)) {
                    if ("completed".equals(existing.status)) {
                        existing.beginMessageId = envelope.getMessageId();
                        existing.touch(now());
                        sendRaw(connection, codec.create("FILE_READY",
                            readyPayload(existing, true, existing.sizeBytes,
                                "OK", "文件已完成，等待 FILE_COMPLETE 重放结果"),
                            envelope.getMessageId()));
                        return;
                    }
                    sendFileReadyRejected(connection, envelope, clientId, transferId, "FILE_TRANSFER_ABORTED",
                        "该传输已经结束");
                    return;
                }
                existing.beginMessageId = envelope.getMessageId();
                existing.touch(now());
                sendFileReady(connection, existing);
                return;
            }

            long activeCount = incomingTransfers.values().stream()
                .filter(item -> item.clientId.equals(clientId) && "receiving".equals(item.status))
                .count() + outgoingTransfers.values().stream()
                .filter(item -> item.clientId.equals(clientId)).count();
            if (activeCount >= properties.getMaxTransfersPerConnection()) {
                sendFileReadyRejected(connection, envelope, clientId, transferId, "TRANSFER_LIMIT_EXCEEDED",
                    "同时进行的文件传输数量超过限制");
                return;
            }

            try {
                Path clientDir = resumeDirectory.resolve(sha256(clientId).substring(0, 24));
                Files.createDirectories(clientDir);
                Path tempFile = clientDir.resolve(transferId + ".part").normalize();
                if (!tempFile.startsWith(resumeDirectory)) {
                    throw new IOException("Illegal temp path");
                }
                RandomAccessFile output = new RandomAccessFile(tempFile.toFile(), "rw");
                output.setLength(0);
                IncomingTransfer transfer = new IncomingTransfer(
                    clientId, transferId, envelope.getMessageId(), purpose, relatedCommandId, fileName,
                    mimeType, sizeBytes, sha256, (int) Math.min(proposedChunkSize, properties.getMaxChunkSizeBytes()),
                    tempFile, output, now()
                );
                incomingTransfers.put(key, transfer);
                sendFileReady(connection, transfer);
            } catch (IOException e) {
                log.warn("Unable to create incoming file transfer: {}", e.getMessage());
                sendFileReadyRejected(connection, envelope, clientId, transferId, "INTERNAL_ERROR", "创建临时文件失败");
            }
        }
    }

    private void handleIncomingComplete(RobotControlConnection connection, ControlEnvelope envelope) {
        Map<String, Object> payload = envelope.getPayload();
        String clientId = stringValue(payload, "clientId", "");
        String transferId = stringValue(payload, "transferId", "");
        if (!connection.getClientId().equals(clientId)) {
            return;
        }
        String key = transferKey(clientId, transferId);
        synchronized (transferLock) {
            IncomingTransfer transfer = incomingTransfers.get(key);
            if (transfer == null) {
                sendFileResultFailure(connection, clientId, transferId, "INVALID_FILE", "传输不存在", envelope.getMessageId());
                return;
            }
            if (transfer.terminalEnvelope != null) {
                resendTerminalWithCurrentCorrelation(connection, transfer.terminalEnvelope, envelope.getMessageId());
                return;
            }
            long sizeBytes = longValue(payload.get("sizeBytes"), -1L);
            String sha256 = stringValue(payload, "sha256", "");
            if (sizeBytes != transfer.sizeBytes) {
                failIncoming(connection, transfer, "FILE_SIZE_MISMATCH", "文件大小不一致", envelope.getMessageId());
                return;
            }
            if (!StringUtils.equals(sha256, transfer.sha256)) {
                failIncoming(connection, transfer, "FILE_HASH_MISMATCH", "FILE_COMPLETE 摘要不一致", envelope.getMessageId());
                return;
            }
            if (transfer.receivedBytes != transfer.sizeBytes) {
                failIncoming(connection, transfer, "FILE_SIZE_MISMATCH", "文件尚未完整接收", envelope.getMessageId());
                return;
            }
            try {
                closeQuietly(transfer);
                String actualSha256 = sha256(transfer.tempFile);
                if (!StringUtils.equals(actualSha256, transfer.sha256)) {
                    failIncoming(connection, transfer, "FILE_HASH_MISMATCH", "文件 SHA-256 校验失败", envelope.getMessageId());
                    return;
                }
                if (LOGIN_QR_PURPOSE.equals(transfer.purpose) && !hasPngSignature(transfer.tempFile)) {
                    failIncoming(connection, transfer, "INVALID_FILE", "登录窗口图片不是合法 PNG", envelope.getMessageId());
                    return;
                }
                String fileId = UUID.randomUUID().toString();
                String storageFileName = fileId + extensionOf(transfer.fileName);
                Path target = fileDirectory.resolve(storageFileName).normalize();
                Files.move(transfer.tempFile, target, StandardCopyOption.REPLACE_EXISTING);
                long ttlMs = LOGIN_QR_PURPOSE.equals(transfer.purpose)
                    ? Math.min(properties.getLoginQrFileTtlMs(), properties.getFileIdTtlMs())
                    : properties.getFileIdTtlMs();
                Instant expiresAt = now().plusMillis(ttlMs);
                RobotControlFile document = RobotControlFile.builder()
                    .fileId(fileId)
                    .clientId(transfer.clientId)
                    .transferId(transfer.transferId)
                    .purpose(transfer.purpose)
                    .relatedCommandId(transfer.relatedCommandId)
                    .fileName(transfer.fileName)
                    .mimeType(transfer.mimeType)
                    .sizeBytes(transfer.sizeBytes)
                    .sha256(transfer.sha256)
                    .storageFileName(storageFileName)
                    .expiresAt(expiresAt)
                    .createdAt(now())
                    .build();
                try {
                    repository.save(document);
                } catch (DataAccessException e) {
                    Files.deleteIfExists(target);
                    throw new IOException("Unable to persist file metadata", e);
                }

                Map<String, Object> resultPayload = new LinkedHashMap<>();
                resultPayload.put("clientId", transfer.clientId);
                resultPayload.put("transferId", transfer.transferId);
                resultPayload.put("success", true);
                resultPayload.put("fileId", fileId);
                resultPayload.put("expiresAt", expiresAt.toString());
                resultPayload.put("code", "OK");
                resultPayload.put("message", "文件接收成功");
                ControlEnvelope resultEnvelope = codec.create("FILE_RESULT", resultPayload, envelope.getMessageId());
                transfer.status = "completed";
                transfer.terminalAt = now().toEpochMilli();
                transfer.terminalEnvelope = resultEnvelope;
                sendRaw(connection, resultEnvelope);
                log.info("Received v1 file: clientId={}, transferId={}, purpose={}, fileId={}, sizeBytes={}",
                    transfer.clientId, transfer.transferId, transfer.purpose, fileId, transfer.sizeBytes);
            } catch (IOException e) {
                log.warn("Unable to finalize incoming file transfer: {}", e.getMessage());
                failIncoming(connection, transfer, "INTERNAL_ERROR", "保存文件失败", envelope.getMessageId());
            }
        }
    }

    private void handleOutgoingReady(RobotControlConnection connection, ControlEnvelope envelope) {
        OutgoingTransfer transfer = findOutgoingByMessage(connection.getClientId(), envelope.getCorrelationId());
        if (transfer != null) {
            transfer.readyFuture.complete(envelope.getPayload());
        }
    }

    private void handleOutgoingChunkAck(RobotControlConnection connection, ControlEnvelope envelope) {
        Map<String, Object> payload = envelope.getPayload();
        String transferId = stringValue(payload, "transferId", "");
        OutgoingTransfer transfer = outgoingTransfers.get(transferKey(connection.getClientId(), transferId));
        if (transfer == null) {
            return;
        }
        long nextOffset = longValue(payload.get("nextOffset"), -1L);
        if (nextOffset < 0) {
            return;
        }
        transfer.ackOffset = nextOffset;
        CompletableFuture<Long> waiter = transfer.ackFuture;
        if (waiter != null && nextOffset >= transfer.ackTarget) {
            waiter.complete(nextOffset);
        }
    }

    private void handleOutgoingResult(RobotControlConnection connection, ControlEnvelope envelope) {
        Map<String, Object> payload = envelope.getPayload();
        String transferId = stringValue(payload, "transferId", "");
        OutgoingTransfer transfer = outgoingTransfers.get(transferKey(connection.getClientId(), transferId));
        if (transfer != null) {
            transfer.resultFuture.complete(envelope.getPayload());
        }
    }

    private void handleCancel(RobotControlConnection connection, ControlEnvelope envelope) {
        Map<String, Object> payload = envelope.getPayload();
        String clientId = stringValue(payload, "clientId", "");
        String transferId = stringValue(payload, "transferId", "");
        String reason = stringValue(payload, "message", "调用方取消传输");
        String key = transferKey(clientId, transferId);
        synchronized (transferLock) {
            IncomingTransfer incoming = incomingTransfers.get(key);
            if (incoming != null && connection.getClientId().equals(clientId)) {
                if (incoming.terminalEnvelope != null) {
                    sendRaw(connection, incoming.terminalEnvelope);
                    return;
                }
                failIncoming(connection, incoming, "FILE_CANCELLED", reason, envelope.getMessageId());
                return;
            }
        }
        OutgoingTransfer outgoing = outgoingTransfers.get(transferKey(connection.getClientId(), transferId));
        if (outgoing != null) {
            Map<String, Object> cancelled = new LinkedHashMap<>();
            cancelled.put("success", false);
            cancelled.put("code", "FILE_CANCELLED");
            cancelled.put("message", reason);
            outgoing.readyFuture.complete(cancelled);
            outgoing.resultFuture.complete(cancelled);
        }
    }

    private void sendFileReady(RobotControlConnection connection, IncomingTransfer transfer) {
        Map<String, Object> payload = readyPayload(transfer, true, transfer.receivedBytes,
            "OK", "可以开始传输");
        sendRaw(connection, codec.create("FILE_READY", payload, transfer.beginMessageId));
    }

    private void sendFileReadyRejected(RobotControlConnection connection, ControlEnvelope envelope,
                                       String clientId, String transferId, String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", clientId);
        payload.put("transferId", transferId);
        payload.put("accepted", false);
        payload.put("resumeOffset", 0);
        payload.put("chunkSizeBytes", 0);
        payload.put("code", code);
        payload.put("message", message);
        sendRaw(connection, codec.create("FILE_READY", payload, envelope.getMessageId()));
    }

    private Map<String, Object> readyPayload(IncomingTransfer transfer, boolean accepted, long resumeOffset,
                                             String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", transfer.clientId);
        payload.put("transferId", transfer.transferId);
        payload.put("accepted", accepted);
        payload.put("resumeOffset", resumeOffset);
        payload.put("chunkSizeBytes", transfer.chunkSizeBytes);
        payload.put("code", code);
        payload.put("message", message);
        return payload;
    }

    private void sendChunkAck(RobotControlConnection connection, IncomingTransfer transfer) {
        transfer.unackedChunks = 0;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", transfer.clientId);
        payload.put("transferId", transfer.transferId);
        payload.put("nextOffset", transfer.receivedBytes);
        sendRaw(connection, codec.create("FILE_CHUNK_ACK", payload, transfer.beginMessageId));
    }

    private void failIncoming(RobotControlConnection connection, IncomingTransfer transfer,
                              String code, String message, String correlationId) {
        closeQuietly(transfer);
        deleteQuietly(transfer.tempFile);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", transfer.clientId);
        payload.put("transferId", transfer.transferId);
        payload.put("success", false);
        payload.put("fileId", null);
        payload.put("expiresAt", null);
        payload.put("code", code);
        payload.put("message", message);
        ControlEnvelope result = codec.create("FILE_RESULT", payload,
            StringUtils.defaultIfBlank(correlationId, transfer.beginMessageId));
        transfer.status = "failed";
        transfer.terminalAt = now().toEpochMilli();
        transfer.terminalEnvelope = result;
        sendRaw(connection, result);
    }

    private void sendFileResultFailure(RobotControlConnection connection, String clientId, String transferId,
                                       String code, String message, String correlationId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientId", clientId);
        payload.put("transferId", transferId);
        payload.put("success", false);
        payload.put("fileId", null);
        payload.put("expiresAt", null);
        payload.put("code", code);
        payload.put("message", message);
        sendRaw(connection, codec.create("FILE_RESULT", payload, correlationId));
    }

    private void resendTerminalWithCurrentCorrelation(RobotControlConnection connection,
                                                       ControlEnvelope terminalEnvelope,
                                                       String correlationId) {
        ControlEnvelope response = ControlEnvelope.builder()
            .protocolVersion(terminalEnvelope.getProtocolVersion())
            .type(terminalEnvelope.getType())
            .messageId(terminalEnvelope.getMessageId())
            .correlationId(correlationId)
            .timestamp(terminalEnvelope.getTimestamp())
            .payload(new LinkedHashMap<>(terminalEnvelope.getPayload()))
            .build();
        sendRaw(connection, response);
    }

    private void sendBinaryChunk(RobotControlConnection connection, String clientId, String transferId,
                                 int chunkIndex, long offset, byte[] data, int dataOffset, int length) {
        try {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("protocolVersion", ControlEnvelope.PROTOCOL_VERSION);
            metadata.put("clientId", clientId);
            metadata.put("transferId", transferId);
            metadata.put("chunkIndex", chunkIndex);
            metadata.put("offset", offset);
            byte[] metadataBytes = objectMapper.writeValueAsBytes(metadata);
            ByteBuffer frame = ByteBuffer.allocate(4 + metadataBytes.length + length);
            frame.putInt(metadataBytes.length);
            frame.put(metadataBytes);
            frame.put(data, dataOffset, length);
            frame.flip();
            synchronized (connection.getSession()) {
                if (!connection.getSession().isOpen()) {
                    throw new IOException("WebSocket session is closed");
                }
                connection.getSession().sendMessage(new BinaryMessage(frame));
            }
        } catch (IOException e) {
            throw new ControlCommandException("FILE_TRANSFER_ABORTED", "发送文件分块失败: " + e.getMessage(), true);
        }
    }

    private boolean sendEnvelope(RobotControlConnection connection, ControlEnvelope envelope) {
        try {
            synchronized (connection.getSession()) {
                if (!connection.getSession().isOpen()) {
                    return false;
                }
                connection.getSession().sendMessage(new TextMessage(codec.serialize(envelope)));
                return true;
            }
        } catch (IOException e) {
            log.warn("Failed to send file protocol envelope: {}", e.getMessage());
            return false;
        }
    }

    private void sendRaw(RobotControlConnection connection, ControlEnvelope envelope) {
        sendEnvelope(connection, envelope);
    }

    private void sendError(RobotControlConnection connection, String correlationId, String code,
                           String message, boolean retryable) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        payload.put("retryable", retryable);
        sendRaw(connection, codec.create("ERROR", payload, correlationId));
    }

    private OutgoingTransfer findOutgoingByMessage(String clientId, String messageId) {
        if (StringUtils.isBlank(messageId)) {
            return null;
        }
        for (OutgoingTransfer transfer : outgoingTransfers.values()) {
            if (transfer.clientId.equals(clientId) && messageId.equals(transfer.beginMessageId)) {
                return transfer;
            }
        }
        return null;
    }

    private void ensureTransferLimit(String clientId) {
        long active = outgoingTransfers.values().stream()
            .filter(item -> item.clientId.equals(clientId)).count()
            + incomingTransfers.values().stream()
            .filter(item -> item.clientId.equals(clientId) && "receiving".equals(item.status)).count();
        if (active > properties.getMaxTransfersPerConnection()) {
            throw new ControlCommandException("TRANSFER_LIMIT_EXCEEDED", "同时进行的文件传输数量超过限制", true);
        }
    }

    private void ensureBeforeDeadline(long deadline) {
        if (System.currentTimeMillis() >= deadline) {
            throw new ControlCommandException("FILE_TRANSFER_ABORTED", "文件传输超时", true);
        }
    }

    private String validateFileName(String fileName) {
        if (!isSafeFileName(fileName)) {
            throw new ControlCommandException("INVALID_FILE", "文件名不合法", false);
        }
        return fileName.trim();
    }

    private boolean isSafeFileName(String fileName) {
        if (StringUtils.isBlank(fileName) || fileName.length() > 255) {
            return false;
        }
        String normalized = fileName.trim();
        if (normalized.contains("/") || normalized.contains("\\")
            || ".".equals(normalized) || "..".equals(normalized)) {
            return false;
        }
        for (int i = 0; i < normalized.length(); i++) {
            if (Character.isISOControl(normalized.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private void validateMimeType(String mimeType) {
        if (StringUtils.isBlank(mimeType) || mimeType.length() > 128) {
            throw new ControlCommandException("INVALID_FILE", "mimeType 无效", false);
        }
    }

    private String extensionOf(String fileName) {
        int index = fileName.lastIndexOf('.');
        if (index <= 0 || index == fileName.length() - 1) {
            return "";
        }
        String extension = fileName.substring(index + 1).toLowerCase(Locale.ROOT);
        return extension.matches("[a-z0-9]{1,16}") ? "." + extension : "";
    }

    private boolean isValidSha256(String value) {
        return value != null && value.matches("^[0-9a-f]{64}$");
    }

    private boolean isLoginQrCommand(String clientId, String relatedCommandId) {
        if (StringUtils.isBlank(relatedCommandId)) {
            return false;
        }
        try {
            RobotControlCommand command = commandRepository.findById(relatedCommandId).orElse(null);
            return command != null
                && StringUtils.equals(clientId, command.getClientId())
                && "GET_LOGIN_QR".equals(command.getCommandType())
                && !command.isTerminal();
        } catch (DataAccessException e) {
            log.warn("Unable to validate LOGIN_QR command relation: {}", e.getMessage());
            return false;
        }
    }

    private boolean hasPngSignature(Path file) throws IOException {
        byte[] header = new byte[PNG_SIGNATURE.length];
        int read = 0;
        try (java.io.InputStream input = Files.newInputStream(file)) {
            while (read < header.length) {
                int current = input.read(header, read, header.length - read);
                if (current < 0) {
                    return false;
                }
                read += current;
            }
        }
        return Arrays.equals(PNG_SIGNATURE, header);
    }

    private String transferKey(String clientId, String transferId) {
        return clientId + "::" + transferId;
    }

    private String stringValue(Map<String, Object> payload, String key, String defaultValue) {
        if (payload == null) {
            return defaultValue;
        }
        Object value = payload.get(key);
        return value instanceof String ? (String) value : defaultValue;
    }

    private long longValue(Object value, long defaultValue) {
        if (!(value instanceof Number)) {
            return defaultValue;
        }
        Number number = (Number) value;
        double asDouble = number.doubleValue();
        if (!Double.isFinite(asDouble) || asDouble != Math.floor(asDouble)) {
            return defaultValue;
        }
        return number.longValue();
    }

    private String sha256(byte[] data) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return hex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private String hex(byte[] digest) {
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte current : digest) {
            result.append(String.format("%02x", current));
        }
        return result.toString();
    }

    private void closeQuietly(IncomingTransfer transfer) {
        if (transfer.output != null) {
            try {
                transfer.output.close();
            } catch (IOException ignored) {
                // 清理阶段忽略关闭异常。
            }
            transfer.output = null;
        }
    }

    private void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // 临时文件清理失败由下一次清理任务继续处理。
            }
        }
    }

    private void deleteStoredFile(RobotControlFile file) {
        Path path = fileDirectory.resolve(file.getStorageFileName()).normalize();
        if (path.startsWith(fileDirectory)) {
            deleteQuietly(path);
        }
    }

    private Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private static final class IncomingTransfer {
        private final String clientId;
        private final String transferId;
        private String beginMessageId;
        private final String purpose;
        private final String relatedCommandId;
        private final String fileName;
        private final String mimeType;
        private final long sizeBytes;
        private final String sha256;
        private final int chunkSizeBytes;
        private final Path tempFile;
        private RandomAccessFile output;
        private long receivedBytes;
        private int unackedChunks;
        private long lastActivityAt;
        private String status = "receiving";
        private long terminalAt;
        private ControlEnvelope terminalEnvelope;

        private IncomingTransfer(String clientId, String transferId, String beginMessageId,
                                 String purpose, String relatedCommandId, String fileName, String mimeType,
                                 long sizeBytes, String sha256, int chunkSizeBytes, Path tempFile,
                                 RandomAccessFile output, Instant createdAt) {
            this.clientId = clientId;
            this.transferId = transferId;
            this.beginMessageId = beginMessageId;
            this.purpose = purpose;
            this.relatedCommandId = relatedCommandId;
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
            this.chunkSizeBytes = chunkSizeBytes;
            this.tempFile = tempFile;
            this.output = output;
            this.lastActivityAt = createdAt.toEpochMilli();
        }

        private boolean matches(String clientId, String transferId, String purpose, String relatedCommandId,
                                String fileName, String mimeType, long sizeBytes, String sha256,
                                long proposedChunkSize) {
            return this.clientId.equals(clientId)
                && this.transferId.equals(transferId)
                && this.purpose.equals(purpose)
                && StringUtils.equals(this.relatedCommandId, relatedCommandId)
                && this.fileName.equals(fileName)
                && this.mimeType.equals(mimeType)
                && this.sizeBytes == sizeBytes
                && this.sha256.equals(sha256)
                && this.chunkSizeBytes == proposedChunkSize;
        }

        private void touch(Instant timestamp) {
            this.lastActivityAt = timestamp.toEpochMilli();
        }
    }

    private static final class OutgoingTransfer {
        private final String clientId;
        private final String transferId;
        private final String fileName;
        private final String mimeType;
        private final byte[] data;
        private final String sha256;
        private volatile int chunkSizeBytes;
        private volatile String beginMessageId;
        private volatile String completeMessageId;
        private volatile long ackOffset;
        private volatile long ackTarget;
        private volatile CompletableFuture<Long> ackFuture;
        private final CompletableFuture<Map<String, Object>> readyFuture = new CompletableFuture<>();
        private final CompletableFuture<Map<String, Object>> resultFuture = new CompletableFuture<>();
        private final long expiresAt;

        private OutgoingTransfer(String clientId, String transferId, String fileName, String mimeType,
                                 byte[] data, String sha256, int chunkSizeBytes) {
            this.clientId = clientId;
            this.transferId = transferId;
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.data = data;
            this.sha256 = sha256;
            this.chunkSizeBytes = chunkSizeBytes;
            this.expiresAt = System.currentTimeMillis() + 5 * 60_000L;
        }
    }

    @Data
    @AllArgsConstructor
    public static class DownloadedFile {
        private RobotControlFile metadata;
        private Path path;
    }
}
