package com.tvbox.web.controller;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 网速检测。把播放链路拆成两段各量一次，才能说清「卡」是哪一环：
 *
 * <ul>
 *   <li>{@code /api/speedtest/local} —— 浏览器 → 播放服务器。回一堆 0 字节，
 *       量的是局域网 + Docker 端口转发这一段，跟源站没关系。</li>
 *   <li>{@code /api/speedtest/upstream} —— 播放服务器 → 源站。由服务端自己掐表，
 *       浏览器只收一个 JSON。</li>
 * </ul>
 *
 * 源站那段<b>故意不走 {@code /proxy}</b>：proxy 会按会话里「上一个用过的 spider」
 * 决定这条地址交给谁解析，同一个地址换个会话就可能落到别的 spider 手里，
 * 报「URI is not absolute」。测速要的是裸链路，直连最干净。
 */
@RestController
public class SpeedTestController {

    private static final int PLAYLIST_HOPS = 3;
    private static final int PLAYLIST_LIMIT = 256 * 1024;

    /** 跟浏览器一个口径的 UA —— 有些 CDN 看 UA 决定给不给 Range、限不限速。 */
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** 浏览器 ↔ 播放服务器：回固定字节数的 0，客户端自己掐表算速度。 */
    @GetMapping("/api/speedtest/local")
    public ResponseEntity<StreamingResponseBody> local(
            @RequestParam(defaultValue = "8388608") long bytes) {
        // 上下都夹一下：这是一次性探测，放任客户端要 10GB 只会白占一条线程。
        final long total = Math.max(256 * 1024L, Math.min(bytes, 64L * 1024 * 1024));
        final byte[] chunk = new byte[64 * 1024];
        StreamingResponseBody body = outputStream -> {
            long left = total;
            while (left > 0) {
                int n = (int) Math.min(chunk.length, left);
                outputStream.write(chunk, 0, n);
                left -= n;
            }
            outputStream.flush();
        };
        return ResponseEntity.ok()
                // 0 字节压缩了就没法测速，也别让中间层缓存这份结果
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Speedtest-Bytes", String.valueOf(total))
                .body(body);
    }

