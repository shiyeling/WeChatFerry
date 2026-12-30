package com.wechat.ferry.control.command;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.wechat.ferry.control.config.ControlProtocolProperties;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.control.protocol.ControlEnvelope;
import com.wechat.ferry.control.protocol.ControlEnvelopeCodec;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.TextMessage;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.wechat.ferry.control.command.RobotControlCommandStatus.ACKED;
import static com.wechat.ferry.control.command.RobotControlCommandStatus.CANCELLED;
import static com.wechat.ferry.control.command.RobotControlCommandStatus.CREATED;
import static com.wechat.ferry.control.command.RobotControlCommandStatus.EXPIRED;
import static com.wechat.ferry.control.command.RobotControlCommandStatus.FAILED;
import static com.wechat.ferry.control.command.RobotControlCommandStatus.RUNNING;
import static com.wechat.ferry.control.command.RobotControlCommandStatus.SENT;
import static com.wechat.ferry.control.command.RobotControlCommandStatus.SUCCEEDED;

/**
 * v1 命令调度器，负责下发、重发、ACK/结果确认、幂等与恢复。
 */
@Service
@Slf4j
public class RobotControlCommandService {

    private static final Map<String, List<String>> COMMAND_CAPABILITY_REQUIREMENTS;
    private static final Set<String> SUPPORTED_COMMAND_TYPES;

    static {
        Map<String, List<String>> requirements = new LinkedHashMap<>();
        requirements.put("WECHAT_START", Collections.singletonList("wechat.start"));
        requirements.put("WECHAT_STOP", Collections.singletonList("wechat.stop"));
        requirements.put("WECHAT_RESTART", Collections.singletonList("wechat.stop"));
        requirements.put("GET_ACCOUNT", Collections.singletonList("wechat.account"));
        requirements.put("LIST_CONTACTS", Collections.singletonList("wechat.contacts"));
        requirements.put("LIST_GROUPS", Collections.singletonList("wechat.groups"));
        requirements.put("SEND_TEXT", Collections.singletonList("message.text"));
        requirements.put("SEND_IMAGE", Arrays.asList("message.image", "file.transfer"));
        requirements.put("SEND_FILE", Arrays.asList("message.file", "file.transfer"));
        requirements.put("SEND_XML", Collections.singletonList("message.xml"));
        requirements.put("SEND_EMOTION", Arrays.asList("message.emotion", "file.transfer"));
        requirements.put("SEND_RICH_TEXT", Collections.singletonList("message.richtext"));
        requirements.put("SEND_PAT", Collections.singletonList("message.pat"));
        requirements.put("GET_LOGIN_QR", Arrays.asList("wechat.login.qr", "file.transfer"));
        requirements.put("WECHAT_CLICK_LOGIN", Collections.singletonList("wechat.login.auto"));
        requirements.put("SCREENSHOT", Arrays.asList("screen.capture", "file.transfer"));
        COMMAND_CAPABILITY_REQUIREMENTS = Collections.unmodifiableMap(requirements);
        SUPPORTED_COMMAND_TYPES = Collections.unmodifiableSet(new LinkedHashSet<>(requirements.keySet()));
    }

    private final RobotControlConnectionRegistry connectionRegistry;
    private final ControlEnvelopeCodec codec;
    private final ControlProtocolProperties properties;
    private final RobotControlCommandRepository repository;
    private final ObjectMapper canonicalObjectMapper;
    private final ConcurrentHashMap<String, Object> idempotencyLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RobotControlCommand> pendingCommands = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<RobotControlCommand>> commandWaiters =
        new ConcurrentHashMap<>();

    public RobotControlCommandService(RobotControlConnectionRegistry connectionRegistry,
                                      ControlEnvelopeCodec codec,
                                      ControlProtocolProperties properties,
                                      RobotControlCommandRepository repository,
                                      ObjectMapper objectMapper) {
        this.connectionRegistry = connectionRegistry;
        this.codec = codec;
        this.properties = properties;
        this.repository = repository;
        this.canonicalObjectMapper = objectMapper.copy()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public Set<String> negotiateCommandTypes(Set<String> acceptedCapabilities) {
        Set<String> commandTypes = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : COMMAND_CAPABILITY_REQUIREMENTS.entrySet()) {
            if (acceptedCapabilities.containsAll(entry.getValue())) {
                commandTypes.add(entry.getKey());
            }
        }
        return commandTypes;
    }

