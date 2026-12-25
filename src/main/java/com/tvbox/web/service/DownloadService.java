package com.tvbox.web.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 把一集片子下成本地 mp4。
 *
 * 源站给的是 HLS 媒体清单，分片用 AES-128-CBC 加密。做法是一边下分片一边解密，
 * 解出来的 TS 直接管进 ffmpeg 重封装成 mp4，ffmpeg 的 stdout 再流给浏览器 ——
 * 全程不落临时文件，一集 500MB 也只占一个分片的内存。
 *
 * mp4 用 fragmented 封装（frag_keyframe+default_base_moof）：非 fragmented 的 mp4 要回头
 * 写 moov box，管道里没法 seek，只有 fragmented 能边转边发。播放器和 VLC 都认。
 */
@Service
public class DownloadService {

    private static final Logger log = LoggerFactory.getLogger(DownloadService.class);

    private final TvboxFacadeService facadeService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${app.ffmpeg-command:ffmpeg}")
    private String ffmpegCommand;

    @Value("${app.download-max-concurrent:2}")
    private int maxConcurrent;

    @Value("${app.download-segment-timeout-seconds:120}")
    private int segmentTimeoutSeconds;

    private Semaphore slots;

    public DownloadService(TvboxFacadeService facadeService, ObjectMapper objectMapper) {
        this.facadeService = facadeService;
        this.objectMapper = objectMapper;
        // 跟探测用同一个信任策略：源站的 CDN 证书经常不在 JVM 的 cacerts 里
        this.httpClient = HttpClientFactory.create(15);
    }

    @jakarta.annotation.PostConstruct
    void initSlots() {
        this.slots = new Semaphore(Math.max(1, maxConcurrent));
    }

    /** 清单里的一个分片。 */
    private record Segment(String url, int mediaSequence) {
    }

    /** 解析出来的播放列表。 */
    private record Playlist(String keyUri, byte[] iv, String keyMethod, List<Segment> segments, URI baseUri) {
    }

    /**
     * 解析出播放地址后边下边转，mp4 字节流直接写进 {@code out}。
     * 阻塞到整集写完或出错为止。
     */
    public void downloadMp4(String sessionId, String key, String flag, String id, OutputStream out) throws Exception {
        if (!slots.tryAcquire()) {
            throw new IllegalStateException("下载任务已满（同时最多 " + maxConcurrent + " 个），稍后再试");
        }
        try {
            JsonNode play = facadeService.play(sessionId, key, flag, id);
            String url = HttpSourceService.extractPlayUrl(play);
            if (!StringUtils.hasText(url)) {
                throw new IllegalStateException("取不到播放地址");
            }
            Map<String, String> headers = readHeaders(play.path("header"));

            // 不是 HLS 的（直链 mp4 之类）没有清单可解，原样流给浏览器
            if (!url.toLowerCase().contains(".m3u8")) {
                log.info("[DOWNLOAD] 非 HLS 直链，直接透传 url={}", url);
                streamRaw(url, headers, out);
                return;
            }

            Playlist playlist = loadPlaylist(url, headers, 0);
            if (playlist.segments().isEmpty()) {
                throw new IllegalStateException("清单里没有分片");
            }
            byte[] keyBytes = null;
            if (playlist.keyUri() != null) {
                keyBytes = fetchBytes(playlist.keyUri(), headers, 30);
            }
            log.info("[DOWNLOAD] key={} id={} segments={} encrypted={}",
                    key, id, playlist.segments().size(), keyBytes != null);

            remuxToMp4(playlist, keyBytes, headers, out);
        } finally {
            slots.release();
        }
    }