    /**
     * 播放服务器 ↔ 源站。传进来的多半是 m3u8 —— 清单只有几 KB，拿它算网速没有意义，
     * 先按播放列表的规矩解开、取第一条分片再量，量的就是真正会卡的那段数据。
     */
    @GetMapping("/api/speedtest/upstream")
    public Map<String, Object> upstream(@RequestParam("url") String url,
                                        @RequestParam(defaultValue = "4194304") long bytes) {
        Map<String, Object> out = new LinkedHashMap<>();
        long limit = Math.max(256 * 1024L, Math.min(bytes, 32L * 1024 * 1024));
        String target = url == null ? "" : url.trim();
        if (target.isEmpty()) {
            out.put("error", "没有测试地址");
            return out;
        }
        // 没有 scheme 的地址交给 HttpClient 只会抛 "URI with undefined scheme"，
        // 那句话给用户看没有意义，先挡在这里说人话。
        if (!target.matches("(?i)^https?://\\S+")) {
            out.put("error", "测试地址不是 http(s) 链接");
            out.put("url", target);
            return out;
        }
        try {
            // 清单 → 分片，最多跳 3 层（master → media → 分片）
            for (int hop = 0; hop < PLAYLIST_HOPS; hop++) {
                long hopStart = System.nanoTime();
                HttpRequest request = HttpRequest.newBuilder(URI.create(target))
                        .header("User-Agent", UA)
                        .header("Accept", "*/*")
                        .header("Range", "bytes=0-" + Math.max(0, limit - 1))
                        .timeout(Duration.ofSeconds(20))
                        .GET()
                        .build();
                HttpResponse<InputStream> response =
                        HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status >= 400) {
                    out.put("error", "源站返回 " + status);
                    out.put("url", target);
                    closeQuietly(response.body());
                    return out;
                }
                String contentType = response.headers().firstValue("Content-Type").orElse("");
                if (isPlaylist(contentType, target)) {
                    String text = readText(response.body(), PLAYLIST_LIMIT);
                    closeQuietly(response.body());
                    // 相对路径要按跳转之后的最终地址解开，源站常把清单 302 到 CDN 上
                    String base = response.uri() == null ? target : response.uri().toString();
                    String next = firstSegment(text, base);
                    if (next == null) {
                        out.put("error", "播放列表里没有分片");
                        out.put("url", target);
                        return out;
                    }
                    target = next;
                    continue;
                }
                return measure(response, target, limit, out, hopStart);
            }
            out.put("error", "播放列表套了太多层");
            out.put("url", target);
        } catch (java.net.http.HttpTimeoutException ex) {
            out.put("error", "连源站超时");
            out.put("url", target);
        } catch (Exception ex) {
            out.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            out.put("url", target);
        }
        return out;
    }

    private Map<String, Object> measure(HttpResponse<InputStream> response, String target,
                                        long limit, Map<String, Object> out, long start) {
        long got = 0;
        long firstBytes = 0;
        long ttfbMs = 0;
        byte[] buf = new byte[32 * 1024];
        try (InputStream in = response.body()) {
            int first = in.read(buf);
            if (first < 0) {
                out.put("error", "源站连上了但一个字节都没吐");
                out.put("url", target);
                out.put("status", response.statusCode());
                return out;
            }
            firstBytes = first;
            ttfbMs = elapsedMs(start);
            got = first;
            while (got < limit) {
                int want = (int) Math.min(buf.length, limit - got);
                int r = in.read(buf, 0, want);
                if (r < 0) break;
                got += r;
            }
        } catch (Exception ex) {
            out.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        long totalMs = Math.max(1, elapsedMs(start));
        long netMs = Math.max(1, totalMs - ttfbMs);
        out.put("url", target);
        out.put("status", response.statusCode());
        out.put("contentType", response.headers().firstValue("Content-Type").orElse(""));
        out.put("bytes", got);
        out.put("ttfbMs", ttfbMs);
        out.put("ms", totalMs);
        // 兆比特/秒 —— 跟宽带套餐、运营商给的数一个口径
        out.put("mbps", round(got * 8.0 / (1000.0 * totalMs)));
        // 去掉握手那一下的稳态速度：TTFB 抖动大的源，整段平均会把速度算低
        out.put("steadyMbps", round(Math.max(0, got - firstBytes) * 8.0 / (1000.0 * netMs)));
        return out;
    }

    private static boolean isPlaylist(String contentType, String url) {
        String ct = contentType == null ? "" : contentType.toLowerCase(java.util.Locale.ROOT);
        if (ct.contains("mpegurl") || ct.contains("m3u8")) return true;
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        path = path.toLowerCase(java.util.Locale.ROOT);
        return path.endsWith(".m3u8") || path.endsWith(".m3u");
    }

    /** 播放列表里第一条不是注释的行就是分片，相对路径按清单自己的地址解开。 */
    private static String firstSegment(String text, String baseUrl) {
        if (text == null) return null;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            // /proxy 改写过的清单：分片行是 /proxy?url=… ，真正的源站地址在 url 参数里。
            // 拿它当相对路径去 resolve 会拼成 https://源站/proxy?url=… ，必 404。
            String proxied = proxyTarget(line);
            if (proxied != null) return proxied;
            try {
                return URI.create(baseUrl).resolve(line).toString();
            } catch (Exception ignore) {
                return line;
            }
        }
        return null;
    }

    private static String proxyTarget(String line) {
        int at = line.indexOf("proxy?");
        if (at < 0) return null;
        for (String pair : line.substring(at + 6).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0 || !pair.substring(0, eq).equals("url")) continue;
            String value = pair.substring(eq + 1);
            try {
                return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
            } catch (Exception ignore) {
                return value;
            }
        }
        return null;
    }

    private static String readText(InputStream in, int limit) throws java.io.IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        int r;
        while (total < limit && (r = in.read(chunk)) >= 0) {
            buf.write(chunk, 0, r);
            total += r;
        }
        return buf.toString(StandardCharsets.UTF_8);
    }

    private static void closeQuietly(InputStream in) {
        try {
            if (in != null) in.close();
        } catch (Exception ignore) {
            // 关不掉就算了，反正是探测
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
