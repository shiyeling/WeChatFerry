package com.wechat.ferry.control.handshake;

import com.wechat.ferry.control.protocol.ControlProtocolConstants;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ControlProtocolHandshakeInterceptorTest {

    private final ControlProtocolHandshakeInterceptor interceptor = new ControlProtocolHandshakeInterceptor();

    @Test
    void acceptsHandshakeRequestingControlV1Subprotocol() {
        HttpHeaders headers = new HttpHeaders();
        headers.add("Sec-WebSocket-Protocol", ControlProtocolConstants.SUBPROTOCOL);
        ServerHttpRequest request = mock(ServerHttpRequest.class);
        when(request.getHeaders()).thenReturn(headers);

        boolean accepted = interceptor.beforeHandshake(
            request, mock(ServerHttpResponse.class), mock(WebSocketHandler.class), new HashMap<>()
        );

        assertThat(accepted).isTrue();
    }

    @Test
    void rejectsHandshakeWithoutRequiredSubprotocol() {
        ServerHttpRequest request = mock(ServerHttpRequest.class);
        ServerHttpResponse response = mock(ServerHttpResponse.class);
        when(request.getHeaders()).thenReturn(new HttpHeaders());

        boolean accepted = interceptor.beforeHandshake(
            request, response, mock(WebSocketHandler.class), new HashMap<>()
        );

        assertThat(accepted).isFalse();
        verify(response).setStatusCode(HttpStatus.BAD_REQUEST);
    }
}
