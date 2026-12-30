package com.wechat.ferry.controller.ws;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.wechat.ferry.controller.ws.dto.RobotStatus;
import com.wechat.ferry.controller.ws.dto.RobotStatusView;
import com.wechat.ferry.controller.ws.msg.CommandType;
import com.wechat.ferry.controller.ws.msg.MessageType;
import com.wechat.ferry.controller.ws.msg.Ping;
import com.wechat.ferry.controller.ws.msg.Pong;
import com.wechat.ferry.controller.ws.msg.RobotStatusQuery;
import com.wechat.ferry.controller.ws.msg.RobotStatusResult;
import com.wechat.ferry.controller.ws.msg.WebSocketErrorMessage;
import com.wechat.ferry.controller.ws.msg.cmd.WzCmdMessage;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import static com.wechat.ferry.controller.ws.AuthHandshakeInterceptor.CLIENT_TOKEN;

@Component
@Slf4j
public class WCFServerWebSocketHandler extends TextWebSocketHandler {

    private final WebSocketSessionManager sessionManager;
    private final RobotControlConnectionRegistry controlConnectionRegistry;
    private final ObjectMapper objectMapper;

    public WCFServerWebSocketHandler(WebSocketSessionManager sessionManager,
                                     RobotControlConnectionRegistry controlConnectionRegistry) {
        this.sessionManager = sessionManager;
        this.controlConnectionRegistry = controlConnectionRegistry;
        this.objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Map<String, Object> attributes = session.getAttributes();
        Object tokenValue = attributes == null ? null : attributes.get(CLIENT_TOKEN);
        String clientToken = tokenValue == null ? null : tokenValue.toString();
        if (StringUtils.isBlank(clientToken)) {
            log.warn("Rejecting WebSocket session {} without robot token", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (controlConnectionRegistry.getActiveReadyConnectionByToken(clientToken) != null) {
            log.info("Rejecting legacy WebSocket session {} because v1 connection owns its token",
                session.getId());
            session.close(WebSocketSessionManager.V1_CONNECTION_REGISTERED);
            return;
        }

        log.info("Robot WebSocket connected: session={}", session.getId());
        sessionManager.addSession(clientToken, session);
        if (controlConnectionRegistry.getActiveReadyConnectionByToken(clientToken) != null) {
            log.info("Removing legacy WebSocket session {} after a concurrent v1 registration", session.getId());
            sessionManager.disconnectToken(clientToken, WebSocketSessionManager.V1_CONNECTION_REGISTERED);
        }
    }

    @Override
    public void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        JsonNode root;
        MessageType type;
        try {
            root = objectMapper.readTree(message.getPayload());
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Message must be a JSON object");
            }
            JsonNode typeNode = root.get("type");
            if (typeNode == null || !typeNode.isTextual()) {
                throw new IllegalArgumentException("Message type is required");
            }
            type = MessageType.valueOf(typeNode.asText());
        } catch (Exception e) {
            log.warn("Invalid WebSocket message from session {}: {}", session.getId(), e.getMessage());
            sendError(session, null, "INVALID_MESSAGE", "Invalid WebSocket message");
            return;
        }

        switch (type) {
            case PING:
                handlePing(session);
                break;
            case SR:
                handleStatusReport(session, root);
                break;
            case STATUS_QUERY:
                handleStatusQuery(session, root);
                break;
            case CMD:
                handleCommand(session, root);
                break;
            default:
                sendError(session, textValue(root, "requestId", null), "UNSUPPORTED_MESSAGE", "Unsupported message type: " + type);
        }
    }

