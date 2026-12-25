package com.tvbox.web.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tvbox.web.model.SiteDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

@Service
public class HttpSourceService {

    private static final Logger log = LoggerFactory.getLogger(HttpSourceService.class);
    private static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024;

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    // 探测专用：必须跟随跳转。默认的 HttpClient 不跟，302 会落在 200~399 区间被当成
    // 成功 —— 实测师兄•APP 的播放地址 302 到 aibox.eu.org 后其实是 402
    // DEPLOYMENT_DISABLED，不跟跳转就永远探不出来。
    private static final HttpClient PROBE_CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public HttpSourceService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClientFactory.create(10);
    }

    /**
     * 本进程实际监听的端口，用来把 spider 生成的内网代理地址改回可达地址。
     * spider 的 Proxy 会扫 9978~9999 找自己的服务，本应用在 18080，永远扫不到，
     * 于是拼出 {@code http://127.0.0.1:-1/proxy?...}。
     * 前端播放时会把它截成相对路径 {@code /proxy?...} 所以页面上能播；
     * 但探针是服务端拿完整 URL 去 {@code java.net.URI}，-1 不是合法端口直接抛异常，
     * 12 个源就被误判成死的。这里按前端同样的语义改写一遍。
     */
    @org.springframework.beans.factory.annotation.Value("${server.port:18080}")
    private String serverPort;

    private static final java.util.regex.Pattern LOCAL_PROXY_PATTERN =
            java.util.regex.Pattern.compile(
                    "^https?://(?:127\\.0\\.0\\.1|localhost|\\[::1\\]):-?\\d+(/proxy(?:\\?.*)?)$",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    private String toReachableLocalProxy(String url) {
        if (!StringUtils.hasText(url)) {
            return url;
        }
        java.util.regex.Matcher m = LOCAL_PROXY_PATTERN.matcher(url.trim());
        if (!m.matches()) {
            return url;
        }
        String port = StringUtils.hasText(serverPort) ? serverPort.trim() : "18080";
        return "http://127.0.0.1:" + port + m.group(1);
    }

    public JsonNode request(SiteDefinition site, Map<String, String> params) {
        long t0 = System.currentTimeMillis();
        if (!StringUtils.hasText(site.getApi())) {
            throw new IllegalArgumentException("站点 api 为空");
        }
        URI uri = buildUri(site.getApi(), params);
        log.info("[HTTP] request uri={}", uri);
        byte[] body = doGet(uri);
        log.info("[HTTP] response bodySize={}", body != null ? body.length : 0);
        if (body != null && body.length > 0 && body.length < 500) {
            log.info("[HTTP] response body={}", new String(body, StandardCharsets.UTF_8));
        }
        try {
            JsonNode result = objectMapper.readTree(body);
            DiagLog.step(log, "HTTP readTree 完成", t0);
            return result;
        } catch (Exception ex) {
            ObjectNode node = objectMapper.createObjectNode();
            String text = body == null || body.length == 0 ? "" : new String(body, StandardCharsets.UTF_8);
            node.put("raw", text);
            node.put("format", text.startsWith("<") ? "xml" : "text");
            DiagLog.step(log, "HTTP readTree 异常(非JSON), 返回raw包装", t0);
            return node;
        }
    }

    private URI buildUri(String api, Map<String, String> params) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(api);
        if (params != null) {
            params.forEach((k, v) -> {
                if (StringUtils.hasText(k) && v != null) {
                    builder.queryParam(k, v);
                }
            });
        }
        return builder.build().encode().toUri();
    }

    /**
     * 只探可达性，不读响应体：体检要判断播放地址是不是活的，清单动辄几百 KB，
     * 没必要为了拿个状态码把它下下来。跟随跳转，返回最终状态码。
     */
    public int probeStatus(String url, Map<String, String> headers) {
        if (!StringUtils.hasText(url)) {
            return 0;
        }
        try {
            URI uri = URI.create(url);
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .GET();
            if (headers != null) {
                headers.forEach((k, v) -> {
                    if (StringUtils.hasText(k) && v != null) {
                        builder.header(k, v);
                    }
                });
            }
            if (headers == null || !headers.containsKey("User-Agent")) {
                builder.header("User-Agent", "okhttp/3.15");
            }
            HttpResponse<byte[]> response = PROBE_CLIENT.send(builder.build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            return response.statusCode();
        } catch (Exception ex) {
            return 0;
        }
    }

    /** 只嗅探响应体前这么多字节，够判断真伪，又不用把几百 KB 的清单整个拉下来。 */
    private static final int PROBE_SNIFF_BYTES = 4096;

    /**
     * 直链媒体判定，与 TvboxFacadeService.DIRECT_MEDIA_PATTERN 保持一致。
     *
     * <p>播放手段不止一种，嗅探必须分档：
     * <ul>
     *   <li><b>直链</b>（金鹰这类 type=1，url 形如 .../index.m3u8）→ 真媒体，必须嗅探内容，
     *       否则被"HTTP 200 + 错误 JSON"骗过去；</li>
     *   <li><b>播放页 / parse=1</b>（采集站给的是播放页，或要走 parses 解析线路）
     *       → 响应本来就该是 HTML，嗅探必然判死，只能看状态码；</li>
     *   <li><b>spider 爬取</b>（type=3，如心心短剧）→ 产出同样落到这里，按 url 形态分档即可；</li>
     *   <li><b>rtmp/rtsp/ed2k…</b> → 不是 http，HttpClient 探不了，维持原样返回 0。</li>
     * </ul>
     */
    private static final java.util.regex.Pattern DIRECT_MEDIA_PATTERN =
            java.util.regex.Pattern.compile("\\.(?:m3u8|mp4|flv|mkv|ts|m4s|mpd)(?:\\?|$)",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    private static boolean isDirectMediaUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return false;
        }
        String lower = url.trim().toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;   // 非 http 协议，交给状态码判定
        }
        return DIRECT_MEDIA_PATTERN.matcher(lower).find();
    }

    /** 媒体探测结果：状态码 + 是否真能播 + 失败原因 + 可疑提醒。 */
    public static final class MediaProbe {
        public final int status;
        public final boolean playable;
        public final String reason;
        /**
         * 能播、但内容可疑（时长短得不像正片）。只用来标红提醒，
         * <b>不参与 playable 判定</b> —— 短不代表放不出来，用户想试就让他试。
         */
        public final String warn;

        MediaProbe(int status, boolean playable, String reason) {
            this(status, playable, reason, "");
        }

        MediaProbe(int status, boolean playable, String reason, String warn) {
            this.status = status;
            this.playable = playable;
            this.reason = reason;
            this.warn = warn == null ? "" : warn;
        }
    }

    /**
     * 探播放地址：状态码 + 内容真伪。
     *
     * <p>只看状态码会被骗 —— 网盘中转站的错误应答是 HTTP 200 配一个
     * <code>{"code":202,"msg":"解析失败了"}</code>，60 字节，按状态码判就是"活的"，
     * 实际点开播不了。所以对<b>直链媒体</b>额外读前 4KB 嗅探：JSON/网页一律判死，
     * m3u8 必须真带 <code>#EXTM3U</code>，二进制媒体（mp4 等）放行。
     *
     * <p>非直链（播放页、parse=1、token 接口）以前只认状态码，注释里的理由是
     * 「不做内容嗅探，否则会把正常 HTML 当成死链误杀」。但我们的播放器就是把地址
     * 丢给 <code>&lt;video&gt;</code>，HTML 页面它根本放不出来 —— 实测爱奇艺那条
     * 线路返回 200 + <code>&lt;!doctype html&gt;</code>，被判成活的，详情页自动换线路
     * 就挑中它，画面永远停在「加载中」，其余 4 条真死线反倒被跳过。所以这里至少
     * 要认出「返回的是网页 / JSON」，这两类都不是媒体。
     */
    public MediaProbe probeMedia(String url, Map<String, String> headers) {
        if (!StringUtils.hasText(url)) {
            return new MediaProbe(0, false, "地址为空");
        }
        url = toReachableLocalProxy(url);
        boolean sniff = isDirectMediaUrl(url);
        java.io.InputStream in = null;
        try {
            URI uri = URI.create(url);
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .GET();
            if (headers != null) {
                headers.forEach((k, v) -> {
                    if (StringUtils.hasText(k) && v != null) {
                        builder.header(k, v);
                    }
                });
            }
            if (headers == null || !headers.containsKey("User-Agent")) {
                builder.header("User-Agent", "okhttp/3.15");
            }
            HttpResponse<java.io.InputStream> response = PROBE_CLIENT.send(
                    builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status < 200 || status >= 400) {
                closeQuietly(response.body());
                return new MediaProbe(status, false, "HTTP " + status);
            }
            in = response.body();
            if (!sniff) {
                // 非直链也得看一眼返回体：状态码骗不了内容。
                byte[] head = readHead(in, PROBE_SNIFF_BYTES);
                String bad = sniffNonMedia(head);
                if (bad != null) {
                    return new MediaProbe(status, false, bad);
                }
                String warn = probeMp4TooShort(url, headers, head);
                if (warn != null) {
                    return new MediaProbe(status, true, "", warn);
                }
                return new MediaProbe(status, true, "");
            }
            in = response.body();
            byte[] head = readHead(in, PROBE_SNIFF_BYTES);
            String bad = sniffMedia(head);
            if (bad != null) {
                return new MediaProbe(status, false, bad);
            }
            String warn = probeMp4TooShort(url, headers, head);
            if (warn != null) {
                return new MediaProbe(status, true, "", warn);
            }
            return new MediaProbe(status, true, "");
        } catch (Exception ex) {
            return new MediaProbe(0, false, String.valueOf(ex.getMessage()));
        } finally {
            closeQuietly(in);
        }
    }

    /** 清单地址判定：只看 url，和 {@link #DIRECT_MEDIA_PATTERN} 里的 m3u8 分支一致。 */
    private static final java.util.regex.Pattern M3U8_PATTERN =
            java.util.regex.Pattern.compile("\\.m3u8(?:\\?|$)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 播放地址牵涉到的主机名：清单自身一个，m3u8 再往下追分片（最多 master → variant → 分片 两层）。
     *
     * <p>只给清单域名是不够的 —— 实测仙逆第164集的清单在 {@code 43.248.131.198} 上完全取得到，
     * 分片却在 {@code v.fengbao14.com}，而那个 CDN 只认国内 IP，走代理出去就被按地区 404，
     * 于是「检测通过却放不出来」。这些主机名是给用户拿去 Clash 加直连规则用的。
     */
    public java.util.List<String> mediaHosts(String url, Map<String, String> headers) {
        java.util.LinkedHashSet<String> hosts = new java.util.LinkedHashSet<>();
        if (!StringUtils.hasText(url)) {
            return java.util.List.of();
        }
        String target = toReachableLocalProxy(url.trim());
        addHost(hosts, target);
        if (!M3U8_PATTERN.matcher(target).find()) {
            return new java.util.ArrayList<>(hosts);
        }
        String current = target;
        for (int depth = 0; depth < 2; depth++) {
            String next;
            try {
                next = firstPlaylistUri(fetchHead(current, headers, PROBE_SNIFF_BYTES));
            } catch (Exception ex) {
                break;
            }
            if (!StringUtils.hasText(next)) {
                break;
            }
            String resolved;
            try {
                resolved = URI.create(current).resolve(next.trim()).toString();
            } catch (Exception ex) {
                break;
            }
            addHost(hosts, resolved);
            if (!M3U8_PATTERN.matcher(resolved).find()) {
                break;   // 已经落到分片上了
            }
            current = resolved;
        }
        return new java.util.ArrayList<>(hosts);
    }

    private static void addHost(java.util.Set<String> out, String url) {
        try {
            String host = URI.create(url).getHost();
            if (StringUtils.hasText(host)) {
                out.add(host.toLowerCase(java.util.Locale.ROOT));
            }
        } catch (Exception ignore) {
            // 不是合法 URI 就没有主机名可言
        }
    }

    /** 清单里第一条非注释行就是下一层地址（variant 或分片）。 */
    private static String firstPlaylistUri(byte[] head) {
        if (head == null || head.length == 0) {
            return null;
        }
        for (String line : new String(head, StandardCharsets.UTF_8).split("\r?\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) {
                continue;
            }
            return s;
        }
        return null;
    }

    private byte[] fetchHead(String url, Map<String, String> headers, int max) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .GET();
        if (headers != null) {
            headers.forEach((k, v) -> {
                if (StringUtils.hasText(k) && v != null) {
                    builder.header(k, v);
                }
            });
        }
        if (headers == null || !headers.containsKey("User-Agent")) {
            builder.header("User-Agent", "okhttp/3.15");
        }
        HttpResponse<java.io.InputStream> response =
                PROBE_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try {
            if (response.statusCode() < 200 || response.statusCode() >= 400) {
                return new byte[0];
            }
            return readHead(response.body(), max);
        } finally {
            closeQuietly(response.body());
        }
    }

    private static byte[] readHead(java.io.InputStream in, int max) throws java.io.IOException {
        if (in == null) {
            return new byte[0];
        }
        byte[] buf = new byte[max];
        int off = 0;
        while (off < max) {
            int n = in.read(buf, off, max - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        if (off == max) {
            return buf;
        }
        byte[] out = new byte[off];
        System.arraycopy(buf, 0, out, 0, off);
        return out;
    }

    /**
     * 非直链地址专用：只拦「网页」和「JSON」这两种确定不是媒体的返回体，
     * 其余（空、二进制、清单、纯文本）一律放行，避免把以前靠状态码判活的
     * 正常线路误杀。
     *
     * @return null 表示通过，否则是失败原因
     */
    private static String sniffNonMedia(byte[] head) {
        if (head == null || head.length == 0) {
            return null;
        }
        int i = 0;
        while (i < head.length && head[i] <= ' ') {
            i++;
        }
        if (i >= head.length) {
            return null;
        }
        String low = new String(head, i, head.length - i, StandardCharsets.UTF_8)
                .stripLeading().toLowerCase(java.util.Locale.ROOT);
        if (low.startsWith("<!doctype") || low.startsWith("<html") || low.startsWith("<head")
                || low.startsWith("<?xml")) {
            return "返回网页而非媒体";
        }
        if (low.startsWith("{") || low.startsWith("[")) {
            return "返回 JSON 而非媒体";
        }
        return null;
    }

    /**
     * 返回 null 表示通过，否则返回失败原因。
     * 抓的全是"HTTP 200 但其实不是媒体"的假活。
     */
    private String sniffMedia(byte[] head) {
        if (head == null || head.length == 0) {
            return "响应体为空";
        }
        int i = 0;
        while (i < head.length && head[i] <= ' ') {
            i++;
        }
        if (i >= head.length) {
            return "响应体为空";
        }
        String text = new String(head, i, head.length - i, StandardCharsets.UTF_8);
        String low = text.stripLeading().toLowerCase(java.util.Locale.ROOT);

        if (low.startsWith("{") || low.startsWith("[")) {
            return "源站返回 JSON 而非媒体: " + abbrev(text);
        }
        if (low.startsWith("<!doctype") || low.startsWith("<html")) {
            return "返回网页而非媒体: " + abbrev(text);
        }
        if (low.startsWith("#extm3u")) {
            return null;
        }
        if (low.startsWith("<?xml") && low.contains("<mpd")) {
            return null;   // MPEG-DASH 清单
        }
        if (text.contains("#EXT-X-")) {
            return null;   // 被截断的 m3u8 片段
        }
        if (isMp4Head(head)) {
            return null;   // MP4：ftyp 盒，正好是可打印 ASCII，会被下面误判成文本
        }
        if (!looksLikeText(head)) {
            return null;   // 二进制媒体（mkv/ts…）
        }
        return "响应不是媒体清单: " + abbrev(text);
    }

    /**
     * MP4/ISOBMFF：前 8 字节是 [4字节盒子长度][ftyp]。
     * 贝乐虎这类源直接吐 .m4a/.mp4，头是 {@code ftypisom} —— 全是可打印字符，
     * 不单独认就会被 looksLikeText 当成文本、再被"不是媒体清单"误杀。
     */
    private static boolean isMp4Head(byte[] head) {
        if (head == null || head.length < 8) {
            return false;
        }
        return head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p';
    }

    /**
     * 正片再短也不至于这么短。低于这个时长的基本可以断定不是正片 ——
     * 源站配额用尽时会拿一段十几秒的提示片顶上，文件本身完全合法：
     * 200 / video/mp4 / 3.8MB / 16秒，状态码、类型、大小全都对，
     * 只看这些探活照样判「可用」，点开播 16 秒就到头。
     */
    private static final long MIN_EPISODE_SECONDS = 30;

    /** 找 moov 时取多少字节：正常 moov 几十 KB，256KB 富余很多。 */
    private static final int MP4_MOOV_BYTES = 256 * 1024;

    /**
     * MP4 时长短得不像正片时返回一句提醒，否则返回 null。
     *
     * <p>这句提醒<b>不判死</b> —— 时长短不代表放不出来，标红让用户自己决定要不要试。
     * 读不出时长也一律返回 null：没读到 moov 只说明这次没读到，不等于片子有问题，
     * 误标一条能播的线比漏标更糟。
     */
    private String probeMp4TooShort(String url, Map<String, String> headers, byte[] head) {
        double seconds = mp4DurationSeconds(head);
        if (seconds < 0) {
            // moov 不在头里就是压在文件尾（没开 faststart），补抓末尾这一段。
            seconds = mp4DurationSeconds(fetchRange(url, headers, "bytes=-" + MP4_MOOV_BYTES));
        }
        if (seconds < 0 || seconds >= MIN_EPISODE_SECONDS) {
            return null;
        }
        return String.format(java.util.Locale.ROOT,
                "媒体时长仅 %.0f 秒，疑似源站占位片而非正片", seconds);
    }

    /**
     * 带 Range 取一段字节找 moov，而不是整段下载 —— 一部电影几百 MB，
     * 探针不该为了一次时长判断把它拉完。
     *
     * <p>服务器不认 Range 会回 200 从头给，那就只读到 512KB 为止再掐断连接；
     * 读到的其实是我们已经看过的头部，moov 找不到就当读不出，不影响判定。
     */
    private byte[] fetchRange(String url, Map<String, String> headers, String range) {
        java.io.InputStream body = null;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .header("Range", range);
            if (headers != null) {
                headers.forEach((k, v) -> {
                    if (StringUtils.hasText(k) && v != null && !"Range".equalsIgnoreCase(k)) {
                        builder.header(k, v);
                    }
                });
            }
            if (headers == null || !headers.containsKey("User-Agent")) {
                builder.header("User-Agent", "okhttp/3.15");
            }
            HttpResponse<java.io.InputStream> response = PROBE_CLIENT.send(
                    builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            body = response.body();
            if (status < 200 || status >= 400) {
                return new byte[0];
            }
            return readHead(body, MP4_MOOV_BYTES * 2);
        } catch (Exception ex) {
            return new byte[0];
        } finally {
            closeQuietly(body);
        }
    }

    /**
     * 从一段 MP4 字节里读 mvhd 的总时长（秒）；找不到 moov/mvhd 或值不合理返回 -1。
     *
     * <p>必须先定位 moov 再在里面找 mvhd —— mdat 的视频数据里撞出 "mvhd"
     * 四个字节并不罕见，裸搜会把随机数据当成时长表。
     */
    private static double mp4DurationSeconds(byte[] buf) {
        int moov = indexOfFourCc(buf, "moov", 0);
        if (moov < 0) {
            return -1;
        }
        int mvhd = indexOfFourCc(buf, "mvhd", moov);
        if (mvhd < 0) {
            return -1;
        }
        int o = mvhd + 4;   // fourcc 之后是 FullBox：version(1) + flags(3)
        if (o + 20 > buf.length) {
            return -1;
        }
        long timescale;
        long duration;
        if ((buf[o] & 0xFF) == 1) {
            if (o + 32 > buf.length) {
                return -1;
            }
            timescale = readUInt32(buf, o + 20);
            duration = readUInt64(buf, o + 24);
        } else {
            timescale = readUInt32(buf, o + 12);
            duration = readUInt32(buf, o + 16);
        }
        if (timescale <= 0 || duration <= 0 || duration == 0xFFFFFFFFL) {
            return -1;   // 全 1 表示时长未知，不是「太短」
        }
        return (double) duration / timescale;
    }

    private static int indexOfFourCc(byte[] buf, String fourCc, int from) {
        if (buf == null) {
            return -1;
        }
        byte[] pat = fourCc.getBytes(StandardCharsets.US_ASCII);
        for (int i = Math.max(from, 0); i <= buf.length - pat.length; i++) {
            int j = 0;
            while (j < pat.length && buf[i + j] == pat[j]) {
                j++;
            }
            if (j == pat.length) {
                return i;
            }
        }
        return -1;
    }

    private static long readUInt32(byte[] b, int i) {
        return ((long) (b[i] & 0xFF) << 24) | ((b[i + 1] & 0xFF) << 16)
                | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
    }

    private static long readUInt64(byte[] b, int i) {
        return (readUInt32(b, i) << 32) | readUInt32(b, i + 4);
    }

    /** 前 512 字节里可打印字符占多数，就当是文本。 */
    private static boolean looksLikeText(byte[] head) {
        int n = Math.min(head.length, 512);
        int printable = 0;
        for (int i = 0; i < n; i++) {
            int b = head[i] & 0xFF;
            if (b == '\t' || b == '\n' || b == '\r' || (b >= 0x20 && b < 0x7F)) {
                printable++;
            }
        }
        return printable * 4 >= n * 3;
    }

    private static String abbrev(String s) {
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= 60 ? one : one.substring(0, 60) + "…";
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Exception ignore) {
            // 关不掉就算了，别让探测失败变成异常
        }
    }

    /**
     * 从 play 结果里取播放地址。
     *
     * <p>{@code url} 有两种形态，只认字符串会把一整批示例源判成"播放地址为空"：
     * <ul>
     *   <li>字符串：{@code "https://…/index.m3u8"}</li>
     *   <li>数组：{@code ["蓝光", "https://…/index.m3u8"]} —— 线路名 + 真实地址，
     *       金牌影视、ACFun 这类 spider 源就是这种，
     *       {@code asText()} 对数组节点返回空串，于是全被误判成死的。</li>
     * </ul>
     */
    public static String extractPlayUrl(JsonNode play) {
        if (play == null) {
            return "";
        }
        JsonNode node = play.path("url");
        if (node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText("");
        }
        if (node.isArray() && node.size() > 0) {
            // 从后往前找像地址的元素，取不到就退而拿最后一个
            for (int i = node.size() - 1; i >= 0; i--) {
                JsonNode n = node.get(i);
                if (n != null && n.isTextual()) {
                    String v = n.asText("");
                    if (v.contains("/") && v.contains("://")) {
                        return v;
                    }
                }
            }
            JsonNode last = node.get(node.size() - 1);
            return last != null && last.isTextual() ? last.asText("") : "";
        }
        if (node.isObject()) {
            String v = node.path("url").asText("");
            return StringUtils.hasText(v) ? v : node.path("playUrl").asText("");
        }
        return "";
    }

    /**
     * 抓一个裸 URL 的原始字节，给"播放页解析"用：不少采集站的 vod_play_url 给的是
     * 播放页地址而不是媒体直链，需要把页面里的 m3u8/mp4 抠出来。跟 request() 不同，
     * 它不做站点 api 拼接，失败一律返回空数组，不抛异常。
     */
    public byte[] fetchRaw(String url) {
        return fetchRaw(url, null);
    }

    /**
     * 同上，但可以带自定义请求头。腾讯的 getinfo 不带 Referer 会回一份空壳 JSON，
     * UA 也认浏览器那套，所以得能覆盖默认的 okhttp。
     */
    public byte[] fetchRaw(String url, Map<String, String> headers) {
        if (!StringUtils.hasText(url)) {
            return new byte[0];
        }
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "okhttp/3.15")
                    .header("Accept", "text/html,application/xhtml+xml,*/*")
                    .timeout(Duration.ofSeconds(15))
                    .GET();
            if (headers != null) {
                headers.forEach((k, v) -> {
                    if (StringUtils.hasText(k) && v != null) {
                        builder.header(k, v);
                    }
                });
            }
            HttpResponse<byte[]> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() >= 200 && response.statusCode() < 300 && response.body() != null) {
                return response.body();
            }
        } catch (Exception ignore) {
            // 播放页抓不到就保持原地址，交给上层决定
        }
        return new byte[0];
    }

    private byte[] doGet(URI uri) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .header("User-Agent", "okhttp/3.15")
                    .header("Accept", "application/json,text/plain,*/*")
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                byte[] body = response.body();
                if (body != null && body.length > MAX_RESPONSE_BYTES) {
                    throw new IllegalStateException("远端响应过大: " + body.length + " bytes (max " + MAX_RESPONSE_BYTES + ")");
                }
                return body == null ? new byte[0] : body;
            }
            throw new UpstreamException("远端请求失败, status=" + response.statusCode(), response.statusCode());
        } catch (UpstreamException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new UpstreamException("远端请求失败: " + ex.getMessage(), 0);
        }
    }
}
