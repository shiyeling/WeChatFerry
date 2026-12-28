package com.wechat.ferry.controller.ws.msg;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * 查询当前连接所绑定机器人状态。
 *
 * 请求示例：{"type":"STATUS_QUERY","requestId":"query-1"}。
 * token 默认取 WebSocket 握手时绑定的 token；也可以显式传入 token，但必须与当前连接一致。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@NoArgsConstructor
public class RobotStatusQuery extends WzWebSocketMessage {

    private String requestId;
    private String token;

    public RobotStatusQuery(String requestId, String token, String src, String tgt) {
        super(MessageType.STATUS_QUERY, src, tgt);
        this.requestId = requestId;
        this.token = token;
    }
}
