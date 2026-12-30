package com.wechat.ferry.control.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v1 控制协议统一消息信封。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ControlEnvelope {

    public static final int PROTOCOL_VERSION = 1;

    private int protocolVersion;
    private String type;
    private String messageId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String correlationId;

    private Instant timestamp;

    @Builder.Default
    private Map<String, Object> payload = new LinkedHashMap<>();
}
