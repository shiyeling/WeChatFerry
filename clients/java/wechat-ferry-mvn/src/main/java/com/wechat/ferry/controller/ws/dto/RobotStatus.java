package com.wechat.ferry.controller.ws.dto;

import lombok.Data;

@Data
public class RobotStatus {
    boolean wxStarted;
    String wxStartError;
    boolean loggedIn;

    /**
     * 登录页面模式，由支持 wechat.login.status 能力的 v1 客户端上报。
     */
    String loginMode;
    String weChatUid;
    String weChatNickname;

    /**
     * 手机号
     */
    String phone;

    /**
     * 文件/图片等父路径
     */
    String homePath;
}
