package com.wechat.ferry.control.handshake;

import com.wechat.ferry.control.protocol.ControlProtocolConstants;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

/**
 * 让 v1 控制端点在 101 响应中回显约定子协议。
 */
@Component
public class RobotControlHandshakeHandler extends DefaultHandshakeHandler {

    public RobotControlHandshakeHandler() {
        setSupportedProtocols(ControlProtocolConstants.SUBPROTOCOL);
    }
}