    public Set<String> getSupportedCommandTypes() {
        return SUPPORTED_COMMAND_TYPES;
    }

    /**
     * 创建并发送命令。相同 (clientId, idempotencyKey) 且参数一致时返回已有记录；参数不同则拒绝。
     */
    public RobotControlCommandView createAndSend(String clientId, String commandType,
                                                 Map<String, Object> payload,
                                                 String requestedIdempotencyKey) {
        if (StringUtils.isBlank(clientId)) {
            throw new ControlCommandException("INVALID_ARGUMENT", "clientId 不能为空", false);
        }
        if (!SUPPORTED_COMMAND_TYPES.contains(commandType)) {
            throw new ControlCommandException("UNSUPPORTED_COMMAND", "不支持的命令: " + commandType, false);
        }
        RobotControlConnection connection = connectionRegistry.getActiveReadyConnection(clientId);
        if (connection == null) {
            throw new ControlCommandException("CLIENT_BUSY", "客户端不在线或尚未完成注册", true);
        }
        if (!connection.getCommandTypes().contains(commandType)) {
            throw new ControlCommandException("UNSUPPORTED_COMMAND", "客户端未协商该命令: " + commandType, false);
        }

        Map<String, Object> normalizedPayload = payload == null
            ? new LinkedHashMap<>()
            : new LinkedHashMap<>(payload);
        String parameterHash = parameterHash(commandType, normalizedPayload);
        String commandId = UUID.randomUUID().toString();
        String idempotencyKey = StringUtils.isBlank(requestedIdempotencyKey)
            ? commandId
            : requestedIdempotencyKey.trim();
        Object lock = idempotencyLocks.computeIfAbsent(
            clientId + "::" + idempotencyKey, ignored -> new Object()
        );

        synchronized (lock) {
            try {
                java.util.Optional<RobotControlCommand> existing = repository
                    .findByClientIdAndIdempotencyKey(clientId, idempotencyKey);
                if (existing.isPresent()) {
                    RobotControlCommand command = existing.get();
                    if (!StringUtils.equals(parameterHash, command.getParameterHash())) {
                        throw new ControlCommandException(
                            "IDEMPOTENCY_CONFLICT",
                            "同一幂等键对应了不同的命令类型或参数",
                            false
                        );
                    }
                    return RobotControlCommandView.from(command, true);
                }

                Instant now = now();
                RobotControlCommand command = RobotControlCommand.builder()
                    .commandId(commandId)
                    .clientId(clientId)
                    .idempotencyKey(idempotencyKey)
                    .commandMessageId(UUID.randomUUID().toString())
                    .commandType(commandType)
                    .parameterHash(parameterHash)
                    .commandPayload(normalizedPayload)
                    .status(CREATED)
                    .commandTimestamp(now)
                    .startDeadlineAt(now.plusMillis(properties.getCommandStartWindowMs()))
                    .resultDeadlineAt(now.plusMillis(properties.getCommandMaxLifetimeMs()))
                    .createdAt(now)
                    .updatedAt(now)
                    .terminal(false)
                    .build();
                command = repository.save(command);
                pendingCommands.put(command.getCommandId(), command);
                command = sendCommand(command, connection);
                log.info("Created v1 command: commandId={}, clientId={}, type={}, attempts={}",
                    command.getCommandId(), clientId, commandType, command.getSendAttempts());
                return RobotControlCommandView.from(command, false);
            } catch (DataAccessException e) {
                throw new ControlCommandException("INTERNAL_ERROR", "命令存储暂时不可用", true);
            }
        }
    }

    public RobotControlCommandView getCommand(String commandId) {
        RobotControlCommand command = repository.findById(commandId)
            .orElseThrow(() -> new ControlCommandException("INVALID_PAYLOAD", "命令不存在: " + commandId, false));
        return RobotControlCommandView.from(command, false);
    }

    /**
     * 创建命令并等待客户端产生终态结果，供保持 HTTP 契约的上行业务接口在内部调用。
     */
    public RobotControlCommandView executeAndWait(String clientId, String commandType,
                                                  Map<String, Object> payload,
                                                  String requestedIdempotencyKey,
                                                  long timeoutMs) {
        RobotControlCommandView created = createAndSend(clientId, commandType, payload, requestedIdempotencyKey);
        if (created.isTerminal()) {
            return created;
        }
        RobotControlCommand terminal = awaitTerminalCommand(created.getCommandId(), timeoutMs);
        return RobotControlCommandView.from(terminal, created.isDuplicate());
    }