    /**
     * 查询当前 WebSocket 连接所绑定 token 对应的机器人状态，不允许跨 token 查询。
     */
    private void handleStatusQuery(WebSocketSession session, JsonNode root) {
        RobotStatusQuery query;
        try {
            query = objectMapper.treeToValue(root, RobotStatusQuery.class);
        } catch (Exception e) {
            log.warn("Invalid status query from session {}: {}", session.getId(), e.getMessage());
            sendError(session, textValue(root, "requestId", null), "INVALID_MESSAGE", "Invalid status query");
            return;
        }

        String requestId = query.getRequestId();
        if (!sessionManager.isCurrentSession(session)) {
            sendError(session, requestId, "SESSION_REPLACED", "This connection is no longer the active session");
            return;
        }

        String boundToken = sessionManager.getSessionToken(session);
        String requestedToken = query.getToken();
        if (StringUtils.isNotBlank(requestedToken) && !tokenEquals(requestedToken, boundToken)) {
            sendError(session, requestId, "FORBIDDEN", "Token does not match the connected robot");
            return;
        }

        RobotStatusView status = sessionManager.getCurrentRobotStatus(session);
        RobotStatusResult result = new RobotStatusResult(requestId, status, "server", session.getId());
        result.setTime(nowUtc());
        sendJson(session, result);
    }

    private void handleStatusReport(WebSocketSession session, JsonNode root) {
        JsonNode dataNode = root.get("data");
        if (dataNode == null || !dataNode.isObject()) {
            sendError(session, textValue(root, "requestId", null), "INVALID_STATUS_REPORT", "Status report data is required");
            return;
        }

        try {
            RobotStatus status = objectMapper.treeToValue(dataNode, RobotStatus.class);
            sessionManager.updateRobotStatus(session, status);
        } catch (Exception e) {
            log.warn("Invalid robot status report from session {}: {}", session.getId(), e.getMessage());
            sendError(session, textValue(root, "requestId", null), "INVALID_STATUS_REPORT", "Invalid status report data");
        }
    }

    private void handleCommand(WebSocketSession session, JsonNode root) throws Exception {
        String requestId = textValue(root, "requestId", null);
        String commandName = textValue(root, "cmd", null);
        if (StringUtils.isBlank(commandName)) {
            sendError(session, requestId, "INVALID_COMMAND", "Command type is required");
            return;
        }

        CommandType cmd;
        try {
            cmd = CommandType.valueOf(commandName);
        } catch (IllegalArgumentException e) {
            sendError(session, requestId, "INVALID_COMMAND", "Unsupported command: " + commandName);
            return;
        }

        WzCmdMessage cmdMessage = objectMapper.treeToValue(root, WzCmdMessage.class);
        switch (cmd) {
            case PLAY:
            case PAUSE:
            case SET_SPEED:
            case SWITCH_PAGE:
                sessionManager.sendCmd(cmdMessage.getTgt(), cmdMessage);
                break;
            case LS:
                String account = sessionManager.getSessionToken(session.getId());
                if (StringUtils.isBlank(account)) {
                    log.warn("WebSocket session {} has no bound token", session.getId());
                }
                break;
            case RS:
                sendError(session, requestId, "UNSUPPORTED_COMMAND", "Use STATUS_QUERY to query robot status");
                break;
            default:
                sendError(session, requestId, "UNSUPPORTED_COMMAND", "Unsupported command: " + cmd);
        }
    }

    private void handlePing(WebSocketSession session) {
        Pong pong = new Pong(null, session.getId());
        pong.setTime(nowUtc());
        sendJson(session, pong);
    }

    private void sendError(WebSocketSession session, String requestId, String code, String message) {
        WebSocketErrorMessage error = new WebSocketErrorMessage(requestId, code, message, "server", session.getId());
        error.setTime(nowUtc());
        sendJson(session, error);
    }

    private void sendJson(WebSocketSession session, Object payload) {
        try {
            String message = objectMapper.writeValueAsString(payload);
            sessionManager.sendMessageToSession(session, message);
        } catch (IOException e) {
            log.warn("Failed to send WebSocket response to session {}: {}", session.getId(), e.getMessage());
        }
    }

    private boolean tokenEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    private String textValue(JsonNode root, String field, String defaultValue) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        return node.asText(defaultValue);
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        log.warn("WebSocket transport error for session {}: {}", session.getId(), exception.getMessage());
        if (session.isOpen()) {
            session.close(CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        log.info("WebSocket closed: session={}, code={}, reason={}", session.getId(), status.getCode(), status.getReason());
        sessionManager.removeSession(session.getId());
    }
}