    /**
     * 拉清单。master playlist（带 EXT-X-STREAM-INF）就取第一条变体再拉一层，
     * 最多跟 3 跳，避免清单互相指变成死循环。
     */
    private Playlist loadPlaylist(String url, Map<String, String> headers, int depth) throws Exception {
        if (depth > 3) {
            throw new IllegalStateException("清单嵌套过深");
        }
        String text = new String(fetchBytes(url, headers, 30), StandardCharsets.UTF_8);
        URI base = URI.create(url);

        List<Segment> segments = new ArrayList<>();
        String keyUri = null;
        byte[] iv = null;
        String keyMethod = null;
        int mediaSequence = 0;
        String firstVariant = null;

        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = Integer.parseInt(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                // master playlist：记下变体的下一行地址
                firstVariant = "";
            } else if (line.startsWith("#EXT-X-KEY:")) {
                String uri = between(line, "URI=\"", "\"");
                String ivHex = between(line, "IV=0x", null);
                keyUri = uri == null ? null : base.resolve(uri).toString();
                iv = ivHex == null ? null : hexToBytes(ivHex.trim());
                int methodAt = line.indexOf("METHOD=");
                if (methodAt >= 0) {
                    int end = line.indexOf(',', methodAt);
                    keyMethod = (end < 0 ? line.substring(methodAt + 7) : line.substring(methodAt + 7, end)).trim();
                }
            } else if (!line.startsWith("#")) {
                if (firstVariant != null) {
                    // master playlist 的变体清单，跟着下钻
                    return loadPlaylist(base.resolve(line).toString(), headers, depth + 1);
                }
                segments.add(new Segment(base.resolve(line).toString(), mediaSequence + segments.size()));
            }
        }
        return new Playlist(keyUri, iv, keyMethod, segments, base);
    }

    private void remuxToMp4(Playlist playlist, byte[] keyBytes, Map<String, String> headers, OutputStream out)
            throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegCommand);
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-f");
        cmd.add("mpegts");
        cmd.add("-i");
        cmd.add("pipe:0");
        cmd.add("-c");
        cmd.add("copy");
        // TS 里的 AAC 是 ADTS 裸流，进 mp4 必须换头，否则 muxer 直接报错退出
        cmd.add("-bsf:a");
        cmd.add("aac_adtstoasc");
        // fragmented 是为了能边转边发（非 fragmented 要回头写 moov，管道里没法 seek）。
        // 但**不能加 empty_moov**：它会在第一个分片到达前就把 moov 写出去，这时候
        // aac_adtstoasc 还没产出 AudioSpecificConfig，mp4a 里就没有 extradata，
        // 解码器拿不到 AAC 参数 —— 画面正常但没声音。实测去掉 empty_moov 后
        // 音频 profile=LC、extradata=2 字节，而加着的时候 profile=-1、extradata 为空。
        cmd.add("-movflags");
        cmd.add("frag_keyframe+default_base_moof");
        cmd.add("-f");
        cmd.add("mp4");
        cmd.add("pipe:1");

        ProcessBuilder builder = new ProcessBuilder(cmd);
        Process process;
        try {
            process = builder.start();
        } catch (IOException ex) {
            throw new IllegalStateException("启动 ffmpeg 失败（" + ffmpegCommand + "）：" + ex.getMessage(), ex);
        }

        AtomicBoolean aborted = new AtomicBoolean(false);
        AtomicReference<Throwable> feedFailure = new AtomicReference<>();

        // 一边下分片一边解密，喂给 ffmpeg 的 stdin
        Thread feeder = new Thread(() -> {
            try (OutputStream stdin = process.getOutputStream()) {
                int index = 0;
                for (Segment segment : playlist.segments()) {
                    if (aborted.get()) {
                        break;
                    }
                    byte[] body = fetchBytes(segment.url(), headers, segmentTimeoutSeconds);
                    byte[] plain = keyBytes == null ? body : decryptAes128Cbc(body, keyBytes, ivFor(playlist, segment));
                    stdin.write(plain);
                    index++;
                    if (index % 20 == 0) {
                        log.info("[DOWNLOAD] 已处理 {}/{} 个分片", index, playlist.segments().size());
                    }
                }
                stdin.flush();
            } catch (Throwable ex) {
                feedFailure.set(ex);
            }
        }, "download-feeder");
        feeder.setDaemon(true);
        feeder.start();

        // 把 ffmpeg 的 stderr 读掉，不然缓冲区写满会把 ffmpeg 卡死
        Thread stderrDrain = new Thread(() -> {
            try (InputStream err = process.getErrorStream()) {
                err.readAllBytes();
            } catch (IOException ignore) {
            }
        }, "download-stderr");
        stderrDrain.setDaemon(true);
        stderrDrain.start();

        try (InputStream stdout = process.getInputStream()) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = stdout.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
            out.flush();
        } catch (IOException ex) {
            // 客户端断开是最常见的原因：标记中止，让 feeder 和 ffmpeg 一起收掉
            aborted.set(true);
            process.destroy();
            throw ex;
        } finally {
            aborted.set(true);
            try {
                feeder.join(5000);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
            process.destroy();
        }

        int exit = process.waitFor();
        Throwable feed = feedFailure.get();
        if (feed != null) {
            throw new IllegalStateException("分片下载/解密失败：" + feed.getMessage(), feed);
        }
        if (exit != 0) {
            throw new IllegalStateException("ffmpeg 退出码 " + exit);
        }
    }

    private byte[] decryptAes128Cbc(byte[] data, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    /**
     * RFC 8216：EXT-X-KEY 没给 IV 时，用该分片的 media sequence 号当 IV
     * （128 位大端，前面补 0）。
     */
    private byte[] ivFor(Playlist playlist, Segment segment) {
        if (playlist.iv() != null) {
            return playlist.iv();
        }
        byte[] iv = new byte[16];
        int seq = segment.mediaSequence();
        iv[12] = (byte) (seq >>> 24);
        iv[13] = (byte) (seq >>> 16);
        iv[14] = (byte) (seq >>> 8);
        iv[15] = (byte) seq;
        return iv;
    }

    /** 直链媒体：没有清单可解，把源站字节原样搬过去。 */
    private void streamRaw(String url, Map<String, String> headers, OutputStream out) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(30, segmentTimeoutSeconds)))
                .GET();
        headers.forEach((name, value) -> {
            if (StringUtils.hasText(name) && value != null) {
                builder.header(name, value);
            }
        });
        if (!headers.containsKey("User-Agent")) {
            builder.header("User-Agent", "okhttp/3.15");
        }
        HttpResponse<InputStream> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            response.body().close();
            throw new IOException("HTTP " + response.statusCode() + " url=" + url);
        }
        try (InputStream in = response.body()) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
        }
    }

    private byte[] fetchBytes(String url, Map<String, String> headers, int timeoutSeconds) throws Exception {        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(5, timeoutSeconds)))
                .GET();
        headers.forEach((name, value) -> {
            if (StringUtils.hasText(name) && value != null) {
                builder.header(name, value);
            }
        });
        if (!headers.containsKey("User-Agent")) {
            builder.header("User-Agent", "okhttp/3.15");
        }
        HttpResponse<byte[]> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("HTTP " + response.statusCode() + " url=" + url);
        }
        return response.body();
    }

    private Map<String, String> readHeaders(JsonNode headerNode) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (headerNode == null || !headerNode.isObject()) {
            return headers;
        }
        headerNode.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value.isTextual()) {
                headers.put(entry.getKey(), value.asText());
            } else if (value.isArray() && !value.isEmpty()) {
                headers.put(entry.getKey(), value.get(0).asText());
            }
        });
        return headers;
    }

    private static String between(String text, String from, String to) {
        int start = text.indexOf(from);
        if (start < 0) {
            return null;
        }
        start += from.length();
        int end = to == null ? text.length() : text.indexOf(to, start);
        return end < 0 ? null : text.substring(start, end);
    }

    private static byte[] hexToBytes(String hex) {
        String clean = hex.trim();
        if (clean.length() % 2 != 0) {
            clean = "0" + clean;
        }
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
