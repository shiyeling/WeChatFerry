package com.wechat.ferry.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 配置类-配置项目首页
 *
 * @author chandler
 * @date 2024-10-04 10:30
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/", "/robot-status.html");
        registry.addRedirectViewController("/robot-status", "/robot-status.html");
        registry.addRedirectViewController("/token-management", "/token-management.html");
        WebMvcConfigurer.super.addViewControllers(registry);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // 添加资源处理器，用于映射静态资源路径
        registry.addResourceHandler("/**")
            // 添加资路径
            .addResourceLocations("classpath:/templates/");
        WebMvcConfigurer.super.addResourceHandlers(registry);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
            .allowedOriginPatterns("*")          // 或具体域名
            .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")  // ← 这里必须包含 PUT
            .allowedHeaders("*")
            .allowCredentials(true)
            .maxAge(3600);
    }
}
