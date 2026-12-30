package com.wechat.ferry.control.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.wechat.ferry.control.config.ControlProtocolProperties;
import com.wechat.ferry.control.command.RobotControlCommandService;
import com.wechat.ferry.control.file.RobotControlFileService;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.service.RobotTokenService;
import com.wechat.ferry.service.LegacyProtocolRegistrationCleanupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RobotControlWebSocketHandlerTest {

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private RobotTokenService tokenService;
    private RobotControlConnectionRegistry connectionRegistry;
    private RobotControlWebSocketHandler handler;
    private ControlEnvelopeCodec codec;
    private RobotControlCommandService commandService;
    private RobotControlFileService fileService;
    private LegacyProtocolRegistrationCleanupService legacyCleanupService;

    @BeforeEach
    void setUp() {
        tokenService = mock(RobotTokenService.class);
        connectionRegistry = new RobotControlConnectionRegistry();
        codec = new ControlEnvelopeCodec(objectMapper);
        commandService = mock(RobotControlCommandService.class);
        fileService = mock(RobotControlFileService.class);
        legacyCleanupService = mock(LegacyProtocolRegistrationCleanupService.class);
        lenient().when(commandService.negotiateCommandTypes(any())).thenReturn(new java.util.LinkedHashSet<>(
            Arrays.asList("WECHAT_START", "WECHAT_STOP", "WECHAT_RESTART", "GET_ACCOUNT",
                "LIST_CONTACTS", "LIST_GROUPS", "SEND_TEXT", "SEND_IMAGE", "SEND_FILE", "SEND_XML",
                "SEND_EMOTION", "SEND_RICH_TEXT", "SEND_PAT", "GET_LOGIN_QR", "WECHAT_CLICK_LOGIN",
                "SCREENSHOT")
        ));
        handler = new RobotControlWebSocketHandler(
            connectionRegistry, tokenService, codec, new ControlProtocolProperties(), commandService, fileService,
            legacyCleanupService
        );
    }

    @AfterEach
    void tearDown() {
        handler.shutdown();
    }

    @Test
    void authRegisterStatusAndHeartbeatCompleteTheFirstProtocolBatch() throws Exception {
        mockValidToken();
        SessionFixture session = mockSession("session-1");
        handler.afterConnectionEstablished(session.session);

        handler.handleMessage(session.session, message("AUTH", authPayload(), null));
        JsonNode authResult = latestResponse(session.session, "AUTH_RESULT");
        assertThat(authResult.path("payload").path("success").asBoolean()).isTrue();
        assertThat(authResult.path("payload").path("clientId").asText()).isEqualTo("robot-token-1");
        assertThat(authResult.path("payload").path("connectionId").asText()).isNotBlank();
        assertThat(authResult.path("payload").path("heartbeatTimeoutMs").asLong()).isEqualTo(60_000L);

        handler.handleMessage(session.session, message("REGISTER", registerPayload(), null));
        JsonNode registerResult = latestResponse(session.session, "REGISTER_RESULT");
        assertThat(registerResult.path("payload").path("success").asBoolean()).isTrue();
        assertThat(registerResult.path("payload").path("acceptedCapabilities").toString())
            .contains("wechat.status");
        assertThat(registerResult.path("payload").path("commandTypes").toString())
            .contains("WECHAT_START", "SEND_TEXT", "SEND_IMAGE", "SEND_FILE", "SEND_XML",
                "SEND_EMOTION", "SEND_RICH_TEXT", "SEND_PAT", "GET_LOGIN_QR", "WECHAT_CLICK_LOGIN");
        assertThat(registerResult.path("payload").path("expectedAccountWxid").asText())
            .isEqualTo("wxid_expected");
        org.mockito.Mockito.verify(legacyCleanupService).cleanup("valid-token");

        String bootId = session.bootId();
        handler.handleMessage(session.session, message("STATUS_REPORT", statusPayload(bootId, 1, true, true), null));
        RobotControlConnection connection = connectionRegistry.getByClientId("robot-token-1");
        assertThat(connection.getLastStatusSequence()).isEqualTo(1L);
        assertThat(connection.getRobotStatus().isWxStarted()).isTrue();
        assertThat(connection.getRobotStatus().isLoggedIn()).isTrue();
        assertThat(connection.getRobotStatus().getWeChatNickname()).isEqualTo("测试机器人");
        assertThat(connection.getRobotStatus().getLoginMode()).isEqualTo("loggedIn");

        Map<String, Object> pingPayload = new LinkedHashMap<>();
        pingPayload.put("nonce", "nonce-1");
        handler.handleMessage(session.session, message("PING", pingPayload, null));
        JsonNode pong = latestResponse(session.session, "PONG");
        assertThat(pong.path("payload").path("nonce").asText()).isEqualTo("nonce-1");
        assertThat(pong.path("payload").path("serverTime").asText()).isNotBlank();
    }

    @Test
    void invalidTokenReturnsAuthFailureAndClosesWith4401() throws Exception {
        when(tokenService.findByToken("bad-token")).thenReturn(Optional.empty());
        SessionFixture session = mockSession("session-bad-token");
        handler.afterConnectionEstablished(session.session);

        Map<String, Object> payload = authPayload();
        payload.put("token", "bad-token");
        handler.handleMessage(session.session, message("AUTH", payload, null));

        JsonNode result = latestResponse(session.session, "AUTH_RESULT");
        assertThat(result.path("payload").path("success").asBoolean()).isFalse();
        assertThat(result.path("payload").path("code").asText()).isEqualTo("AUTH_INVALID");
        assertThat(session.closeCodes).containsExactly(4401);
    }

    @Test
    void disabledTokenReturnsForbiddenCodeAndCloseCode4403() throws Exception {
        RobotToken token = RobotToken.builder()
            .id("token-disabled")
            .token("valid-token")
            .name("已禁用机器人")
            .enabled(false)
            .build();
        when(tokenService.findByToken("valid-token")).thenReturn(Optional.of(token));
        SessionFixture session = mockSession("session-disabled");
        handler.afterConnectionEstablished(session.session);

        handler.handleMessage(session.session, message("AUTH", authPayload(), null));

        JsonNode result = latestResponse(session.session, "AUTH_RESULT");
        assertThat(result.path("payload").path("code").asText()).isEqualTo("AUTH_DISABLED");
        assertThat(session.closeCodes).containsExactly(4403);
    }

    @Test
    void newAuthenticatedConnectionReplacesOldConnectionWith4409() throws Exception {
        mockValidToken();
        SessionFixture oldSession = mockSession("session-old");
        SessionFixture newSession = mockSession("session-new", oldSession.bootId());
        handler.afterConnectionEstablished(oldSession.session);
        handler.handleMessage(oldSession.session, message("AUTH", authPayload(), null));
        handler.handleMessage(oldSession.session, message("REGISTER", registerPayload(), null));

        handler.afterConnectionEstablished(newSession.session);
        handler.handleMessage(newSession.session, message("AUTH", authPayload(), null));

        assertThat(oldSession.closeCodes).contains(4409);
        assertThat(connectionRegistry.getByClientId("robot-token-1").getSessionId())
            .isEqualTo("session-new");
        assertThat(latestResponse(oldSession.session, "ERROR").path("payload").path("code").asText())
            .isEqualTo("CONNECTION_REPLACED");
    }

    @Test
    void lowerStatusSequenceDoesNotOverwriteNewerSnapshot() throws Exception {
        mockValidToken();
        SessionFixture session = mockSession("session-status-order");
        handler.afterConnectionEstablished(session.session);
        handler.handleMessage(session.session, message("AUTH", authPayload(), null));
        handler.handleMessage(session.session, message("REGISTER", registerPayload(), null));

        handler.handleMessage(session.session,
            message("STATUS_REPORT", statusPayload(session.bootId(), 2, true, true), null));
        handler.handleMessage(session.session,
            message("STATUS_REPORT", statusPayload(session.bootId(), 1, false, false), null));

        RobotControlConnection connection = connectionRegistry.getByClientId("robot-token-1");
        assertThat(connection.getLastStatusSequence()).isEqualTo(2L);
        assertThat(connection.getRobotStatus().isWxStarted()).isTrue();
        assertThat(connection.getRobotStatus().isLoggedIn()).isTrue();
    }

    @Test
    void nonAuthFirstMessageIsRejectedWith4401() throws Exception {
        SessionFixture session = mockSession("session-no-auth");
        handler.afterConnectionEstablished(session.session);

        handler.handleMessage(session.session, message("PING", new LinkedHashMap<>(), null));

        assertThat(latestResponse(session.session, "ERROR").path("payload").path("code").asText())
            .isEqualTo("AUTH_REQUIRED");
        assertThat(session.closeCodes).containsExactly(4401);
    }

    @Test
    void fileControlAndBinaryMessagesAreRoutedToFileService() throws Exception {
        mockValidToken();
        SessionFixture session = mockSession("session-file-routing");
        handler.afterConnectionEstablished(session.session);
        handler.handleMessage(session.session, message("AUTH", authPayload(), null));
        handler.handleMessage(session.session, message("REGISTER", registerPayload(), null));

        Map<String, Object> filePayload = new LinkedHashMap<>();
        filePayload.put("clientId", "robot-token-1");
        handler.handleMessage(session.session, message("FILE_CANCEL", filePayload, null));
        handler.handleMessage(session.session,
            new BinaryMessage(ByteBuffer.wrap(new byte[]{0, 0, 0, 0})));

        org.mockito.Mockito.verify(fileService).handleEnvelope(
            org.mockito.ArgumentMatchers.eq(connectionRegistry.getByClientId("robot-token-1")),
            org.mockito.ArgumentMatchers.any(ControlEnvelope.class)
        );
        org.mockito.Mockito.verify(fileService).handleBinaryFrame(
            org.mockito.ArgumentMatchers.eq(connectionRegistry.getByClientId("robot-token-1")),
            org.mockito.ArgumentMatchers.any(BinaryMessage.class)
        );
    }

    private void mockValidToken() {
        RobotToken token = RobotToken.builder()
            .id("token-1")
            .token("valid-token")
            .name("测试机器人")
            .expectedAccountWxid("wxid_expected")
            .enabled(true)
            .expiresAt(Instant.now().plusSeconds(3600))
            .build();
        when(tokenService.findByToken("valid-token")).thenReturn(Optional.of(token));
    }

    private Map<String, Object> authPayload() {
        Map<String, Object> platform = new LinkedHashMap<>();
        platform.put("os", "win32");
        platform.put("arch", "x64");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("token", "valid-token");
        payload.put("clientType", "wx-robot-client");
        payload.put("clientVersion", "1.0.0");
        payload.put("clientInstanceId", "10000000-0000-4000-8000-000000000002");
        payload.put("bootId", "10000000-0000-4000-8000-000000000003");
        payload.put("platform", platform);
        return payload;
    }

    private Map<String, Object> registerPayload() {
        Map<String, Object> platform = new LinkedHashMap<>();
        platform.put("os", "win32");
        platform.put("arch", "x64");
        Map<String, Object> runtime = new LinkedHashMap<>();
        runtime.put("localWechatBridge", "nng-pair1");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clientInstanceId", "10000000-0000-4000-8000-000000000002");
        payload.put("bootId", "10000000-0000-4000-8000-000000000003");
        payload.put("clientVersion", "1.0.0");
        payload.put("platform", platform);
        payload.put("runtime", runtime);
        payload.put("capabilities", Arrays.asList(
            "wechat.start", "wechat.stop", "wechat.status", "wechat.account", "wechat.contacts",
            "wechat.groups", "message.text", "message.image", "message.file", "message.xml",
            "message.emotion", "message.richtext", "message.pat", "wechat.login.status",
            "wechat.login.qr", "wechat.login.auto", "file.transfer"
        ));
        return payload;
    }

    private Map<String, Object> statusPayload(String bootId, long sequence, boolean wxRunning, boolean wxOnline) {
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("wxid", "wxid_test");
        account.put("wechatId", "wechat_test");
        account.put("nickname", "测试机器人");
        account.put("phone", "13800000000");
        account.put("homePath", "C:/wcf");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("bootId", bootId);
        payload.put("sequence", sequence);
        payload.put("observedAt", Instant.now().toString());
        payload.put("processState", wxRunning ? "running" : "stopped");
        payload.put("loginState", wxOnline ? "loggedIn" : "loggedOut");
        payload.put("loginMode", wxOnline ? "loggedIn" : "qrRequired");
        payload.put("wxRunning", wxRunning);
        payload.put("wxOnline", wxOnline);
        payload.put("error", null);
        payload.put("account", account);
        return payload;
    }

    private TextMessage message(String type, Map<String, Object> payload, String correlationId) throws Exception {
        ControlEnvelope envelope = codec.create(type, payload, correlationId);
        return new TextMessage(objectMapper.writeValueAsString(envelope));
    }

    private JsonNode latestResponse(WebSocketSession session, String type) throws Exception {
        ArgumentCaptor<WebSocketMessage<?>> captor = ArgumentCaptor.forClass(WebSocketMessage.class);
        org.mockito.Mockito.verify(session, org.mockito.Mockito.atLeastOnce()).sendMessage(captor.capture());
        List<JsonNode> matching = captor.getAllValues().stream()
            .filter(TextMessage.class::isInstance)
            .map(message -> (TextMessage) message)
            .map(TextMessage::getPayload)
            .map(this::readTree)
            .filter(node -> type.equals(node.path("type").asText()))
            .collect(Collectors.toList());
        assertThat(matching).as("messages of type %s", type).isNotEmpty();
        return matching.get(matching.size() - 1);
    }

    private JsonNode readTree(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private SessionFixture mockSession(String id) throws Exception {
        return mockSession(id, "10000000-0000-4000-8000-000000000003");
    }

    private SessionFixture mockSession(String id, String bootId) throws Exception {
        SessionFixture fixture = new SessionFixture(id, bootId);
        fixture.session = mock(WebSocketSession.class);
        when(fixture.session.getId()).thenReturn(id);
        when(fixture.session.isOpen()).thenAnswer(invocation -> fixture.open.get());
        doAnswer(invocation -> {
            CloseStatus status = invocation.getArgument(0);
            fixture.closeCodes.add(status.getCode());
            fixture.open.set(false);
            return null;
        }).when(fixture.session).close(any(CloseStatus.class));
        return fixture;
    }

    private static final class SessionFixture {
        private final String id;
        private final String bootId;
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final List<Integer> closeCodes = new ArrayList<>();
        private WebSocketSession session;

        private SessionFixture(String id, String bootId) {
            this.id = id;
            this.bootId = bootId;
        }

        private String bootId() {
            return bootId;
        }
    }
}
