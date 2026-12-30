package com.wechat.ferry.service;

import com.wechat.ferry.controller.admin.dto.RobotTokenCreateRequest;
import com.wechat.ferry.controller.admin.dto.RobotTokenCreateResponse;
import com.wechat.ferry.controller.admin.dto.RobotTokenView;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.enums.ResponseCodeEnum;
import com.wechat.ferry.exception.BizException;
import com.wechat.ferry.repository.RobotTokenRepository;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

@Service
@Slf4j
public class RobotTokenService {

    public static final String TOKEN_STATUS_ACTIVE = "ACTIVE";
    public static final String TOKEN_STATUS_DISABLED = "DISABLED";
    public static final String TOKEN_STATUS_EXPIRED = "EXPIRED";
    public static final String TOKEN_STATUS_UNMANAGED = "UNMANAGED";

    private static final int MAX_TOKEN_LENGTH = 256;
    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_REMARK_LENGTH = 500;
    private static final int MAX_WXID_LENGTH = 128;

    private final RobotTokenRepository repository;
    private final MongoTemplate mongoTemplate;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Object indexLock = new Object();
    private volatile boolean uniqueIndexReady;

    public RobotTokenService(RobotTokenRepository repository, MongoTemplate mongoTemplate) {
        this.repository = repository;
        this.mongoTemplate = mongoTemplate;
    }

    public List<RobotToken> findAll() {
        return repository.findAll(Sort.by(Sort.Direction.DESC, "createdAt"));
    }

    public Optional<RobotToken> findByToken(String token) {
        if (StringUtils.isBlank(token)) {
            return Optional.empty();
        }
        return repository.findByToken(token.trim());
    }

