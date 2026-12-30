package com.wechat.ferry.task;

import com.wechat.ferry.controller.ws.WebSocketSessionManager;
import com.wechat.ferry.control.connection.RobotControlConnectionRegistry;
import com.wechat.ferry.entity.document.RobotToken;
import com.wechat.ferry.service.RobotTokenService;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 到期 Token 已在建立连接时被拒绝；这里负责断开过期时仍然存活的旧连接。
 */
@Component
@Slf4j
public class RobotTokenExpiryEnforcer {

    private static final CloseStatus TOKEN_EXPIRED = new CloseStatus(4403, "TOKEN_EXPIRED");

    private final RobotTokenService tokenService;
    private final WebSocketSessionManager sessionManager;
    private final WcfServiceMultiplexerV2 serviceMultiplexer;
    private final RobotControlConnectionRegistry controlConnectionRegistry;
    private final Set<String> processedTokenIds = ConcurrentHashMap.newKeySet();

    public RobotTokenExpiryEnforcer(RobotTokenService tokenService,
                                    WebSocketSessionManager sessionManager,
                                    WcfServiceMultiplexerV2 serviceMultiplexer,
                                    RobotControlConnectionRegistry controlConnectionRegistry) {
        this.tokenService = tokenService;
        this.sessionManager = sessionManager;
        this.serviceMultiplexer = serviceMultiplexer;
        this.controlConnectionRegistry = controlConnectionRegistry;
    }

    @Scheduled(fixedDelayString = "${wechat.ferry.token-expiry-check-ms:60000}")
    public void revokeExpiredConnections() {
        List<RobotToken> expiredTokens;
        try {
            expiredTokens = tokenService.findExpiredEnabledTokens();
        } catch (DataAccessException e) {
            log.debug("检查到期 Token 时 MongoDB 不可用: {}", e.getMessage());
            return;
        }

        for (RobotToken token : expiredTokens) {
            if (token.getId() != null && !processedTokenIds.add(token.getId())) {
                continue;
            }
            boolean disconnected = sessionManager.disconnectToken(token.getToken(), TOKEN_EXPIRED);
            int controlDisconnected = controlConnectionRegistry.disconnectToken(token.getToken(), TOKEN_EXPIRED);
            boolean deregistered = serviceMultiplexer.isBotOnline(token.getToken());
            if (deregistered) {
                serviceMultiplexer.deregisterBotLocation(token.getToken());
            }
            if (disconnected || controlDisconnected > 0 || deregistered) {
                log.info("已断开到期 Token 的活动连接: {}", RobotTokenService.maskToken(token.getToken()));
            }
        }
    }
}
