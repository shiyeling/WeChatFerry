package com.wechat.ferry.controller;

import com.wechat.ferry.controller.admin.dto.RobotTokenView;
import com.wechat.ferry.controller.ws.WebSocketSessionManager;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.entity.TResponse;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.service.RobotStatusOverviewService;
import com.wechat.ferry.service.RobotTokenService;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.socket.CloseStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RobotAdminControllerTest {

    @Mock
    private RobotStatusOverviewService overviewService;

    @Mock
    private RobotTokenService tokenService;

    @Mock
    private WebSocketSessionManager sessionManager;

    @Mock
    private WcfServiceMultiplexerV2 serviceMultiplexer;

    @Mock
    private RobotControlConnectionRegistry controlConnectionRegistry;

    private RobotAdminController controller;

    @BeforeEach
    void setUp() {
        controller = new RobotAdminController(
            overviewService, tokenService, sessionManager, serviceMultiplexer, controlConnectionRegistry
        );
    }

    @Test
    void disablingTokenImmediatelyRevokesWebsocketAndLegacyRegistration() {
        RobotToken disabled = RobotToken.builder()
            .id("token-id")
            .token("token-value-123456")
            .name("测试机器人")
            .enabled(false)
            .build();
        RobotTokenView view = RobotTokenView.builder()
            .id("token-id")
            .name("测试机器人")
            .enabled(false)
            .status(RobotTokenService.TOKEN_STATUS_DISABLED)
            .build();
        when(tokenService.disable("token-id")).thenReturn(disabled);
        when(tokenService.toView(disabled)).thenReturn(view);
        when(sessionManager.disconnectToken(eq("token-value-123456"), argThat(isDisabledCloseStatus()))).thenReturn(true);
        when(controlConnectionRegistry.disconnectToken(eq("token-value-123456"), argThat(isDisabledCloseStatus())))
            .thenReturn(1);
        when(serviceMultiplexer.isBotOnline("token-value-123456")).thenReturn(true);

        TResponse<RobotTokenView> response = controller.disableToken("token-id");

        assertThat(response.getCode()).isEqualTo("200");
        assertThat(response.getData().getStatus()).isEqualTo(RobotTokenService.TOKEN_STATUS_DISABLED);
        verify(sessionManager).disconnectToken(eq("token-value-123456"), argThat(isDisabledCloseStatus()));
        verify(controlConnectionRegistry)
            .disconnectToken(eq("token-value-123456"), argThat(isDisabledCloseStatus()));
        verify(serviceMultiplexer).deregisterBotLocation("token-value-123456");
    }

    private org.mockito.ArgumentMatcher<CloseStatus> isDisabledCloseStatus() {
        return status -> status != null && status.getCode() == 4403
            && "TOKEN_DISABLED".equals(status.getReason());
    }
}
