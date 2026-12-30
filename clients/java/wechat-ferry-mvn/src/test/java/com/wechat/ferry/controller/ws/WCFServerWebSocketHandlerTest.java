package com.wechat.ferry.controller.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.wechat.ferry.controller.ws.AuthHandshakeInterceptor.CLIENT_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WCFServerWebSocketHandlerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private WebSocketSessionManager sessionManager;
    private RobotControlConnectionRegistry controlConnectionRegistry;
    private WCFServerWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        sessionManager = new WebSocketSessionManager();
        controlConnectionRegistry = new RobotControlConnectionRegistry();
        handler = new WCFServerWebSocketHandler(sessionManager, controlConnectionRegistry);
    }

    @Test
    void rejectsLegacySessionWhenV1ConnectionOwnsToken() throws Exception {
        WebSocketSession v1Session = mock(WebSocketSession.class);
        when(v1Session.getId()).thenReturn("v1-session");
        when(v1Session.isOpen()).thenReturn(true);
        com.wechat.ferry.control.connection.RobotControlConnection connection =
            controlConnectionRegistry.registerNewConnection(v1Session);
        connection.markAuthenticated("robot-1", "token-a", "wx-robot-client", "2.0.0",
            "10000000-0000-4000-8000-000000000002", "10000000-0000-4000-8000-000000000003",
            "win32", "x64", System.currentTimeMillis());
        controlConnectionRegistry.markAuthenticated(connection);
        controlConnectionRegistry.markReady(connection, java.util.Collections.emptySet(),
            java.util.Collections.emptySet(), "nng-pair1");
        WebSocketSession legacySession = mockSession("legacy-session", "token-a");

        handler.afterConnectionEstablished(legacySession);

        verify(legacySession).close(WebSocketSessionManager.V1_CONNECTION_REGISTERED);
        assertThat(sessionManager.getRobotStatusByToken("token-a").isClientOnline()).isFalse();
    }

    @Test
    void statusQueryReturnsOwnReportedRobotStatus() throws Exception {
        WebSocketSession session = mockSession("session-a", "token-a");
        sessionManager.addSession("token-a", session);

        handler.handleTextMessage(session, new TextMessage(statusReport(
            true, "", true, "wxid_a", "Robot A")));
        handler.handleTextMessage(session, new TextMessage(
            "{\"type\":\"STATUS_QUERY\",\"requestId\":\"query-1\"}"));

        JsonNode response = lastResponse(session);
        assertThat(response.path("type").asText()).isEqualTo("STATUS_RESULT");
        assertThat(response.path("requestId").asText()).isEqualTo("query-1");
        assertThat(response.path("src").asText()).isEqualTo("server");
        assertThat(response.path("tgt").asText()).isEqualTo("session-a");
        assertThat(response.path("time").asText()).endsWith("Z");

        JsonNode data = response.path("data");
        assertThat(data.path("clientOnline").asBoolean()).isTrue();
        assertThat(data.path("statusReported").asBoolean()).isTrue();
        assertThat(data.path("wxRunning").asBoolean()).isTrue();
        assertThat(data.path("wxOnline").asBoolean()).isTrue();
        assertThat(data.path("weChatUid").asText()).isEqualTo("wxid_a");
        assertThat(data.path("weChatNickname").asText()).isEqualTo("Robot A");
        assertThat(data.path("phone").asText()).isEqualTo("13800000000");
        assertThat(data.path("homePath").asText()).isEqualTo("C:/wcf");
        assertThat(data.path("connectedAt").isNumber()).isTrue();
        assertThat(data.path("lastReportAt").isNumber()).isTrue();
    }

    @Test
    void statusQueryBeforeFirstReportStillReturnsServerOnlineState() throws Exception {
        WebSocketSession session = mockSession("session-b", "token-b");
        sessionManager.addSession("token-b", session);

        handler.handleTextMessage(session, new TextMessage("{\"type\":\"STATUS_QUERY\"}"));

        JsonNode data = lastResponse(session).path("data");
        assertThat(data.path("clientOnline").asBoolean()).isTrue();
        assertThat(data.path("statusReported").asBoolean()).isFalse();
        assertThat(data.path("wxRunning").asBoolean()).isFalse();
        assertThat(data.path("wxOnline").asBoolean()).isFalse();
        assertThat(data.path("lastReportAt").isNull()).isTrue();
    }

    @Test
    void statusQueryNeverReadsAnotherTokenStatus() throws Exception {
        WebSocketSession sessionA = mockSession("session-a", "token-a");
        WebSocketSession sessionB = mockSession("session-b", "token-b");
        sessionManager.addSession("token-a", sessionA);
        sessionManager.addSession("token-b", sessionB);
        handler.handleTextMessage(sessionA, new TextMessage(statusReport(
            true, "", true, "wxid_a", "Robot A")));
        handler.handleTextMessage(sessionB, new TextMessage(statusReport(
            true, "", false, "wxid_b", "Robot B")));

        handler.handleTextMessage(sessionB, new TextMessage("{\"type\":\"STATUS_QUERY\"}"));
        JsonNode ownStatus = lastResponse(sessionB).path("data");
        assertThat(ownStatus.path("wxRunning").asBoolean()).isTrue();
        assertThat(ownStatus.path("wxOnline").asBoolean()).isFalse();
        assertThat(ownStatus.path("weChatUid").asText()).isEqualTo("wxid_b");

        handler.handleTextMessage(sessionB, new TextMessage(
            "{\"type\":\"STATUS_QUERY\",\"requestId\":\"query-forbidden\",\"token\":\"token-a\"}"));
        JsonNode forbidden = lastResponse(sessionB);
        assertThat(forbidden.path("type").asText()).isEqualTo("ERROR");
        assertThat(forbidden.path("requestId").asText()).isEqualTo("query-forbidden");
        assertThat(forbidden.path("code").asText()).isEqualTo("FORBIDDEN");
    }

    @Test
    void explicitOwnTokenIsAccepted() throws Exception {
        WebSocketSession session = mockSession("session-c", "token-c");
        sessionManager.addSession("token-c", session);

        handler.handleTextMessage(session, new TextMessage(
            "{\"type\":\"STATUS_QUERY\",\"token\":\"token-c\"}"));

        assertThat(lastResponse(session).path("type").asText()).isEqualTo("STATUS_RESULT");
        assertThat(lastResponse(session).path("data").path("clientOnline").asBoolean()).isTrue();
    }

    @Test
    void malformedMessageReturnsErrorWithoutThrowing() throws Exception {
        WebSocketSession session = mockSession("session-d", "token-d");
        sessionManager.addSession("token-d", session);

        assertThatCode(() -> handler.handleTextMessage(session, new TextMessage("{broken")))
            .doesNotThrowAnyException();

        JsonNode response = lastResponse(session);
        assertThat(response.path("type").asText()).isEqualTo("ERROR");
        assertThat(response.path("code").asText()).isEqualTo("INVALID_MESSAGE");
    }

    private WebSocketSession mockSession(String sessionId, String token) {
        WebSocketSession session = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(CLIENT_TOKEN, token);
        when(session.getId()).thenReturn(sessionId);
        when(session.getAttributes()).thenReturn(attributes);
        when(session.isOpen()).thenReturn(true);
        return session;
    }

    private String statusReport(boolean wxStarted, String wxStartError, boolean loggedIn,
                                String weChatUid, String weChatNickname) throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("@class", "com.wechat.ferry.controller.ws.dto.RobotStatus");
        data.put("wxStarted", wxStarted);
        data.put("wxStartError", wxStartError);
        data.put("loggedIn", loggedIn);
        data.put("weChatUid", weChatUid);
        data.put("weChatNickname", weChatNickname);
        data.put("phone", "13800000000");
        data.put("homePath", "C:/wcf");

        Map<String, Object> message = new HashMap<>();
        message.put("type", "SR");
        message.put("src", "");
        message.put("tgt", "");
        message.put("time", "2026-12-24T01:02:03.456Z");
        message.put("data", data);
        return objectMapper.writeValueAsString(message);
    }

    private JsonNode lastResponse(WebSocketSession session) throws Exception {
        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(session, atLeastOnce()).sendMessage(captor.capture());
        List<TextMessage> messages = captor.getAllValues();
        String payload = messages.stream()
            .map(TextMessage::getPayload)
            .collect(Collectors.toList())
            .get(messages.size() - 1);
        return objectMapper.readTree(payload);
    }
}
