package com.wechat.ferry.service;

import com.wechat.ferry.controller.admin.dto.RobotOverviewView;
import com.wechat.ferry.controller.admin.dto.RobotStatusCounts;
import com.wechat.ferry.controller.admin.dto.RobotStatusOverviewResponse;
import com.wechat.ferry.control.connection.RobotControlConnection;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.controller.ws.WebSocketSessionManager;
import com.wechat.ferry.controller.ws.dto.RobotConnectionSnapshot;
import com.wechat.ferry.controller.ws.dto.RobotStatusView;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@Slf4j
public class RobotStatusOverviewService {

    private final RobotTokenService tokenService;
    private final WebSocketSessionManager sessionManager;
    private final WcfServiceMultiplexerV2 serviceMultiplexer;
    private final RobotControlConnectionRegistry controlConnectionRegistry;

    public RobotStatusOverviewService(RobotTokenService tokenService,
                                      WebSocketSessionManager sessionManager,
                                      WcfServiceMultiplexerV2 serviceMultiplexer,
                                      RobotControlConnectionRegistry controlConnectionRegistry) {
        this.tokenService = tokenService;
        this.sessionManager = sessionManager;
        this.serviceMultiplexer = serviceMultiplexer;
        this.controlConnectionRegistry = controlConnectionRegistry;
    }

    public RobotStatusOverviewResponse getOverview() {
        boolean tokenStorageAvailable = true;
        String warning = null;
        List<RobotToken> storedTokens = new ArrayList<>();
        try {
            storedTokens = tokenService.findAll();
        } catch (DataAccessException e) {
            tokenStorageAvailable = false;
            warning = "Token 存储暂时不可用，当前仅展示活动连接和旧链路注册信息";
            log.warn("加载机器人状态页时无法读取 Token 存储: {}", e.getMessage());
        }

        Map<String, RobotConnectionSnapshot> websocketSnapshots = new LinkedHashMap<>();
        for (RobotConnectionSnapshot snapshot : sessionManager.getAllRobotStatuses()) {
            websocketSnapshots.put(snapshot.getToken(), snapshot);
        }
        for (RobotControlConnection connection : controlConnectionRegistry.getReadyConnections()) {
            if (StringUtils.isNotBlank(connection.getToken())) {
                websocketSnapshots.put(connection.getToken(),
                    new RobotConnectionSnapshot(connection.getToken(), toStatusView(connection)));
            }
        }
        Set<String> legacyRegisteredTokens = new HashSet<>(serviceMultiplexer.getRegisteredBotTokens());

        Map<String, RobotOverviewView> overviewByToken = new LinkedHashMap<>();
        for (RobotToken storedToken : storedTokens) {
            RobotConnectionSnapshot snapshot = websocketSnapshots.get(storedToken.getToken());
            RobotStatusView status = snapshot == null
                ? sessionManager.getRobotStatusByToken(storedToken.getToken())
                : snapshot.getStatus();
            boolean legacyRegistered = legacyRegisteredTokens.contains(storedToken.getToken());
            overviewByToken.put(storedToken.getToken(), RobotOverviewView.builder()
                .id(storedToken.getId())
                .managed(true)
                .name(storedToken.getName())
                .remark(storedToken.getRemark())
                .tokenMasked(RobotTokenService.maskToken(storedToken.getToken()))
                .enabled(storedToken.isEnabled())
                .tokenStatus(tokenService.tokenStatus(storedToken))
                .expiresAt(storedToken.getExpiresAt())
                .websocketOnline(snapshot != null && status.isClientOnline())
                .legacyRegistered(legacyRegistered)
                .clientOnline(status.isClientOnline() || legacyRegistered)
                .status(status)
                .build());
        }

        for (RobotConnectionSnapshot snapshot : websocketSnapshots.values()) {
            if (overviewByToken.containsKey(snapshot.getToken())) {
                continue;
            }
            boolean legacyRegistered = legacyRegisteredTokens.contains(snapshot.getToken());
            overviewByToken.put(snapshot.getToken(), unmanagedView(snapshot.getToken(), snapshot.getStatus(), legacyRegistered));
        }

        for (String legacyToken : legacyRegisteredTokens) {
            if (overviewByToken.containsKey(legacyToken)) {
                continue;
            }
            overviewByToken.put(legacyToken,
                unmanagedView(legacyToken, sessionManager.getRobotStatusByToken(legacyToken), true));
        }

        List<RobotOverviewView> robots = new ArrayList<>(overviewByToken.values());
        robots.sort(this::compareOverview);

        RobotStatusCounts counts = RobotStatusCounts.builder()
            .total(robots.size())
            .clientOnline(count(robots, RobotOverviewView::isClientOnline))
            .websocketOnline(count(robots, RobotOverviewView::isWebsocketOnline))
            .wxOnline(count(robots, robot -> robot.getStatus() != null && robot.getStatus().isWxOnline()))
            .managed(count(robots, RobotOverviewView::isManaged))
            .activeTokens(count(robots, robot -> RobotTokenService.TOKEN_STATUS_ACTIVE.equals(robot.getTokenStatus())))
            .disabledTokens(count(robots, robot -> RobotTokenService.TOKEN_STATUS_DISABLED.equals(robot.getTokenStatus())))
            .expiredTokens(count(robots, robot -> RobotTokenService.TOKEN_STATUS_EXPIRED.equals(robot.getTokenStatus())))
            .unmanaged(count(robots, robot -> RobotTokenService.TOKEN_STATUS_UNMANAGED.equals(robot.getTokenStatus())))
            .build();

        return RobotStatusOverviewResponse.builder()
            .generatedAt(Instant.now())
            .tokenStorageAvailable(tokenStorageAvailable)
            .warning(warning)
            .counts(counts)
            .robots(robots)
            .build();
    }

