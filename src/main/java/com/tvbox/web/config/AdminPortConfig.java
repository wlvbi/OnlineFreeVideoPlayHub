package com.tvbox.web.config;

import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 管理端口。普通入口是 server.port（容器里 18080，docker 映射成宿主机 18090），
 * 管理入口再挂一个 connector（18098）。两个端口跑的是同一个应用、同一套静态资源、
 * 同一个会话池 —— 区别只在请求从哪个 connector 进来，管理接口就是靠这个放行的。
 *
 * 端口改了要同步改前端 frontend/src/App.jsx 里的 ADMIN_PORT，那边靠它决定渲染哪个页面。
 */
@Configuration
public class AdminPortConfig {

    @Value("${playhub.admin-port:18098}")
    private int adminPort;

    @Value("${server.port:18080}")
    private int appPort;

    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> adminPortCustomizer() {
        return factory -> {
            if (adminPort <= 0 || adminPort == appPort) {
                return;
            }
            // 协议写死成 Spring Boot 的默认 NIO 实现：new Connector() 不带参时拿的是
            // CoyoteAdapter 默认值，跟主 connector 不一定一致。
            Connector connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
            connector.setPort(adminPort);
            factory.addAdditionalTomcatConnectors(connector);
        };
    }
}
