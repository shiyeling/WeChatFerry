package com.wechat.ferry.service;

import com.wechat.ferry.controller.ws.WebSocketSessionManager;
import com.wechat.ferry.service.impl.WcfServiceMultiplexerV2;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * v1 注册成功后的旧协议清理入口。
 *
 * <p>v1 已经接管 Token 后，旧 WebSocket 和旧 NNG 地址都不应继续保留，避免状态页、
 * 路由判断或灰度切换把残留的混合协议会话误认为活动客户端。</p>
 */
@Service
@Slf4j
public class LegacyProtocolRegistrationCleanupService {

    private final WebSocketSessionManager legacySessionManager;
    private final WcfServiceMultiplexerV2 legacyServiceMultiplexer;

    public LegacyProtocolRegistrationCleanupService(WebSocketSessionManager legacySessionManager,
                                                    WcfServiceMultiplexerV2 legacyServiceMultiplexer) {
        this.legacySessionManager = legacySessionManager;
        this.legacyServiceMultiplexer = legacyServiceMultiplexer;
    }

    public CleanupResult cleanup(String token) {
        boolean websocketRemoved = legacySessionManager.disconnectToken(
            token, WebSocketSessionManager.V1_CONNECTION_REGISTERED
        );
        boolean nngRegistered = legacyServiceMultiplexer.isBotOnline(token);
        if (nngRegistered) {
            legacyServiceMultiplexer.deregisterBotLocation(token);
        }
        if (websocketRemoved || nngRegistered) {
            log.info("Cleared legacy protocol registration after v1 registration: token={}, websocketRemoved={}, nngRemoved={}",
                RobotTokenService.maskToken(token), websocketRemoved, nngRegistered);
        }
        return new CleanupResult(websocketRemoved, nngRegistered);
    }

    public static final class CleanupResult {
        private final boolean websocketRemoved;
        private final boolean nngRemoved;

        private CleanupResult(boolean websocketRemoved, boolean nngRemoved) {
            this.websocketRemoved = websocketRemoved;
            this.nngRemoved = nngRemoved;
        }

        public boolean isWebsocketRemoved() {
            return websocketRemoved;
        }

        public boolean isNngRemoved() {
            return nngRemoved;
        }
    }
}
