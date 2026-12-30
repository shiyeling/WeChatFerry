package com.wechat.ferry.control.command;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v1 控制命令的持久化状态。幂等作用域由 clientId + idempotencyKey 唯一确定。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "robot_control_commands")
public class RobotControlCommand {

    @Id
    private String commandId;

    private String clientId;
    private String idempotencyKey;
    private String commandMessageId;
    private String commandType;
    private String parameterHash;

    @Builder.Default
    private Map<String, Object> commandPayload = new LinkedHashMap<>();

    private String status;
    private Instant commandTimestamp;
    private Instant startDeadlineAt;
    private Instant resultDeadlineAt;
    private Instant lastAttemptAt;
    private Instant ackedAt;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant finishedAt;
    private int sendAttempts;

    private String resultStatus;
    private String resultCode;
    private String resultMessage;
    private Instant resultStartedAt;
    private Instant resultFinishedAt;
    private Instant resultReceivedAt;

    @Builder.Default
    private Map<String, Object> resultData = new LinkedHashMap<>();

    private boolean terminal;
}
