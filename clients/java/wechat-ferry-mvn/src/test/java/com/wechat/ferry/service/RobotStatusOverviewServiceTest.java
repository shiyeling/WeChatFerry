package com.wechat.ferry.service;

import com.wechat.ferry.controller.admin.dto.RobotOverviewView;
import com.wechat.ferry.controller.admin.dto.RobotStatusOverviewResponse;
import com.wechat.ferry.controller.ws.WebSocketSessionManager;
import com.wechat.ferry.controller.ws.dto.RobotConnectionSnapshot;
import com.wechat.ferry.controller.ws.dto.RobotStatusView;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RobotStatusOverviewServiceTest {

    @Mock
    private RobotTokenService tokenService;

    @Mock
    private WebSocketSessionManager sessionManager;

    @Mock
    private WcfServiceMultiplexerV2 serviceMultiplexer;

    @Mock
    private RobotControlConnectionRegistry controlConnectionRegistry;

    private RobotStatusOverviewService overviewService;

    @BeforeEach
    void setUp() {
        overviewService = new RobotStatusOverviewService(
            tokenService, sessionManager, serviceMultiplexer, controlConnectionRegistry
        );
        when(controlConnectionRegistry.getReadyConnections()).thenReturn(Collections.emptyList());
    }

    @Test
    void overviewMergesManagedTokensWebsocketConnectionsAndLegacyRegistrations() {
        RobotToken stored = RobotToken.builder()
            .id("id-1")
            .token("stored-token-123456789")
            .name("客服机器人")
            .remark("售后")
            .enabled(true)
            .expiresAt(Instant.now().plusSeconds(3600))
            .build();
        when(tokenService.findAll()).thenReturn(Collections.singletonList(stored));
        when(tokenService.tokenStatus(stored)).thenReturn(RobotTokenService.TOKEN_STATUS_ACTIVE);

        RobotStatusView storedStatus = RobotStatusView.builder()
            .clientOnline(true)
            .statusReported(true)
            .wxRunning(true)
            .wxOnline(true)
            .weChatNickname("客服小助手")
            .weChatUid("wxid_stored")
            .connectedAt(3000L)
            .lastReportAt(4000L)
            .build();
        RobotStatusView unmanagedStatus = RobotStatusView.builder()
            .clientOnline(true)
            .statusReported(true)
            .connectedAt(2000L)
            .lastReportAt(3500L)
            .build();
        RobotStatusView offline = RobotStatusView.builder().clientOnline(false).build();
        when(sessionManager.getAllRobotStatuses()).thenReturn(Arrays.asList(
            new RobotConnectionSnapshot(stored.getToken(), storedStatus),
            new RobotConnectionSnapshot("unmanaged-token-abcdef", unmanagedStatus)
        ));
        when(serviceMultiplexer.getRegisteredBotTokens()).thenReturn(new HashSet<>(Arrays.asList(
            stored.getToken(), "legacy-token-abcdef"
        )));
        when(sessionManager.getRobotStatusByToken("legacy-token-abcdef")).thenReturn(offline);

        RobotStatusOverviewResponse response = overviewService.getOverview();

        assertThat(response.isTokenStorageAvailable()).isTrue();
        assertThat(response.getRobots()).hasSize(3);
        assertThat(response.getCounts().getTotal()).isEqualTo(3);
        assertThat(response.getCounts().getManaged()).isEqualTo(1);
        assertThat(response.getCounts().getWebsocketOnline()).isEqualTo(2);
        assertThat(response.getCounts().getClientOnline()).isEqualTo(3);
        assertThat(response.getCounts().getWxOnline()).isEqualTo(1);
        assertThat(response.getCounts().getUnmanaged()).isEqualTo(2);

        RobotOverviewView managed = response.getRobots().stream()
            .filter(RobotOverviewView::isManaged)
            .findFirst()
            .orElseThrow(AssertionError::new);
        assertThat(managed.getName()).isEqualTo("客服机器人");
        assertThat(managed.getRemark()).isEqualTo("售后");
        assertThat(managed.getTokenMasked()).isEqualTo("stor****6789");
        assertThat(managed.isWebsocketOnline()).isTrue();
        assertThat(managed.isLegacyRegistered()).isTrue();
        assertThat(managed.getStatus().getWeChatNickname()).isEqualTo("客服小助手");
    }

    @Test
    void overviewStillReturnsActiveConnectionsWhenMongoIsUnavailable() {
        when(tokenService.findAll()).thenThrow(new DataAccessResourceFailureException("mongo unavailable"));
        RobotStatusView status = RobotStatusView.builder().clientOnline(true).statusReported(true).build();
        when(sessionManager.getAllRobotStatuses()).thenReturn(Collections.singletonList(
            new RobotConnectionSnapshot("active-token-123456", status)
        ));
        when(serviceMultiplexer.getRegisteredBotTokens()).thenReturn(Collections.emptySet());

        RobotStatusOverviewResponse response = overviewService.getOverview();

        assertThat(response.isTokenStorageAvailable()).isFalse();
        assertThat(response.getWarning()).contains("Token 存储暂时不可用");
        assertThat(response.getRobots()).hasSize(1);
        assertThat(response.getRobots().get(0).isManaged()).isFalse();
        assertThat(response.getRobots().get(0).isClientOnline()).isTrue();
    }
}
