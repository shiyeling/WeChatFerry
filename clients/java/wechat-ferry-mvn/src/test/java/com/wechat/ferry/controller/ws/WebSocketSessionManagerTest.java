package com.wechat.ferry.controller.ws;

import com.wechat.ferry.controller.ws.dto.RobotStatus;
import com.wechat.ferry.controller.ws.dto.RobotStatusView;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.wechat.ferry.controller.ws.AuthHandshakeInterceptor.CLIENT_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketSessionManagerTest {

    @Test
    void offlineTokenHasOfflineStatusView() {
        WebSocketSessionManager manager = new WebSocketSessionManager();

        RobotStatusView status = manager.getRobotStatusByToken("missing-token");

        assertThat(status.isClientOnline()).isFalse();
        assertThat(status.isStatusReported()).isFalse();
        assertThat(status.isWxRunning()).isFalse();
        assertThat(status.isWxOnline()).isFalse();
    }

    @Test
    void replacementClosesOldSessionAndIgnoresItsLateStatusReports() throws Exception {
        WebSocketSessionManager manager = new WebSocketSessionManager();
        AtomicBoolean oldOpen = new AtomicBoolean(true);
        WebSocketSession oldSession = mockSession("old-session", "token-a", oldOpen);
        WebSocketSession newSession = mockSession("new-session", "token-a", new AtomicBoolean(true));

        manager.addSession("token-a", oldSession);
        manager.updateRobotStatus(oldSession, status(false, false));
        manager.addSession("token-a", newSession);

        ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
        verify(oldSession).close(closeStatus.capture());
        assertThat(closeStatus.getValue().getCode()).isEqualTo(4009);

        RobotStatusView immediatelyAfterReconnect = manager.getRobotStatusByToken("token-a");
        assertThat(immediatelyAfterReconnect.isClientOnline()).isTrue();
        assertThat(immediatelyAfterReconnect.isStatusReported()).isFalse();

        manager.updateRobotStatus(oldSession, status(true, true));
        assertThat(manager.getRobotStatusByToken("token-a").isStatusReported()).isFalse();

        manager.updateRobotStatus(newSession, status(true, true));
        RobotStatusView reported = manager.getRobotStatusByToken("token-a");
        assertThat(reported.isStatusReported()).isTrue();
        assertThat(reported.isWxRunning()).isTrue();
        assertThat(reported.isWxOnline()).isTrue();
    }

    @Test
    void closingOldSessionCannotRemoveReplacementSession() throws Exception {
        WebSocketSessionManager manager = new WebSocketSessionManager();
        WebSocketSession oldSession = mockSession("old-session", "token-a", new AtomicBoolean(true));
        WebSocketSession newSession = mockSession("new-session", "token-a", new AtomicBoolean(true));
        manager.addSession("token-a", oldSession);
        manager.addSession("token-a", newSession);

        manager.removeSession(oldSession.getId());

        RobotStatusView status = manager.getRobotStatusByToken("token-a");
        assertThat(status.isClientOnline()).isTrue();
        assertThat(manager.isCurrentSession(newSession)).isTrue();
    }

    @Test
    void listsAllActiveConnectionsAndCanDisconnectOneToken() throws Exception {
        WebSocketSessionManager manager = new WebSocketSessionManager();
        WebSocketSession sessionA = mockSession("session-a", "token-a", new AtomicBoolean(true));
        WebSocketSession sessionB = mockSession("session-b", "token-b", new AtomicBoolean(true));
        manager.addSession("token-a", sessionA);
        manager.addSession("token-b", sessionB);
        manager.updateRobotStatus(sessionA, status(true, true));

        List<com.wechat.ferry.controller.ws.dto.RobotConnectionSnapshot> snapshots = manager.getAllRobotStatuses();

        assertThat(snapshots).hasSize(2);
        assertThat(snapshots).extracting("token").containsExactlyInAnyOrder("token-a", "token-b");

        boolean disconnected = manager.disconnectToken("token-a", new CloseStatus(4403, "TOKEN_DISABLED"));

        assertThat(disconnected).isTrue();
        ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
        verify(sessionA).close(closeStatus.capture());
        assertThat(closeStatus.getValue().getCode()).isEqualTo(4403);
        assertThat(manager.getRobotStatusByToken("token-a").isClientOnline()).isFalse();
        assertThat(manager.getRobotStatusByToken("token-b").isClientOnline()).isTrue();
        assertThat(manager.getAllRobotStatuses()).hasSize(1);
    }

    private WebSocketSession mockSession(String sessionId, String token, AtomicBoolean open) throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(CLIENT_TOKEN, token);
        when(session.getId()).thenReturn(sessionId);
        when(session.getAttributes()).thenReturn(attributes);
        when(session.isOpen()).thenAnswer(invocation -> open.get());
        doAnswer(invocation -> {
            open.set(false);
            return null;
        }).when(session).close(any(CloseStatus.class));
        return session;
    }

    private RobotStatus status(boolean wxStarted, boolean loggedIn) {
        RobotStatus status = new RobotStatus();
        status.setWxStarted(wxStarted);
        status.setLoggedIn(loggedIn);
        status.setWxStartError("");
        status.setWeChatUid("wxid_test");
        status.setWeChatNickname("Test Robot");
        status.setPhone("13800000000");
        status.setHomePath("C:/wcf");
        return status;
    }
}
