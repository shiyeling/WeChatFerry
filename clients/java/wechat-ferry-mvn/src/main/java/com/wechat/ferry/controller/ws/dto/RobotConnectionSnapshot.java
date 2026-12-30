package com.wechat.ferry.controller.ws.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 服务端内部使用的活动 WebSocket 连接快照，不直接返回给机器人客户端。
 */
@Data
@AllArgsConstructor
public class RobotConnectionSnapshot {

    private String token;
    private RobotStatusView status;
}
