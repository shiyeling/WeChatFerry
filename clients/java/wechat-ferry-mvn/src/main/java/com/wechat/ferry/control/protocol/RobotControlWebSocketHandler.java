package com.wechat.ferry.control.protocol;

import com.wechat.ferry.control.config.ControlProtocolProperties;
import com.wechat.ferry.control.command.ControlCommandException;
import com.wechat.ferry.control.command.RobotControlCommandService;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.control.file.RobotControlFileService;
import com.wechat.ferry.controller.ws.dto.RobotStatus;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.service.RobotTokenService;
import com.wechat.ferry.service.LegacyProtocolRegistrationCleanupService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.SessionLimitExceededException;

import javax.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import static com.wechat.ferry.control.protocol.ControlProtocolConstants.CLIENT_TYPE;
import static com.wechat.ferry.control.protocol.ControlProtocolConstants.KNOWN_CAPABILITIES;

/**
 * 微信助手 v1 控制协议处理器。
 *
 * <p>当前实现覆盖端点连接、AUTH、REGISTER、PING/PONG、STATUS_REPORT、连接替换，
 * 以及命令 ACK/结果消息路由；旧版 /wechat-ferry/ws 由 WCFServerWebSocketHandler
 * 独立处理，互不共享会话状态。</p>
 */
@Component
@Slf4j
public class RobotControlWebSocketHandler extends AbstractWebSocketHandler {

