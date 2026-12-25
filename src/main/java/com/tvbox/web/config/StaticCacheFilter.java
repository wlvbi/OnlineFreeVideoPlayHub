package com.tvbox.web.config;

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
 * 静态资源的缓存策略：入口页每次回源，带哈希的产物缓存一年。
 *
 * <p>为什么要管这件事：{@code index.html} 的文件名永远不变，但它决定了浏览器
 * 接下来加载哪个 {@code assets/index-XXXX.js}。以前这里一个 Cache-Control 都不回，
 * 浏览器只能按 Last-Modified 猜一个新鲜期（heuristic cache），猜出来的是
 * 「一段时间内直接用本地的」—— 于是**手机上打开过的页面会一直跑旧 bundle**：
 * 服务端明明已经发了新版本，手机上死活看不到新功能，表现成「这个改动在手机上
 * 没生效」。
 *
 * <p>反过来，{@code assets/} 下面的文件名里带内容哈希，内容一变名字就变，
 * 旧文件永远不会被新内容顶掉，所以可以放心缓存一整年，命中连 304 都不用发。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class StaticCacheFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (uri.contains("/assets/")) {
            response.setHeader("Cache-Control", "public, max-age=31536000, immutable");
        } else if (uri.isEmpty() || uri.equals("/") || uri.endsWith(".html")) {
            // no-cache = 可以存，但每次必须回源问一句「变没变」（304 很便宜）
            response.setHeader("Cache-Control", "no-cache");
        }
        chain.doFilter(request, response);
    }
}
