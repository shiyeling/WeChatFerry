package com.wechat.ferry.controller.admin.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RobotStatusCounts {

    private int total;
    private int clientOnline;
    private int websocketOnline;
    private int wxOnline;
    private int managed;
    private int activeTokens;
    private int disabledTokens;
    private int expiredTokens;
    private int unmanaged;
}
