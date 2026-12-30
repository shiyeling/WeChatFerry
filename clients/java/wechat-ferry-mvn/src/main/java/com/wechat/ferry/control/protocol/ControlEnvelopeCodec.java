package com.wechat.ferry.control.protocol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
public class ControlEnvelopeCodec {

    private final ObjectMapper objectMapper;

    public ControlEnvelopeCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper.copy()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public ControlEnvelope parse(String rawMessage) {
        ControlEnvelope envelope;
        try {
            envelope = objectMapper.readValue(rawMessage, ControlEnvelope.class);
        } catch (JsonProcessingException e) {
            throw new ControlProtocolException(
                "INVALID_JSON",
                "消息不是合法的 JSON",
                false,
                ControlCloseCodes.INVALID_FRAME_PAYLOAD
            );
        }

        validateEnvelope(envelope);
        return envelope;
    }

    public ControlEnvelope create(String type, Map<String, Object> payload, String correlationId) {
        return ControlEnvelope.builder()
            .protocolVersion(ControlEnvelope.PROTOCOL_VERSION)
            .type(type)
            .messageId(UUID.randomUUID().toString())
            .correlationId(correlationId)
            .timestamp(now())
            .payload(payload == null ? new LinkedHashMap<>() : new LinkedHashMap<>(payload))
            .build();
    }

    public String serialize(ControlEnvelope envelope) {
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize control envelope", e);
        }
    }

    public Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private void validateEnvelope(ControlEnvelope envelope) {
        if (envelope == null) {
            throw invalidEnvelope("消息信封不能为空");
        }
        if (envelope.getProtocolVersion() != ControlEnvelope.PROTOCOL_VERSION) {
            throw new ControlProtocolException(
                "PROTOCOL_VERSION_UNSUPPORTED",
                "不支持的协议版本: " + envelope.getProtocolVersion(),
                false,
                ControlCloseCodes.PROTOCOL_ERROR
            );
        }
        if (StringUtils.isBlank(envelope.getType())) {
            throw invalidEnvelope("消息类型不能为空");
        }
        if (!isUuid(envelope.getMessageId())) {
            throw invalidEnvelope("messageId 必须是 UUID");
        }
        if (envelope.getTimestamp() == null) {
            throw invalidEnvelope("timestamp 不能为空");
        }
        if (envelope.getPayload() == null) {
            throw invalidEnvelope("payload 必须是对象");
        }
    }

    private ControlProtocolException invalidEnvelope(String message) {
        return new ControlProtocolException(
            "INVALID_MESSAGE",
            message,
            false,
            ControlCloseCodes.PROTOCOL_ERROR
        );
    }

    public static boolean isUuid(String value) {
        if (StringUtils.isBlank(value)) {
            return false;
        }
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