    public RobotControlCommandView cancelCommand(String clientId, String commandId, String reason) {
        RobotControlConnection connection = connectionRegistry.getActiveReadyConnection(clientId);
        if (connection == null) {
            throw new ControlCommandException("CLIENT_BUSY", "客户端不在线或尚未完成注册", true);
        }
        RobotControlCommand command = repository.findById(commandId)
            .filter(item -> StringUtils.equals(clientId, item.getClientId()))
            .orElseThrow(() -> new ControlCommandException("INVALID_PAYLOAD", "命令不存在", false));
        if (command.isTerminal()) {
            return RobotControlCommandView.from(command, true);
        }
        pendingCommands.putIfAbsent(commandId, command);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("commandId", commandId);
        payload.put("reason", StringUtils.defaultIfBlank(reason, "request_cancelled"));
        sendEnvelope(connection, codec.create("COMMAND_CANCEL", payload, null));
        return RobotControlCommandView.from(command, false);
    }

    /**
     * 客户端重连并注册成功后，补发所有未终态命令。
     */
    public void onConnectionReady(String clientId) {
        RobotControlConnection connection = connectionRegistry.getActiveReadyConnection(clientId);
        if (connection == null) {
            return;
        }
        try {
            for (RobotControlCommand command : repository.findByClientIdAndTerminalFalse(clientId)) {
                pendingCommands.put(command.getCommandId(), command);
                if (isSendAllowed(command, now()) && command.getSendAttempts() < properties.getCommandMaxSendAttempts()) {
                    sendCommand(command, connection);
                }
            }
        } catch (DataAccessException e) {
            log.warn("Unable to restore pending commands for clientId={}: {}", clientId, e.getMessage());
        }
    }

    public void handleCommandAck(RobotControlConnection connection, ControlEnvelope envelope) {
        ensureCurrentReadyConnection(connection);
        Map<String, Object> payload = envelope.getPayload();
        String commandId = stringValue(payload, "commandId");
        if (!ControlEnvelopeCodec.isUuid(commandId)) {
            throw new ControlCommandException("INVALID_PAYLOAD", "COMMAND_ACK.commandId 无效", false);
        }
        RobotControlCommand command = findOwnedCommand(connection, commandId);
        if (command.isTerminal()) {
            return;
        }

        Object acceptedValue = payload.get("accepted");
        if (!(acceptedValue instanceof Boolean)) {
            throw new ControlCommandException("INVALID_PAYLOAD", "COMMAND_ACK.accepted 必须是布尔值", false);
        }
        Instant now = now();
        if (!((Boolean) acceptedValue)) {
            command.setStatus(FAILED);
            command.setTerminal(true);
            command.setFinishedAt(now);
            command.setResultStatus(FAILED);
            command.setResultCode(StringUtils.defaultIfBlank(stringValue(payload, "code"), "UNSUPPORTED_COMMAND"));
            command.setResultMessage(StringUtils.defaultString(stringValue(payload, "message")));
            command.setResultReceivedAt(now);
            idempotencyLocks.remove(command.getClientId() + "::" + command.getIdempotencyKey());
            pendingCommands.remove(commandId);
        } else {
            command.setStatus(Boolean.TRUE.equals(payload.get("inProgress")) ? RUNNING : ACKED);
            command.setAckedAt(now);
        }
        command.setUpdatedAt(now);
        repository.save(command);
        if (command.isTerminal()) {
            completeWaiters(command);
        }
    }

