package com.wechat.ferry.service;

import com.wechat.ferry.controller.admin.dto.RobotTokenCreateRequest;
import com.wechat.ferry.controller.admin.dto.RobotTokenCreateResponse;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.exception.BizException;
import com.wechat.ferry.repository.RobotTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexOperations;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RobotTokenServiceTest {

    @Mock
    private RobotTokenRepository repository;

    @Mock
    private MongoTemplate mongoTemplate;

    @Mock
    private IndexOperations indexOperations;

    private RobotTokenService service;

    @BeforeEach
    void setUp() {
        service = new RobotTokenService(repository, mongoTemplate);
    }

    @Test
    void createGeneratesSecureTokenAndReturnsItOnlyInCreateResponse() {
        when(mongoTemplate.indexOps(RobotToken.class)).thenReturn(indexOperations);
        when(repository.existsByToken(any())).thenReturn(false);
        when(repository.save(any(RobotToken.class))).thenAnswer(invocation -> {
            RobotToken entity = invocation.getArgument(0);
            entity.setId("token-id-1");
            return entity;
        });

        RobotTokenCreateRequest request = new RobotTokenCreateRequest();
        request.setName("客服机器人一号");
        request.setRemark("负责售后消息");
        request.setExpectedAccountWxid(" wxid_bound_robot ");
        request.setExpiresAt(Instant.now().plusSeconds(3600));

        RobotTokenCreateResponse response = service.create(request);

        assertThat(response.getRawToken()).startsWith("wf_").hasSizeGreaterThan(32);
        assertThat(response.getToken().getId()).isEqualTo("token-id-1");
        assertThat(response.getToken().getName()).isEqualTo("客服机器人一号");
        assertThat(response.getToken().getExpectedAccountWxid()).isEqualTo("wxid_bound_robot");
        assertThat(response.getToken().getTokenMasked()).isNotEqualTo(response.getRawToken());
        assertThat(response.getToken().getTokenMasked()).contains("****");
        assertThat(response.getToken().getStatus()).isEqualTo(RobotTokenService.TOKEN_STATUS_ACTIVE);
        verify(indexOperations).ensureIndex(any(Index.class));
    }

    @Test
    void createRejectsDuplicateManualToken() {
        when(mongoTemplate.indexOps(RobotToken.class)).thenReturn(indexOperations);
        when(repository.existsByToken("existing-token")).thenReturn(true);
        RobotTokenCreateRequest request = new RobotTokenCreateRequest();
        request.setName("重复 Token");
        request.setToken("existing-token");

        assertThatThrownBy(() -> service.create(request))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("Token 已存在");
        verify(repository, never()).save(any(RobotToken.class));
    }

    @Test
    void disableMarksTokenDisabledAndRecordsTimestamp() {
        RobotToken entity = RobotToken.builder()
            .id("token-id-2")
            .token("token-value-123456")
            .name("测试机器人")
            .enabled(true)
            .createdAt(Instant.now().minusSeconds(60))
            .build();
        when(repository.findById("token-id-2")).thenReturn(Optional.of(entity));
        when(repository.save(entity)).thenReturn(entity);

        RobotToken disabled = service.disable("token-id-2");

        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.getDisabledAt()).isNotNull();
        assertThat(disabled.getUpdatedAt()).isNotNull();
        assertThat(service.tokenStatus(disabled)).isEqualTo(RobotTokenService.TOKEN_STATUS_DISABLED);
    }

    @Test
    void connectionValidationAllowsUnknownButRejectsDisabledAndExpiredManagedTokens() {
        RobotToken disabled = RobotToken.builder().token("disabled-token").enabled(false).build();
        RobotToken expired = RobotToken.builder()
            .token("expired-token")
            .enabled(true)
            .expiresAt(Instant.now().minusSeconds(1))
            .build();
        when(repository.findByToken("unknown-token")).thenReturn(Optional.empty());
        when(repository.findByToken("disabled-token")).thenReturn(Optional.of(disabled));
        when(repository.findByToken("expired-token")).thenReturn(Optional.of(expired));

        assertThat(service.isTokenAcceptable("unknown-token")).isTrue();
        assertThat(service.isTokenAcceptable("disabled-token")).isFalse();
        assertThat(service.isTokenAcceptable("expired-token")).isFalse();
    }

    @Test
    void maskTokenNeverReturnsTheCompleteValue() {
        String masked = RobotTokenService.maskToken("wf_1234567890abcdefghijklmnopqrstuvwxyz");

        assertThat(masked).isEqualTo("wf_1****wxyz");
        assertThat(masked).doesNotContain("1234567890");
        assertThat(RobotTokenService.maskToken("ddasd")).isEqualTo("d****d");
    }
}
