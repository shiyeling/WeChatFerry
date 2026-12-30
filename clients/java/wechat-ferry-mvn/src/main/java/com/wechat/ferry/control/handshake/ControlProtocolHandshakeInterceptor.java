package com.wechat.ferry.control.handshake;

import com.wechat.ferry.control.protocol.ControlProtocolConstants;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Arrays;
import java.util.Map;

/**
 * v1 控制端点握手阶段必须请求 wxrobot.control.v1 子协议。
 */
@Component
@Slf4j
public class ControlProtocolHandshakeInterceptor implements HandshakeInterceptor {

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String requestedProtocols = request.getHeaders().getFirst("Sec-WebSocket-Protocol");
        boolean supported = StringUtils.isNotBlank(requestedProtocols)
            && Arrays.stream(requestedProtocols.split(","))
            .map(String::trim)
            .anyMatch(ControlProtocolConstants.SUBPROTOCOL::equals);
        if (!supported) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            log.warn("Rejected v1 WebSocket handshake without required subprotocol");
            return false;
        }
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // 无需额外处理
    }
}
