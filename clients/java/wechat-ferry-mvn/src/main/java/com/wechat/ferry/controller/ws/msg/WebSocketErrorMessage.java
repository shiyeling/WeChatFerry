package com.wechat.ferry.controller.ws.msg;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * WebSocket 协议层错误响应。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@NoArgsConstructor
public class WebSocketErrorMessage extends WzWebSocketMessage {

    private String requestId;
    private String code;
    private String message;

    public WebSocketErrorMessage(String requestId, String code, String message, String src, String tgt) {
        super(MessageType.ERROR, src, tgt);
        this.requestId = requestId;
        this.code = code;
        this.message = message;
    }
}