    private RobotOverviewView unmanagedView(String token, RobotStatusView status, boolean legacyRegistered) {
        return RobotOverviewView.builder()
            .managed(false)
            .name("未纳管客户端")
            .remark("")
            .tokenMasked(RobotTokenService.maskToken(token))
            .enabled(true)
            .tokenStatus(RobotTokenService.TOKEN_STATUS_UNMANAGED)
            .websocketOnline(status != null && status.isClientOnline())
            .legacyRegistered(legacyRegistered)
            .clientOnline((status != null && status.isClientOnline()) || legacyRegistered)
            .status(status == null ? sessionManager.getRobotStatusByToken(token) : status)
            .build();
    }

    private RobotStatusView toStatusView(RobotControlConnection connection) {
        com.wechat.ferry.controller.ws.dto.RobotStatus robotStatus = connection.getRobotStatus();
        boolean reported = robotStatus != null && connection.getLastReportAt() > 0;
        return RobotStatusView.builder()
            .clientOnline(connection.isReady())
            .statusReported(reported)
            .wxRunning(reported && robotStatus.isWxStarted())
            .wxOnline(reported && robotStatus.isLoggedIn())
            .loginMode(reported ? defaultString(robotStatus.getLoginMode()) : "")
            .wxStartError(reported ? defaultString(robotStatus.getWxStartError()) : "")
            .weChatUid(reported ? defaultString(robotStatus.getWeChatUid()) : "")
            .weChatNickname(reported ? defaultString(robotStatus.getWeChatNickname()) : "")
            .phone(reported ? defaultString(robotStatus.getPhone()) : "")
            .homePath(reported ? defaultString(robotStatus.getHomePath()) : "")
            .connectedAt(connection.getConnectedAt())
            .lastReportAt(reported ? connection.getLastReportAt() : null)
            .build();
    }

    private String defaultString(String value) {
        return value == null ? "" : value;
    }

    private int compareOverview(RobotOverviewView left, RobotOverviewView right) {
        int compared = Boolean.compare(right.isClientOnline(), left.isClientOnline());
        if (compared != 0) {
            return compared;
        }
        compared = Boolean.compare(isWxOnline(right), isWxOnline(left));
        if (compared != 0) {
            return compared;
        }
        compared = Boolean.compare(right.isManaged(), left.isManaged());
        if (compared != 0) {
            return compared;
        }
        compared = compareNullable(lastReportAt(left), lastReportAt(right), true);
        if (compared != 0) {
            return compared;
        }
        return String.valueOf(left.getTokenMasked()).compareTo(String.valueOf(right.getTokenMasked()));
    }

    private int compareNullable(Long left, Long right, boolean descending) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return descending ? 1 : -1;
        }
        if (right == null) {
            return descending ? -1 : 1;
        }
        return descending ? Long.compare(right, left) : Long.compare(left, right);
    }

    private boolean isWxOnline(RobotOverviewView robot) {
        return robot.getStatus() != null && robot.getStatus().isWxOnline();
    }

    private Long lastReportAt(RobotOverviewView robot) {
        return robot.getStatus() == null ? null : robot.getStatus().getLastReportAt();
    }

    private int count(List<RobotOverviewView> robots, java.util.function.Predicate<RobotOverviewView> predicate) {
        return (int) robots.stream().filter(predicate).count();
    }
}
