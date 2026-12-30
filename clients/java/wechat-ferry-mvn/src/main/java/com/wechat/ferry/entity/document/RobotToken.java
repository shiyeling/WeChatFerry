package com.wechat.ferry.entity.document;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * 微信助手客户端访问主控服务所使用的 Token。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "robot_tokens")
public class RobotToken {

    @Id
    private String id;

    /**
     * 客户端携带的原始 Token。管理页面列表只展示脱敏结果。
     */
    private String token;

    private String name;

    private String remark;

    /**
     * 可选。机器人绑定的预期微信 wxid；登录后由客户端校验，避免误用其他微信账号。
     */
    private String expectedAccountWxid;

    private boolean enabled;

    /**
     * 为空表示永久有效。
     */
    private Instant expiresAt;

    private Instant createdAt;

    private Instant updatedAt;

    private Instant disabledAt;
}
