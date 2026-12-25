package com.tvbox.web.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 腾讯视频播放页 → 媒体直链。
 *
 * <p>腾讯的官源 spider（drpy 规则 {@code 腾云驾雾/7294.js}）的 {@code lazy} 只会去问
 * {@code 127.0.0.1:9978/proxy?do=seachdanmu&go=getuserjx} —— 那是 TVBox 安卓壳自己的本地服务，
 * 网页端没有，于是永远走 else 分支，把 {@code v.qq.com/x/cover/…/vid.html} 这个 HTML 页原样
 * 当播放地址返回（{@code jx:1}）。Plyr 拿到 HTML 只会黑屏。
 *
 * <p>这里补上那一步：从播放页 URL 里取出 vid，调 {@code h5vv.video.qq.com/getinfo} 拿到
 * {@code vl.vi[0].fn} + {@code ul.ui[0].url}，再拼上 {@code fvkey} 才是真正的直链。
 * <b>少了 {@code ?vkey=} 会被 CDN 以 {@code TencentMovieError: lego get uri failed / Error -9}
 * 挡掉（403）</b>，光拼 {@code url+fn} 是放不了的。
 *
 * <p>解不出来一律返回 null，调用方保持原样，不影响其它源。
 */
@Service
public class TencentPlayResolver {

    private static final Logger log = LoggerFactory.getLogger(TencentPlayResolver.class);

    /** https://v.qq.com/x/cover/<cid>/<vid>.html —— 取最后一段的 vid。 */
    private static final Pattern COVER_PAGE = Pattern.compile(
            "https?://(?:[a-z0-9-]+\\.)?qq\\.com/[^\\s\"']*/([^/?#]+)\\.html(?:[?#]|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern VID_QUERY = Pattern.compile(
            "[?&]vid=([0-9A-Za-z]+)", Pattern.CASE_INSENSITIVE);

    private static final String GETINFO =
            "https://h5vv.video.qq.com/getinfo?vids=%s&platform=101001&charge=0&otype=json"
                    + "&defnpri=2&sdtfrom=v1101&defsrc=2&_qv_=v1403";

    private final HttpSourceService httpSourceService;
    private final ObjectMapper objectMapper;

    public TencentPlayResolver(HttpSourceService httpSourceService, ObjectMapper objectMapper) {
        this.httpSourceService = httpSourceService;
        this.objectMapper = objectMapper;
    }

    /** 只认腾讯的播放页；别的 host 直接返回 null，不发任何请求。 */
    public String resolve(String pageUrl) {
        if (!StringUtils.hasText(pageUrl)) {
            return null;
        }
        String lower = pageUrl.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return null;
        }
        if (!lower.contains("qq.com/")) {
            return null;
        }
        String vid = extractVid(pageUrl);
        if (!StringUtils.hasText(vid)) {
            return null;
        }
        try {
            String direct = fetchDirectUrl(vid);
            if (StringUtils.hasText(direct)) {
                log.info("[TENCENT] {} -> {}", vid, direct.substring(0, Math.min(90, direct.length())));
            }
            return direct;
        } catch (Exception ex) {
            log.debug("[TENCENT] resolve failed vid={}: {}", vid, ex.getMessage());
            return null;
        }
    }

    private String extractVid(String pageUrl) {
        Matcher query = VID_QUERY.matcher(pageUrl);
        if (query.find()) {
            return query.group(1);
        }
        Matcher path = COVER_PAGE.matcher(pageUrl);
        if (path.find()) {
            String candidate = path.group(1);
            // 封面页 /x/cover/<cid>.html 拿到的是 cid，不是 vid —— getinfo 会回空壳，别浪费一次请求
            if (candidate.startsWith("mzc") || candidate.startsWith("r1a") || candidate.length() < 8) {
                return null;
            }
            return candidate;
        }
        return null;
    }

    private String fetchDirectUrl(String vid) throws Exception {
        String url = String.format(GETINFO, URLEncoder.encode(vid, StandardCharsets.UTF_8));
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        headers.put("Referer", "https://v.qq.com/");
        byte[] body = httpSourceService.fetchRaw(url, headers);
        if (body == null || body.length == 0) {
            return null;
        }
        String text = new String(body, StandardCharsets.UTF_8).trim();
        // 接口回的是 QZOutputJson={…}; 不是裸 JSON
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        JsonNode root = objectMapper.readTree(text.substring(start, end + 1));
        if (root.path("em").asInt(-1) != 0) {
            return null;
        }
        JsonNode vi = root.path("vl").path("vi");
        if (!vi.isArray() || vi.isEmpty()) {
            return null;
        }
        JsonNode first = vi.get(0);
        String fn = first.path("fn").asText(null);
        String fvkey = first.path("fvkey").asText("");
        JsonNode ui = first.path("ul").path("ui");
        if (!StringUtils.hasText(fn) || !ui.isArray() || ui.isEmpty()) {
            return null;
        }
        String base = ui.get(0).path("url").asText("");
        if (!StringUtils.hasText(base)) {
            return null;
        }
        String direct = base + fn;
        if (StringUtils.hasText(fvkey)) {
            direct = direct + "?vkey=" + fvkey;
        }
        return direct;
    }
}