    public void handleCommandResult(RobotControlConnection connection, ControlEnvelope envelope) {
        ensureCurrentReadyConnection(connection);
        Map<String, Object> payload = envelope.getPayload();
        String commandId = stringValue(payload, "commandId");
        if (!ControlEnvelopeCodec.isUuid(commandId)) {
            throw new ControlCommandException("INVALID_PAYLOAD", "COMMAND_RESULT.commandId 无效", false);
        }
        RobotControlCommand command = findOwnedCommand(connection, commandId);
        String resultStatus = stringValue(payload, "status");
        if (!Arrays.asList(SUCCEEDED, FAILED, CANCELLED).contains(resultStatus)) {
            throw new ControlCommandException("INVALID_PAYLOAD", "COMMAND_RESULT.status 无效", false);
        }
        if (!StringUtils.equals(command.getCommandType(), stringValue(payload, "commandType"))) {
            throw new ControlCommandException("INVALID_PAYLOAD", "COMMAND_RESULT.commandType 与命令不一致", false);
        }

        Instant now = now();
        if (!command.isTerminal()) {
            command.setStatus(resultStatus);
            command.setTerminal(true);
            command.setResultStatus(resultStatus);
            command.setResultCode(StringUtils.defaultIfBlank(stringValue(payload, "code"),
                SUCCEEDED.equals(resultStatus) ? "OK" : "INTERNAL_ERROR"));
            command.setResultMessage(StringUtils.defaultString(stringValue(payload, "message")));
            command.setResultStartedAt(instantValue(payload.get("startedAt")));
            command.setResultFinishedAt(instantValue(payload.get("finishedAt")));
            command.setFinishedAt(command.getResultFinishedAt() == null ? now : command.getResultFinishedAt());
            command.setResultReceivedAt(now);
            command.setResultData(mapValue(payload.get("data")));
            command.setUpdatedAt(now);
            // 必须先把终态结果持久化，再返回 COMMAND_RESULT_ACK。
            repository.save(command);
            idempotencyLocks.remove(command.getClientId() + "::" + command.getIdempotencyKey());
            pendingCommands.remove(commandId);
            completeWaiters(command);
        }

        Map<String, Object> ackPayload = new LinkedHashMap<>();
        ackPayload.put("commandId", commandId);
        ackPayload.put("receivedAt", now.toString());
        sendEnvelope(connection, codec.create("COMMAND_RESULT_ACK", ackPayload, envelope.getMessageId()));
    }

    @Scheduled(fixedDelayString = "${wechat.ferry.control.command-check-ms:1000}")
    public void processPendingCommands() {
        if (pendingCommands.isEmpty()) {
            return;
        }
        Instant now = now();
        for (RobotControlCommand command : new ArrayList<>(pendingCommands.values())) {
            if (command.isTerminal()) {
                pendingCommands.remove(command.getCommandId(), command);
                continue;
            }
            if (!now.isBefore(command.getResultDeadlineAt())) {
                markExpired(command, now);
                continue;
            }
            RobotControlConnection connection = connectionRegistry.getActiveReadyConnection(command.getClientId());
            if (connection == null || !isSendAllowed(command, now)) {
                continue;
            }
            if (command.getSendAttempts() >= properties.getCommandMaxSendAttempts()) {
                continue;
            }
            if (command.getLastAttemptAt() == null
                || now.toEpochMilli() - command.getLastAttemptAt().toEpochMilli()
                >= properties.getCommandAckTimeoutMs()) {
                sendCommand(command, connection);
            }
        }
    }

    private RobotControlCommand findOwnedCommand(RobotControlConnection connection, String commandId) {
        RobotControlCommand command = pendingCommands.get(commandId);
        if (command == null) {
            command = repository.findById(commandId)
                .orElseThrow(() -> new ControlCommandException("INVALID_PAYLOAD", "命令不存在", false));
            if (!command.isTerminal()) {
                pendingCommands.put(commandId, command);
            }
        }
        if (!StringUtils.equals(connection.getClientId(), command.getClientId())) {
            throw new ControlCommandException("INVALID_PAYLOAD", "连接无权更新该命令", false);
        }
        return command;
    }

