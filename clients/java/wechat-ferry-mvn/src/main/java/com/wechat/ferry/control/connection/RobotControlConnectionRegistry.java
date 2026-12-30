package com.wechat.ferry.control.connection;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 维护 v1 连接代际、认证状态和按 clientId 唯一的活动连接。
 */
@Component
@Slf4j
public class RobotControlConnectionRegistry {

    private final ConcurrentHashMap<String, RobotControlConnection> connectionsBySessionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RobotControlConnection> activeConnectionByClientId = new ConcurrentHashMap<>();

    public RobotControlConnection registerNewConnection(WebSocketSession session) {
        RobotControlConnection connection = new RobotControlConnection(session, System.currentTimeMillis());
        connectionsBySessionId.put(session.getId(), connection);
        log.info("Robot control connection opened: connectionId={}, sessionId={}",
            connection.getConnectionId(), session.getId());
        return connection;
    }

    public RobotControlConnection getBySessionId(String sessionId) {
        return connectionsBySessionId.get(sessionId);
    }

    public RobotControlConnection getByClientId(String clientId) {
        if (StringUtils.isBlank(clientId)) {
            return null;
        }
        return activeConnectionByClientId.get(clientId);
    }

    public RobotControlConnection getActiveReadyConnection(String clientId) {
        RobotControlConnection connection = getByClientId(clientId);
        return connection != null && connection.isReady() ? connection : null;
    }

    /**
     * 按客户端使用的原始 Token 查找当前 v1 活动连接，供旧上行 HTTP 接口兼容读取状态。
     */
    public RobotControlConnection getActiveReadyConnectionByToken(String token) {
        if (StringUtils.isBlank(token)) {
            return null;
        }
        for (RobotControlConnection connection : getReadyConnections()) {
            if (connection.getToken() != null && constantTimeEquals(connection.getToken(), token)) {
                return connection;
            }
        }
        return null;
    }

    public RobotControlConnection markAuthenticated(RobotControlConnection connection) {
        return activeConnectionByClientId.put(connection.getClientId(), connection);
    }

    public boolean markReady(RobotControlConnection connection, Set<String> capabilities,
                             Set<String> commandTypes, String localWechatBridge) {
        if (activeConnectionByClientId.get(connection.getClientId()) != connection) {
            return false;
        }
        connection.markReady(capabilities, commandTypes, localWechatBridge, System.currentTimeMillis());
        return true;
    }

    public boolean isCurrentReadyConnection(RobotControlConnection connection) {
        return connection != null
            && connection.isReady()
            && activeConnectionByClientId.get(connection.getClientId()) == connection;
    }

    public void removeConnection(String sessionId) {
        RobotControlConnection removed = connectionsBySessionId.remove(sessionId);
        if (removed == null) {
            return;
        }
        if (removed.getClientId() != null) {
            activeConnectionByClientId.remove(removed.getClientId(), removed);
        }
        removed.markClosed();
        log.info("Robot control connection removed: connectionId={}, sessionId={}",
            removed.getConnectionId(), sessionId);
    }

    public boolean closeConnection(RobotControlConnection connection, CloseStatus status) {
        if (connection == null) {
            return false;
        }
        connectionsBySessionId.remove(connection.getSessionId(), connection);
        if (connection.getClientId() != null) {
            activeConnectionByClientId.remove(connection.getClientId(), connection);
        }
        try {
            connection.close(status);
        } catch (Exception e) {
            log.debug("Failed to close robot control connection {}: {}", connection.getConnectionId(), e.getMessage());
        }
        return true;
    }

    public List<RobotControlConnection> getReadyConnections() {
        List<RobotControlConnection> connections = new ArrayList<>();
        for (RobotControlConnection connection : connectionsBySessionId.values()) {
            if (isCurrentReadyConnection(connection)) {
                connections.add(connection);
            }
        }
        return connections;
    }

    public List<RobotControlConnection> getOpenConnections() {
        List<RobotControlConnection> connections = new ArrayList<>();
        for (RobotControlConnection connection : connectionsBySessionId.values()) {
            if (connection.getState() != RobotControlConnection.State.CLOSED && connection.getSession().isOpen()) {
                connections.add(connection);
            }
        }
        return connections;
    }

    /**
     * 主动断开某个原始 Token 关联的全部 v1 连接；比较时使用常量时间字节比较。
     */
    public int disconnectToken(String token, CloseStatus closeStatus) {
        if (StringUtils.isBlank(token)) {
            return 0;
        }
        int disconnected = 0;
        for (RobotControlConnection connection : new ArrayList<>(connectionsBySessionId.values())) {
            if (connection.getToken() != null && constantTimeEquals(connection.getToken(), token)) {
                closeConnection(connection, closeStatus);
                disconnected++;
            }
        }
        return disconnected;
    }

    private boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(
            left.getBytes(StandardCharsets.UTF_8),
            right.getBytes(StandardCharsets.UTF_8)
        );
    }
}