    private static final Set<String> PROCESS_STATES = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("stopped", "starting", "running", "stopping", "failed")));
    private static final Set<String> LOGIN_STATES = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList("unavailable", "loggedOut", "loggingIn", "loggedIn")));
    private static final Set<String> LOGIN_MODES = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "unavailable", "qrRequired", "quickLoginAvailable", "loggingIn", "loggedIn", "unsupportedVersion"
        )));

    private final RobotControlConnectionRegistry connectionRegistry;
    private final RobotTokenService tokenService;
    private final ControlEnvelopeCodec codec;
    private final ControlProtocolProperties properties;
    private final RobotControlCommandService commandService;
    private final RobotControlFileService fileService;
    private final LegacyProtocolRegistrationCleanupService legacyRegistrationCleanupService;
    private final ScheduledExecutorService timeoutScheduler;

    public RobotControlWebSocketHandler(RobotControlConnectionRegistry connectionRegistry,
                                        RobotTokenService tokenService,
                                        ControlEnvelopeCodec codec,
                                        ControlProtocolProperties properties,
                                        RobotControlCommandService commandService,
                                        RobotControlFileService fileService,
                                        LegacyProtocolRegistrationCleanupService legacyRegistrationCleanupService) {
        this.connectionRegistry = connectionRegistry;
        this.tokenService = tokenService;
        this.codec = codec;
        this.properties = properties;
        this.commandService = commandService;
        this.fileService = fileService;
        this.legacyRegistrationCleanupService = legacyRegistrationCleanupService;
        this.timeoutScheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            private int sequence;

            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "robot-control-timeout-" + (++sequence));
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        RobotControlConnection connection = connectionRegistry.registerNewConnection(session);
        connection.setAuthTimeoutFuture(timeoutScheduler.schedule(
            () -> handleAuthTimeout(connection),
            properties.getAuthTimeoutMs(),
            TimeUnit.MILLISECONDS
        ));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        RobotControlConnection connection = connectionRegistry.getBySessionId(session.getId());
        if (connection == null) {
            closeQuietly(session, ControlCloseCodes.PROTOCOL_ERROR, "UNKNOWN_CONNECTION");
            return;
        }

        ControlEnvelope envelope;
        try {
            envelope = codec.parse(message.getPayload());
        } catch (ControlProtocolException e) {
            sendError(session, null, e.getCode(), e.getMessage(), e.isRetryable());
            closeQuietly(session, e.getCloseCode(), e.getCode());
            return;
        }

        connection.touch(System.currentTimeMillis());

        if (connection.getState() == RobotControlConnection.State.CONNECTING && !"AUTH".equals(envelope.getType())) {
            sendError(session, envelope.getMessageId(), "AUTH_REQUIRED", "请先完成 AUTH 鉴权", false);
            closeQuietly(session, ControlCloseCodes.AUTH_FAILED, "AUTH_REQUIRED");
            return;
        }

        try {
            switch (envelope.getType()) {
                case "AUTH":
                    handleAuth(connection, envelope);
                    break;
                case "REGISTER":
                    handleRegister(connection, envelope);
                    break;
                case "PING":
                    handlePing(connection, envelope);
                    break;
                case "PONG":
                    break;
                case "STATUS_REPORT":
                    handleStatusReport(connection, envelope);
                    break;
                case "COMMAND_ACK":
                    commandService.handleCommandAck(connection, envelope);
                    break;
                case "COMMAND_RESULT":
                    commandService.handleCommandResult(connection, envelope);
                    break;
                case "FILE_BEGIN":
                case "FILE_READY":
                case "FILE_CHUNK_ACK":
                case "FILE_COMPLETE":
                case "FILE_RESULT":
                case "FILE_CANCEL":
                    fileService.handleEnvelope(connection, envelope);
                    break;
                default:
                    sendError(session, envelope.getMessageId(), "UNKNOWN_MESSAGE_TYPE",
                        "暂不支持的消息类型: " + envelope.getType(), false);
            }
        } catch (ControlProtocolException e) {
            sendError(session, envelope.getMessageId(), e.getCode(), e.getMessage(), e.isRetryable());
            if (e.getCloseCode() > 0) {
                closeQuietly(session, e.getCloseCode(), e.getCode());
            }
        } catch (ControlCommandException e) {
            sendError(session, envelope.getMessageId(), e.getCode(), e.getMessage(), e.isRetryable());
        } catch (Exception e) {
            log.error("Failed to process robot control message type={}, messageId={}",
                envelope.getType(), envelope.getMessageId(), e);
            sendError(session, envelope.getMessageId(), "INTERNAL_ERROR", "服务端处理消息失败", true);
            closeQuietly(session, ControlCloseCodes.INTERNAL_ERROR, "INTERNAL_ERROR");
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        RobotControlConnection connection = connectionRegistry.getBySessionId(session.getId());
        if (connection != null) {
            connection.touch(System.currentTimeMillis());
        }
        if (connection == null || !connection.isReady()) {
            sendError(session, null, "AUTH_REQUIRED", "连接尚未完成注册", false);
            return;
        }
        fileService.handleBinaryFrame(connection, message);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        int closeCode = isMessageTooLarge(exception)
            ? ControlCloseCodes.MESSAGE_TOO_BIG
            : ControlCloseCodes.INTERNAL_ERROR;
        String reason = closeCode == ControlCloseCodes.MESSAGE_TOO_BIG ? "MESSAGE_TOO_BIG" : "TRANSPORT_ERROR";
        log.warn("Robot control transport error: session={}, code={}, reason={}",
            session.getId(), closeCode, exception.getMessage());
        closeQuietly(session, closeCode, reason);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        connectionRegistry.removeConnection(session.getId());
        log.info("Robot control connection closed: session={}, code={}, reason={}",
            session.getId(), status.getCode(), status.getReason());
    }

    @Scheduled(fixedDelayString = "${wechat.ferry.control.heartbeat-check-ms:5000}")
    public void closeHeartbeatTimeouts() {
        long now = System.currentTimeMillis();
        long timeout = properties.getHeartbeatTimeoutMs();
        for (RobotControlConnection connection : connectionRegistry.getOpenConnections()) {
            if (connection.getState() == RobotControlConnection.State.CONNECTING) {
                continue;
            }
            if (now - connection.getLastSeenAt() > timeout) {
                log.warn("Robot control heartbeat timeout: connectionId={}, clientId={}",
                    connection.getConnectionId(), connection.getClientId());
                connectionRegistry.closeConnection(connection,
                    new CloseStatus(ControlCloseCodes.GOING_AWAY, "HEARTBEAT_TIMEOUT"));
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        timeoutScheduler.shutdownNow();
    }

    private void handleAuth(RobotControlConnection connection, ControlEnvelope envelope) {
        Map<String, Object> payload = envelope.getPayload();
        String token = stringValue(payload, "token");
        String clientType = stringValue(payload, "clientType");
        String clientVersion = stringValue(payload, "clientVersion");
        String clientInstanceId = stringValue(payload, "clientInstanceId");
        String bootId = stringValue(payload, "bootId");
        Map<String, Object> platform = mapValue(payload.get("platform"));

        if (connection.getState() == RobotControlConnection.State.AUTHENTICATED
            || connection.getState() == RobotControlConnection.State.READY) {
            send(session(connection), "AUTH_RESULT",
                authSuccessPayload(connection.getClientId(), connection.getConnectionId()),
                envelope.getMessageId());
            return;
        }

        if (StringUtils.isAnyBlank(token, clientType, clientVersion, clientInstanceId, bootId)
            || platform == null
            || !CLIENT_TYPE.equals(clientType)
            || !ControlEnvelopeCodec.isUuid(clientInstanceId)
            || !ControlEnvelopeCodec.isUuid(bootId)) {
            rejectAuth(connection, envelope, "AUTH_INVALID", "AUTH 参数无效", false,
                ControlCloseCodes.AUTH_FAILED);
            return;
        }

        Optional<RobotToken> tokenEntity;
        try {
            tokenEntity = tokenService.findByToken(token);
        } catch (DataAccessException e) {
            log.error("Unable to validate v1 robot token because token store is unavailable: {}", e.getMessage());
            rejectAuth(connection, envelope, "INTERNAL_ERROR", "Token 存储暂时不可用", true,
                ControlCloseCodes.INTERNAL_ERROR);
            return;
        }

        if (!tokenEntity.isPresent()) {
            rejectAuth(connection, envelope, "AUTH_INVALID", "Token 无效", false,
                ControlCloseCodes.AUTH_FAILED);
            return;
        }
        RobotToken storedToken = tokenEntity.get();
        if (!storedToken.isEnabled()) {
            rejectAuth(connection, envelope, "AUTH_DISABLED", "Token 已被禁用", false,
                ControlCloseCodes.FORBIDDEN);
            return;
        }
        if (storedToken.getExpiresAt() != null && !storedToken.getExpiresAt().isAfter(Instant.now())) {
            rejectAuth(connection, envelope, "AUTH_EXPIRED", "Token 已过期", false,
                ControlCloseCodes.FORBIDDEN);
            return;
        }

        String clientId = deriveClientId(storedToken);
        long now = System.currentTimeMillis();
        connection.markAuthenticated(
            clientId,
            token,
            clientType,
            clientVersion,
            clientInstanceId,
            bootId,
            stringValue(platform, "os"),
            stringValue(platform, "arch"),
            storedToken.getExpectedAccountWxid(),
            now
        );
        connection.cancelAuthTimeout();

        RobotControlConnection previous = connectionRegistry.markAuthenticated(connection);
        if (previous != null && previous != connection) {
            sendError(previous.getSession(), null, "CONNECTION_REPLACED", "当前客户端已被新连接替换", false);
            connectionRegistry.closeConnection(previous,
                new CloseStatus(ControlCloseCodes.CONNECTION_REPLACED, "CONNECTION_REPLACED"));
        }

        connection.setRegisterTimeoutFuture(timeoutScheduler.schedule(
            () -> handleRegisterTimeout(connection),
            properties.getRegisterTimeoutMs(),
            TimeUnit.MILLISECONDS
        ));

        log.info("Robot control authenticated: clientId={}, connectionId={}, token={}, clientVersion={}",
            clientId, connection.getConnectionId(), RobotTokenService.maskToken(token), clientVersion);
        send(session(connection), "AUTH_RESULT", authSuccessPayload(clientId, connection.getConnectionId()),
            envelope.getMessageId());
    }

    private void handleRegister(RobotControlConnection connection, ControlEnvelope envelope) {
        if (connection.getState() != RobotControlConnection.State.AUTHENTICATED
            && connection.getState() != RobotControlConnection.State.READY) {
            sendRegisterRejected(connection, envelope, "REGISTRATION_REJECTED", "连接尚未通过 AUTH 鉴权", false,
                ControlCloseCodes.PROTOCOL_ERROR);
            return;
        }

        Map<String, Object> payload = envelope.getPayload();
        String clientInstanceId = stringValue(payload, "clientInstanceId");
        String bootId = stringValue(payload, "bootId");
        String clientVersion = stringValue(payload, "clientVersion");
        Map<String, Object> platform = mapValue(payload.get("platform"));
        Map<String, Object> runtime = mapValue(payload.get("runtime"));
        List<String> declaredCapabilities = stringListValue(payload.get("capabilities"));

        boolean identityMatches = StringUtils.equals(clientInstanceId, connection.getClientInstanceId())
            && StringUtils.equals(bootId, connection.getBootId());
        if (!identityMatches
            || StringUtils.isBlank(clientVersion)
            || platform == null
            || declaredCapabilities == null) {
            sendRegisterRejected(connection, envelope, "REGISTRATION_REJECTED", "注册信息不完整或与 AUTH 不一致",
                false, ControlCloseCodes.PROTOCOL_ERROR);
            return;
        }

        Set<String> acceptedCapabilities = new LinkedHashSet<>();
        Set<String> disabledCapabilities = new LinkedHashSet<>();
        for (String capability : declaredCapabilities) {
            if (KNOWN_CAPABILITIES.contains(capability)) {
                acceptedCapabilities.add(capability);
            } else {
                disabledCapabilities.add(capability);
            }
        }

        String bridge = runtime == null ? "" : stringValue(runtime, "localWechatBridge");
        Set<String> commandTypes = commandService.negotiateCommandTypes(acceptedCapabilities);
        if (!connectionRegistry.markReady(connection, acceptedCapabilities, commandTypes, bridge)) {
            sendRegisterRejected(connection, envelope, "CONNECTION_REPLACED", "当前连接已不再是活动连接", false,
                ControlCloseCodes.CONNECTION_REPLACED);
            return;
        }
        connection.cancelRegisterTimeout();
        connection.touch(System.currentTimeMillis());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("clientId", connection.getClientId());
        if (StringUtils.isNotBlank(connection.getExpectedAccountWxid())) {
            result.put("expectedAccountWxid", connection.getExpectedAccountWxid());
        }
        result.put("acceptedCapabilities", new ArrayList<>(acceptedCapabilities));
        result.put("disabledCapabilities", new ArrayList<>(disabledCapabilities));
        result.put("commandTypes", new ArrayList<>(commandTypes));
        send(session(connection), "REGISTER_RESULT", result, envelope.getMessageId());
        log.info("Robot control registered: clientId={}, connectionId={}, capabilities={}, commandTypes={}",
            connection.getClientId(), connection.getConnectionId(), acceptedCapabilities, commandTypes);
        legacyRegistrationCleanupService.cleanup(connection.getToken());
        commandService.onConnectionReady(connection.getClientId());
    }

    private void handlePing(RobotControlConnection connection, ControlEnvelope envelope) {
        if (connection.getState() == RobotControlConnection.State.CONNECTING) {
            throw new ControlProtocolException("AUTH_REQUIRED", "请先完成 AUTH 鉴权", false,
                ControlCloseCodes.AUTH_FAILED);
        }
        String nonce = stringValue(envelope.getPayload(), "nonce");
        if (nonce == null) {
            throw new ControlProtocolException("INVALID_PAYLOAD", "PING.nonce 必须是字符串", false, 0);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nonce", nonce);
        result.put("serverTime", codec.now().toString());
        send(session(connection), "PONG", result, envelope.getMessageId());
    }

    private void handleStatusReport(RobotControlConnection connection, ControlEnvelope envelope) {
        if (!connectionRegistry.isCurrentReadyConnection(connection)) {
            log.warn("Ignoring status report from non-active v1 connection: connectionId={}, clientId={}",
                connection.getConnectionId(), connection.getClientId());
            return;
        }

        Map<String, Object> payload = envelope.getPayload();
        String bootId = stringValue(payload, "bootId");
        Long sequence = longValue(payload.get("sequence"));
        Instant observedAt = instantValue(payload.get("observedAt"));
        String processState = stringValue(payload, "processState");
        String loginState = stringValue(payload, "loginState");
        String loginMode = stringValue(payload, "loginMode");
        Boolean wxRunning = booleanValue(payload.get("wxRunning"));
        Boolean wxOnline = booleanValue(payload.get("wxOnline"));
        if (!ControlEnvelopeCodec.isUuid(bootId)
            || sequence == null || sequence <= 0
            || observedAt == null
            || !PROCESS_STATES.contains(processState)
            || !LOGIN_STATES.contains(loginState)
            || (payload.get("loginMode") != null && !LOGIN_MODES.contains(loginMode))
            || wxRunning == null
            || wxOnline == null
            || (payload.get("error") != null && !(payload.get("error") instanceof Map))
            || (payload.get("account") != null && !(payload.get("account") instanceof Map))) {
            sendError(session(connection), envelope.getMessageId(), "INVALID_PAYLOAD", "STATUS_REPORT 字段无效", false);
            return;
        }
        if (!bootId.equals(connection.getBootId())) {
            log.warn("Ignoring status report with mismatched bootId: clientId={}, expected={}, actual={}",
                connection.getClientId(), connection.getBootId(), bootId);
            return;
        }
        if (!connection.shouldApplyStatus(bootId, sequence)) {
            log.debug("Ignoring stale or duplicate status report: clientId={}, bootId={}, sequence={}",
                connection.getClientId(), bootId, sequence);
            return;
        }

        Map<String, Object> account = mapValue(payload.get("account"));
        Map<String, Object> error = mapValue(payload.get("error"));
        RobotStatus status = new RobotStatus();
        status.setWxStarted(wxRunning);
        status.setLoggedIn(wxOnline);
        status.setLoginMode(loginMode);
        status.setWxStartError(error == null ? "" : StringUtils.defaultString(stringValue(error, "message")));
        if (account != null) {
            status.setWeChatUid(StringUtils.defaultString(stringValue(account, "wxid")));
            status.setWeChatNickname(StringUtils.defaultString(stringValue(account, "nickname")));
            status.setPhone(StringUtils.defaultString(stringValue(account, "phone")));
            status.setHomePath(StringUtils.defaultString(stringValue(account, "homePath")));
        } else {
            status.setWeChatUid("");
            status.setWeChatNickname("");
            status.setPhone("");
            status.setHomePath("");
        }

        long reportedAt = System.currentTimeMillis();
        connection.updateStatus(bootId, sequence, status, reportedAt);
        log.debug("Updated v1 robot status: clientId={}, sequence={}, processState={}, loginState={}",
            connection.getClientId(), sequence, processState, loginState);
    }

    private void rejectAuth(RobotControlConnection connection, ControlEnvelope envelope, String code,
                            String message, boolean retryable, int closeCode) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        result.put("code", code);
        result.put("message", message);
        result.put("retryable", retryable);
        send(session(connection), "AUTH_RESULT", result, envelope.getMessageId());
        connectionRegistry.closeConnection(connection, new CloseStatus(closeCode, code));
    }

    private void sendRegisterRejected(RobotControlConnection connection, ControlEnvelope envelope, String code,
                                      String message, boolean retryable, int closeCode) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        result.put("code", code);
        result.put("message", message);
        result.put("retryable", retryable);
        send(session(connection), "REGISTER_RESULT", result, envelope.getMessageId());
        connectionRegistry.closeConnection(connection, new CloseStatus(closeCode, code));
    }

    private Map<String, Object> authSuccessPayload(String clientId, String connectionId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("clientId", clientId);
        result.put("connectionId", connectionId);
        result.put("serverVersion", properties.getServerVersion());
        result.put("heartbeatIntervalMs", properties.getHeartbeatIntervalMs());
        result.put("heartbeatTimeoutMs", properties.getHeartbeatTimeoutMs());
        result.put("statusIntervalMs", properties.getStatusIntervalMs());
        result.put("commandAckTimeoutMs", properties.getCommandAckTimeoutMs());
        result.put("commandStartWindowMs", properties.getCommandStartWindowMs());
        result.put("commandMaxLifetimeMs", properties.getCommandMaxLifetimeMs());
        result.put("commandMaxSendAttempts", properties.getCommandMaxSendAttempts());
        result.put("commandResultRetryMs", properties.getCommandResultRetryMs());
        result.put("commandResultMaxSendAttempts", properties.getCommandResultMaxSendAttempts());
        result.put("commandResultDeliveryTimeoutMs", properties.getCommandResultDeliveryTimeoutMs());
        result.put("commandRetentionMs", properties.getCommandRetentionMs());
        result.put("maxControlMessageBytes", properties.getMaxControlMessageBytes());
        result.put("maxChunkSizeBytes", properties.getMaxChunkSizeBytes());
        result.put("maxFileSizeBytes", properties.getMaxFileSizeBytes());
        result.put("fileIdTtlMs", properties.getFileIdTtlMs());
        return result;
    }

    private void handleAuthTimeout(RobotControlConnection connection) {
        if (connection.getState() == RobotControlConnection.State.CONNECTING) {
            sendError(session(connection), null, "AUTH_REQUIRED", "AUTH 鉴权超时", false);
            connectionRegistry.closeConnection(connection,
                new CloseStatus(ControlCloseCodes.AUTH_FAILED, "AUTH_TIMEOUT"));
        }
    }

    private void handleRegisterTimeout(RobotControlConnection connection) {
        if (connection.getState() == RobotControlConnection.State.AUTHENTICATED) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", false);
            result.put("code", "REGISTRATION_REJECTED");
            result.put("message", "REGISTER 注册超时");
            result.put("retryable", true);
            send(session(connection), "REGISTER_RESULT", result, null);
            connectionRegistry.closeConnection(connection,
                new CloseStatus(ControlCloseCodes.PROTOCOL_ERROR, "REGISTER_TIMEOUT"));
        }
    }

    private void send(WebSocketSession session, String type, Map<String, Object> payload, String correlationId) {
        try {
            String serialized = codec.serialize(codec.create(type, payload, correlationId));
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(serialized));
                }
            }
        } catch (Exception e) {
            log.warn("Failed to send robot control response type={}, session={}: {}",
                type, session.getId(), e.getMessage());
        }
    }

    private void sendError(WebSocketSession session, String correlationId, String code, String message,
                           boolean retryable) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        payload.put("retryable", retryable);
        send(session, "ERROR", payload, correlationId);
    }

    private WebSocketSession session(RobotControlConnection connection) {
        return connection.getSession();
    }

    private String deriveClientId(RobotToken token) {
        if (StringUtils.isNotBlank(token.getId())) {
            return "robot-" + token.getId();
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(token.getToken().getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder("robot-");
            for (int i = 0; i < 8; i++) {
                value.append(String.format("%02x", digest[i]));
            }
            return value.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private boolean isMessageTooLarge(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof SessionLimitExceededException
                || StringUtils.containsIgnoreCase(current.getMessage(), "too large")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private String stringValue(Map<String, Object> map, String key) {
        if (map == null) {
            return null;
        }
        Object value = map.get(key);
        return value instanceof String ? ((String) value).trim() : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mapValue(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    private Long longValue(Object value) {
        if (!(value instanceof Number)) {
            return null;
        }
        Number number = (Number) value;
        double asDouble = number.doubleValue();
        if (!Double.isFinite(asDouble) || asDouble != Math.floor(asDouble)) {
            return null;
        }
        return number.longValue();
    }

    private Boolean booleanValue(Object value) {
        return value instanceof Boolean ? (Boolean) value : null;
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

    private List<String> stringListValue(Object value) {
        if (!(value instanceof Collection)) {
            return null;
        }
        List<String> result = new ArrayList<>();
        for (Object item : (Collection<?>) value) {
            if (!(item instanceof String)) {
                return null;
            }
            result.add((String) item);
        }
        return result;
    }

    private void closeQuietly(WebSocketSession session, int code, String reason) {
        try {
            if (session.isOpen()) {
                session.close(new CloseStatus(code, reason));
            }
        } catch (Exception e) {
            log.debug("Failed to close robot control session {}: {}", session.getId(), e.getMessage());
        }
    }
}
