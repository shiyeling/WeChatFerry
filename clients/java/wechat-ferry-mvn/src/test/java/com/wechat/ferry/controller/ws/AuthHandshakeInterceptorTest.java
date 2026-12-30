package com.wechat.ferry.controller.ws;

import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.service.RobotTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketHandler;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthHandshakeInterceptorTest {

    @Test
    void rejectsLegacyHandshakeWhenV1ConnectionOwnsToken() {
        RobotTokenService tokenService = mock(RobotTokenService.class);
        RobotControlConnectionRegistry controlRegistry = mock(RobotControlConnectionRegistry.class);
        when(tokenService.isTokenAcceptable("token-1")).thenReturn(true);
        when(controlRegistry.getActiveReadyConnectionByToken("token-1"))
            .thenReturn(mock(RobotControlConnection.class));
        AuthHandshakeInterceptor interceptor = new AuthHandshakeInterceptor(tokenService, controlRegistry);
        MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        servletRequest.setParameter("token", "token-1");
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();

        boolean accepted = interceptor.beforeHandshake(
            new ServletServerHttpRequest(servletRequest),
            new ServletServerHttpResponse(servletResponse),
            mock(WebSocketHandler.class),
            new HashMap<>()
        );

        assertThat(accepted).isFalse();
        assertThat(servletResponse.getStatus()).isEqualTo(409);
    }
}
