package com.wechat.ferry.controller.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.google.common.base.Preconditions;
import com.wechat.ferry.controller.ws.dto.RobotStatus;
import com.wechat.ferry.controller.ws.dto.RobotStatusView;
import com.wechat.ferry.controller.ws.msg.WzWebSocketMessage;
import com.wechat.ferry.controller.ws.msg.cmd.WzCmdMessage;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

import static com.wechat.ferry.controller.ws.AuthHandshakeInterceptor.CLIENT_TOKEN;

/**
 * 维护机器人 WebSocket 会话及其最近上报的运行状态。
 */
@Component
@Slf4j
public class WebSocketSessionManager {

    private static final CloseStatus SESSION_REPLACED = new CloseStatus(4009, "SESSION_REPLACED");

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    /**
     * 机器人 token 对应当前活跃连接。
     */
    private final ConcurrentHashMap<String, ClientConnection> tokenConnectionMap = new ConcurrentHashMap<>();

    /**
     * WebSocket sessionId 对应当前连接。
     */
    private final ConcurrentHashMap<String, ClientConnection> sessionConnectionMap = new ConcurrentHashMap<>();

    private final Object lifecycleLock = new Object();

    public void addSession(String token, WebSocketSession session) {
        Preconditions.checkArgument(StringUtils.isNotBlank(token), "Token cannot be blank");
        Preconditions.checkArgument(session != null, "WebSocketSession cannot be null");

        ClientConnection newConnection = new ClientConnection(token, session, System.currentTimeMillis());
        ClientConnection previous;
        synchronized (lifecycleLock) {
            previous = tokenConnectionMap.put(token, newConnection);
            sessionConnectionMap.put(session.getId(), newConnection);

            if (previous != null && !previous.sessionId.equals(newConnection.sessionId)) {
                sessionConnectionMap.remove(previous.sessionId, previous);
            }
        }

        if (previous != null && !previous.sessionId.equals(newConnection.sessionId)) {
            log.info("Replacing WebSocket session {} with {} for the same robot", previous.sessionId, newConnection.sessionId);
            closeQuietly(previous.session, SESSION_REPLACED);
        }
    }

    public void updateRobotStatus(WebSocketSession session, RobotStatus status) {
        if (session == null || status == null) {
            log.warn("Ignoring empty robot status update");
            return;
        }

        ClientConnection connection = sessionConnectionMap.get(session.getId());
        if (!isActive(connection)) {
            log.warn("Ignoring status update from stale or unknown session {}", session.getId());
            return;
        }

        connection.robotStatus = status;
        connection.lastReportAt = System.currentTimeMillis();
        log.debug("Updated robot status for session {}", session.getId());
    }

    /**
     * 查询当前连接所绑定机器人的状态。
     *
     * 状态中的 clientOnline 以当前 WebSocket 会话为准，微信运行和登录状态取自客户端最近一次上报。
     */
    public RobotStatusView getCurrentRobotStatus(WebSocketSession session) {
        ClientConnection connection = session == null ? null : sessionConnectionMap.get(session.getId());
        if (!isActive(connection)) {
            return offlineView();
        }
        return toView(connection, true);
    }

    /**
     * 按机器人 token 查询主控服务器视角的状态快照。
     */
    public RobotStatusView getRobotStatusByToken(String token) {
        if (StringUtils.isBlank(token)) {
            return offlineView();
        }
        ClientConnection connection = tokenConnectionMap.get(token);
        return toView(connection, isActive(connection));
    }

    public boolean isCurrentSession(WebSocketSession session) {
        if (session == null) {
            return false;
        }
        return isActive(sessionConnectionMap.get(session.getId()));
    }

    public String getSessionToken(WebSocketSession session) {
        Preconditions.checkArgument(session != null, "WebSocketSession cannot be null");
        String token = (String) session.getAttributes().get(CLIENT_TOKEN);
        if (StringUtils.isBlank(token)) {
            log.warn("Token is not available in WebSocket session {}", session.getId());
        }
        return token;
    }

    public String getSessionToken(String sessionId) {
        ClientConnection connection = sessionConnectionMap.get(sessionId);
        Preconditions.checkArgument(connection != null, "No session found with id " + sessionId);
        return connection.token;
    }

    /**
     * 兼容原有调用名称，返回指定 WebSocket 会话最近上报的机器人状态。
     */
    public RobotStatus getPlayerStatus(String sessionId) {
        ClientConnection connection = sessionConnectionMap.get(sessionId);
        return connection == null ? null : connection.robotStatus;
    }

