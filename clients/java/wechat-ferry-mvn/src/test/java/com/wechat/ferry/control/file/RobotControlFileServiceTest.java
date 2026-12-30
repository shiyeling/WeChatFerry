package com.wechat.ferry.control.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.wechat.ferry.control.config.ControlProtocolProperties;
import com.wechat.ferry.control.command.ControlCommandException;
import com.wechat.ferry.control.command.RobotControlCommand;
import com.wechat.ferry.control.command.RobotControlCommandRepository;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.control.protocol.ControlEnvelope;
import com.wechat.ferry.control.protocol.ControlEnvelopeCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RobotControlFileServiceTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private RobotControlConnectionRegistry connectionRegistry;
    private RobotControlCommandRepositoryStub repositoryStub;
    private RobotControlFileRepository repository;
    private RobotControlCommandRepository commandRepository;
    private ControlEnvelopeCodec codec;
    private RobotControlFileService service;
    private RobotControlConnection connection;
    private TestSession session;

    @BeforeEach
    void setUp() throws Exception {
        connectionRegistry = new RobotControlConnectionRegistry();
        repository = mock(RobotControlFileRepository.class);
        commandRepository = mock(RobotControlCommandRepository.class);
        repositoryStub = new RobotControlCommandRepositoryStub();
        lenient().when(repository.save(any(RobotControlFile.class))).thenAnswer(invocation -> {
            RobotControlFile file = invocation.getArgument(0);
            repositoryStub.files.put(file.getFileId(), file);
            return file;
        });
        lenient().when(repository.findById(anyString())).thenAnswer(invocation ->
            Optional.ofNullable(repositoryStub.files.get(invocation.getArgument(0))));
        lenient().when(repository.findByExpiresAtBefore(any())).thenReturn(Collections.emptyList());

        ControlProtocolProperties properties = new ControlProtocolProperties();
        properties.setFileStorageDir(tempDir.toString());
        properties.setMaxFileSizeBytes(10 * 1024 * 1024L);
        properties.setMaxChunkSizeBytes(1024 * 1024);
        properties.setFileTransferTimeoutMs(5_000L);
        properties.setFileAckTimeoutMs(1_000L);
        codec = new ControlEnvelopeCodec(objectMapper);
        service = new RobotControlFileService(
            connectionRegistry, codec, properties, repository, commandRepository, objectMapper
        );

        session = new TestSession("session-file");
        connection = connectionRegistry.registerNewConnection(session.session);
        connection.markAuthenticated("robot-1", "token-1", "wx-robot-client", "1.0.0",
            "10000000-0000-4000-8000-000000000002", "10000000-0000-4000-8000-000000000003",
            "win32", "x64", System.currentTimeMillis());
        connectionRegistry.markAuthenticated(connection);
        connectionRegistry.markReady(connection,
            new LinkedHashSet<>(Arrays.asList("file.transfer", "screen.capture", "message.image")),
            new LinkedHashSet<>(Arrays.asList("SCREENSHOT", "SEND_IMAGE")), "nng-pair1");
    }

    @Test
    void receivesScreenshotChunksAndPersistsReusableFileId() throws Exception {
        byte[] content = "BMP-CONTENT".getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256(content);
        String transferId = UUID.randomUUID().toString();
        String commandId = UUID.randomUUID().toString();
        Map<String, Object> beginPayload = new LinkedHashMap<>();
        beginPayload.put("clientId", "robot-1");
        beginPayload.put("transferId", transferId);
        beginPayload.put("destination", "server");
        beginPayload.put("purpose", "SCREENSHOT");
        beginPayload.put("relatedCommandId", commandId);
        beginPayload.put("fileName", "screenshot.bmp");
        beginPayload.put("mimeType", "image/bmp");
        beginPayload.put("sizeBytes", content.length);
        beginPayload.put("sha256", sha256);
        beginPayload.put("chunkSizeBytes", 4);
        ControlEnvelope begin = codec.create("FILE_BEGIN", beginPayload, null);

        service.handleEnvelope(connection, begin);
        JsonNode ready = latestText("FILE_READY");
        assertThat(ready.path("payload").path("accepted").asBoolean()).isTrue();
        assertThat(ready.path("payload").path("resumeOffset").asLong()).isZero();
        assertThat(ready.path("payload").path("chunkSizeBytes").asInt()).isEqualTo(4);

        int offset = 0;
        int chunkIndex = 0;
        while (offset < content.length) {
            int length = Math.min(4, content.length - offset);
            service.handleBinaryFrame(connection,
                binaryChunk("robot-1", transferId, chunkIndex, offset, content, offset, length));
            offset += length;
            chunkIndex++;
        }
        JsonNode lastAck = latestText("FILE_CHUNK_ACK");
        assertThat(lastAck.path("payload").path("nextOffset").asLong()).isEqualTo(content.length);

        Map<String, Object> completePayload = new LinkedHashMap<>();
        completePayload.put("clientId", "robot-1");
        completePayload.put("transferId", transferId);
        completePayload.put("sizeBytes", content.length);
        completePayload.put("sha256", sha256);
        ControlEnvelope complete = codec.create("FILE_COMPLETE", completePayload, null);
        service.handleEnvelope(connection, complete);

        JsonNode result = latestText("FILE_RESULT");
        assertThat(result.path("payload").path("success").asBoolean()).isTrue();
        String fileId = result.path("payload").path("fileId").asText();
        assertThat(fileId).isNotBlank();

        RobotControlFileService.DownloadedFile downloaded = service.loadFile(fileId);
        assertThat(Files.readAllBytes(downloaded.getPath())).isEqualTo(content);
        assertThat(downloaded.getMetadata().getPurpose()).isEqualTo("SCREENSHOT");
        assertThat(downloaded.getMetadata().getRelatedCommandId()).isEqualTo(commandId);
    }

    @Test
    void receivesLoginQrPngForRelatedCommandWithShortTtl() throws Exception {
        byte[] content = new byte[]{
            (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4
        };
        String sha256 = sha256(content);
        String transferId = UUID.randomUUID().toString();
        String commandId = UUID.randomUUID().toString();
        RobotControlCommand command = RobotControlCommand.builder()
            .commandId(commandId)
            .clientId("robot-1")
            .commandType("GET_LOGIN_QR")
            .terminal(false)
            .build();
        when(commandRepository.findById(commandId)).thenReturn(Optional.of(command));

        Map<String, Object> beginPayload = new LinkedHashMap<>();
        beginPayload.put("clientId", "robot-1");
        beginPayload.put("transferId", transferId);
        beginPayload.put("destination", "server");
        beginPayload.put("purpose", "LOGIN_QR");
        beginPayload.put("relatedCommandId", commandId);
        beginPayload.put("fileName", "login-qr.png");
        beginPayload.put("mimeType", "image/png");
        beginPayload.put("sizeBytes", content.length);
        beginPayload.put("sha256", sha256);
        beginPayload.put("chunkSizeBytes", content.length);
        service.handleEnvelope(connection, codec.create("FILE_BEGIN", beginPayload, null));
        assertThat(latestText("FILE_READY").path("payload").path("accepted").asBoolean()).isTrue();

        service.handleBinaryFrame(connection,
            binaryChunk("robot-1", transferId, 0, 0, content, 0, content.length));
        Map<String, Object> completePayload = new LinkedHashMap<>();
        completePayload.put("clientId", "robot-1");
        completePayload.put("transferId", transferId);
        completePayload.put("sizeBytes", content.length);
        completePayload.put("sha256", sha256);
        service.handleEnvelope(connection, codec.create("FILE_COMPLETE", completePayload, null));

        JsonNode result = latestText("FILE_RESULT");
        assertThat(result.path("payload").path("success").asBoolean()).isTrue();
        RobotControlFile file = service.loadFile(result.path("payload").path("fileId").asText()).getMetadata();
        assertThat(file.getPurpose()).isEqualTo("LOGIN_QR");
        assertThat(file.getRelatedCommandId()).isEqualTo(commandId);
        assertThat(file.getMimeType()).isEqualTo("image/png");
        assertThat(file.getExpiresAt()).isBefore(Instant.now().plusSeconds(125));
    }

    @Test
    void rejectsLoginQrFileThatIsNotOwnedByGetLoginQrCommand() throws Exception {
        String commandId = UUID.randomUUID().toString();
        when(commandRepository.findById(commandId)).thenReturn(Optional.empty());
        Map<String, Object> beginPayload = new LinkedHashMap<>();
        beginPayload.put("clientId", "robot-1");
        beginPayload.put("transferId", UUID.randomUUID().toString());
        beginPayload.put("destination", "server");
        beginPayload.put("purpose", "LOGIN_QR");
        beginPayload.put("relatedCommandId", commandId);
        beginPayload.put("fileName", "login-qr.png");
        beginPayload.put("mimeType", "image/png");
        beginPayload.put("sizeBytes", 12);
        beginPayload.put("sha256", sha256(new byte[]{1, 2, 3}));
        beginPayload.put("chunkSizeBytes", 12);

        service.handleEnvelope(connection, codec.create("FILE_BEGIN", beginPayload, null));

        JsonNode ready = latestText("FILE_READY");
        assertThat(ready.path("payload").path("accepted").asBoolean()).isFalse();
        assertThat(ready.path("payload").path("code").asText()).isEqualTo("INVALID_FILE");
    }

    @Test
    void uploadsMp4FileToClientUsingReadAckAndCompleteRoundTrip() throws Exception {
        byte[] content = "MP4-BYTES-1234567890".getBytes(StandardCharsets.UTF_8);
        final RobotControlFileService[] serviceHolder = new RobotControlFileService[]{service};
        final RobotControlConnection[] connectionHolder = new RobotControlConnection[]{connection};
        session.onMessage = message -> {
            try {
                if (message instanceof TextMessage) {
                    JsonNode envelope = objectMapper.readTree(((TextMessage) message).getPayload());
                    String type = envelope.path("type").asText();
                    if ("FILE_BEGIN".equals(type)) {
                        serviceHolder[0].handleEnvelope(connectionHolder[0], codec.create("FILE_READY",
                            readyPayload("robot-1", envelope),
                            envelope.path("messageId").asText()
                        ));
                    } else if ("FILE_COMPLETE".equals(type)) {
                        Map<String, Object> result = new LinkedHashMap<>();
                        result.put("clientId", "robot-1");
                        result.put("transferId", envelope.path("payload").path("transferId").asText());
                        result.put("success", true);
                        result.put("fileId", "client-file-1");
                        result.put("expiresAt", Instant.now().plusSeconds(1800).toString());
                        result.put("code", "OK");
                        result.put("message", "文件接收成功");
                        serviceHolder[0].handleEnvelope(connectionHolder[0], codec.create(
                            "FILE_RESULT", result, envelope.path("messageId").asText()
                        ));
                    }
                } else if (message instanceof BinaryMessage) {
                    BinaryMessage binary = (BinaryMessage) message;
                    ByteBuffer buffer = binary.getPayload().duplicate();
                    int metadataLength = buffer.getInt();
                    byte[] metadataBytes = new byte[metadataLength];
                    buffer.get(metadataBytes);
                    JsonNode metadata = objectMapper.readTree(metadataBytes);
                    int payloadLength = buffer.remaining();
                    Map<String, Object> ackPayload = new LinkedHashMap<>();
                    ackPayload.put("clientId", "robot-1");
                    ackPayload.put("transferId", metadata.path("transferId").asText());
                    ackPayload.put("nextOffset", metadata.path("offset").asLong() + payloadLength);
                    serviceHolder[0].handleEnvelope(connectionHolder[0], codec.create(
                        "FILE_CHUNK_ACK", ackPayload, null
                    ));
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };

        FileTransferResult result = service.sendFileToClient(
            "robot-1", "大屏与小程序联动.mp4", "video/mp4", content, null
        );

        assertThat(result.getFileId()).isEqualTo("client-file-1");
        assertThat(result.getSizeBytes()).isEqualTo(content.length);
        assertThat(result.getSha256()).isEqualTo(sha256(content));
        assertThat(session.messages.stream().filter(TextMessage.class::isInstance)
            .map(message -> ((TextMessage) message).getPayload())
            .anyMatch(payload -> payload.contains("\"type\":\"FILE_BEGIN\""))).isTrue();
        assertThat(session.messages.stream().filter(BinaryMessage.class::isInstance).count()).isGreaterThan(0);
    }

    @Test
    void rejectsFileNameWithPathTraversal() {
        assertThatThrownBy(() -> service.sendFileToClient(
            "robot-1", "../大屏与小程序联动.mp4", "video/mp4", new byte[]{1, 2, 3}, null
        )).isInstanceOf(ControlCommandException.class)
            .hasMessageContaining("文件名不合法");
    }

    private Map<String, Object> readyPayload(String clientId, JsonNode beginEnvelope) {
        JsonNode beginPayload = beginEnvelope.path("payload");
        Map<String, Object> ready = new LinkedHashMap<>();
        ready.put("clientId", clientId);
        ready.put("transferId", beginPayload.path("transferId").asText());
        ready.put("accepted", true);
        ready.put("resumeOffset", 0);
        ready.put("chunkSizeBytes", beginPayload.path("chunkSizeBytes").asInt());
        ready.put("code", "OK");
        ready.put("message", "可以开始传输");
        return ready;
    }

    private BinaryMessage binaryChunk(String clientId, String transferId, int chunkIndex, int offset,
                                      byte[] content, int dataOffset, int length) throws Exception {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("protocolVersion", 1);
        metadata.put("clientId", clientId);
        metadata.put("transferId", transferId);
        metadata.put("chunkIndex", chunkIndex);
        metadata.put("offset", offset);
        byte[] metadataBytes = objectMapper.writeValueAsBytes(metadata);
        ByteBuffer frame = ByteBuffer.allocate(4 + metadataBytes.length + length);
        frame.putInt(metadataBytes.length);
        frame.put(metadataBytes);
        frame.put(content, dataOffset, length);
        frame.flip();
        return new BinaryMessage(frame);
    }

    private JsonNode latestText(String type) throws Exception {
        List<JsonNode> matches = session.messages.stream()
            .filter(TextMessage.class::isInstance)
            .map(message -> ((TextMessage) message).getPayload())
            .map(this::readTree)
            .filter(node -> type.equals(node.path("type").asText()))
            .collect(Collectors.toList());
        assertThat(matches).isNotEmpty();
        return matches.get(matches.size() - 1);
    }

    private JsonNode readTree(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String sha256(byte[] value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(value);
        StringBuilder result = new StringBuilder();
        for (byte current : digest) {
            result.append(String.format("%02x", current));
        }
        return result.toString();
    }

    private static final class TestSession {
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final WebSocketSession session;
        private final List<WebSocketMessage<?>> messages = new ArrayList<>();
        private java.util.function.Consumer<WebSocketMessage<?>> onMessage = ignored -> { };

        private TestSession(String id) throws Exception {
            session = mock(WebSocketSession.class);
            when(session.getId()).thenReturn(id);
            when(session.isOpen()).thenAnswer(invocation -> open.get());
            doAnswer(invocation -> {
                open.set(false);
                return null;
            }).when(session).close(any(CloseStatus.class));
            doAnswer(invocation -> {
                WebSocketMessage<?> message = invocation.getArgument(0);
                messages.add(message);
                onMessage.accept(message);
                return null;
            }).when(session).sendMessage(any());
        }
    }

    private static final class RobotControlCommandRepositoryStub {
        private final Map<String, RobotControlFile> files = new LinkedHashMap<>();
    }
}