    private RobotControlCommand awaitTerminalCommand(String commandId, long timeoutMs) {
        CompletableFuture<RobotControlCommand> createdWaiter = new CompletableFuture<>();
        CompletableFuture<RobotControlCommand> waiter =
            commandWaiters.putIfAbsent(commandId, createdWaiter);
        if (waiter == null) {
            waiter = createdWaiter;
        }

        RobotControlCommand current = pendingCommands.get(commandId);
        if (current == null) {
            current = repository.findById(commandId).orElse(null);
        }
        if (current != null && current.isTerminal()) {
            waiter.complete(current);
        } else if (current != null) {
            pendingCommands.putIfAbsent(commandId, current);
        }

        try {
            return waiter.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            commandWaiters.remove(commandId, waiter);
            throw new ControlCommandException("COMMAND_TIMEOUT", "等待客户端命令结果超时", true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            commandWaiters.remove(commandId, waiter);
            throw new ControlCommandException("INTERNAL_ERROR", "等待命令结果被中断", true);
        } catch (ExecutionException e) {
            commandWaiters.remove(commandId, waiter);
            if (e.getCause() instanceof ControlCommandException) {
                throw (ControlCommandException) e.getCause();
            }
            throw new ControlCommandException("INTERNAL_ERROR", "等待命令结果失败", true);
        }
    }

    private void completeWaiters(RobotControlCommand command) {
        CompletableFuture<RobotControlCommand> waiter = commandWaiters.remove(command.getCommandId());
        if (waiter != null) {
            waiter.complete(command);
        }
    }

    private void ensureCurrentReadyConnection(RobotControlConnection connection) {
        if (connection == null || connectionRegistry.getActiveReadyConnection(connection.getClientId()) != connection) {
            throw new ControlCommandException("CONNECTION_REPLACED", "当前连接已不再是活动连接", false);
        }
    }

    private RobotControlCommand sendCommand(RobotControlCommand command, RobotControlConnection connection) {
        Instant now = now();
        if (!isSendAllowed(command, now)) {
            return command;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("commandId", command.getCommandId());
        payload.put("idempotencyKey", command.getIdempotencyKey());
        payload.put("commandType", command.getCommandType());
        payload.put("startDeadlineAt", command.getStartDeadlineAt().toString());
        payload.put("resultDeadlineAt", command.getResultDeadlineAt().toString());
        payload.put("payload", command.getCommandPayload());

        ControlEnvelope envelope = ControlEnvelope.builder()
            .protocolVersion(ControlEnvelope.PROTOCOL_VERSION)
            .type("COMMAND")
            .messageId(command.getCommandMessageId())
            .timestamp(command.getCommandTimestamp())
            .payload(payload)
            .build();
        boolean sent = sendEnvelope(connection, envelope);
        if (sent) {
            command.setSendAttempts(command.getSendAttempts() + 1);
            command.setLastAttemptAt(now);
            command.setUpdatedAt(now);
            if (CREATED.equals(command.getStatus())) {
                command.setStatus(SENT);
            }
        } else {
            log.warn("Failed to send v1 command: commandId={}, clientId={}, attempt={}",
                command.getCommandId(), command.getClientId(), command.getSendAttempts());
        }
        RobotControlCommand saved = repository.save(command);
        if (!saved.isTerminal()) {
            pendingCommands.put(saved.getCommandId(), saved);
        }
        return saved;
    }

    private boolean isSendAllowed(RobotControlCommand command, Instant now) {
        return !command.isTerminal() && now.isBefore(command.getResultDeadlineAt());
    }

    private void markExpired(RobotControlCommand command, Instant now) {
        command.setStatus(EXPIRED);
        command.setTerminal(true);
        command.setResultStatus(FAILED);
        command.setResultCode("COMMAND_TIMEOUT");
        command.setResultMessage("命令超过结果期限");
        command.setFinishedAt(now);
        command.setUpdatedAt(now);
        repository.save(command);
        pendingCommands.remove(command.getCommandId(), command);
        completeWaiters(command);
        log.warn("V1 command expired: commandId={}, clientId={}, type={}",
            command.getCommandId(), command.getClientId(), command.getCommandType());
    }

    private boolean sendEnvelope(RobotControlConnection connection, ControlEnvelope envelope) {
        try {
            String serialized = codec.serialize(envelope);
            synchronized (connection.getSession()) {
                if (!connection.getSession().isOpen()) {
                    return false;
                }
                connection.getSession().sendMessage(new TextMessage(serialized));
            }
            return true;
        } catch (Exception e) {
            log.warn("Failed to send control envelope type={}, clientId={}: {}",
                envelope.getType(), connection.getClientId(), e.getMessage());
            return false;
        }
    }

    private String parameterHash(String commandType, Map<String, Object> payload) {
        try {
            byte[] canonical = canonicalObjectMapper.writer()
                .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsBytes(Arrays.asList(commandType, payload));
            return sha256(canonical);
        } catch (JsonProcessingException e) {
            throw new ControlCommandException("INVALID_ARGUMENT", "命令参数无法规范化", false);
        }
    }

    private String sha256(byte[] value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value);
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte current : digest) {
                result.append(String.format("%02x", current));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private String stringValue(Map<String, Object> map, String key) {
        if (map == null) {
            return null;
        }
        Object value = map.get(key);
        return value instanceof String ? ((String) value).trim() : null;
    }

    private Instant instantValue(Object value) {
        if (!(value instanceof String)) {
            return null;
        }
        try {
            return Instant.parse((String) value);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mapValue(Object value) {
        return value instanceof Map ? new LinkedHashMap<>((Map<String, Object>) value) : new LinkedHashMap<>();
    }
}
