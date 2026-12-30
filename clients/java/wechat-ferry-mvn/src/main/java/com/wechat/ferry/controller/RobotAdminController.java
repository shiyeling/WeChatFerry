package com.wechat.ferry.controller;

import com.wechat.ferry.controller.admin.dto.RobotStatusOverviewResponse;
import com.wechat.ferry.controller.admin.dto.RobotTokenCreateRequest;
import com.wechat.ferry.controller.admin.dto.RobotTokenCreateResponse;
import com.wechat.ferry.controller.admin.dto.RobotTokenView;
import com.wechat.ferry.controller.ws.WebSocketSessionManager;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.entity.TResponse;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.enums.ResponseCodeEnum;
import com.wechat.ferry.service.RobotStatusOverviewService;
import com.wechat.ferry.service.RobotTokenService;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.CloseStatus;

import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/admin")
@Api(tags = "机器人状态与 Token 管理")
public class RobotAdminController {

    private static final CloseStatus TOKEN_DISABLED = new CloseStatus(4403, "TOKEN_DISABLED");

    private final RobotStatusOverviewService overviewService;
    private final RobotTokenService tokenService;
    private final WebSocketSessionManager sessionManager;
    private final WcfServiceMultiplexerV2 serviceMultiplexer;
    private final RobotControlConnectionRegistry controlConnectionRegistry;

    public RobotAdminController(RobotStatusOverviewService overviewService,
                                RobotTokenService tokenService,
                                WebSocketSessionManager sessionManager,
                                WcfServiceMultiplexerV2 serviceMultiplexer,
                                RobotControlConnectionRegistry controlConnectionRegistry) {
        this.overviewService = overviewService;
        this.tokenService = tokenService;
        this.sessionManager = sessionManager;
        this.serviceMultiplexer = serviceMultiplexer;
        this.controlConnectionRegistry = controlConnectionRegistry;
    }

    @ApiOperation("查询全部微信助手客户端状态")
    @GetMapping("/robots/status")
    public TResponse<RobotStatusOverviewResponse> robotStatus() {
        return TResponse.ok(ResponseCodeEnum.SUCCESS, overviewService.getOverview());
    }

    @ApiOperation("查询全部 Token")
    @GetMapping("/tokens")
    public TResponse<List<RobotTokenView>> listTokens() {
        List<RobotTokenView> tokens = tokenService.findAll().stream()
            .map(tokenService::toView)
            .collect(Collectors.toList());
        return TResponse.ok(ResponseCodeEnum.SUCCESS, tokens);
    }

    @ApiOperation("新增 Token")
    @PostMapping("/tokens")
    public TResponse<RobotTokenCreateResponse> createToken(@RequestBody RobotTokenCreateRequest request) {
        RobotTokenCreateResponse response = tokenService.create(request);
        log.info("Created robot token id={}, name={}, masked={}",
            response.getToken().getId(), response.getToken().getName(), response.getToken().getTokenMasked());
        return TResponse.ok(ResponseCodeEnum.SUCCESS, response);
    }

    @ApiOperation("禁用 Token")
    @PostMapping("/tokens/{id}/disable")
    public TResponse<RobotTokenView> disableToken(@PathVariable String id) {
        RobotToken disabled = tokenService.disable(id);

        boolean websocketDisconnected = sessionManager.disconnectToken(disabled.getToken(), TOKEN_DISABLED);
        int controlConnectionsDisconnected = controlConnectionRegistry.disconnectToken(disabled.getToken(), TOKEN_DISABLED);
        boolean legacyDeregistered = serviceMultiplexer.isBotOnline(disabled.getToken());
        if (legacyDeregistered) {
            serviceMultiplexer.deregisterBotLocation(disabled.getToken());
        }

        log.info("Disabled robot token id={}, name={}, masked={}, websocketDisconnected={}, "
                + "controlConnectionsDisconnected={}, legacyDeregistered={}",
            disabled.getId(), disabled.getName(), RobotTokenService.maskToken(disabled.getToken()),
            websocketDisconnected, controlConnectionsDisconnected, legacyDeregistered);
        return TResponse.ok(ResponseCodeEnum.SUCCESS, tokenService.toView(disabled));
    }
}
