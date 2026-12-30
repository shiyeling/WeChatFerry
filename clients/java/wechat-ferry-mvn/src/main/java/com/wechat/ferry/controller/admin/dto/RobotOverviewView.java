package com.wechat.ferry.controller.admin.dto;

import com.wechat.ferry.controller.ws.dto.RobotStatusView;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RobotOverviewView {

    /**
     * MongoDB Token 记录 ID；未纳管的活动连接为空。
     */
    private String id;

    private boolean managed;
    private String name;
    private String remark;
    private String tokenMasked;
    private boolean enabled;
    private String tokenStatus;
    private Instant expiresAt;

    private boolean websocketOnline;
    private boolean legacyRegistered;
    private boolean clientOnline;

    private RobotStatusView status;
}
