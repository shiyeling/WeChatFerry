package com.wechat.ferry.controller;

import com.wechat.ferry.control.command.RobotControlCommandService;
import com.wechat.ferry.control.command.RobotControlCommandView;
import com.wechat.ferry.controller.admin.dto.RobotCommandCreateRequest;
import com.wechat.ferry.entity.TResponse;
import com.wechat.ferry.enums.ResponseCodeEnum;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Api(tags = "机器人 v1 控制命令")
@RestController
@RequestMapping("/api/admin")
public class RobotControlCommandController {

    private final RobotControlCommandService commandService;

    public RobotControlCommandController(RobotControlCommandService commandService) {
        this.commandService = commandService;
    }

    @ApiOperation("通过 v1 WebSocket 向机器人下发类型化命令")
    @PostMapping("/robots/{clientId}/commands")
    public TResponse<RobotControlCommandView> createCommand(@PathVariable String clientId,
                                                            @RequestBody RobotCommandCreateRequest request) {
        RobotControlCommandView result = commandService.createAndSend(
            clientId,
            request == null ? null : request.getCommandType(),
            request == null ? null : request.getPayload(),
            request == null ? null : request.getIdempotencyKey()
        );
        return TResponse.ok(ResponseCodeEnum.SUCCESS, result);
    }

    @ApiOperation("查询 v1 控制命令状态")
    @GetMapping("/commands/{commandId}")
    public TResponse<RobotControlCommandView> getCommand(@PathVariable String commandId) {
        return TResponse.ok(ResponseCodeEnum.SUCCESS, commandService.getCommand(commandId));
    }

    @ApiOperation("取消未完成的 v1 控制命令")
    @PostMapping("/robots/{clientId}/commands/{commandId}/cancel")
    public TResponse<RobotControlCommandView> cancelCommand(@PathVariable String clientId,
                                                            @PathVariable String commandId,
                                                            @RequestParam(required = false) String reason) {
        return TResponse.ok(ResponseCodeEnum.SUCCESS,
            commandService.cancelCommand(clientId, commandId, reason));
    }
}
