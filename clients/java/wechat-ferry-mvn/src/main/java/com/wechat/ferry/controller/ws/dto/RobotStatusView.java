package com.wechat.ferry.controller.ws.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 主控服务器视角下的机器人状态快照。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RobotStatusView {

    /**
     * WebSocket 会话当前是否在线，以主控服务器维护的会话为准。
     */
    private boolean clientOnline;

    /**
     * 客户端是否已经上报过运行状态。
     */
    private boolean statusReported;

    /**
     * 客户端管理的微信进程是否运行。
     */
    private boolean wxRunning;

    /**
     * 客户端管理的微信是否已登录在线。
     */
    private boolean wxOnline;

    /**
     * 登录页面模式；旧客户端未提供时为空。
     */
    private String loginMode;

    private String wxStartError;
    private String weChatUid;
    private String weChatNickname;
    private String phone;
    private String homePath;

    /**
     * 当前 WebSocket 会话建立时间，Unix 毫秒时间戳。
     */
    private Long connectedAt;

    /**
     * 最近一次状态上报时间，Unix 毫秒时间戳；未上报时为空。
     */
    private Long lastReportAt;
}
