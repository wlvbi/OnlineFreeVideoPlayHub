package com.tvbox.web.controller;

import com.tvbox.web.service.JarSpiderService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.util.Map;

@RestController
public class ProxyController {

    private final JarSpiderService jarSpiderService;

    public ProxyController(JarSpiderService jarSpiderService) {
        this.jarSpiderService = jarSpiderService;
    }

    /**
     * @param request 用来读已有的会话 id 和 Range 头。
     *               刻意**不注入 HttpSession**：注入等于 getSession(true)，每个分片请求
     *               都会新建会话并回一个 Set-Cookie，浏览器因此永远不缓存这个响应 ——
     *               前端的分片预取就白做了。sessionId 只是 JarSpiderService 的缓存命名
     *               空间，取已有的即可，没有就留空（normalizeSessionId 会退回全局键）。
     */
    @GetMapping("/proxy")
    public ResponseEntity<StreamingResponseBody> proxy(jakarta.servlet.http.HttpServletRequest request,
                                                       @RequestParam Map<String, String> params) {
        Map<String, String> forwarded = params == null ? new java.util.HashMap<>() : new java.util.HashMap<>(params);
        // 浏览器的 Range 要原样转给上游。不转的话代理一律回 200 chunked、没有
        // Accept-Ranges，<video> 只能从头顺序读 —— moov 在文件尾的 mp4 要拉完整个
        // 文件才起播（稀饭的 JOJO01 是 693MB 的 mdat 在前）。
        String range = request.getHeader(org.springframework.http.HttpHeaders.RANGE);
        if (range != null && !range.isBlank()) {
            forwarded.put(com.tvbox.web.service.JarSpiderService.RANGE_PARAM, range);
        }

        jakarta.servlet.http.HttpSession existing = request.getSession(false);
        String sessionId = existing == null ? null : existing.getId();

        JarSpiderService.ProxyResponse response = jarSpiderService.proxy(sessionId, forwarded);
        if (response == null) {
            return ResponseEntity.notFound().build();
        }

        StreamingResponseBody body = outputStream -> {
            try (InputStream inputStream = response.body()) {
                if (inputStream != null) {
                    inputStream.transferTo(outputStream);
                }
            }
        };

        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.CONTENT_TYPE, response.contentType());
        if (response.headers() != null) {
            response.headers().forEach(headers::add);
        }
        // 分片地址对同一个文件是不变的，给长缓存：预取进浏览器的 HTTP 缓存之后，
        // hls.js 自己那条 XHR 会直接命中，拖到哪一集的哪个位置都是秒开。
        // 实测（dx268 之前）三次 fetch 的 transferSize 都是满值，压根没缓存 ——
        // 没有 Cache-Control 时 Chrome 不给新鲜度，每次都重新拉。
        if (response.status() == 200 || response.status() == 206) {
            headers.set(HttpHeaders.CACHE_CONTROL, "public, max-age=604800");
        } else {
            // 4xx/5xx 一定不能缓存，否则一次超时会把这条地址钉死一天
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        }
        return ResponseEntity.status(response.status())
                .headers(headers)
                .body(body);
    }
}
