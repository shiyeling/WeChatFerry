package com.wechat.ferry.controller.ws;

import com.wechat.ferry.control.handshake.ControlProtocolHandshakeInterceptor;
import com.wechat.ferry.control.handshake.RobotControlHandshakeHandler;
import com.wechat.ferry.control.protocol.ControlProtocolConstants;
import com.wechat.ferry.control.protocol.RobotControlWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import java.util.List;

@Configuration
@EnableWebSocketMessageBroker
@EnableWebSocket
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer, WebSocketConfigurer {
    private static final Logger log = LoggerFactory.getLogger(WebSocketConfig.class);
    private final AuthHandshakeInterceptor authInterceptor;
    private final WCFServerWebSocketHandler handler;
    private final RobotControlWebSocketHandler controlHandler;
    private final ControlProtocolHandshakeInterceptor controlHandshakeInterceptor;
    private final RobotControlHandshakeHandler controlHandshakeHandler;

    @Autowired
    private StompAuthHandshakeHandler authHandshakeHandler;

    @Value("${cors.allowed.origins:https://*.weizhukeji.net,http://10.33.10.185:3000,http://localhost:3000}")
    private List<String> allowedOrigins;

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        log.info("Allowed origins: {}", allowedOrigins);
        registry.addEndpoint("/api/v1/websocket")
                .setAllowedOrigins(allowedOrigins.toArray(new String[0]))
                .setHandshakeHandler(authHandshakeHandler)
                .withSockJS();
    }

    public WebSocketConfig(AuthHandshakeInterceptor authInterceptor,
                           WCFServerWebSocketHandler handler,
                           RobotControlWebSocketHandler controlHandler,
                           ControlProtocolHandshakeInterceptor controlHandshakeInterceptor,
                           RobotControlHandshakeHandler controlHandshakeHandler) {
        this.authInterceptor = authInterceptor;
        this.handler = handler;
        this.controlHandler = controlHandler;
        this.controlHandshakeInterceptor = controlHandshakeInterceptor;
        this.controlHandshakeHandler = controlHandshakeHandler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/wechat-ferry/ws")
                .addInterceptors(authInterceptor)
                .setAllowedOrigins("*"); // 生产环境可改为指定域名

        registry.addHandler(controlHandler, ControlProtocolConstants.ENDPOINT)
                .addInterceptors(controlHandshakeInterceptor)
                .setHandshakeHandler(controlHandshakeHandler)
                .setAllowedOrigins("*");
    }

    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(256 * 1024);
        container.setMaxBinaryMessageBufferSize(1024 * 1024 + 4096);
        return container;
    }
}
