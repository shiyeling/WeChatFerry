package com.wechat.ferry.controller.ws.msg;

import com.wechat.ferry.controller.ws.dto.RobotStatusView;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * 当前连接所绑定机器人的状态查询结果。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@NoArgsConstructor
public class RobotStatusResult extends WzWebSocketMessage {

    private String requestId;
    private RobotStatusView data;

    public RobotStatusResult(String requestId, RobotStatusView data, String src, String tgt) {
        super(MessageType.STATUS_RESULT, src, tgt);
        this.requestId = requestId;
        this.data = data;
    }
}
