package com.wechat.ferry.controller.admin.dto;

import lombok.Data;

import java.time.Instant;

@Data
public class RobotTokenCreateRequest {

    /**
     * 可选。留空时由服务端生成随机 Token。
     */
    private String token;

    private String name;

    private String remark;

    /**
     * 可选。绑定到该 Token 的预期微信 wxid。
     */
    private String expectedAccountWxid;

    /**
     * 可选。为空表示永久有效。
     */
    private Instant expiresAt;
}
