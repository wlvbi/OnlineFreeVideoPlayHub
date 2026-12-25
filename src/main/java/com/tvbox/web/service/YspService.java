package com.tvbox.web.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 央视频（CCTV 官方）直播地址解析。
 *
 * <p>公开的 m3u 列表里央视那几条基本都是死的：中转站边缘 502、限速到 10KB/s、
 * 或者干脆只有音频轨（黑屏有声）。央视频自己的信息服务接口能换到官方 CDN 的
 * 1080P 地址，但地址带票，<b>一张票只够取 2~3 次清单</b>，取多了就 403，
 * 所以这里每次要清单都重新换一张票，不做长期缓存。
 *
 * <p>调用方约定：m3u 里写成 {@code ysp:cctv1} 这样的引用，
 * {@link #isYsp(String)} 判定、{@link #fetchManifest(String)} 取清单。
 * 清单里的分片行是相对路径，由 {@code JarSpiderService.rewriteManifestSegments}
 * 按返回的播放地址当基准改写成 {@code /proxy?url=…}，所以这里只负责出清单正文
 * 和那个基准地址。
 *
 * <p>实测（2026-12-23）：CCTV-1 分片 1920×1080 H.264 + AAC，2.37MB / 284ms
 * ≈ 8MB/s；清单接口 UA 必须是 {@code qqlive}，清单本身必须带
 * {@code Referer: https://live.cctv.cn/}（只给 UA 不给 Referer 会回 200 但正文
 * 不是 #EXTM3U）。
 */
public final class YspService {

    private static final Logger log = LoggerFactory.getLogger(YspService.class);

    private static final String PREFIX = "ysp:";

    private static final int PLATFORM = 4330403;
    private static final String APP_VERSION = "V8.22.1035.3031";
    private static final String INFO_URL = "https://bkliveinfo.ysp.cctv.cn/";

    private static final byte[] TEA_KEY = hex("59b2f7cf725ef43c34fdd7c123411ed3");
    private static final byte[] GUARD_KEY = hex("110DBEC10C23E7D2E56A1CAD6914EF1B");
    private static final byte[] XOR_KEY = new byte[]{
            (byte) 132, 46, (byte) 237, 8, (byte) 240, 102, (byte) 230, (byte) 234,
            72, (byte) 180, (byte) 202, (byte) 169, (byte) 145, (byte) 237, 111, (byte) 243};
    private static final byte[] GUARD_XOR = new byte[]{
            (byte) 179, (byte) 201, 83, (byte) 160, 105, 19, (byte) 173, 77};

    private static final String VCODEC_CAP = Base64.getEncoder()
            .encodeToString("H(30:1080,60:1080|30:1080,60:1080)".getBytes(StandardCharsets.US_ASCII));

    private static final String INFO_UA = "qqlive";
    private static final String HLS_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String HLS_REFERER = "https://live.cctv.cn/";

    /** slug -> {cnlid, livepid, defn}。defn：fhd=1080P / shd=720P。 */
    private static final Map<String, String[]> CHANNELS = new LinkedHashMap<>();

    static {
        // 央视
        put("cctv1", "2024078201", "600001859", "fhd");
        put("cctv2", "2024075401", "600001800", "fhd");
        put("cctv3", "2024068501", "600001801", "fhd");
        put("cctv4", "2029797101", "600001814", "fhd");
        put("cctv5", "2024078401", "600001818", "fhd");
        put("cctv5p", "2024078001", "600001817", "fhd");
        put("cctv6", "2013693901", "600108442", "fhd");
        put("cctv7", "2024072001", "600004092", "fhd");
        put("cctv8", "2029793001", "600001803", "fhd");
        put("cctv9", "2024078601", "600004078", "fhd");
        put("cctv10", "2024078701", "600001805", "fhd");
        put("cctv11", "2027248701", "600001806", "fhd");
        put("cctv12", "2027248801", "600001807", "fhd");
        put("cctv13", "2029797201", "600001811", "fhd");
        put("cctv14", "2027248901", "600001809", "fhd");
        put("cctv15", "2027249001", "600001815", "fhd");
        put("cctv16", "2027249101", "600098637", "fhd");
        put("cctv17", "2027249401", "600001810", "fhd");
        // 三个剧场只认 720P，报 fhd 会被回 iretcode=25「无登录信息」
        put("cctvfyjc", "2025637103", "600099658", "shd");
        put("cctvdyjc", "2026874203", "600099655", "shd");
        put("cctvhjjc", "2026874303", "600099620", "shd");
        // CGTN
        put("cgtn", "2024181701", "600014550", "fhd");
        put("cgtndoc", "2024182301", "600084781", "fhd");
        // 卫视
        put("bjws", "2024052703", "600002309", "fhd");
        put("jsws", "2024171103", "600002521", "fhd");
        put("dfws", "2024054503", "600002483", "fhd");
        put("zjws", "2024054703", "600002520", "fhd");
        put("hnws", "2024054803", "600002475", "fhd");
        put("hbws", "2024171203", "600002508", "fhd");
        put("gdws", "2024060903", "600002485", "fhd");
        put("gxws", "2024060703", "600002509", "fhd");
        put("hljws", "2029797003", "600002498", "fhd");
        put("hainanws", "2024055603", "600002506", "fhd");
        put("cqws", "2024061103", "600002531", "fhd");
        put("szws", "2024061303", "600002481", "fhd");
        put("scws", "2024061403", "600002516", "fhd");
        put("henanws", "2029797303", "600002525", "fhd");
        put("dnws", "2024061503", "600002484", "fhd");
        put("gzws", "2024061603", "600002490", "fhd");
        put("jxws", "2024061703", "600002503", "fhd");
        put("lnws", "2024171303", "600002505", "fhd");
        put("ahws", "2024171403", "600002532", "fhd");
        put("hebws", "2024171503", "600002493", "fhd");
        put("sdws", "2029787903", "600002513", "fhd");
        put("tjws", "2019927003", "600152137", "fhd");
        put("jlws", "2025561503", "600190405", "fhd");
        put("saxws", "2029795103", "600190400", "fhd");
        put("nxws", "2025608503", "600190737", "fhd");
        put("nmgws", "2025561203", "600190401", "fhd");
        put("ynws", "2025561303", "600190402", "fhd");
        put("shanxiws", "2025560803", "600190407", "fhd");
        put("gsws", "2025561703", "600190408", "fhd");
        put("qhws", "2025559103", "600190406", "fhd");
        put("xizangws", "2025558003", "600190403", "fhd");
        put("xjws", "2019927403", "600152138", "fhd");
    }

    private static void put(String slug, String cnlid, String livepid, String defn) {
        CHANNELS.put(slug, new String[]{cnlid, livepid, defn});
    }

    /** 清单正文 + 分片改写用的基准地址。 */
    public record Manifest(String playUrl, String body) {
    }

    private static final SecureRandom RND = new SecureRandom();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /**
     * 同一张票只够取两三次清单，重复取就 403。短缓存把「播放器 + 探活同时来」
     * 这种并发压成一次上游请求，又不至于让票过期。
     *
     * <p>10 秒而不是更短：hls.js 按 {@code TARGETDURATION:7} 大约每 3.5~7 秒就要一次
     * 清单，缓存 6 秒等于<b>几乎每次都真去换票</b>，探测 + 播放叠起来很容易把出口打进
     * 上游限流（实测一限就是全线 403）。10 秒能挡掉一大半，而直播窗口本身有 17 秒，
     * 留给播放器的时间还够。
     */
    private static final long MANIFEST_TTL_MS = 10_000L;

    /**
     * 刷新失败时最多还能把缓存发多久。
     *
     * <p>清单本身只有 3 条分片、每条约 5.9 秒，**整个直播窗口就 17 秒左右**。发一份
     * 老清单，播放器会把它手里的分片全放完（实测就是卡在 00:16）然后停住 —— 不报错、
     * 不换源，比直接失败难查得多。所以只容忍一次抖动，超过就返回 null 让调用方回 404，
     * 走播放器的报错 + 看门狗换源那条路。
     */
    private static final long STALE_SERVE_MS = 16_000L;

    /**
     * 清单 403/429 之后的冷却。以前这里不但不冷却，还把 {@code infoBlockedUntilMs}
     * 清零鼓励立刻重试 —— 结果是播放器每 3.5 秒敲一次、探活每 5 秒敲一次，
     * 上游限流被越敲越死，全线 403 永远好不了。冷却期内直接发旧清单（或 404），
     * 让上游的罚期自然过去。
     */
    private static final long MANIFEST_BACKOFF_MS = 15_000L;
    private static volatile long manifestBlockedUntilMs;

    private static final Map<String, Manifest> MANIFEST_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_FETCH_MS = new ConcurrentHashMap<>();

    /**
     * 上一次失败原因，给探活接口用。前端那句「当前源已失效（ysp）」里的 ysp 就是这么来的 ——
     * 用户要靠它分清「网络延迟」还是「真的报错」，一个代号什么都说明不了，
     * 得是「清单403 源站拒绝」这种能直接读出结论的话。只用于显示，没有任何地方拿它做判断。
     */
    private static final Map<String, String> LAST_ERROR = new ConcurrentHashMap<>();

    /** {@code ysps:} 引用上次失败的原因，没失败过返回空串。 */
    public static String lastError(String ref) {
        if (!isYsp(ref)) {
            return "";
        }
        String why = LAST_ERROR.get(slugOf(ref));
        return why == null ? "" : why;
    }

    private static void markError(String slug, String why) {
        LAST_ERROR.put(slug, why);
    }
    private static volatile long lastInfoAtMs;
    private static volatile long infoBlockedUntilMs;

    private YspService() {
    }

    public static boolean isYsp(String ref) {
        return ref != null && ref.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
    }

    public static String slugOf(String ref) {
        if (!isYsp(ref)) {
            return "";
        }
        return ref.substring(PREFIX.length()).trim().toLowerCase(Locale.ROOT);
    }

    public static boolean supports(String ref) {
        return CHANNELS.containsKey(slugOf(ref));
    }

    /**
     * 取一份可直接交给播放器的清单。分片行是相对路径，调用方拿 {@link Manifest#playUrl()}
     * 当基准改写成 {@code /proxy?url=…}。
     *
     * @return 失败返回 {@code null}，由调用方决定报什么错
     */
    public static Manifest fetchManifest(String ref) {
        String slug = slugOf(ref);
        if (!CHANNELS.containsKey(slug)) {
            log.warn("[YSP] 未知频道引用 {}", ref);
            return null;
        }
        Manifest cached = MANIFEST_CACHE.get(slug);
        if (cached != null && System.currentTimeMillis() - cachedAt(slug) < MANIFEST_TTL_MS) {
            return cached;
        }
        if (System.currentTimeMillis() < manifestBlockedUntilMs) {
            // 上游刚拒过，别再一条条敲 —— 敲得越勤罚期越长。冷却期内发旧清单，
            // 老到放不出去了就 404，让播放器切到能用的源。
            return serveStale(cached, slug, "清单403 冷却中");
        }

        long now = System.currentTimeMillis();
        // 上游按出口限流，两次取票之间给个最小间隔，别把探活的并发全砸过去
        synchronized (YspService.class) {
            long wait = lastInfoAtMs + 250 - now;
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return serveStale(cached, slug, "等待取票间隔时被中断");
                }
            }
            if (System.currentTimeMillis() < infoBlockedUntilMs) {
                // 取票接口在罚期：拿不到新清单。以前这里无条件回旧清单、一个字都不打，
                // 结果就是播放器放完 17 秒后干等，日志里干干净净，查都查不到。
                return serveStale(cached, slug, "取票接口冷却中");
            }
            lastInfoAtMs = System.currentTimeMillis();
        }

        String playUrl;
        try {
            playUrl = resolvePlayUrl(slug);
        } catch (Exception ex) {
            log.warn("[YSP] 换票失败 slug={} : {}", slug, ex.getMessage());
            return serveStale(cached, slug, "换票失败");
        }
        if (playUrl == null) {
            log.warn("[YSP] 换票没给地址 slug={}", slug);
            return serveStale(cached, slug, "换票没给地址");
        }

        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(playUrl))
                        .header("User-Agent", HLS_UA)
                        .header("Referer", HLS_REFERER)
                        .header("Accept", "application/vnd.apple.mpegurl,application/json,*/*")
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
                String body = new String(resp.body(), StandardCharsets.UTF_8);
                if (resp.statusCode() == 403 || resp.statusCode() == 429) {
                    // 冷却而不是立刻重试：以前这里把 infoBlockedUntilMs 清零、下一轮
                    // 马上再来一次，等于拿头撞墙，限流永远出不来。
                    manifestBlockedUntilMs = System.currentTimeMillis() + MANIFEST_BACKOFF_MS;
                    infoBlockedUntilMs = 0;
                    // 把票打出来：同一个地址换一个出口再打一次，就能分清是「出口被限流」
                    // 还是「这张票本身被拒」—— 光有状态码区分不了这两件事。
                    log.warn("[YSP] 清单 {} slug={}（冷却 {}s）url={}", resp.statusCode(), slug,
                            MANIFEST_BACKOFF_MS / 1000, playUrl);
                    log.warn("[YSP] 被拒响应 slug={} head={}", slug,
                            body.substring(0, Math.min(120, body.length())).replace('\n', ' '));
                    return serveStale(cached, slug, "清单403 · 源站拒绝");
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300 || !body.contains("#EXTM3U")) {
                    log.warn("[YSP] 清单异常 slug={} status={} head={}", slug, resp.statusCode(),
                            body.substring(0, Math.min(80, body.length())).replace('\n', ' '));
                    return serveStale(cached, slug, "清单" + resp.statusCode());
                }
                Manifest manifest = new Manifest(playUrl, body);
                MANIFEST_CACHE.put(slug, manifest);
                LAST_FETCH_MS.put(slug, System.currentTimeMillis());
                LAST_ERROR.remove(slug);
                return manifest;
            } catch (IOException ex) {
                // 上游掐连接（"fixed content-length: N, bytes received: 0"）是瞬时的，
                // 播放器每 3~6 秒就要一次清单，重试一次比直接发旧清单划算得多。
                log.warn("[YSP] 取清单失败 slug={} ({}/2) : {}", slug, attempt, ex.getMessage());
                if (attempt < 2) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return serveStale(cached, slug, "重试等待时被中断");
                    }
                }
            } catch (Exception ex) {
                log.warn("[YSP] 取清单失败 slug={} : {}", slug, ex.getMessage());
                return serveStale(cached, slug, "清单连不上（网络）");
            }
        }
        return serveStale(cached, slug, "清单连不上（网络）");
    }

    /**
     * 刷新失败时的兜底：缓存还够新鲜就再发一次，太老就返回 {@code null} 让调用方回 404。
     *
     * <p>以前是<b>无条件</b>回旧清单，而且冷却期、没给地址、清单 403 这三条路一个字都不打
     * （403 那条还是 debug）。后果是清单永远冻在第一次成功的那一版，播放器放完手里的
     * 分片就卡住，不报错也不换源，日志还干干净净。
     */
    private static Manifest serveStale(Manifest cached, String slug, String why) {
        markError(slug, why);
        if (cached == null) {
            log.warn("[YSP] 没有可用清单 slug={} ({})", slug, why);
            return null;
        }
        long age = System.currentTimeMillis() - cachedAt(slug);
        if (age > STALE_SERVE_MS) {
            log.warn("[YSP] 清单太老不发了 slug={} age={}ms ({}) —— 回 404 让播放器换源", slug, age, why);
            return null;
        }
        log.warn("[YSP] 刷新失败，沿用缓存 slug={} age={}ms ({})", slug, age, why);
        return cached;
    }

    private static long cachedAt(String slug) {
        Long at = LAST_FETCH_MS.get(slug);
        return at == null ? 0L : at;
    }

    /** 换一张播放地址票。地址有时效，这里每次都是新票，不做跨请求复用。 */
    private static String resolvePlayUrl(String slug) throws Exception {
        String[] channel = CHANNELS.get(slug);
        String cnlid = channel[0];
        String livepid = channel[1];
        String defn = channel[2];

        Map<String, String> token = makeCkey(cnlid);
        StringBuilder query = new StringBuilder();
        appendQuery(query, "atime", "120");
        appendQuery(query, "livepid", livepid);
        appendQuery(query, "cnlid", cnlid);
        appendQuery(query, "appVer", APP_VERSION);
        appendQuery(query, "app_version", "300090");
        appendQuery(query, "caplv", "1");
        appendQuery(query, "cmd", "2");
        appendQuery(query, "defn", defn);
        appendQuery(query, "device", "iPhone");
        appendQuery(query, "encryptVer", "4.2");
        appendQuery(query, "getpreviewinfo", "0");
        appendQuery(query, "hevclv", "0");
        appendQuery(query, "lang", "zh-Hans_CN");
        appendQuery(query, "livequeue", "0");
        appendQuery(query, "logintype", "1");
        appendQuery(query, "nettype", "1");
        appendQuery(query, "newnettype", "1");
        appendQuery(query, "newplatform", String.valueOf(PLATFORM));
        appendQuery(query, "platform", String.valueOf(PLATFORM));
        appendQuery(query, "sdtfrom", "v3021");
        appendQuery(query, "spacode", "23");
        appendQuery(query, "spaudio", "1");
        appendQuery(query, "spdemuxer", "6");
        appendQuery(query, "spdrm", "2");
        appendQuery(query, "spdynamicrange", "1");
        appendQuery(query, "spflv", "1");
        appendQuery(query, "spflvaudio", "1");
        appendQuery(query, "sphdrfps", "60");
        appendQuery(query, "sphttps", "1");
        appendQuery(query, "spvcode", VCODEC_CAP);
        appendQuery(query, "spvideo", "4");
        appendQuery(query, "stream", "1");
        appendQuery(query, "system", "1");
        appendQuery(query, "sysver", "ios18.2.1");
        appendQuery(query, "uhd_flag", "0");
        appendQuery(query, "cKey", token.get("cKey"));
        appendQuery(query, "guid", token.get("guid"));
        appendQuery(query, "fntick", token.get("ts"));
        appendQuery(query, "flowid", token.get("flowId"));
        appendQuery(query, "playbacktime", "0");

        HttpRequest request = HttpRequest.newBuilder(URI.create(INFO_URL + "?" + query))
                .header("User-Agent", INFO_UA)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 403 || resp.statusCode() == 429) {
            // 出口被限：冷却一会再试，别一条条频道接着敲把罚期续长
            infoBlockedUntilMs = System.currentTimeMillis() + 30_000L;
            throw new IllegalStateException("取票接口 " + resp.statusCode());
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("取票接口 HTTP " + resp.statusCode());
        }
        String json = resp.body();
        int code = intField(json, "iretcode", -1);
        if (code == 8) {
            // 节目切换空档，隔一下原地再来一次
            Thread.sleep(400);
            resp = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            json = resp.body();
            code = intField(json, "iretcode", -1);
        }
        if (code != 0) {
            throw new IllegalStateException("iretcode=" + code);
        }
        String playUrl = stringField(json, "playurl");
        if (playUrl == null || playUrl.isBlank()) {
            playUrl = firstUrlAfter(json, "backurl_list");
        }
        if (playUrl == null || playUrl.isBlank()) {
            throw new IllegalStateException("接口没有给出地址");
        }
        return playUrl;
    }

    /** 备用线路是对象数组 {@code [{"url":"…"}]}，只取其中第一个 http 地址。 */
    private static String firstUrlAfter(String json, String key) {
        int at = json.indexOf("\"" + key + "\"");
        if (at < 0) {
            return null;
        }
        int from = json.indexOf("http", at);
        if (from < 0) {
            return null;
        }
        // 取到收尾引号为止：URL 里可能带着 & 这类转义，按字符猜终止位置会被
        // 反斜杠截断。
        int end = json.indexOf('"', from);
        if (end < 0) {
            end = json.length();
        }
        return unescapeJson(json.substring(from, end));
    }

    private static void appendQuery(StringBuilder sb, String key, String value) {
        if (sb.length() > 0) {
            sb.append('&');
        }
        sb.append(java.net.URLEncoder.encode(key, StandardCharsets.UTF_8))
                .append('=')
                .append(java.net.URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ //
    // 请求键值构造
    // ------------------------------------------------------------------ //

    private static Map<String, String> makeCkey(String channelId) {
        long ts = System.currentTimeMillis() / 1000L;
        String guid = randomHex(16);
        String guard = makeGuard(ts, guid);
        String uid = randomHex(4).toUpperCase(Locale.ROOT);

        byte[] body = concat(
                hex("0000004200000004000004d2"),
                be32(PLATFORM),
                be32(0),
                be32((int) ts),
                lp("dcgh"),
                lp("_zj1A5Gh6QYcxWjIUGos2w=="),
                lp(APP_VERSION),
                lp(channelId),
                lp(guid),
                be32(1),
                be32(1),
                lp(uid),
                lp("nil"),
                lp("57eab0c4-2c58-44c6-8ae9-dd2757525dc5"),
                lp("nil"),
                lp("v0.1.000"),
                lp("com.cctv.yangshipin.app.iphone"),
                lp(String.valueOf(PLATFORM)),
                lp("ex_json_bus"),
                lp("ex_json_vs"),
                lp(guard));

        byte[] packet = concat(be16(body.length), body);
        // 第 18..22 字节是包内校验位：先按整包原样算，再回填
        int sum = checksum(packet);
        packet[18] = (byte) (sum >>> 24);
        packet[19] = (byte) (sum >>> 16);
        packet[20] = (byte) (sum >>> 8);
        packet[21] = (byte) sum;

        byte[] enc = concat(encryptPacket(packet, TEA_KEY), be32(checksum(packet)));
        String b64 = Base64.getEncoder().encodeToString(xor(enc, XOR_KEY))
                .replace('+', '_')
                .replace('/', '-');
        while (b64.endsWith("=")) {
            b64 = b64.substring(0, b64.length() - 1);
        }

        Map<String, String> out = new LinkedHashMap<>();
        out.put("cKey", "--01" + b64);
        out.put("guid", guid);
        out.put("ts", String.valueOf(ts));
        out.put("flowId", randomHex(16).toUpperCase(Locale.ROOT) + "_" + PLATFORM);
        return out;
    }

    private static String makeGuard(long ts, String guid) {
        byte[] body = concat(
                be32((int) ts),
                lp(tail(guid)),
                lp(tail("null")),
                lp(tail("null")),
                lp("-1"));
        byte[] plain = lpBytes(body);
        byte[] enc = concat(encryptPacket(plain, GUARD_KEY), be32(checksum(plain)));
        return hexUpper(xor(enc, GUARD_XOR));
    }

    private static String tail(String value) {
        return value != null && value.length() >= 5 ? value.substring(value.length() - 5) : "";
    }

    private static byte[] encryptPacket(byte[] data, byte[] key) {
        int pad = (8 - ((data.length + 10) % 8)) % 8;
        byte[] plain = new byte[1 + pad + 2 + data.length + 7];
        int o = 0;
        plain[o++] = (byte) ((RND.nextInt(256) & 0xF8) | pad);
        for (int i = 0; i < pad; i++) {
            plain[o++] = (byte) RND.nextInt(256);
        }
        for (int i = 0; i < 2; i++) {
            plain[o++] = (byte) RND.nextInt(256);
        }
        System.arraycopy(data, 0, plain, o, data.length);

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(plain.length + 8);
        byte[] prevPlain = new byte[8];
        byte[] prevCipher = new byte[8];
        for (int off = 0; off < plain.length; off += 8) {
            byte[] mixed = new byte[8];
            for (int i = 0; i < 8; i++) {
                mixed[i] = (byte) (plain[off + i] ^ prevCipher[i]);
            }
            byte[] block = encryptBlock(mixed, key);
            byte[] cipher = new byte[8];
            for (int i = 0; i < 8; i++) {
                cipher[i] = (byte) (block[i] ^ prevPlain[i]);
            }
            out.write(cipher, 0, 8);
            prevPlain = mixed;
            prevCipher = cipher;
        }
        return out.toByteArray();
    }

    /** 16 轮分组编码，大端序。 */
    private static byte[] encryptBlock(byte[] block, byte[] key) {
        int y = readU32(block, 0);
        int z = readU32(block, 4);
        int k0 = readU32(key, 0);
        int k1 = readU32(key, 4);
        int k2 = readU32(key, 8);
        int k3 = readU32(key, 12);
        long total = 0;
        for (int i = 0; i < 16; i++) {
            total = (total + 2654435769L) & 0xFFFFFFFFL;
            int t = (int) total;
            y = y + (((z << 4) + k0) ^ (z + t) ^ ((z >>> 5) + k1));
            z = z + (((y << 4) + k2) ^ (y + t) ^ ((y >>> 5) + k3));
        }
        return concat(be32(y), be32(z));
    }

    /** 滚动校验：v = 131*v + b，取 31 位。 */
    private static int checksum(byte[] buf) {
        int v = 0;
        for (byte b : buf) {
            v = (int) ((131L * v + (b & 0xFF)) & 0x7FFFFFFFL);
        }
        return v;
    }

    private static byte[] xor(byte[] data, byte[] key) {
        byte[] out = new byte[data.length];
        for (int i = 0; i < data.length; i++) {
            out[i] = (byte) (data[i] ^ key[i % key.length]);
        }
        return out;
    }

    private static byte[] lp(String text) {
        return lpBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] lpBytes(byte[] raw) {
        byte[] out = new byte[2 + raw.length];
        out[0] = (byte) (raw.length >>> 8);
        out[1] = (byte) raw.length;
        System.arraycopy(raw, 0, out, 2, raw.length);
        return out;
    }

    private static byte[] be16(int v) {
        return new byte[]{(byte) (v >>> 8), (byte) v};
    }

    private static byte[] be32(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static int readU32(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24) | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8) | (buf[off + 3] & 0xFF);
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) {
            len += p.length;
        }
        byte[] out = new byte[len];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }

    private static String randomHex(int bytes) {
        byte[] raw = new byte[bytes];
        RND.nextBytes(raw);
        return hexLower(raw);
    }

    private static byte[] hex(String text) {
        String clean = text.trim();
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String hexLower(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String hexUpper(byte[] data) {
        return hexLower(data).toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ //
    // 返回 JSON 的极简读取（只为少引一个依赖，字段都是扁平的）
    // ------------------------------------------------------------------ //

    private static int intField(String json, String key, int fallback) {
        String value = stringField(json, key);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String stringField(String json, String key) {
        String pattern = "\"" + key + "\"";
        int at = json.indexOf(pattern);
        if (at < 0) {
            return null;
        }
        int colon = json.indexOf(':', at + pattern.length());
        if (colon < 0) {
            return null;
        }
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length()) {
            return null;
        }
        if (json.charAt(i) != '"') {
            int end = i;
            while (end < json.length() && ",}] \r\n\t".indexOf(json.charAt(end)) < 0) {
                end++;
            }
            return json.substring(i, end);
        }
        StringBuilder raw = new StringBuilder();
        for (int j = i + 1; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '\\' && j + 1 < json.length()) {
                raw.append(c).append(json.charAt(++j));
                continue;
            }
            if (c == '"') {
                break;
            }
            raw.append(c);
        }
        return unescapeJson(raw.toString());
    }

    /**
     * 解掉 JSON 字符串里的转义。
     *
     * <p>上游把 {@code playurl} 里的 {@code &} 写成 {@code &}，不还原的话拼出来的
     * URI 里带着字面反斜杠，{@code URI.create} 直接报「Illegal character in query」——
     * 换票成功、取清单却一直失败，日志里只看得到这一句。
     */
    private static String unescapeJson(String raw) {
        if (raw.indexOf('\\') < 0) {
            return raw;
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= raw.length()) {
                out.append(c);
                continue;
            }
            char next = raw.charAt(++i);
            switch (next) {
                case 'u' -> {
                    if (i + 4 < raw.length()) {
                        try {
                            out.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (NumberFormatException ex) {
                            out.append('u');
                        }
                    } else {
                        out.append('u');
                    }
                }
                case 'n' -> out.append('\n');
                case 't' -> out.append('\t');
                case 'r' -> out.append('\r');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                default -> out.append(next);   // \" \\ \/ 等
            }
        }
        return out.toString();
    }

    /** 给测试/诊断用：把当前缓存状态打出来。 */
    public static String describe() {
        return "ysp channels=" + CHANNELS.size() + " cached=" + MANIFEST_CACHE.size();
    }
}
