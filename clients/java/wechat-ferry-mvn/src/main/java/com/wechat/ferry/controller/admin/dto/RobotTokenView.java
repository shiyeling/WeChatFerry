package com.wechat.ferry.controller.admin.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RobotTokenView {

    private String id;
    private String name;
    private String remark;
    private String expectedAccountWxid;
    private String tokenMasked;
    private boolean enabled;
    private String status;
    private Instant expiresAt;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant disabledAt;
}