    public void removeSession(WebSocketSession session) {
        if (session != null) {
            removeSession(session.getId());
        }
    }

    public void removeSession(String sessionId) {
        ClientConnection removed = sessionConnectionMap.remove(sessionId);
        if (removed == null) {
            log.debug("Session {} is already removed", sessionId);
            return;
        }

        synchronized (lifecycleLock) {
            tokenConnectionMap.remove(removed.token, removed);
        }

        closeQuietly(removed.session, CloseStatus.NORMAL);
        log.info("Removed WebSocket session {}", sessionId);
    }

    public void removeSession(String token, String sessionId) {
        ClientConnection connection = sessionConnectionMap.get(sessionId);
        if (connection != null && connection.token.equals(token)) {
            removeSession(sessionId);
        }
    }

    public void sendCmd(String sessionId, WzCmdMessage cmdMessage) throws JsonProcessingException {
        sendMessageToSession(sessionId, objectMapper.writeValueAsString(cmdMessage));
    }

    public void sendMessageToSession(WebSocketSession session, String message) throws IOException {
        Preconditions.checkArgument(session != null, "WebSocketSession cannot be null");
        Preconditions.checkArgument(StringUtils.isNotBlank(message), "Message cannot be blank");
        synchronized (session) {
            if (!session.isOpen()) {
                throw new IOException("WebSocket session is closed");
            }
            session.sendMessage(new TextMessage(message));
        }
    }

    public void sendMessage(WzWebSocketMessage message) throws JsonProcessingException {
        sendMessageToSession(message.getTgt(), objectMapper.writeValueAsString(message));
    }

    public void sendMessageToSession(String sessionId, String message) {
        ClientConnection connection = sessionConnectionMap.get(sessionId);
        if (connection == null) {
            log.warn("No WebSocket session found with id {}", sessionId);
            return;
        }

        WebSocketSession session = connection.session;
        if (!session.isOpen()) {
            log.warn("WebSocket session {} is closed", sessionId);
            return;
        }

        try {
            sendMessageToSession(session, message);
        } catch (IOException e) {
            log.error("Failed to send WebSocket message to session {}: {}", sessionId, e.getMessage());
        }
    }

    private boolean isActive(ClientConnection connection) {
        return connection != null
            && connection.session.isOpen()
            && sessionConnectionMap.get(connection.sessionId) == connection
            && tokenConnectionMap.get(connection.token) == connection;
    }

    private RobotStatusView toView(ClientConnection connection, boolean clientOnline) {
        if (connection == null || !clientOnline) {
            return offlineView();
        }

        RobotStatus status = connection.robotStatus;
        boolean reported = status != null;
        return RobotStatusView.builder()
            .clientOnline(true)
            .statusReported(reported)
            .wxRunning(reported && status.isWxStarted())
            .wxOnline(reported && status.isLoggedIn())
            .wxStartError(reported ? defaultString(status.getWxStartError()) : "")
            .weChatUid(reported ? defaultString(status.getWeChatUid()) : "")
            .weChatNickname(reported ? defaultString(status.getWeChatNickname()) : "")
            .phone(reported ? defaultString(status.getPhone()) : "")
            .homePath(reported ? defaultString(status.getHomePath()) : "")
            .connectedAt(connection.connectedAt)
            .lastReportAt(reported ? connection.lastReportAt : null)
            .build();
    }

    private RobotStatusView offlineView() {
        return RobotStatusView.builder()
            .clientOnline(false)
            .statusReported(false)
            .wxRunning(false)
            .wxOnline(false)
            .wxStartError("")
            .weChatUid("")
            .weChatNickname("")
            .phone("")
            .homePath("")
            .build();
    }

    private String defaultString(String value) {
        return value == null ? "" : value;
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            if (status == null) {
                session.close();
            } else {
                session.close(status);
            }
        } catch (Exception e) {
            log.debug("Failed to close WebSocket session {}: {}", session.getId(), e.getMessage());
        }
    }

    private static final class ClientConnection {
        private final String token;
        private final String sessionId;
        private final WebSocketSession session;
        private final long connectedAt;
        private volatile RobotStatus robotStatus;
        private volatile long lastReportAt;

        private ClientConnection(String token, WebSocketSession session, long connectedAt) {
            this.token = token;
            this.sessionId = session.getId();
            this.session = session;
            this.connectedAt = connectedAt;
        }
    }
}
