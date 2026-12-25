package com.tvbox.web.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tvbox.web.model.ConfigPayload;
import com.tvbox.web.model.SiteDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class TvboxFacadeService {

    private static final Logger log = LoggerFactory.getLogger(TvboxFacadeService.class);
    private static final Pattern PLAY_URL_PREFIX_PATTERN = Pattern.compile("^[^,，]{1,30}[,，](.+)$");
    // spider 吐出来的播放地址大多是带签名的短效链接（咕噜的 m.php?data=… 实测几分钟就 404）。
    // 存 1 天等于把死地址反复发给播放器：第一次能播，之后每次点开都拿同一条过期地址，
    // 表现就是「刚才还好好的，现在又放不了」。5 分钟足够挡住详情页反复探测的重复调用。
    private static final long PLAY_CACHE_TTL = 300000L; // 5 minutes

    private final ConfigService configService;
    private final HttpSourceService httpSourceService;
    private final JarSpiderService jarSpiderService;
    private final TencentPlayResolver tencentPlayResolver;
    private final BoundedCache<String, CachedPlayResult> playCache = new BoundedCache<>(512);
    /**
     * 逐集可用性的结果缓存。只在「首集能放、尾集不能放」这种混合情况下才会全量探一遍，
     * 结果按播放地址存 60 秒 —— 前端 120 秒后再来问，缓存刚好过期，源站恢复了就能翻绿。
     */
    private final BoundedCache<String, CachedEpisode> epStatusCache = new BoundedCache<>(4096);

    private static final long EP_STATUS_TTL = 60_000L;

    /**
     * 线路资源主机名的缓存。全量扫一遍要给每集 play() + 取清单 + 取分片，
     * 205 集的剧得几百个请求，不缓存的话每开一次详情页都要重来。
     */
    private final BoundedCache<String, CachedDomains> domainCache = new BoundedCache<>(256);

    private static final long DOMAIN_CACHE_TTL = 300_000L;

    private static class CachedDomains {
        final Map<String, Object> data;
        final long timestamp;

        CachedDomains(Map<String, Object> data) {
            this.data = data;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isExpired() {
            return System.currentTimeMillis() - timestamp > DOMAIN_CACHE_TTL;
        }
    }

    private static class CachedEpisode {
        final String status;
        final long timestamp;

        CachedEpisode(String status) {
            this.status = status;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isExpired() {
            return System.currentTimeMillis() - timestamp > EP_STATUS_TTL;
        }
    }

    private static class CachedPlayResult {
        final JsonNode result;
        final long timestamp;

        CachedPlayResult(JsonNode result) {
            this.result = result;
            this.timestamp = System.currentTimeMillis();
        }

        boolean isExpired() {
            return System.currentTimeMillis() - timestamp > PLAY_CACHE_TTL;
        }
    }

    public TvboxFacadeService(ConfigService configService,
                              HttpSourceService httpSourceService,
                              JarSpiderService jarSpiderService,
                              TencentPlayResolver tencentPlayResolver) {
        this.configService = configService;
        this.httpSourceService = httpSourceService;
        this.jarSpiderService = jarSpiderService;
        this.tencentPlayResolver = tencentPlayResolver;
    }

    public ConfigPayload load(String url) {
        return load(null, url);
    }

    public ConfigPayload load(String sessionId, String url) {
        return configService.loadConfig(sessionId, url);
    }

    public ConfigPayload getConfig() {
        return getConfig(null);
    }

    public ConfigPayload getConfig(String sessionId) {
        ConfigPayload payload = configService.getPayload(sessionId);
        if (payload == null) {
            throw new IllegalStateException("尚未加载配置，请先输入配置 URL");
        }
        return payload;
    }

    // —— 源级体检 ——
    // 源列表来自公开配置，站关了、接口改了、jar 过期了都会留下死源。之前只能挨个
    // 点开才知道，这里一次探完，结果同时用来让搜索跳过死源。
    private final Map<String, java.util.Set<String>> deadBySession = new java.util.concurrent.ConcurrentHashMap<>();

    public boolean isDeadSource(String sessionId, String uid) {
        java.util.Set<String> dead = deadBySession.get(sessionId);
        return dead != null && uid != null && dead.contains(uid);
    }

    public java.util.List<Map<String, Object>> probeSources(String sessionId) {
        return probeSources(sessionId, null);
    }

    /**
     * @param onResult 每探完一个源回调一次，用于 SSE 流式推送 —— 64 个源全跑完要一分多钟，
     *                 等全量返回再标记的话用户要干等。传 null 就只取最终列表。
     */
    public java.util.List<Map<String, Object>> probeSources(String sessionId,
                                                            java.util.function.Consumer<Map<String, Object>> onResult) {
        ConfigPayload payload = getConfig(sessionId);
        List<SiteDefinition> sites = payload.getSites() == null ? List.of() : payload.getSites();
        // searchable=0 的源界面上根本列不出来（前端 filter(s => s.searchable !== 0)），
        // 探了也是白烧一分钟，还会把「可用 / 不可用」计数撑得比列表多几个 —— 跳过。
        sites = sites.stream().filter(s -> s.getSearchable() != 0).toList();
        if (sites.isEmpty()) {
            return List.of();
        }

        List<SiteDefinition> httpSites = sites.stream().filter(s -> s.getType() != 3).toList();
        List<SiteDefinition> spiderSites = sites.stream().filter(s -> s.getType() == 3).toList();
        // 并发探测时会有多个线程往里加，ArrayList 不保证线程安全
        java.util.List<Map<String, Object>> rows =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>(sites.size()));

        // HTTP 类便宜，并发跑；谁先回来谁先推给前端
        if (!httpSites.isEmpty()) {
            java.util.concurrent.ExecutorService pool =
                    java.util.concurrent.Executors.newFixedThreadPool(Math.min(8, httpSites.size()));
            try {
                java.util.List<java.util.concurrent.CompletableFuture<Void>> futures =
                        new java.util.ArrayList<>(httpSites.size());
                for (SiteDefinition site : httpSites) {
                    futures.add(java.util.concurrent.CompletableFuture
                            .supplyAsync(() -> probeSource(sessionId, site), pool)
                            // 15s 是「只探一条线路」时代的预算。现在 probePlay 要走完
                            // 详情 + 全部线路，艾旦影视 3 条线路实测就能撑爆 15s，
                            // 金鹰/虎牙这种上游稍慢的也会被误判「超时或中断」。
                            // HTTP 源是 8 线程并发跑的，放宽到 45s 不会线性拉长总时长。
                            .orTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
                            .exceptionally(ex -> healthRow(site, false, 0, "超时或中断"))
                            .thenAccept(row -> {
                                rows.add(row);
                                emit(onResult, row);
                            }));
                }
                java.util.concurrent.CompletableFuture
                        .allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0]))
                        .join();
            } finally {
                pool.shutdownNow();
            }
        }

        // jar spider 类必须串行。spider 自己的线程池是 max(2, min(4, CPU)) 且有界队列 +
        // AbortPolicy，并发提交会被直接拒掉 —— 那样测出来的是「OnlineFreeVideoPlayHub 忙」而不是
        // 「源死了」。串行也顺带不把线程池占满，免得体检期间正常请求被拒。
        java.util.concurrent.ExecutorService serial =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            for (SiteDefinition site : spiderSites) {
                java.util.concurrent.Future<Map<String, Object>> future =
                        serial.submit(() -> probeSource(sessionId, site));
                Map<String, Object> row;
                try {
                    // 冷启动要下载并转 dex 整个 jar，比一次 HTTP 慢得多
                    row = future.get(90, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Throwable ex) {
                    future.cancel(true);
                    row = healthRow(site, false, 0, "超时或中断");
                }
                rows.add(row);
                emit(onResult, row);
            }
        } finally {
            serial.shutdownNow();
        }

        java.util.Set<String> dead = new java.util.HashSet<>();
        for (Map<String, Object> row : rows) {
            if (!Boolean.TRUE.equals(row.get("alive"))) {
                dead.add(String.valueOf(row.get("uid")));
            }
        }
        if (StringUtils.hasText(sessionId)) {
            deadBySession.put(sessionId, dead);
        }
        return rows;
    }

    private static void emit(java.util.function.Consumer<Map<String, Object>> onResult,
                              Map<String, Object> row) {
        if (onResult == null) {
            return;
        }
        try {
            onResult.accept(row);
        } catch (Throwable ignore) {
            // 客户端断开连接时推送会失败，不该影响剩下的探测
        }
    }

    private Map<String, Object> probeSource(String sessionId, SiteDefinition site) {
        long t0 = System.currentTimeMillis();
        try {
            JsonNode home;
            if (site.getType() == 3) {
                // jar spider：必须真的把 jar 载起来调一次 home 才知道
                home = jarSpiderService.home(sessionId, site, true);
                if (!isHomeUsable(home)) {
                    return healthRow(site, false, System.currentTimeMillis() - t0, "首页无内容");
                }
            } else {
                // Apple CMS 类：不带关键词拉一页列表，空列表才算死
                Map<String, String> params = new LinkedHashMap<>();
                params.put("ac", "videolist");
                params.put("pg", "1");
                home = httpSourceService.request(site, params);
                if (extractList(home).isEmpty()) {
                    return healthRow(site, false, System.currentTimeMillis() - t0, "首页无内容");
                }
            }
            // 首页能出列表不代表能播：实测师兄•APP 首页正常，播放地址跳到
            // aibox.eu.org 却返回 402 DEPLOYMENT_DISABLED。再探一次播放链。
            String playError = probePlay(sessionId, site, home);
            return healthRow(site, playError == null, System.currentTimeMillis() - t0, playError);
        } catch (Throwable ex) {
            return healthRow(site, false, System.currentTimeMillis() - t0, String.valueOf(ex.getMessage()));
        }
    }

    /**
     * 探测一部片能不能播：详情 → 播放地址 → 取一次清单。搜索结果里混着大量
     * 「能搜到但播不了」的条目（师兄•APP 首页正常，播放地址跳到 aibox.eu.org 却是
     * 402 DEPLOYMENT_DISABLED），搜索只能拿到片名，不实际走一遍播放链看不出来。
     */
    public Map<String, Object> probePlayable(String sessionId, String key, String vodId) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            JsonNode detail = detail(sessionId, key, vodId);
            List<JsonNode> rows = extractList(detail);
            if (rows.isEmpty()) {
                out.put("playable", false);
                out.put("reason", "详情为空");
                return out;
            }
            JsonNode vod = rows.get(0);
            String flag = firstFlag(vod);
            String raw = firstEpisode(vod, flag);
            if (!StringUtils.hasText(raw)) {
                out.put("playable", false);
                out.put("reason", "无剧集");
                return out;
            }
            JsonNode play = play(sessionId, key, flag, raw);
            String url = HttpSourceService.extractPlayUrl(play);
            if (!StringUtils.hasText(url)) {
                out.put("playable", false);
                out.put("reason", "播放地址为空");
                return out;
            }
            HttpSourceService.MediaProbe probe =
                    httpSourceService.probeMedia(url, parseHeaders(play.path("header")));
            out.put("playable", probe.playable);
            out.put("status", probe.status);
            if (!probe.playable) {
                out.put("reason", probe.reason);
            }
            if (StringUtils.hasText(probe.warn)) {
                out.put("warn", probe.warn);
            }
            return out;
        } catch (Throwable ex) {
            out.put("playable", false);
            out.put("reason", String.valueOf(ex.getMessage()));
            return out;
        } finally {
            DiagLog.step(log, "FAC probePlayable 完成 key=" + key + " vodId=" + vodId, t0);
        }
    }

    /**
     * 探测一条播放线路能不能用：先让 spider 把不透明 token 解成真地址，再取一次清单
     * 看可达性。spider 源的剧集 id 不是 URL，前端没法直接探，只能走这里。
     */
    public Map<String, Object> probePlayLine(String sessionId, String key, String flag, String id) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            JsonNode play = play(sessionId, key, flag, id);
            String url = HttpSourceService.extractPlayUrl(play);
            if (!StringUtils.hasText(url)) {
                out.put("playable", false);
                out.put("reason", "播放地址为空");
                return out;
            }
            out.put("url", url);
            HttpSourceService.MediaProbe probe =
                    httpSourceService.probeMedia(url, parseHeaders(play.path("header")));
            out.put("playable", probe.playable);
            out.put("status", probe.status);
            if (!probe.playable) {
                out.put("reason", probe.reason);
            }
            if (StringUtils.hasText(probe.warn)) {
                out.put("warn", probe.warn);
            }
            return out;
        } catch (Throwable ex) {
            out.put("playable", false);
            out.put("reason", String.valueOf(ex.getMessage()));
            return out;
        } finally {
            DiagLog.step(log, "FAC probePlayLine 完成 flag=" + flag, t0);
        }
    }

    /**
     * 一条线路牵涉到的资源主机名 —— 给用户拿去 Clash 加直连规则。
     *
     * <p>有些 CDN 架在境外却只认国内 IP：清单往往取得到（所以「检测通过」），分片一取就被
     * 按地区 404，画面黑屏。这类问题在应用层修不了 —— 走直连还是走代理是系统代理按规则
     * 决定的，Java 进程里没有开关 —— 只能把域名摊开，让用户自己加
     * {@code DOMAIN-SUFFIX,…,DIRECT}。
     *
     * <p>前端每一集都带 {@code scanAll=true} 过来：只解首尾两集会漏掉中间的集 —— 首尾恰好
     * 落在同一个 CDN 上时 {@code mixed} 恒为 false，而仙逆第 94 集的分片其实在
     * {@code v.fengbao8.com}，抄出去的规则就盖不住它。{@code scanAll} 参数留着，只是
     * 前端不再用首尾当代表。
     *
     * <p>{@code refresh=true} 绕开缓存重新扫 —— 源站会把分片在 {@code v.fengbao8/14/15.com}
     * 之间挪，扫出来的清单只是某一时刻的快照，用户得能手动刷。
     */
    public Map<String, Object> resourceDomains(String sessionId, String key, String flag,
                                               String vodId, boolean scanAll, boolean refresh) {
        long t0 = System.currentTimeMillis();
        String cacheKey = key + "|" + flag + "|" + vodId + "|" + (scanAll ? "all" : "first");
        CachedDomains cached = domainCache.get(cacheKey);
        if (!refresh && cached != null && !cached.isExpired()) {
            return cached.data;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            JsonNode detail = detail(sessionId, key, vodId);
            List<JsonNode> rows = extractList(detail);
            JsonNode vod = rows.isEmpty() ? null : rows.get(0);
            String useFlag = vod == null || StringUtils.hasText(flag) ? flag : firstFlag(vod);
            List<String> ids = vod == null ? List.of() : episodeIds(vod, useFlag);
            out.put("flag", useFlag == null ? "" : useFlag);
            out.put("total", ids.size());

            List<String> targets;
            if (scanAll || ids.size() <= 2) {
                targets = ids;
            } else {
                targets = List.of(ids.get(0), ids.get(ids.size() - 1));
            }

            List<java.util.Set<String>> per = resolveHostSets(sessionId, key, useFlag, targets);
            java.util.LinkedHashSet<String> union = new java.util.LinkedHashSet<>();
            java.util.Set<String> firstSet = null;
            boolean same = true;
            for (java.util.Set<String> hosts : per) {
                if (hosts == null || hosts.isEmpty()) {
                    continue;
                }
                union.addAll(hosts);
                if (firstSet == null) {
                    firstSet = hosts;
                } else if (!hosts.equals(firstSet)) {
                    same = false;
                }
            }

            List<String> domains = new ArrayList<>(union);
            List<String> rules = new ArrayList<>(domains.size());
            for (String host : domains) {
                rules.add(clashRuleFor(host));
            }
            // 逐条 DOMAIN-SUFFIX 追不上换号的域名（fengbao8 → fengbao15 → 下一个），
            // 同族的再补一条 DOMAIN-KEYWORD，一次盖住整族。
            List<String> extraRules = keywordRulesFor(domains);
            // rules 是「域名 → 规则」一一对应的，前端拿它配下拉显示；copyRules 才是
            // 真正粘进 Clash 的那份，被词根盖住的 DOMAIN-SUFFIX 会在这里被剔掉。
            List<String> copyRules = dedupRules(rules, extraRules);
            // 各集的主机名集合对不上 = 分片散在几个 CDN 上（前端拿它提示「分散在 N 个域名上」）
            out.put("mixed", !same && targets.size() > 1);
            out.put("complete", targets.size() >= ids.size());
            out.put("scanned", targets.size());
            out.put("domains", domains);
            out.put("rules", rules);
            out.put("extraRules", extraRules);
            out.put("copyRules", copyRules);
            domainCache.put(cacheKey, new CachedDomains(out));
            return out;
        } catch (Throwable ex) {
            out.put("domains", List.of());
            out.put("rules", List.of());
            out.put("extraRules", List.of());
            out.put("copyRules", List.of());
            out.put("error", String.valueOf(ex.getMessage()));
            return out;
        } finally {
            DiagLog.step(log, "FAC resourceDomains 完成 key=" + key + " flag=" + flag
                    + " scanAll=" + scanAll, t0);
        }
    }

    /** 并发把每集的播放地址解成主机名集合，口径和 {@code epStatus} 一致。 */
    private List<java.util.Set<String>> resolveHostSets(String sessionId, String key, String flag,
                                                        List<String> ids) {
        @SuppressWarnings("unchecked")
        java.util.Set<String>[] slots = new java.util.Set[ids.size()];
        int workers = Math.min(8, Math.max(1, ids.size()));
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(workers);
        try {
            List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>(ids.size());
            for (int i = 0; i < ids.size(); i++) {
                final int index = i;
                final String id = ids.get(i);
                futures.add(java.util.concurrent.CompletableFuture
                        .runAsync(() -> {
                            try {
                                JsonNode play = play(sessionId, key, flag, id);
                                String url = HttpSourceService.extractPlayUrl(play);
                                slots[index] = new java.util.LinkedHashSet<>(
                                        httpSourceService.mediaHosts(url, parseHeaders(play.path("header"))));
                            } catch (Throwable ex) {
                                slots[index] = java.util.Set.of();
                            }
                        }, pool)
                        .orTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                        .exceptionally(ex -> {
                            slots[index] = java.util.Set.of();
                            return null;
                        }));
            }
            java.util.concurrent.CompletableFuture
                    .allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0]))
                    .join();
        } finally {
            pool.shutdownNow();
        }
        List<java.util.Set<String>> out = new ArrayList<>(ids.size());
        for (java.util.Set<String> hosts : slots) {
            out.add(hosts == null ? java.util.Set.of() : hosts);
        }
        return out;
    }

    /** 主机名 → 能直接粘进 Clash 的一条规则。IP 得用 IP-CIDR，域名才用 DOMAIN-SUFFIX。 */
    private static String clashRuleFor(String host) {
        if (host != null && host.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
            return "- IP-CIDR," + host + "/32,DIRECT";
        }
        return "- DOMAIN-SUFFIX," + host + ",DIRECT";
    }

    /**
     * 生成真正要粘进 Clash 的清单：词根已经盖住的 {@code DOMAIN-SUFFIX} 剔掉，免得同一条
     * 域名出现两行（{@code DOMAIN-SUFFIX,v.fengbao15.com} 本来就被 {@code DOMAIN-KEYWORD,fengbao}
     * 包含）。IP 一律留着 —— 词根规则匹配不到裸 IP。
     *
     * <p>{@code rules} 本身不动：它和 {@code domains} 是一一对应的，前端靠下标配对显示。
     */
    private static List<String> dedupRules(List<String> rules, List<String> extraRules) {
        List<String> roots = new ArrayList<>(extraRules.size());
        for (String rule : extraRules) {
            String[] parts = rule.split(",");
            if (parts.length >= 2) {
                roots.add(parts[1]);
            }
        }
        List<String> copy = new ArrayList<>(rules.size() + extraRules.size());
        for (String rule : rules) {
            if (rule.startsWith("- DOMAIN-SUFFIX,") && !roots.isEmpty()) {
                String host = rule.substring("- DOMAIN-SUFFIX,".length());
                int comma = host.lastIndexOf(',');
                if (comma > 0) {
                    host = host.substring(0, comma);
                }
                boolean covered = false;
                for (String root : roots) {
                    if (host.contains(root)) {
                        covered = true;
                        break;
                    }
                }
                if (covered) {
                    continue;
                }
            }
            copy.add(rule);
        }
        copy.addAll(extraRules);
        return copy;
    }

    /**
     * 从域名里挖词根，同族的给一条 {@code DOMAIN-KEYWORD}。
     *
     * <p>源站会把分片在 {@code v.fengbao8.com} → {@code v.fengbao15.com} 之间挪，逐条
     * {@code DOMAIN-SUFFIX} 永远追不上下一次换号。二级域名带数字尾巴（{@code fengbao8}、
     * {@code rrcdnbf6}）就是「同族编号」的信号，砍掉尾巴剩下的 {@code fengbao}、
     * {@code rrcdnbf} 能一次盖住整族。
     *
     * <p>只在二级域名以数字结尾时才挖：{@code baidu.com} 这种没有编号的不给关键词，
     * 免得生成一条覆盖面大却没必要的规则。词根少于 5 个字符也丢掉（{@code cdn}、
     * {@code qq} 这种太宽）。
     */
    private static List<String> keywordRulesFor(List<String> domains) {
        java.util.LinkedHashSet<String> roots = new java.util.LinkedHashSet<>();
        for (String host : domains) {
            if (host == null || host.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
                continue;   // IP 没有词根可挖
            }
            String[] parts = host.split("\\.");
            if (parts.length < 3) {
                continue;
            }
            String sld = parts[parts.length - 2];
            if (!sld.matches(".*\\d$")) {
                continue;   // 没有编号尾巴，谈不上「同族换号」
            }
            String root = sld.replaceAll("\\d+$", "");
            if (root.length() < 5) {
                continue;
            }
            roots.add(root);
        }
        List<String> rules = new ArrayList<>(roots.size());
        for (String root : roots) {
            rules.add("- DOMAIN-KEYWORD," + root + ",DIRECT");
        }
        return rules;
    }

    /**
     * 逐集可用性：一条线路里哪几集现在放不了。
     *
     * <p>只在「首集能放、尾集不能放」这种混合情况下才会被调用 —— 齐活的线没必要花这个钱。
     * 典型场景是 U酷：同一部剧的集数分散在多个 CDN 域上，{@code ukubf4} 源站 502、
     * {@code ukubf3} 好好的，于是 195 集里一半能放一半不能放，只探首尾是看不出来的。
     *
     * <p>剧集 id 是 URL 的直接探地址（一次 GET 就够，502 和 200 已经能区分），
     * spider 源那种不透明 token 才走完整 play() 解析。结果按地址缓存 60 秒。
     */
    public Map<String, Object> epStatus(String sessionId, String key, String flag, String vodId) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            JsonNode detail = detail(sessionId, key, vodId);
            List<JsonNode> rows = extractList(detail);
            if (rows.isEmpty()) {
                out.put("flag", flag);
                out.put("status", List.of());
                return out;
            }
            List<String> ids = episodeIds(rows.get(0), flag);
            if (ids.isEmpty()) {
                out.put("flag", flag);
                out.put("status", List.of());
                return out;
            }
            String[] status = new String[ids.size()];
            java.util.Arrays.fill(status, "unknown");
            // 并发探：一部 195 集的剧串行要跑几分钟，8 路并发十几秒出结果
            int workers = Math.min(8, ids.size());
            java.util.concurrent.ExecutorService pool =
                    java.util.concurrent.Executors.newFixedThreadPool(workers);
            try {
                List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>(ids.size());
                for (int i = 0; i < ids.size(); i++) {
                    final int index = i;
                    final String id = ids.get(i);
                    futures.add(java.util.concurrent.CompletableFuture
                            .runAsync(() -> status[index] = probeEpisode(sessionId, key, flag, id), pool)
                            .orTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                            .exceptionally(ex -> {
                                status[index] = "bad";
                                return null;
                            }));
                }
                java.util.concurrent.CompletableFuture
                        .allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0]))
                        .join();
            } finally {
                pool.shutdownNow();
            }
            out.put("flag", flag);
            // Arrays.asList 而不是 List.of：并发兜底路径下万一留了 null，List.of 会直接 NPE
            out.put("status", java.util.Arrays.asList(status));
            return out;
        } catch (Throwable ex) {
            out.put("flag", flag);
            out.put("status", List.of());
            out.put("error", String.valueOf(ex.getMessage()));
            return out;
        } finally {
            DiagLog.step(log, "FAC epStatus 完成 flag=" + flag + " vod=" + vodId, t0);
        }
    }

    private String probeEpisode(String sessionId, String key, String flag, String id) {
        if (!StringUtils.hasText(id)) {
            return "unknown";
        }
        String cacheKey = key + "|" + id;
        CachedEpisode cached = epStatusCache.get(cacheKey);
        if (cached != null && !cached.isExpired()) {
            return cached.status;
        }
        String status;
        try {
            String lower = id.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                // 剧集地址本身就是媒体/分享页 URL：一次 GET 就能区分 200 和 502
                int code = httpSourceService.probeStatus(id, null);
                status = code >= 200 && code < 400 ? "ok" : "bad";
            } else {
                Map<String, Object> probe = probePlayLine(sessionId, key, flag, id);
                if (!Boolean.TRUE.equals(probe.get("playable"))) {
                    status = "bad";
                } else if (probe.get("warn") instanceof String warn && StringUtils.hasText(warn)) {
                    // 能播、但内容可疑（时长短得不像正片）：标红提醒，不当死集 ——
                    // 短不代表放不出来，用户想试就让他试。
                    status = "warn";
                } else {
                    status = "ok";
                }
            }
        } catch (Throwable ex) {
            status = "bad";
        }
        epStatusCache.put(cacheKey, new CachedEpisode(status));
        return status;
    }

    /** 把 {@code vod_play_url} 里指定线路的剧集 id 全取出来，顺序和前端 parsePlayGroups 一致。 */
    private static List<String> episodeIds(JsonNode vod, String flag) {
        String from = vod.path("vod_play_from").asText("");
        String urls = vod.path("vod_play_url").asText("");
        if (!StringUtils.hasText(urls)) {
            return List.of();
        }
        String[] flags = from.split("\\$\\$\\$");
        String[] lines = urls.split("\\$\\$\\$");
        int index = 0;
        for (int i = 0; i < flags.length; i++) {
            if (flags[i].trim().equals(flag)) {
                index = i;
                break;
            }
        }
        if (index >= lines.length) {
            index = 0;
        }
        List<String> ids = new ArrayList<>();
        for (String row : lines[index].split("#")) {
            String trimmed = row.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int dollar = trimmed.indexOf('$');
            ids.add(dollar < 0 ? trimmed : trimmed.substring(dollar + 1).trim());
        }
        return ids;
    }

    /**
     * 从首页挑最多 3 条片，各走一遍 详情 → 播放地址 → 取一次清单，全部拿不到可用地址
     * 才判定不可播。返回 null 表示通过，否则是失败原因。
     */
    private String probePlay(String sessionId, SiteDefinition site, JsonNode home) {
        List<JsonNode> items = extractList(home);
        if (items.isEmpty()) {
            // 分类驱动的源首页只给 class 不给 list（一起/蓝鸟/哔哩视频/移动4K 这类），
            // isHomeUsable 认 class 所以第一关过了，到这却直接判死 —— 16 个好源被标红。
            // 点进第一个分类取列表，和探针 pick_items 的回退逻辑保持一致。
            items = itemsFromFirstClass(sessionId, site, home);
        }
        if (items.isEmpty()) {
            return "首页无内容";
        }
        int tried = 0;
        String last = "取不到播放地址";
        // 整个源共用一个截止时间：每条目各给 60s 的话，3 个条目照样能把外面的
        // 90s 预算吃穿。
        long deadline = System.currentTimeMillis() + 60_000L;
        for (JsonNode item : items) {
            if (tried++ >= 3 || System.currentTimeMillis() > deadline) {
                break;
            }
            String vodId = firstText(item, "vod_id", "id");
            if (!StringUtils.hasText(vodId)) {
                continue;
            }
            try {
                JsonNode detail = detail(sessionId, site.getUid(), vodId);
                List<JsonNode> rows = extractList(detail);
                if (rows.isEmpty()) {
                    last = "详情为空";
                    continue;
                }
                // 只探 firstFlag 一条线路会漏掉「第 1 条 404、第 3 条 OK」的源：
                // 艾旦影视 lzm3u8 404 而 hnm3u8 OK，师兄 8 条线路只有后面几条能用。
                String lineError = probeAllLines(sessionId, site, rows.get(0), deadline);
                if (lineError == null) {
                    return null;
                }
                last = lineError;
            } catch (Throwable ex) {
                last = "播放探测失败: " + ex.getMessage();
            }
        }
        return last;
    }

    /**
     * 首页只有 class 时点进第一个能出货的分类取列表。
     * 某个分类空了就换下一个，全空才返回空。
     */
    private List<JsonNode> itemsFromFirstClass(String sessionId, SiteDefinition site, JsonNode home) {
        JsonNode classes = home.path("class");
        if (!classes.isArray() || classes.size() == 0) {
            return List.of();
        }
        for (JsonNode c : classes) {
            String tid = firstText(c, "type_id", "id");
            if (!StringUtils.hasText(tid)) {
                continue;
            }
            try {
                List<JsonNode> items = extractList(
                        category(sessionId, site.getUid(), tid, "1", false, null));
                if (!items.isEmpty()) {
                    return items;
                }
            } catch (Throwable ignore) {
                // 这个分类取不到就试下一个
            }
        }
        return List.of();
    }

    /**
     * 遍历该片的全部播放线路，任一线路的第一集能播即通过。
     * 返回 null 表示可播，否则是最后一趟的失败原因。
     *
     * 线路数不再只有 1 条后，最坏尝试次数是原来的 3 倍（3 个条目 × 多条线路），
     * 单条卡住就能把 probeSources 的 90s 预算整个吃掉 —— 艾旦影视就是这么被判
     * 「超时或中断」的。deadline 由 probePlay 统一给出，到点就收手。
     */
    private String probeAllLines(String sessionId, SiteDefinition site, JsonNode vod, long deadline) {
        String from = vod.path("vod_play_from").asText("");
        String urls = vod.path("vod_play_url").asText("");
        if (!StringUtils.hasText(urls)) {
            return "无剧集";
        }
        String[] flags = from.split("\\$\\$\\$");
        String[] lines = urls.split("\\$\\$\\$");
        String last = "无剧集";
        for (int i = 0; i < lines.length; i++) {
            if (System.currentTimeMillis() > deadline) {
                return last;
            }
            String flag = i < flags.length ? flags[i].trim() : "";
            if (!StringUtils.hasText(flag)) {
                continue;
            }
            String raw = firstEpisodeOf(lines[i]);
            if (!StringUtils.hasText(raw)) {
                continue;
            }
            try {
                JsonNode play = play(sessionId, site.getUid(), flag, raw);
                String url = HttpSourceService.extractPlayUrl(play);
                if (!StringUtils.hasText(url)) {
                    last = "播放地址为空";
                    continue;
                }
                HttpSourceService.MediaProbe probe =
                        httpSourceService.probeMedia(url, parseHeaders(play.path("header")));
                if (probe.playable) {
                    return null;
                }
                last = probe.reason;
            } catch (Throwable ex) {
                last = "播放探测失败: " + ex.getMessage();
            }
        }
        return last;
    }

    /** 一段 vod_play_url（"集名$链接#集名$链接"）里的第一个播放 id。 */
    private static String firstEpisodeOf(String group) {
        for (String row : group.split("#")) {
            String trimmed = row.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int dollar = trimmed.indexOf('$');
            return dollar < 0 ? trimmed : trimmed.substring(dollar + 1);
        }
        return "";
    }

    private static String firstText(JsonNode node, String... fields) {
        if (node == null) {
            return "";
        }
        for (String field : fields) {
            String value = node.path(field).asText("");
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return "";
    }

    private static String firstFlag(JsonNode vod) {
        String from = vod.path("vod_play_from").asText("");
        for (String flag : from.split("\\$\\$\\$")) {
            if (StringUtils.hasText(flag)) {
                return flag.trim();
            }
        }
        return "";
    }

    private static String firstEpisode(JsonNode vod, String flag) {
        String from = vod.path("vod_play_from").asText("");
        String urls = vod.path("vod_play_url").asText("");
        if (!StringUtils.hasText(urls)) {
            return "";
        }
        String[] flags = from.split("\\$\\$\\$");
        String[] lines = urls.split("\\$\\$\\$");
        int index = 0;
        for (int i = 0; i < flags.length; i++) {
            if (flags[i].trim().equals(flag)) {
                index = i;
                break;
            }
        }
        if (index >= lines.length) {
            index = 0;
        }
        for (String row : lines[index].split("#")) {
            String trimmed = row.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int dollar = trimmed.indexOf('$');
            return dollar < 0 ? trimmed : trimmed.substring(dollar + 1);
        }
        return "";
    }

    private static Map<String, String> parseHeaders(JsonNode headerNode) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (headerNode == null || headerNode.isMissingNode() || headerNode.isNull()) {
            return headers;
        }
        if (headerNode.isObject()) {
            headerNode.fields().forEachRemaining(e -> headers.put(e.getKey(), e.getValue().asText()));
            return headers;
        }
        // spider 给的是 JSON 字符串
        String raw = headerNode.asText("");
        if (!StringUtils.hasText(raw)) {
            return headers;
        }
        try {
            JsonNode parsed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            parsed.fields().forEachRemaining(e -> headers.put(e.getKey(), e.getValue().asText()));
        } catch (Exception ignore) {
        }
        return headers;
    }

    private Map<String, Object> healthRow(SiteDefinition site, boolean alive, long ms, String error) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("uid", site.getUid());
        row.put("name", site.getName());
        row.put("type", site.getType());
        row.put("alive", alive);
        row.put("ms", ms);
        if (StringUtils.hasText(error)) {
            row.put("error", error.length() > 120 ? error.substring(0, 120) : error);
        }
        return row;
    }

    public SiteDefinition getSite(String key) {
        return getSite(null, key);
    }

    public SiteDefinition getSite(String sessionId, String key) {
        return configService.getSite(sessionId, key)
                .or(() -> getConfig(sessionId).getSites().stream()
                        .filter(site -> key.equals(site.getUid())
                                || key.equals(site.getKey())
                                || key.equals(site.getApi())
                                || key.equals(site.getName())
                                || key.equalsIgnoreCase(site.getApi()))
                        .findFirst())
                .orElseThrow(() -> new IllegalArgumentException("找不到站点: " + key));
    }

    public JsonNode home(String key, boolean filter) {
        return home(null, key, filter);
    }

    public JsonNode home(String sessionId, String key, boolean filter) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "FAC home 开始  key=" + key);
        SiteDefinition site = getSite(sessionId, key);
        DiagLog.step(log, "FAC home getSite完成  type=" + site.getType() + " api=" + site.getApi(), t0);
        if (site.getType() == 3) {
            DiagLog.step(log, "FAC home 走JAR爬虫路径", t0);
            JsonNode home;
            try {
                home = jarSpiderService.home(sessionId, site, filter);
                DiagLog.step(log, "FAC home jarSpiderService.home 返回", t0);
            } catch (Throwable ex) {
                home = JsonNodeFactory.instance.objectNode();
                DiagLog.step(log, "FAC home jarSpiderService.home 异常: " + ex.getMessage(), t0);
                // Guard spider NPE fallback: try HTTP direct
                if (hasApiUrl(site)) {
                    DiagLog.step(log, "FAC home JAR失败, 尝试HTTP直连回退", t0);
                    try {
                        JsonNode httpHome = httpSourceService.request(site, new LinkedHashMap<>());
                        if (isHomeUsable(httpHome)) {
                            DiagLog.step(log, "FAC home HTTP回退成功", t0);
                            return httpHome;
                        }
                    } catch (Throwable ignore) {
                    }
                }
            }
            if (isHomeUsable(home)) {
                DiagLog.step(log, "FAC home JAR结果可用, 直接返回", t0);
                return home;
            }
            DiagLog.step(log, "FAC home JAR结果不可用, 走category兜底", t0);
            ObjectNode fallbackHome = JsonNodeFactory.instance.objectNode();
            fallbackHome.set("class", defaultClasses());
            for (String tid : List.of("1", "2", "3", "4", "5", "6")) {
                try {
                    JsonNode category = jarSpiderService.category(sessionId, site, tid, "1", true, Map.of());
                    List<JsonNode> list = extractList(category);
                    if (!list.isEmpty()) {
                        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
                        for (JsonNode item : list) {
                            arr.add(item);
                        }
                        fallbackHome.set("list", arr);
                        DiagLog.step(log, "FAC home category兜底成功 tid=" + tid, t0);
                        return fallbackHome;
                    }
                } catch (Throwable ignore) {
                }
            }
            // Final HTTP fallback for category too
            if (hasApiUrl(site)) {
                for (String tid : List.of("1", "2", "3", "4")) {
                    try {
                        Map<String, String> params = new LinkedHashMap<>();
                        params.put("ac", "videolist");
                        params.put("t", tid);
                        params.put("pg", "1");
                        JsonNode cat = httpSourceService.request(site, params);
                        List<JsonNode> list = extractList(cat);
                        if (!list.isEmpty()) {
                            ArrayNode arr = JsonNodeFactory.instance.arrayNode();
                            for (JsonNode item : list) arr.add(item);
                            fallbackHome.set("list", arr);
                            DiagLog.step(log, "FAC home HTTP category回退成功 tid=" + tid, t0);
                            return fallbackHome;
                        }
                    } catch (Throwable ignore) {}
                }
            }
            fallbackHome.set("list", JsonNodeFactory.instance.arrayNode());
            DiagLog.step(log, "FAC home 所有回退失败, 返回空", t0);
            return fallbackHome;
        }
        if (site.getType() == 4) {
            DiagLog.step(log, "FAC home 走HTTP type=4路径", t0);
            return httpSourceService.request(site, mapOf("ac", "detail", "filter", String.valueOf(filter)));
        }
        DiagLog.step(log, "FAC home 走HTTP默认路径", t0);
        return httpSourceService.request(site, new LinkedHashMap<>());
    }

    private boolean hasApiUrl(SiteDefinition site) {
        return StringUtils.hasText(site.getApi())
                && (site.getApi().startsWith("http://") || site.getApi().startsWith("https://"));
    }

    public JsonNode category(String key, String tid, String pg, boolean filter, Map<String, String> extend) {
        return category(null, key, tid, pg, filter, extend);
    }

    public JsonNode category(String sessionId, String key, String tid, String pg, boolean filter, Map<String, String> extend) {
        SiteDefinition site = getSite(sessionId, key);
        log.info("[CATEGORY] key={} type={} api={} tid={} pg={} filter={}", key, site.getType(), site.getApi(), tid, pg, filter);
        if (site.getType() == 3) {
            return jarSpiderService.category(sessionId, site, tid, pg, filter, extend);
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("ac", site.getType() == 0 ? "videolist" : "detail");
        params.put("t", tid);
        params.put("pg", StringUtils.hasText(pg) ? pg : "1");
        if (extend != null) {
            params.putAll(extend);
        }
        log.info("[CATEGORY] HTTP request params={}", params);
        JsonNode result = httpSourceService.request(site, params);
        log.info("[CATEGORY] response keys={}", result.isObject() ? ((com.fasterxml.jackson.databind.node.ObjectNode) result).fieldNames() : "not-object");
        return result;
    }

    public JsonNode detail(String key, String id) {
        return detail(null, key, id);
    }

    public JsonNode detail(String sessionId, String key, String id) {
        SiteDefinition site = getSite(sessionId, key);
        if (site.getType() == 3) {
            return jarSpiderService.detail(sessionId, site, id);
        }
        return httpSourceService.request(site, mapOf("ac", site.getType() == 0 ? "videolist" : "detail", "ids", id));
    }

    public JsonNode search(String key, String wd, boolean quick) {
        return search(null, key, wd, quick);
    }

    public JsonNode search(String sessionId, String key, String wd, boolean quick) {
        SiteDefinition site = getSite(sessionId, key);
        if (site.getType() == 3) {
            return jarSpiderService.search(sessionId, site, wd, quick);
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("wd", wd);
        // ac=videolist 才是采集接口的搜索；ac=detail 是按 ids 查详情用的。
        // 之前传 detail，所有 Apple CMS 源都只能返回默认列表，一个关键词都搜不出来。
        params.put("ac", "videolist");
        if (site.getType() == 4) {
            params.put("quick", String.valueOf(quick));
        }
        return httpSourceService.request(site, params);
    }

    public JsonNode searchAll(String wd, boolean quick) {
        return searchAll(null, wd, quick);
    }

    public void searchAllBackground(String sessionId, String wd, boolean quick,
                                     ProgressTrackerService.ProgressInfo progress) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "FAC searchAllBackground 多线程入口 wd=" + wd);
        ConfigPayload payload = getConfig(sessionId);

        List<SiteDefinition> searchable = payload.getSites().stream()
                .filter(s -> s != null && s.getSearchable() != 0)
                .filter(s -> !isDeadSource(sessionId, s.getUid()))
                .toList();

        if (searchable.isEmpty()) {
            if (progress != null) progress.setDone(true);
            return;
        }

        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(
                Math.min(searchable.size(), 6));
        JsonNodeFactory factory = JsonNodeFactory.instance;

        java.util.List<java.util.concurrent.CompletableFuture<Void>> futures = new java.util.ArrayList<>();

        for (SiteDefinition site : searchable) {
            futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                if (progress != null) progress.setCurrentSource(site.getName());
                try {
                    JsonNode response = search(sessionId, site.getUid(), wd, quick);
                    List<JsonNode> items = extractList(response);
                    synchronized (progress) {
                        for (JsonNode item : items) {
                            ObjectNode row = (item != null && item.isObject())
                                    ? ((ObjectNode) item).deepCopy()
                                    : factory.objectNode();
                            if (!item.isObject()) row.set("raw", item);
                            row.put("source_uid", site.getUid());
                            row.put("source_key", site.getApi());
                            row.put("source_name", site.getName());
                            row.put("source_type", site.getType());
                            progress.addResult(row);
                        }
                        progress.incrementCompleted();
                    }
                } catch (Throwable ex) {
                    synchronized (progress) {
                        ObjectNode err = factory.objectNode();
                        err.put("source_uid", site.getUid());
                        err.put("source_name", site.getName());
                        err.put("error", ex.getMessage() == null ? "unknown" : ex.getMessage());
                        progress.addResult(err);
                        progress.incrementCompleted();
                        progress.incrementFailed();
                    }
                }
            }, executor));
        }

        for (java.util.concurrent.CompletableFuture<Void> f : futures) {
            try {
                f.get(8, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                // timeout, skip
            }
        }
        executor.shutdown();

        int total = progress != null ? progress.getResults().size() : 0;
        DiagLog.step(log, "FAC searchAllBackground 完成 totalResults=" + total, t0);
    }

    public JsonNode searchAll(String sessionId, String wd, boolean quick) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "FAC searchAll 多线程入口 wd=" + wd);
        ConfigPayload payload = getConfig(sessionId);
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode list = root.putArray("list");
        ArrayNode errors = root.putArray("errors");

        List<SiteDefinition> searchable = payload.getSites().stream()
                .filter(s -> s != null && s.getSearchable() != 0)
                .toList();

        if (searchable.isEmpty()) {
            root.put("searched", 0);
            root.put("hits", 0);
            root.put("failed", 0);
            return root;
        }

        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(
                Math.min(searchable.size(), 6));

        JsonNodeFactory factory = JsonNodeFactory.instance;
        java.util.List<java.util.concurrent.CompletableFuture<Void>> futures = new java.util.ArrayList<>();

        for (SiteDefinition site : searchable) {
            futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    JsonNode response = search(sessionId, site.getUid(), wd, quick);
                    List<JsonNode> items = extractList(response);
                    synchronized (list) {
                        for (JsonNode item : items) {
                            ObjectNode row = (item != null && item.isObject())
                                    ? ((ObjectNode) item).deepCopy()
                                    : factory.objectNode();
                            if (!item.isObject()) row.set("raw", item);
                            row.put("source_uid", site.getUid());
                            row.put("source_key", site.getApi());
                            row.put("source_name", site.getName());
                            row.put("source_type", site.getType());
                            list.add(row);
                        }
                    }
                } catch (Throwable ex) {
                    synchronized (errors) {
                        ObjectNode err = factory.objectNode();
                        err.put("source_uid", site.getUid());
                        err.put("source_key", site.getApi());
                        err.put("source_name", site.getName());
                        err.put("error", ex.getMessage() == null ? "unknown" : ex.getMessage());
                        errors.add(err);
                    }
                }
            }, executor));
        }

        for (java.util.concurrent.CompletableFuture<Void> f : futures) {
            try {
                f.get(8, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                // timeout, skip
            }
        }
        executor.shutdown();

        root.put("searched", searchable.size());
        root.put("hits", list.size());
        root.put("failed", errors.size());
        DiagLog.step(log, "FAC searchAll 完成 hits=" + list.size() + " failed=" + errors.size(), t0);
        return root;
    }

    public JsonNode play(String key, String flag, String id) {
        return play(null, key, flag, id);
    }

    public JsonNode play(String sessionId, String key, String flag, String id) {
        return play(sessionId, key, flag, id, false);
    }

    /**
     * @param refresh true 时跳过缓存强制回源站重新解一次地址。播放失败点「重试」走这条：
     *                 缓存里那条多半就是已经过期的那条，再取一次只会拿到同样的死链。
     */
    public JsonNode play(String sessionId, String key, String flag, String id, boolean refresh) {
        String cacheKey = key + "::" + flag + "::" + id;
        if (!refresh) {
            CachedPlayResult cached = playCache.get(cacheKey);
            if (cached != null && !cached.isExpired()) {
                log.info("[PLAY] cache hit for key={} flag={} id={}", key, flag, id);
                return cached.result;
            }
        } else {
            log.info("[PLAY] refresh, bypass cache key={} flag={} id={}", key, flag, id);
        }

        SiteDefinition site = getSite(sessionId, key);
        String normalizedId = sanitizePlayableUrl(id);
        JsonNode result;
        if (site.getType() == 3) {
            List<String> vipFlags = getConfig(sessionId).getFlags();
            result = jarSpiderService.play(sessionId, site, flag, normalizedId, vipFlags);
        } else {
            JsonNode response = httpSourceService.request(site, mapOf("play", normalizedId, "flag", flag));
            ObjectNode node;
            if (response.isObject()) {
                node = (ObjectNode) response;
            } else {
                node = JsonNodeFactory.instance.objectNode();
                node.set("data", response);
            }
            if (!node.has("flag")) node.put("flag", flag);
            if (!node.has("key")) node.put("key", normalizedId);
            if (!node.has("url")) node.put("url", normalizedId);
            if (!node.has("parse")) node.put("parse", 1);
            if (!node.has("playUrl")) node.put("playUrl", site.getPlayUrl() == null ? "" : site.getPlayUrl());
            if (node.has("url") && node.get("url").isTextual()) {
                node.put("url", resolvePagePlayUrl(sanitizePlayableUrl(node.get("url").asText())));
            }
            result = node;
        }

        result = resolveParsedPlayTarget(result);

        playCache.put(cacheKey, new CachedPlayResult(result));
        return result;
    }

    /**
     * spider 说「这条要走解析」（{@code jx:1}）时，它交回来的是一个 HTML 播放页。
     * TVBox 安卓壳会把这种页塞进 webview 或丢给解析线路，网页播放器两样都没有 ——
     * Plyr 拿到 HTML 只会黑屏。能在服务端直接解出媒体直链的（目前是腾讯）就地解掉，
     * 解不动的原样返回，交给前端按老路子处理。
     */
    private JsonNode resolveParsedPlayTarget(JsonNode result) {
        if (result == null || !result.isObject()) {
            return result;
        }
        ObjectNode node = (ObjectNode) result;
        if (!node.has("url") || !node.get("url").isTextual()) {
            return result;
        }
        String url = node.get("url").asText();
        if (!StringUtils.hasText(url)) {
            return result;
        }
        boolean needsParse = node.path("jx").asInt(0) != 0
                || (node.has("parse") && node.path("parse").asInt(0) == 1);
        if (!needsParse) {
            return result;
        }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (DIRECT_MEDIA_PATTERN.matcher(lower).find()) {
            return result;
        }
        String direct = tencentPlayResolver.resolve(url);
        if (!StringUtils.hasText(direct)) {
            return result;
        }
        node.put("url", direct);
        node.put("parse", 0);
        node.put("jx", 0);
        DiagLog.step(log, "FAC play 解析页已就地解出直链");
        return node;
    }

    public Map<String, Object> health() {
        return health(null);
    }

    public Map<String, Object> health(String sessionId) {
        return configService.summary(sessionId);
    }

    private Map<String, String> mapOf(String... values) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < values.length - 1; i += 2) {
            map.put(values[i], values[i + 1]);
        }
        return map;
    }

    private List<JsonNode> extractList(JsonNode data) {
        if (data == null) {
            return List.of();
        }
        if (data.has("list") && data.get("list").isArray()) {
            return java.util.stream.StreamSupport.stream(data.get("list").spliterator(), false).toList();
        }
        if (data.has("data") && data.get("data").has("list") && data.get("data").get("list").isArray()) {
            return java.util.stream.StreamSupport.stream(data.get("data").get("list").spliterator(), false).toList();
        }
        if (data.has("videoList") && data.get("videoList").isArray()) {
            return java.util.stream.StreamSupport.stream(data.get("videoList").spliterator(), false).toList();
        }
        return List.of();
    }

    private boolean isHomeUsable(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        boolean hasClass = node.has("class") && node.get("class").isArray() && node.get("class").size() > 0;
        boolean hasList = node.has("list") && node.get("list").isArray() && node.get("list").size() > 0;
        return hasClass || hasList;
    }

    private ArrayNode defaultClasses() {
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        arr.add(classNode("1", "电影"));
        arr.add(classNode("2", "剧集"));
        arr.add(classNode("3", "综艺"));
        arr.add(classNode("4", "动漫"));
        return arr;
    }

    private ObjectNode classNode(String id, String name) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("type_id", id);
        node.put("type_name", name);
        return node;
    }

    private static final Pattern PAGE_MEDIA_PATTERN = Pattern.compile(
            "(?:https?://[^\"'\\s<>\\\\]+?|/[^\"'\\s<>\\\\]+?)\\.(?:m3u8|mp4|flv)(?:\\?[^\"'\\s<>\\\\]*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DIRECT_MEDIA_PATTERN = Pattern.compile(
            "\\.(?:m3u8|mp4|flv|mkv|ts|m4s|mpd)(?:\\?|$)", Pattern.CASE_INSENSITIVE);

    /**
     * 采集类站点（type != 3）的 vod_play_url 给的常常是播放页地址而不是媒体直链，
     * 例如金鹰资源的 https://hd.kuktxu.com/play/xxxx，真正的流是页面里的 xxxx/index.m3u8。
     * 前端 PlyrPlayer 只认 .m3u8 直链，拿到 HTML 页就是黑屏。
     * 这里抓页面把媒体地址抠出来；抠不到或抓取失败一律返回原地址，不改变任何既有行为。
     *
     * <p>分享页里写的经常是<b>站内相对路径</b>（U酷的 {@code playlist='[{"url":"/20240321/xx/index.m3u8"}]'}、
     * 量子的 v.cdnlz28.com/share/… 同款），只认 http 开头会整条漏掉，于是「源不可用」其实只是没补全路径。
     */
    private String resolvePagePlayUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return url;
        }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return url;
        }
        if (DIRECT_MEDIA_PATTERN.matcher(lower).find()) {
            return url;
        }
        try {
            byte[] body = httpSourceService.fetchRaw(url);
            if (body == null || body.length == 0) {
                return url;
            }
            String html = new String(body, 0, Math.min(body.length, 512 * 1024),
                    java.nio.charset.StandardCharsets.UTF_8);
            Matcher matcher = PAGE_MEDIA_PATTERN.matcher(html);
            if (matcher.find()) {
                String absolute = absolutizeMediaUrl(matcher.group(), url);
                if (absolute == null) {
                    return url;
                }
                DiagLog.step(log, "FAC play 播放页解析出媒体地址: " + absolute);
                return absolute;
            }
        } catch (Throwable ignore) {
            // 解析失败就保持原地址，行为与改动前一致
        }
        return url;
    }

    /**
     * 页面里抠出来的可能是 {@code /20240321/xx/index.m3u8} 这种站内相对路径，按播放页地址补全。
     * 补不全就返回 null，让调用方当「没抠到」处理 —— 返回一个相对路径只会把播放搞坏。
     */
    private String absolutizeMediaUrl(String found, String pageUrl) {
        String candidate = found == null ? "" : found.trim();
        if (candidate.isEmpty()) {
            return null;
        }
        if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
            return candidate;
        }
        try {
            java.net.URI base = java.net.URI.create(pageUrl);
            if (candidate.startsWith("//")) {
                return base.getScheme() + ":" + candidate;
            }
            return base.resolve(candidate).toString();
        } catch (Throwable ignore) {
            return null;
        }
    }

    private String sanitizePlayableUrl(String input) {
        if (!StringUtils.hasText(input)) {
            return input;
        }
        String url = input.trim();

        // Direct URL — return as-is
        if (startsWithPlayableScheme(url) && url.contains("/")) {
            return url;
        }

        // Split by TVBox separator characters and find the URL part
        String[] separators = {"@", ",", "，", "#", "|", ";", "~"};
        for (String sep : separators) {
            if (!url.contains(sep)) continue;
            String[] parts = url.split(Pattern.quote(sep));
            for (String part : parts) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && startsWithPlayableScheme(trimmed) && trimmed.contains("/")) {
                    return trimmed;
                }
            }
        }

        return url;
    }

    private boolean startsWithPlayableScheme(String text) {
        String lower = text.toLowerCase();
        return lower.startsWith("http://")
                || lower.startsWith("https://")
                || lower.startsWith("rtmp://")
                || lower.startsWith("rtsp://")
                || lower.startsWith("ftp://")
                || lower.startsWith("magnet:")
                || lower.startsWith("thunder:")
                || lower.startsWith("ed2k://")
                || lower.startsWith("//");
    }
}
