package com.wechat.ferry.control.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.wechat.ferry.control.config.ControlProtocolProperties;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.control.protocol.ControlEnvelope;
import com.wechat.ferry.control.protocol.ControlEnvelopeCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RobotControlCommandServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private RobotControlCommandRepository repository;
    private RobotControlConnectionRegistry connectionRegistry;
    private ControlEnvelopeCodec codec;
    private RobotControlCommandService service;
    private WebSocketSession session;
    private RobotControlConnection connection;
    private Map<String, RobotControlCommand> commandStore;
    private Map<String, String> idempotencyIndex;

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(RobotControlCommandRepository.class);
        commandStore = new LinkedHashMap<>();
        idempotencyIndex = new LinkedHashMap<>();
        lenient().when(repository.save(any(RobotControlCommand.class))).thenAnswer(invocation -> {
            RobotControlCommand command = invocation.getArgument(0);
            commandStore.put(command.getCommandId(), command);
            idempotencyIndex.put(command.getClientId() + "::" + command.getIdempotencyKey(), command.getCommandId());
            return command;
        });
        lenient().when(repository.findById(anyString())).thenAnswer(invocation ->
            Optional.ofNullable(commandStore.get(invocation.getArgument(0))));
        lenient().when(repository.findByClientIdAndIdempotencyKey(anyString(), anyString())).thenAnswer(invocation -> {
            String id = idempotencyIndex.get(invocation.getArgument(0) + "::" + invocation.getArgument(1));
            return Optional.ofNullable(id == null ? null : commandStore.get(id));
        });
        lenient().when(repository.findByClientIdAndTerminalFalse(anyString())).thenAnswer(invocation ->
            commandStore.values().stream()
                .filter(command -> invocation.getArgument(0).equals(command.getClientId()) && !command.isTerminal())
                .collect(Collectors.toList()));
        connectionRegistry = new RobotControlConnectionRegistry();
        codec = new ControlEnvelopeCodec(objectMapper);
        service = new RobotControlCommandService(
            connectionRegistry, codec, new ControlProtocolProperties(), repository, objectMapper
        );

        session = readySession("session-command");
        connection = connectionRegistry.registerNewConnection(session);
        connection.markAuthenticated("robot-1", "token-1", "wx-robot-client", "1.0.0",
            "10000000-0000-4000-8000-000000000002", "10000000-0000-4000-8000-000000000003",
            "win32", "x64", System.currentTimeMillis());
        connectionRegistry.markAuthenticated(connection);
        connectionRegistry.markReady(connection,
            new LinkedHashSet<>(Collections.singletonList("message.text")),
            new LinkedHashSet<>(Collections.singletonList("SEND_TEXT")), "nng-pair1");
    }

    @Test
    void sameIdempotencyKeyReplaysExistingCommandAndDifferentPayloadConflicts() throws Exception {
        Map<String, Object> firstPayload = new LinkedHashMap<>();
        firstPayload.put("receiverWxid", "wxid_receiver");
        firstPayload.put("text", "你好");

        RobotControlCommandView first = service.createAndSend(
            "robot-1", "SEND_TEXT", firstPayload, "idem-1"
        );
        assertThat(first.isDuplicate()).isFalse();
        assertThat(first.getStatus()).isEqualTo(RobotControlCommandStatus.SENT);
        assertThat(first.getSendAttempts()).isEqualTo(1);

        Map<String, Object> reorderedPayload = new LinkedHashMap<>();
        reorderedPayload.put("text", "你好");
        reorderedPayload.put("receiverWxid", "wxid_receiver");
        RobotControlCommandView duplicate = service.createAndSend(
            "robot-1", "SEND_TEXT", reorderedPayload, "idem-1"
        );

        assertThat(duplicate.isDuplicate()).isTrue();
        assertThat(duplicate.getCommandId()).isEqualTo(first.getCommandId());
        assertThat(sentEnvelopes()).hasSize(1);
        JsonNode commandPayload = sentEnvelopes().get(0).path("payload");
        assertThat(commandPayload.path("commandType").asText()).isEqualTo("SEND_TEXT");
        assertThat(commandPayload.path("payload").path("text").asText()).isEqualTo("你好");

        Map<String, Object> conflictingPayload = new LinkedHashMap<>(firstPayload);
        conflictingPayload.put("text", "不同内容");
        assertThatThrownBy(() -> service.createAndSend(
            "robot-1", "SEND_TEXT", conflictingPayload, "idem-1"
        )).isInstanceOf(ControlCommandException.class)
            .hasMessageContaining("不同的命令类型或参数");
    }

    @Test
    void commandResultIsPersistedBeforeResultAckIsSent() throws Exception {
        RobotControlCommandView created = service.createAndSend(
            "robot-1", "SEND_TEXT", textPayload("hello"), "idem-result"
        );
        String commandMessageId = sentEnvelopes().get(0).path("messageId").asText();
        clearInvocations(repository, session);

        Map<String, Object> ackPayload = new LinkedHashMap<>();
        ackPayload.put("commandId", created.getCommandId());
        ackPayload.put("accepted", true);
        ackPayload.put("duplicate", false);
        ackPayload.put("inProgress", false);
        ackPayload.put("code", "OK");
        ackPayload.put("message", "已接受");
        service.handleCommandAck(connection, codec.create("COMMAND_ACK", ackPayload, commandMessageId));
        assertThat(commandStore.get(created.getCommandId()).getStatus()).isEqualTo(RobotControlCommandStatus.ACKED);

        clearInvocations(repository, session);
        Map<String, Object> resultData = new LinkedHashMap<>();
        resultData.put("receiverWxid", "wxid_receiver");
        resultData.put("sentAt", Instant.now().toString());
        Map<String, Object> resultPayload = new LinkedHashMap<>();
        resultPayload.put("commandId", created.getCommandId());
        resultPayload.put("commandType", "SEND_TEXT");
        resultPayload.put("status", "succeeded");
        resultPayload.put("code", "OK");
        resultPayload.put("message", "消息已发送");
        resultPayload.put("startedAt", Instant.now().minusMillis(20).toString());
        resultPayload.put("finishedAt", Instant.now().toString());
        resultPayload.put("data", resultData);
        ControlEnvelope resultEnvelope = codec.create("COMMAND_RESULT", resultPayload, commandMessageId);

        service.handleCommandResult(connection, resultEnvelope);

        RobotControlCommand stored = commandStore.get(created.getCommandId());
        assertThat(stored.isTerminal()).isTrue();
        assertThat(stored.getStatus()).isEqualTo(RobotControlCommandStatus.SUCCEEDED);
        assertThat(stored.getResultCode()).isEqualTo("OK");

        InOrder order = inOrder(repository, session);
        order.verify(repository).save(stored);
        ArgumentCaptor<WebSocketMessage<?>> messageCaptor = ArgumentCaptor.forClass(WebSocketMessage.class);
        order.verify(session).sendMessage(messageCaptor.capture());
        JsonNode ack = objectMapper.readTree(((TextMessage) messageCaptor.getValue()).getPayload());
        assertThat(ack.path("type").asText()).isEqualTo("COMMAND_RESULT_ACK");
        assertThat(ack.path("correlationId").asText()).isEqualTo(resultEnvelope.getMessageId());
        assertThat(ack.path("payload").path("commandId").asText()).isEqualTo(created.getCommandId());
    }

    @Test
    void outcomeUnknownStopsAutomaticCommandRetries() throws Exception {
        RobotControlCommandView created = service.createAndSend(
            "robot-1", "SEND_TEXT", textPayload("unknown"), "idem-unknown"
        );
        clearInvocations(session);

        Map<String, Object> resultPayload = new LinkedHashMap<>();
        resultPayload.put("commandId", created.getCommandId());
        resultPayload.put("commandType", "SEND_TEXT");
        resultPayload.put("status", "failed");
        resultPayload.put("code", "COMMAND_OUTCOME_UNKNOWN");
        resultPayload.put("message", "结果未知");
        resultPayload.put("data", new LinkedHashMap<>());
        service.handleCommandResult(connection,
            codec.create("COMMAND_RESULT", resultPayload, created.getCommandId()));

        clearInvocations(session);
        service.processPendingCommands();

        verify(session, org.mockito.Mockito.never()).sendMessage(any());
        assertThat(commandStore.get(created.getCommandId()).isTerminal()).isTrue();
        assertThat(commandStore.get(created.getCommandId()).getResultCode()).isEqualTo("COMMAND_OUTCOME_UNKNOWN");
    }

    @Test
    void fileCommandsRequireFileTransferCapability() {
        Set<String> withoutFileTransfer = new LinkedHashSet<>(Arrays.asList(
            "wechat.status", "message.image", "message.file", "screen.capture"
        ));
        assertThat(service.negotiateCommandTypes(withoutFileTransfer))
            .doesNotContain("SEND_IMAGE", "SEND_FILE", "SCREENSHOT");

        Set<String> withFileTransfer = new LinkedHashSet<>(withoutFileTransfer);
        withFileTransfer.add("file.transfer");
        assertThat(service.negotiateCommandTypes(withFileTransfer))
            .contains("SEND_IMAGE", "SEND_FILE", "SCREENSHOT");
    }

    @Test
    void idleSchedulerDoesNotQueryMongoDb() {
        clearInvocations(repository);

        service.processPendingCommands();

        verifyNoInteractions(repository);
    }

    @Test
    void executeAndWaitReturnsTerminalResultThroughMongoBackedWaiter() throws Exception {
        Map<String, Object> payload = textPayload("wait-for-result");
        RobotControlCommandView created = service.createAndSend("robot-1", "SEND_TEXT", payload, "idem-wait");
        String commandMessageId = sentEnvelopes().get(0).path("messageId").asText();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<RobotControlCommandView> future = executor.submit(() ->
                service.executeAndWait("robot-1", "SEND_TEXT", payload, "idem-wait", 2_000L));
            TimeUnit.MILLISECONDS.sleep(50);

            Map<String, Object> ackPayload = new LinkedHashMap<>();
            ackPayload.put("commandId", created.getCommandId());
            ackPayload.put("accepted", true);
            ackPayload.put("inProgress", false);
            service.handleCommandAck(connection, codec.create("COMMAND_ACK", ackPayload, commandMessageId));

            Map<String, Object> resultPayload = new LinkedHashMap<>();
            resultPayload.put("commandId", created.getCommandId());
            resultPayload.put("commandType", "SEND_TEXT");
            resultPayload.put("status", "succeeded");
            resultPayload.put("code", "OK");
            resultPayload.put("message", "成功");
            resultPayload.put("data", Collections.singletonMap("receiverWxid", "wxid_receiver"));
            service.handleCommandResult(connection,
                codec.create("COMMAND_RESULT", resultPayload, commandMessageId));

            RobotControlCommandView terminal = future.get(2, TimeUnit.SECONDS);
            assertThat(terminal.getStatus()).isEqualTo(RobotControlCommandStatus.SUCCEEDED);
            assertThat(terminal.getResultData()).containsEntry("receiverWxid", "wxid_receiver");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void negotiatesProtocol14MessageAndLoginCommandsFromCapabilities() {
        Set<String> commands = service.negotiateCommandTypes(new LinkedHashSet<>(Arrays.asList(
            "message.xml", "message.emotion", "message.richtext", "message.pat", "file.transfer",
            "wechat.login.qr", "wechat.login.auto"
        )));

        assertThat(commands).containsExactly(
            "SEND_XML", "SEND_EMOTION", "SEND_RICH_TEXT", "SEND_PAT", "GET_LOGIN_QR", "WECHAT_CLICK_LOGIN"
        );
    }

    private Map<String, Object> textPayload(String text) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("receiverWxid", "wxid_receiver");
        payload.put("text", text);
        return payload;
    }

    private List<JsonNode> sentEnvelopes() throws Exception {
        ArgumentCaptor<WebSocketMessage<?>> captor = ArgumentCaptor.forClass(WebSocketMessage.class);
        verify(session, org.mockito.Mockito.atLeastOnce()).sendMessage(captor.capture());
        return captor.getAllValues().stream()
            .filter(TextMessage.class::isInstance)
            .map(message -> ((TextMessage) message).getPayload())
            .map(this::readTree)
            .collect(Collectors.toList());
    }

    private JsonNode readTree(String raw) {
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private WebSocketSession readySession(String id) throws Exception {
        WebSocketSession mockSession = mock(WebSocketSession.class);
        AtomicBoolean open = new AtomicBoolean(true);
        when(mockSession.getId()).thenReturn(id);
        when(mockSession.isOpen()).thenAnswer(invocation -> open.get());
        doAnswer(invocation -> {
            open.set(false);
            return null;
        }).when(mockSession).close(any(CloseStatus.class));
        return mockSession;
    }
}
