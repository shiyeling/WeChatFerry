package com.wechat.ferry.control.command;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RobotControlCommandView {

    private String commandId;
    private String clientId;
    private String idempotencyKey;
    private String commandType;
    private String status;
    private int sendAttempts;
    private Instant createdAt;
    private Instant startDeadlineAt;
    private Instant resultDeadlineAt;
    private Instant finishedAt;
    private String resultStatus;
    private String resultCode;
    private String resultMessage;
    private Map<String, Object> resultData;
    private boolean terminal;
    private boolean duplicate;

    public static RobotControlCommandView from(RobotControlCommand command, boolean duplicate) {
        return RobotControlCommandView.builder()
            .commandId(command.getCommandId())
            .clientId(command.getClientId())
            .idempotencyKey(command.getIdempotencyKey())
            .commandType(command.getCommandType())
            .status(command.getStatus())
            .sendAttempts(command.getSendAttempts())
            .createdAt(command.getCreatedAt())
            .startDeadlineAt(command.getStartDeadlineAt())
            .resultDeadlineAt(command.getResultDeadlineAt())
            .finishedAt(command.getFinishedAt())
            .resultStatus(command.getResultStatus())
            .resultCode(command.getResultCode())
            .resultMessage(command.getResultMessage())
            .resultData(command.getResultData() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(command.getResultData()))
            .terminal(command.isTerminal())
            .duplicate(duplicate)
            .build();
    }
}
