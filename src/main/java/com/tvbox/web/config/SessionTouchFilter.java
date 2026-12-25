package com.tvbox.web.config;

import com.tvbox.web.service.SessionTracker;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 给在线客户端登记表补「最后活跃时间」和「最后命中的接口」。
 * 放在链路最外层，赶在响应写出去之前记一笔，这样 SSE、代理、普通接口都算数。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SessionTouchFilter extends OncePerRequestFilter {

    private final SessionTracker tracker;

    public SessionTouchFilter(SessionTracker tracker) {
        this.tracker = tracker;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        filterChain.doFilter(request, response);
        if (request.getRequestURI().startsWith("/api/")) {
            try {
                tracker.touch(request);
            } catch (Exception ignore) {
                // 登记失败绝不能影响正常请求
            }
        }
    }
}
