package com.wechat.ferry.controller.admin.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RobotStatusOverviewResponse {

    private Instant generatedAt;
    private boolean tokenStorageAvailable;
    private String warning;
    private RobotStatusCounts counts;
    private List<RobotOverviewView> robots;
}
