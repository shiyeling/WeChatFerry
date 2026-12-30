package com.wechat.ferry.service;

import com.wechat.ferry.controller.ws.WebSocketSessionManager;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LegacyProtocolRegistrationCleanupServiceTest {

    @Test
    void removesLegacyWebSocketAndNngRegistrationForToken() {
        WebSocketSessionManager sessionManager = mock(WebSocketSessionManager.class);
        WcfServiceMultiplexerV2 multiplexer = mock(WcfServiceMultiplexerV2.class);
        when(sessionManager.disconnectToken(
            "token-1", WebSocketSessionManager.V1_CONNECTION_REGISTERED
        )).thenReturn(true);
        when(multiplexer.isBotOnline("token-1")).thenReturn(true);
        LegacyProtocolRegistrationCleanupService service =
            new LegacyProtocolRegistrationCleanupService(sessionManager, multiplexer);

        LegacyProtocolRegistrationCleanupService.CleanupResult result = service.cleanup("token-1");

        assertThat(result.isWebsocketRemoved()).isTrue();
        assertThat(result.isNngRemoved()).isTrue();
        verify(sessionManager).disconnectToken(
            "token-1", WebSocketSessionManager.V1_CONNECTION_REGISTERED
        );
        verify(multiplexer).deregisterBotLocation("token-1");
    }
}
