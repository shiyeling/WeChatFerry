package com.wechat.ferry.controller.admin.dto;

import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

@Data
public class RobotCommandCreateRequest {

    private String commandType;
    private String idempotencyKey;
    private Map<String, Object> payload = new LinkedHashMap<>();
}
