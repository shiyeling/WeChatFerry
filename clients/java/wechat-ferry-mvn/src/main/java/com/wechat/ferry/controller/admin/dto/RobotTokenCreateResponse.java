package com.wechat.ferry.controller.admin.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class RobotTokenCreateResponse {

    private RobotTokenView token;

    /**
     * 仅在创建成功响应中返回，便于管理员复制到客户端配置中。
     */
    private String rawToken;
}