    public RobotTokenCreateResponse create(RobotTokenCreateRequest request) {
        if (request == null) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR, "请求内容不能为空");
        }

        String name = normalizeName(request.getName());
        String remark = normalizeRemark(request.getRemark());
        String expectedAccountWxid = normalizeExpectedAccountWxid(request.getExpectedAccountWxid());
        String token = normalizeOrGenerateToken(request.getToken());
        Instant now = Instant.now();
        if (request.getExpiresAt() != null && !request.getExpiresAt().isAfter(now)) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR, "到期时间必须晚于当前时间");
        }

        ensureUniqueIndex();
        if (repository.existsByToken(token)) {
            throw duplicateTokenException();
        }

        RobotToken entity = RobotToken.builder()
            .token(token)
            .name(name)
            .remark(remark)
            .expectedAccountWxid(expectedAccountWxid)
            .enabled(true)
            .expiresAt(request.getExpiresAt())
            .createdAt(now)
            .updatedAt(now)
            .build();

        try {
            entity = repository.save(entity);
        } catch (DuplicateKeyException e) {
            throw duplicateTokenException();
        }

        return new RobotTokenCreateResponse(toView(entity), token);
    }

    public RobotToken disable(String id) {
        if (StringUtils.isBlank(id)) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR, "Token ID 不能为空");
        }

        RobotToken entity = repository.findById(id.trim())
            .orElseThrow(() -> new BizException(ResponseCodeEnum.NOT_FOUND, "Token 不存在"));
        if (!entity.isEnabled()) {
            return entity;
        }

        Instant now = Instant.now();
        entity.setEnabled(false);
        entity.setDisabledAt(now);
        entity.setUpdatedAt(now);
        return repository.save(entity);
    }

    public List<RobotToken> findExpiredEnabledTokens() {
        return repository.findByEnabledTrueAndExpiresAtLessThanEqual(Instant.now());
    }

    /**
     * 未知 Token 保持旧版本兼容；一旦 Token 已纳管，则禁用或过期后拒绝新建连接。
     * MongoDB 暂时不可用时同样保持兼容模式，避免已有客户端整体无法连接。
     */
    public boolean isTokenAcceptable(String token) {
        if (StringUtils.isBlank(token)) {
            return false;
        }
        try {
            return findByToken(token)
                .map(entity -> isUsable(entity, Instant.now()))
                .orElse(true);
        } catch (DataAccessException e) {
            log.warn("Token 存储暂时不可用，按兼容模式处理连接: {}", e.getMessage());
            return true;
        }
    }

    public boolean isUsable(RobotToken token) {
        return isUsable(token, Instant.now());
    }

    public String tokenStatus(RobotToken token) {
        return tokenStatus(token, Instant.now());
    }

    public RobotTokenView toView(RobotToken entity) {
        Instant now = Instant.now();
        return RobotTokenView.builder()
            .id(entity.getId())
            .name(entity.getName())
            .remark(entity.getRemark())
            .expectedAccountWxid(entity.getExpectedAccountWxid())
            .tokenMasked(maskToken(entity.getToken()))
            .enabled(entity.isEnabled())
            .status(tokenStatus(entity, now))
            .expiresAt(entity.getExpiresAt())
            .createdAt(entity.getCreatedAt())
            .updatedAt(entity.getUpdatedAt())
            .disabledAt(entity.getDisabledAt())
            .build();
    }

    public static String maskToken(String token) {
        if (StringUtils.isBlank(token)) {
            return "****";
        }
        String value = token.trim();
        int length = value.length();
        if (length <= 2) {
            return "****";
        }
        if (length <= 6) {
            return value.charAt(0) + "****" + value.charAt(length - 1);
        }
        return value.substring(0, 4) + "****" + value.substring(length - 4);
    }

    private boolean isUsable(RobotToken token, Instant now) {
        return token.isEnabled() && (token.getExpiresAt() == null || token.getExpiresAt().isAfter(now));
    }

    private String tokenStatus(RobotToken token, Instant now) {
        if (!token.isEnabled()) {
            return TOKEN_STATUS_DISABLED;
        }
        if (token.getExpiresAt() != null && !token.getExpiresAt().isAfter(now)) {
            return TOKEN_STATUS_EXPIRED;
        }
        return TOKEN_STATUS_ACTIVE;
    }

    private String normalizeName(String value) {
        String normalized = StringUtils.trimToEmpty(value);
        if (normalized.isEmpty()) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR, "Token 名称不能为空");
        }
        if (normalized.length() > MAX_NAME_LENGTH) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR, "Token 名称不能超过 " + MAX_NAME_LENGTH + " 个字符");
        }
        return normalized;
    }

    private String normalizeRemark(String value) {
        String normalized = StringUtils.trimToEmpty(value);
        if (normalized.length() > MAX_REMARK_LENGTH) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR, "备注不能超过 " + MAX_REMARK_LENGTH + " 个字符");
        }
        return normalized;
    }

    private String normalizeExpectedAccountWxid(String value) {
        String normalized = StringUtils.trimToNull(value);
        if (normalized != null && normalized.length() > MAX_WXID_LENGTH) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR,
                "预期微信 wxid 不能超过 " + MAX_WXID_LENGTH + " 个字符");
        }
        return normalized;
    }

    private String normalizeOrGenerateToken(String value) {
        if (StringUtils.isBlank(value)) {
            byte[] bytes = new byte[32];
            secureRandom.nextBytes(bytes);
            return "wf_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }

        String token = value.trim();
        if (token.length() > MAX_TOKEN_LENGTH) {
            throw new BizException(ResponseCodeEnum.PARAM_ERROR, "Token 不能超过 " + MAX_TOKEN_LENGTH + " 个字符");
        }
        for (int i = 0; i < token.length(); i++) {
            char current = token.charAt(i);
            if (Character.isWhitespace(current) || Character.isISOControl(current)) {
                throw new BizException(ResponseCodeEnum.PARAM_ERROR, "Token 不能包含空白或控制字符");
            }
        }
        return token;
    }

    private BizException duplicateTokenException() {
        return new BizException(ResponseCodeEnum.PARAM_ERROR, "Token 已存在");
    }

    private void ensureUniqueIndex() {
        if (uniqueIndexReady) {
            return;
        }
        synchronized (indexLock) {
            if (uniqueIndexReady) {
                return;
            }
            Index index = new Index()
                .on("token", Sort.Direction.ASC)
                .unique()
                .named("uk_robot_tokens_token");
            mongoTemplate.indexOps(RobotToken.class).ensureIndex(index);
            uniqueIndexReady = true;
        }
    }
}
