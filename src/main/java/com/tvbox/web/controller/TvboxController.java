package com.tvbox.web.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.tvbox.web.model.ConfigPayload;
import com.tvbox.web.model.SiteDefinition;
import com.tvbox.web.model.request.CategoryRequest;
import com.tvbox.web.model.request.LoadConfigRequest;
import com.tvbox.web.service.DiagLog;
import com.tvbox.web.service.DownloadService;
import com.tvbox.web.service.ProgressTrackerService;
import com.tvbox.web.service.TvboxFacadeService;
import com.tvbox.web.util.LanAddress;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
@Validated
public class TvboxController {

    private static final Logger log = LoggerFactory.getLogger(TvboxController.class);
    private final TvboxFacadeService facadeService;
    private final ProgressTrackerService progressTracker;
    private final DownloadService downloadService;

    public TvboxController(TvboxFacadeService facadeService,
                          ProgressTrackerService progressTracker,
                          DownloadService downloadService) {
        this.facadeService = facadeService;
        this.progressTracker = progressTracker;
        this.downloadService = downloadService;
    }

    @PostMapping("/config/load")
    public Map<String, Object> loadConfig(HttpSession session,
                                          @Valid @RequestBody LoadConfigRequest request) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "CTL config/load 入口  url=" + request.getUrl());
        String sessionId = session.getId();
        ConfigPayload payload = facadeService.load(sessionId, request.getUrl());
        DiagLog.step(log, "CTL config/load facadeService.load 返回", t0);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("summary", facadeService.health(sessionId));
        data.put("config", stripConfig(payload));
        DiagLog.step(log, "CTL config/load stripConfig 完成, 即将返回", t0);
        return data;
    }

    private Map<String, Object> stripConfig(ConfigPayload payload) {
        Map<String, Object> slim = new LinkedHashMap<>();
        slim.put("spider", payload.getSpider());
        slim.put("wallpaper", payload.getWallpaper());
        slim.put("sites", payload.getSites() != null ? payload.getSites() : new ArrayList<>());
        slim.put("parses", payload.getParses() != null ? new ArrayList<>(payload.getParses().stream().limit(20).toList()) : new ArrayList<>());
        slim.put("flags", payload.getFlags() != null ? payload.getFlags() : new ArrayList<>());
        slim.put("liveCount", payload.getLives() != null ? payload.getLives().size() : 0);
        // 直播源清单要原样发给前端：网页的默认直播地址就是从这里取的
        // （没在设置里配过 liveSourceUrl 时用 lives[0].api），改 default-config.json 即可换源。
        slim.put("lives", payload.getLives() != null ? payload.getLives() : new ArrayList<>());
        slim.put("ruleCount", payload.getRules() != null ? payload.getRules().size() : 0);
        // 播放走代理还是直链按配置声明，前端据此决定，不再每次启动探一遍。
        slim.put("proxyRules", payload.getProxyRules() != null ? payload.getProxyRules() : Map.of());
        return slim;
    }

    @GetMapping("/config")
    public Map<String, Object> getConfig(HttpSession session) {
        return stripConfig(facadeService.getConfig(session.getId()));
    }

    /**
     * 源级体检：逐个源探一次，看它还能不能出东西。jar spider 必须真把 jar 载起来
     * 调一次才知道，所以 46 个源全跑一遍要十几秒 —— 手动触发，不挂在配置加载上。
     */
    @GetMapping("/config/health")
    public Map<String, Object> sourceHealth(HttpSession session) {
        long t0 = System.currentTimeMillis();
        String sessionId = session.getId();
        java.util.List<Map<String, Object>> rows = facadeService.probeSources(sessionId);
        long alive = rows.stream().filter(r -> Boolean.TRUE.equals(r.get("alive"))).count();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("total", rows.size());
        data.put("alive", alive);
        data.put("dead", rows.size() - alive);
        data.put("results", rows);
        DiagLog.step(log, "CTL config/health 返回", t0);
        return data;
    }

    /**
     * 探测一部片能不能播。搜索结果只能拿到片名，能不能播要实际走一遍播放链才知道。
     */
    @GetMapping("/source/{key}/probe-vod")
    public Map<String, Object> probeVod(HttpSession session,
                                        @PathVariable String key,
                                        @RequestParam String id) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> data = facadeService.probePlayable(session.getId(), key, id);
        DiagLog.step(log, "CTL probeVod 返回 key=" + key, t0);
        return data;
    }

    /**
     * 探测一条播放线路能不能用。spider 源的剧集 id 是不透明 token，前端没法直接探，
     * 由这里解成真地址再取一次清单。
     */
    @GetMapping("/source/{key}/probe")
    public Map<String, Object> probeLine(HttpSession session,
                                         @PathVariable String key,
                                         @RequestParam String flag,
                                         @RequestParam String id) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> data = facadeService.probePlayLine(session.getId(), key, flag, id);
        DiagLog.step(log, "CTL probeLine 返回 key=" + key, t0);
        return data;
    }

    /**
     * 一条线路牵涉到的资源主机名，给用户拿去 Clash 加直连规则。
     *
     * <p>有些 CDN 架在境外却只认国内 IP，走代理出去被按地区 404，而清单又是通的 ——
     * 于是「检测通过却放不出来」。走直连还是走代理由系统代理按规则决定，应用层改不了，
     * 只能把域名摊开让用户自己加 {@code DOMAIN-SUFFIX,…,DIRECT}。
     *
     * <p>默认只解首尾两集；{@code mixed=true} 时前端带 {@code scanAll=true} 再来一次。
     * {@code refresh=true} 绕开 5 分钟缓存重扫 —— 源站会把分片换到别的域名上，
     * 扫出来的清单是快照，用户得能手动刷。
     */
    @GetMapping("/source/{key}/resource-domains")
    public Map<String, Object> resourceDomains(HttpSession session,
                                               @PathVariable String key,
                                               @RequestParam(required = false, defaultValue = "") String flag,
                                               @RequestParam String id,
                                               @RequestParam(defaultValue = "false") boolean scanAll,
                                               @RequestParam(defaultValue = "false") boolean refresh) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> data = facadeService.resourceDomains(session.getId(), key, flag, id, scanAll, refresh);
        DiagLog.step(log, "CTL resourceDomains 返回 key=" + key + " scanAll=" + scanAll
                + " refresh=" + refresh, t0);
        return data;
    }

    /**
     * 和 /config/health 一样，但每探完一个源就推一条事件。64 个源全跑完要一分多钟，
     * 等全量返回再标记的话用户要干等 —— 前端用 EventSource 接，收到一条标一条。
     */
    @GetMapping(value = "/config/health/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter sourceHealthStream(HttpSession session) {
        String sessionId = session.getId();
        SseEmitter emitter = new SseEmitter(java.time.Duration.ofMinutes(10).toMillis());
        Object lock = new Object();
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                facadeService.probeSources(sessionId, row -> {
                    synchronized (lock) {
                        try {
                            emitter.send(SseEmitter.event().name("source").data(row));
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                    }
                });
                synchronized (lock) {
                    emitter.send(SseEmitter.event().name("done").data(Map.of("ok", true)));
                }
                emitter.complete();
            } catch (Throwable ex) {
                // 客户端提前断开也会走到这里，探测本身已经跑完或已在收尾
                emitter.completeWithError(ex);
            }
        });
        return emitter;
    }

    @GetMapping("/health")
    public Map<String, Object> health(HttpSession session) {
        return facadeService.health(session.getId());
    }

    /**
     * 本机局域网 IPv4 —— 前端「分享链接」要把 localhost 换成它，手机上才打得开。
     * 容器里看不到宿主机网卡，地址由 docker-compose 从 {@code HOST_LAN_IP} 注入。
     */
    @GetMapping("/lan")
    public Map<String, Object> lan() {
        return Map.of("ip", LanAddress.resolve());
    }

    @GetMapping("/source/{key}/home")
    public JsonNode home(HttpSession session,
                         @PathVariable String key,
                         @RequestParam(defaultValue = "true") boolean filter) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "CTL home 入口  key=" + key + " filter=" + filter);
        JsonNode result = facadeService.home(session.getId(), key, filter);
        DiagLog.step(log, "CTL home facadeService.home 返回, 即将序列化响应", t0);
        return result;
    }

    @PostMapping("/source/{key}/category")
    public JsonNode category(HttpSession session,
                             @PathVariable String key,
                             @RequestBody(required = false) CategoryRequest request) {
        long t0 = System.currentTimeMillis();
        CategoryRequest req = request == null ? new CategoryRequest() : request;
        DiagLog.step(log, "CTL category 入口  key=" + key + " tid=" + req.getTid());
        JsonNode result = facadeService.category(session.getId(), key, req.getTid(), req.getPg(), req.isFilter(), req.getExtend());
        DiagLog.step(log, "CTL category 返回", t0);
        return result;
    }

    @GetMapping("/source/{key}/detail")
    public JsonNode detail(HttpSession session,
                           @PathVariable String key,
                           @RequestParam String id) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "CTL detail 入口  key=" + key + " id=" + id);
        JsonNode result = facadeService.detail(session.getId(), key, id);
        DiagLog.step(log, "CTL detail 返回", t0);
        return result;
    }

    @GetMapping("/source/{key}/search")
    public JsonNode search(HttpSession session,
                           @PathVariable String key,
                           @RequestParam String wd,
                           @RequestParam(defaultValue = "false") boolean quick) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "CTL search 入口  key=" + key + " wd=" + wd);
        JsonNode result = facadeService.search(session.getId(), key, wd, quick);
        DiagLog.step(log, "CTL search 返回", t0);
        return result;
    }

    @GetMapping("/search/all")
    public JsonNode searchAll(HttpSession session,
                              @RequestParam String wd,
                              @RequestParam(defaultValue = "false") boolean quick) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "CTL searchAll 入口  wd=" + wd);

        String sessionId = session.getId();
        ConfigPayload payload = facadeService.getConfig(sessionId);
        java.util.List<SiteDefinition> searchable = payload.getSites().stream()
                .filter(s -> s != null && s.getSearchable() != 0)
                // 体检判死的源不再参与搜索：它们只会拖慢整体并贡献噪音
                .filter(s -> !facadeService.isDeadSource(sessionId, s.getUid()))
                .toList();

        String progressId = progressTracker.createProgress(searchable.size());
        ProgressTrackerService.ProgressInfo progress = progressTracker.getProgress(progressId);

        // Process in background
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            facadeService.searchAllBackground(sessionId, wd, quick, progress);
            if (progress != null) progress.setDone(true);
            DiagLog.step(log, "CTL searchAll 后台完成 progressId=" + progressId);
        });

        com.fasterxml.jackson.databind.node.ObjectNode response = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        response.put("progressId", progressId);
        DiagLog.step(log, "CTL searchAll 返回 progressId=" + progressId, t0);
        return response;
    }

    @GetMapping("/source/{key}/play")
    public JsonNode play(HttpSession session,
                         @PathVariable String key,
                         @RequestParam String flag,
                         @RequestParam String id,
                         @RequestParam(required = false, defaultValue = "false") boolean refresh) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "CTL play 入口  key=" + key + " flag=" + flag + " refresh=" + refresh);
        JsonNode result = facadeService.play(session.getId(), key, flag, id, refresh);
        DiagLog.step(log, "CTL play 返回", t0);
        return result;
    }

    /**
     * 把一集下成本地 mp4。边下分片边解密边管进 ffmpeg 重封装，输出直接流给
     * 浏览器，全程不落临时文件。
     */
    /**
     * 逐集可用性：一条线路里哪几集现在放不了。只在首尾探测结果不一致（有的集能放、
     * 有的不能放）时前端才会来问，齐活的线不花这个钱。
     */
    @GetMapping("/source/{key}/ep-status")
    public Map<String, Object> epStatus(HttpSession session,
                                        @PathVariable String key,
                                        @RequestParam String flag,
                                        @RequestParam String id) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> data = facadeService.epStatus(session.getId(), key, flag, id);
        DiagLog.step(log, "CTL epStatus 返回 key=" + key + " flag=" + flag, t0);
        return data;
    }

    @GetMapping("/source/{key}/download")
    public void download(HttpSession session,
                         @PathVariable String key,
                         @RequestParam String flag,
                         @RequestParam String id,
                         @RequestParam(required = false) String name,
                         HttpServletResponse response) throws IOException {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "CTL download 入口  key=" + key + " flag=" + flag);

        response.setContentType("video/mp4");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''"
                + URLEncoder.encode(safeFileName(name) + ".mp4", StandardCharsets.UTF_8).replace("+", "%20"));
        response.setHeader("Cache-Control", "no-store");

        try {
            OutputStream out = response.getOutputStream();
            downloadService.downloadMp4(session.getId(), key, flag, id, out);
            out.flush();
            DiagLog.step(log, "CTL download 返回", t0);
        } catch (IllegalStateException ex) {
            // 请求没被响应体冲掉时才补状态码，否则只能断了
            if (!response.isCommitted()) {
                response.reset();
                int status = ex.getMessage() != null && ex.getMessage().startsWith("下载任务已满")
                        ? 429 : HttpServletResponse.SC_BAD_GATEWAY;
                response.sendError(status, String.valueOf(ex.getMessage()));
            }
            log.warn("[DOWNLOAD] 失败 key={} id={}: {}", key, id, ex.getMessage());
        } catch (Exception ex) {
            // 客户端中途取消是常态，不值得当错误刷屏
            if (!isClientAbort(ex)) {
                log.warn("[DOWNLOAD] 异常 key={} id={}", key, id, ex);
            }
            if (!response.isCommitted()) {
                response.reset();
                response.sendError(HttpServletResponse.SC_BAD_GATEWAY, String.valueOf(ex.getMessage()));
            }
        }
    }

    /** 文件名不能带路径分隔符和控制字符，否则既能穿越目录也能注入响应头。 */
    private static String safeFileName(String name) {
        String base = name == null ? "" : name.trim();
        base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (base.length() > 120) {
            base = base.substring(0, 120);
        }
        return base.isEmpty() ? "video" : base;
    }

    private static boolean isClientAbort(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            String type = t.getClass().getName();
            if (type.contains("ClientAbort") || type.contains("Broken pipe") || type.contains("AsyncRequestNotUsable")) {
                return true;
            }
        }
        return false;
    }

    @PostMapping("/batch/detail")
    public JsonNode batchDetail(HttpSession session,
                                @RequestBody JsonNode request) {
        DiagLog.step(log, "CTL batch/detail 入口");
        com.fasterxml.jackson.databind.node.ArrayNode items = (com.fasterxml.jackson.databind.node.ArrayNode) request.get("items");

        if (items == null || items.isEmpty()) {
            com.fasterxml.jackson.databind.node.ObjectNode response = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            response.putArray("results");
            return response;
        }

        String sessionId = session.getId();
        String progressId = progressTracker.createProgress(items.size());
        ProgressTrackerService.ProgressInfo progress = progressTracker.getProgress(progressId);

        // Process in background thread
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(
                    Math.min(items.size(), 6));
            java.util.List<java.util.concurrent.CompletableFuture<JsonNode>> futures = new java.util.ArrayList<>();

            for (JsonNode item : items) {
                String key = item.has("key") ? item.get("key").asText() : "";
                String id = item.has("id") ? item.get("id").asText() : "";
                futures.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    if (progress != null) progress.setCurrentSource(key);
                    try {
                        JsonNode detail = facadeService.detail(sessionId, key, id);
                        com.fasterxml.jackson.databind.node.ObjectNode resultNode =
                                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                        resultNode.put("key", key);
                        resultNode.put("id", id);
                        resultNode.set("detail", detail);
                        if (progress != null) {
                            progress.addResult(resultNode);
                            progress.incrementCompleted();
                        }
                        return resultNode;
                    } catch (Exception e) {
                        com.fasterxml.jackson.databind.node.ObjectNode errNode =
                                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                        errNode.put("key", key);
                        errNode.put("id", id);
                        errNode.putNull("detail");
                        errNode.put("error", e.getMessage());
                        if (progress != null) {
                            progress.addResult(errNode);
                            progress.incrementCompleted();
                            progress.incrementFailed();
                        }
                        return errNode;
                    }
                }, executor));
            }

            // Wait for all to complete
            for (java.util.concurrent.CompletableFuture<JsonNode> f : futures) {
                try {
                    f.get(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }
            executor.shutdown();

            if (progress != null) {
                progress.setDone(true);
            }
            DiagLog.step(log, "CTL batch/detail 后台处理完成 progressId=" + progressId);
        });

        // Return progressId immediately
        com.fasterxml.jackson.databind.node.ObjectNode response = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        response.put("progressId", progressId);
        DiagLog.step(log, "CTL batch/detail 返回 progressId=" + progressId);
        return response;
    }

    @GetMapping("/progress/{id}")
    public JsonNode getProgress(@PathVariable String id) {
        ProgressTrackerService.ProgressInfo progress = progressTracker.getProgress(id);
        com.fasterxml.jackson.databind.node.ObjectNode result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        if (progress == null) {
            result.put("found", false);
        } else {
            result.put("found", true);
            result.put("total", progress.getTotal());
            result.put("completed", progress.getCompleted());
            result.put("failed", progress.getFailed());
            result.put("currentSource", progress.getCurrentSource());
            result.put("done", progress.isDone());
            if (progress.isDone() && !progress.getResults().isEmpty()) {
                result.set("results", com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode().addAll(progress.getResults()));
                progressTracker.removeProgress(id);
            }
        }
        return result;
    }
}
