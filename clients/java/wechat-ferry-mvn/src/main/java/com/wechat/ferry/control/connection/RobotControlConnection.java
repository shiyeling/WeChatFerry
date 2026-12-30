package com.wechat.ferry.control.connection;

import com.wechat.ferry.controller.ws.dto.RobotStatus;
import lombok.Getter;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一条 v1 控制连接及其会话状态。连接对象只由服务端连接注册表维护。
 */
@Getter
public class RobotControlConnection {

    public enum State {
        CONNECTING,
        AUTHENTICATED,
        READY,
        CLOSED
    }

    private final String connectionId = UUID.randomUUID().toString();
    private final String sessionId;
    private final WebSocketSession session;
    private final long connectedAt;
    private final AtomicReference<State> state = new AtomicReference<>(State.CONNECTING);

    private volatile String clientId;
    private volatile String token;
    private volatile String clientType;
    private volatile String clientVersion;
    private volatile String clientInstanceId;
    private volatile String bootId;
    private volatile String platformOs;
    private volatile String platformArch;
    private volatile String localWechatBridge;
    private volatile String expectedAccountWxid;
    private volatile Set<String> capabilities = Collections.emptySet();
    private volatile Set<String> commandTypes = Collections.emptySet();
    private volatile long authenticatedAt;
    private volatile long readyAt;
    private volatile long lastSeenAt;
    private volatile long lastReportAt;
    private volatile String lastStatusBootId;
    private volatile long lastStatusSequence;
    private volatile RobotStatus robotStatus;
    private volatile ScheduledFuture<?> authTimeoutFuture;
    private volatile ScheduledFuture<?> registerTimeoutFuture;

    public RobotControlConnection(WebSocketSession session, long connectedAt) {
        this.sessionId = session.getId();
        this.session = session;
        this.connectedAt = connectedAt;
        this.lastSeenAt = connectedAt;
    }

    public State getState() {
        return state.get();
    }

    public boolean isReady() {
        return state.get() == State.READY && session.isOpen();
    }

    public void markAuthenticated(String clientId, String token, String clientType, String clientVersion,
                                  String clientInstanceId, String bootId, String platformOs,
                                  String platformArch, long authenticatedAt) {
        markAuthenticated(clientId, token, clientType, clientVersion, clientInstanceId, bootId,
            platformOs, platformArch, null, authenticatedAt);
    }

    public void markAuthenticated(String clientId, String token, String clientType, String clientVersion,
                                  String clientInstanceId, String bootId, String platformOs,
                                  String platformArch, String expectedAccountWxid, long authenticatedAt) {
        this.clientId = clientId;
        this.token = token;
        this.clientType = clientType;
        this.clientVersion = clientVersion;
        this.clientInstanceId = clientInstanceId;
        this.bootId = bootId;
        this.platformOs = platformOs;
        this.platformArch = platformArch;
        this.expectedAccountWxid = expectedAccountWxid;
        this.authenticatedAt = authenticatedAt;
        this.lastSeenAt = authenticatedAt;
        this.state.set(State.AUTHENTICATED);
    }

    public void markReady(Set<String> capabilities, Set<String> commandTypes, String localWechatBridge, long readyAt) {
        this.capabilities = Collections.unmodifiableSet(new LinkedHashSet<>(capabilities));
        this.commandTypes = Collections.unmodifiableSet(new LinkedHashSet<>(commandTypes));
        this.localWechatBridge = localWechatBridge;
        this.readyAt = readyAt;
        this.lastSeenAt = readyAt;
        this.state.set(State.READY);
    }

    public void updateStatus(String statusBootId, long sequence, RobotStatus robotStatus, long reportedAt) {
        this.lastStatusBootId = statusBootId;
        this.lastStatusSequence = sequence;
        this.robotStatus = robotStatus;
        this.lastReportAt = reportedAt;
        this.lastSeenAt = reportedAt;
    }

    public boolean shouldApplyStatus(String statusBootId, long sequence) {
        if (statusBootId == null || !statusBootId.equals(this.bootId)) {
            return false;
        }
        return !statusBootId.equals(this.lastStatusBootId) || sequence > this.lastStatusSequence;
    }

    public void touch(long timestamp) {
        if (timestamp > this.lastSeenAt) {
            this.lastSeenAt = timestamp;
        }
    }

    public void cancelTimeouts() {
        if (authTimeoutFuture != null) {
            authTimeoutFuture.cancel(false);
            authTimeoutFuture = null;
        }
        if (registerTimeoutFuture != null) {
            registerTimeoutFuture.cancel(false);
            registerTimeoutFuture = null;
        }
    }

    public void setAuthTimeoutFuture(ScheduledFuture<?> future) {
        if (authTimeoutFuture != null) {
            authTimeoutFuture.cancel(false);
        }
        authTimeoutFuture = future;
    }

    public void setRegisterTimeoutFuture(ScheduledFuture<?> future) {
        if (registerTimeoutFuture != null) {
            registerTimeoutFuture.cancel(false);
        }
        registerTimeoutFuture = future;
    }

    public void cancelAuthTimeout() {
        if (authTimeoutFuture != null) {
            authTimeoutFuture.cancel(false);
            authTimeoutFuture = null;
        }
    }

    public void cancelRegisterTimeout() {
        if (registerTimeoutFuture != null) {
            registerTimeoutFuture.cancel(false);
            registerTimeoutFuture = null;
        }
    }

    public void markClosed() {
        state.set(State.CLOSED);
        cancelTimeouts();
    }

    public void close(CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (Exception ignored) {
            // 连接已损坏时仍需完成本地状态清理。
        } finally {
            markClosed();
        }
    }
}
