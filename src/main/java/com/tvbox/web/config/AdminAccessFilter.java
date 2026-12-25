package com.tvbox.web.config;

import com.tvbox.web.service.ClientBlocklist;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 管理接口的闸门，两件事：
 *
 * 1. /api/sessions* 只认管理端口。普通入口（18080 / 宿主机 18090）连看都不给看 ——
 *    把界面里的按钮藏起来不算权限，直接 curl 一样能打到接口上。
 *
 * 2. 被禁用的会话 id 一律 403。必须排在 SessionTouchFilter 之前：那个 filter 会
 *    touch 并顺手建会话，一旦建出会话浏览器就拿到新 cookie，禁用当场失效。
 *    所以这里的顺序是 HIGHEST_PRECEDENCE - 1（数值越小越靠前）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE - 1)
public class AdminAccessFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminAccessFilter.class);

    private final ClientBlocklist blocklist;
    private final int adminPort;

    public AdminAccessFilter(ClientBlocklist blocklist,
                             @Value("${playhub.admin-port:18098}") int adminPort) {
        this.blocklist = blocklist;
        this.adminPort = adminPort;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        boolean sessionsApi = uri.startsWith("/api/sessions");
        boolean onAdminPort = request.getServerPort() == adminPort;
        // 管理端口上一律放行（包括已禁用的）：cookie 不分端口，管理员自己的浏览器
        // 一旦被误禁，还能从管理页把自己放出来。
        if (onAdminPort) {
            return !sessionsApi;
        }
        return !sessionsApi && !blocklist.contains(sessionId(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        String sid = sessionId(request);

        if (uri.startsWith("/api/sessions")) {
            if (request.getServerPort() != adminPort) {
                reject(response, 403, "管理接口只能从管理端口 " + adminPort + " 访问");
                log.debug("拒绝非管理端口访问 {}（端口 {}）", uri, request.getServerPort());
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        if (blocklist.contains(sid)) {
            reject(response, 403, "这个客户端已被管理端禁用");
            log.debug("拦截已禁用会话 {} 请求 {}", sid, uri);
            return;
        }
        chain.doFilter(request, response);
    }

    /** 不碰 session，只读 cookie —— 这里一旦调了 getSession(true) 就全白搭了。 */
    private String sessionId(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if ("JSESSIONID".equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    private void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"" + jsonEscape(message) + "\"}");
    }

    private String jsonEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
