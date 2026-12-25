package com.tvbox.web.service;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderApi;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tvbox.web.model.ConfigPayload;
import com.tvbox.web.model.SiteDefinition;
import android.app.Activity;
import android.app.Application;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassWriter;
import org.springframework.asm.Opcodes;
import org.springframework.asm.Type;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

@Service
public class JarSpiderService implements DisposableBean, InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(JarSpiderService.class);
    private static final AtomicInteger SPIDER_THREAD_COUNTER = new AtomicInteger();

    private static final Pattern PLAY_URL_PREFIX_PATTERN = Pattern.compile("^[^,，]{1,30}[,，](.+)$");
    private static final String RUNTIME_PATCH_VERSION = "compat-20260423h";
    private static final String DEX_PATCH_VERSION = "compat-20260421a";
    private static final String GLOBAL_SESSION_KEY = "__global__";
    private static final String PROXY_CLASS = "com.github.catvod.spider.Proxy";

    private final ConfigService configService;
    private final ObjectMapper objectMapper;
    private final SpiderBridgeService spiderBridgeService;
    private final ScriptSpiderService scriptSpiderService;
    private final AppPathsService appPathsService;

    @Value("${app.dex2jar-command:}")
    private String dex2jarCommand;

    @Value("${server.port:18080}")
    private String serverPort;

    @Value("${app.spider-operation-timeout-seconds:25}")
    private long spiderOperationTimeoutSeconds;

    @Value("${app.spider-operation-max-concurrency:4}")
    private int spiderOperationMaxConcurrency;

    @Value("${app.spider-operation-queue-capacity:8}")
    private int spiderOperationQueueCapacity;

    @Value("${app.spider-cache-max-classloaders:12}")
    private int spiderCacheMaxClassloaders;

    @Value("${app.spider-cache-max-spiders:48}")
    private int spiderCacheMaxSpiders;

    private BoundedCache<String, URLClassLoader> classLoaderMap;
    private BoundedCache<String, Object> spiderMap;
    private BoundedCache<String, Path> dexConvertedJarMap;
    private BoundedCache<String, Path> runtimePreparedJarMap;
    private BoundedCache<String, Method> proxyMethodMap;
    private BoundedCache<String, String> spiderRuntimeKeyMap;
    private BoundedCache<String, String> siteRuntimeKeyMap;
    private BoundedCache<String, String> recentProxyRuntimeKeyMap;
    private ExecutorService spiderOperationExecutor;
    private ThreadPoolExecutor spiderOperationThreadPool;
    private final Application androidApplication = new Application();
    private final Activity androidContext = new Activity();

    public JarSpiderService(ConfigService configService,
                            ObjectMapper objectMapper,
                            SpiderBridgeService spiderBridgeService,
                            ScriptSpiderService scriptSpiderService,
                            AppPathsService appPathsService) {
        this.configService = configService;
        this.objectMapper = objectMapper;
        this.spiderBridgeService = spiderBridgeService;
        this.scriptSpiderService = scriptSpiderService;
        this.appPathsService = appPathsService;
    }

    @Override
    public void afterPropertiesSet() {
        int defaultConcurrency = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        int concurrency = Math.max(1, spiderOperationMaxConcurrency > 0 ? spiderOperationMaxConcurrency : defaultConcurrency);
        int queueCapacity = Math.max(1, spiderOperationQueueCapacity);
        BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>(queueCapacity);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                concurrency,
                concurrency,
                30L,
                TimeUnit.SECONDS,
                queue,
                runnable -> {
                    Thread thread = new Thread(runnable, "tvbox-spider-op-" + SPIDER_THREAD_COUNTER.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(false);
        this.spiderOperationThreadPool = executor;
        this.spiderOperationExecutor = executor;

        int maxClassloaders = Math.max(4, spiderCacheMaxClassloaders);
        int maxSpiders = Math.max(8, spiderCacheMaxSpiders);
        this.classLoaderMap = new BoundedCache<>(maxClassloaders, (key, loader) -> closeLoader(loader));
        this.spiderMap = new BoundedCache<>(maxSpiders);
        this.dexConvertedJarMap = new BoundedCache<>(maxClassloaders);
        this.runtimePreparedJarMap = new BoundedCache<>(maxClassloaders);
        this.proxyMethodMap = new BoundedCache<>(maxClassloaders * 2);
        this.spiderRuntimeKeyMap = new BoundedCache<>(maxSpiders * 2);
        this.siteRuntimeKeyMap = new BoundedCache<>(maxSpiders * 3);
        this.recentProxyRuntimeKeyMap = new BoundedCache<>(maxClassloaders);
    }

    private void closeLoader(URLClassLoader loader) {
        if (loader == null) return;
        try {
            loader.close();
        } catch (Exception ignore) {
        }
    }

    private String normalizeSessionId(String sessionId) {
        return StringUtils.hasText(sessionId) ? sessionId.trim() : GLOBAL_SESSION_KEY;
    }

    private String siteRuntimeKey(String sessionId, String siteKey) {
        return normalizeSessionId(sessionId) + "|" + siteKey;
    }

    private void rememberRecentProxyRuntimeKey(String sessionId, String runtimeKey) {
        if (StringUtils.hasText(runtimeKey)) {
            recentProxyRuntimeKeyMap.put(normalizeSessionId(sessionId), runtimeKey);
        }
    }

    private String recentProxyRuntimeKey(String sessionId) {
        return recentProxyRuntimeKeyMap.getOrDefault(normalizeSessionId(sessionId), "");
    }

    public JsonNode home(String sessionId, SiteDefinition site, boolean filter) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "JAR home 开始  site=" + site.getName() + " key=" + site.getKey(), t0);
        if (scriptSpiderService.supports(site)) {
            DiagLog.step(log, "JAR home 转发到ScriptSpiderService", t0);
            return scriptSpiderService.home(site, filter);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(sessionId, site, "home", spider -> loadHomeNode(spider, site, filter)),
                () -> spiderBridgeService.home(site, filter),
                true);
    }

    public JsonNode home(SiteDefinition site, boolean filter) {
        return home(null, site, filter);
    }

    public JsonNode homeLocal(SiteDefinition site, boolean filter) {
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.home(site, filter);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(null, site, "home", spider -> loadHomeNode(spider, site, filter)),
                () -> null,
                false);
    }

    private JsonNode loadHomeNode(Object spider, SiteDefinition site, boolean filter) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "JAR loadHomeNode 开始  site=" + site.getName());
        String homeContentRaw = invokeHomeContent(spider, filter);
        DiagLog.step(log, "JAR invokeHomeContent 返回  rawLen=" + (homeContentRaw != null ? homeContentRaw.length() : 0), t0);
        JsonNode home = readJson(homeContentRaw);
        if (isHomeEmpty(home) && filter) {
            DiagLog.step(log, "JAR homeContent filter=true结果为空, 重试filter=false", t0);
            homeContentRaw = invokeHomeContent(spider, false);
            DiagLog.step(log, "JAR invokeHomeContent(filter=false) 返回  rawLen=" + (homeContentRaw != null ? homeContentRaw.length() : 0), t0);
            home = readJson(homeContentRaw);
        }
        ObjectNode result = toObjectNode(home);
        boolean needsVideoList = !result.has("list") || !result.get("list").isArray() || result.get("list").isEmpty();
        if (isHomeEmpty(home) || needsVideoList) {
            DiagLog.step(log, "JAR home list为空, 尝试homeVideoContent", t0);
            String videoRaw = invokeHomeVideoContent(spider);
            DiagLog.step(log, "JAR invokeHomeVideoContent 返回  rawLen=" + (videoRaw != null ? videoRaw.length() : 0), t0);
            JsonNode videoNode = readJson(videoRaw);
            if (videoNode != null && videoNode.isObject() && videoNode.has("list") && videoNode.get("list").isArray()) {
                result.set("list", videoNode.get("list"));
            } else if (videoNode != null && videoNode.isArray()) {
                result.set("list", videoNode);
            }
        }
        ensureHomeClassesFromSite(site, result);
        if (!result.has("list") || !result.get("list").isArray()) {
            result.set("list", JsonNodeFactory.instance.arrayNode());
        }
        int listSize = result.has("list") && result.get("list").isArray() ? result.get("list").size() : 0;
        DiagLog.step(log, "JAR loadHomeNode 完成  listSize=" + listSize, t0);
        return result;
    }

    private ObjectNode toObjectNode(JsonNode node) {
        if (node != null && node.isObject()) {
            return (ObjectNode) node;
        }
        return JsonNodeFactory.instance.objectNode();
    }

    private boolean isHomeEmpty(JsonNode node) {
        if (node == null) {
            return true;
        }
        if (!node.isObject()) {
            return node.isEmpty();
        }
        boolean hasList = node.has("list") && node.get("list").isArray() && node.get("list").size() > 0;
        boolean hasClass = node.has("class") && node.get("class").isArray() && node.get("class").size() > 0;
        return !hasList && !hasClass;
    }

    private void ensureHomeClassesFromSite(SiteDefinition site, ObjectNode home) {
        if (home.has("class") && home.get("class").isArray() && home.get("class").size() > 0) {
            return;
        }
        ArrayNode classes = JsonNodeFactory.instance.arrayNode();
        if (site.getCategories() != null) {
            for (String category : site.getCategories()) {
                if (!StringUtils.hasText(category)) {
                    continue;
                }
                ObjectNode row = JsonNodeFactory.instance.objectNode();
                row.put("type_id", category);
                row.put("type_name", category);
                classes.add(row);
            }
        }
        home.set("class", classes);
    }

    public JsonNode category(String sessionId, SiteDefinition site, String tid, String pg, boolean filter, Map<String, String> extend) {
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.category(site, tid, pg, filter, extend);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(sessionId, site, "category", spider -> loadCategoryNode(spider, tid, pg, filter, extend)),
                () -> spiderBridgeService.category(site, tid, pg, filter, extend),
                true);
    }

    public JsonNode category(SiteDefinition site, String tid, String pg, boolean filter, Map<String, String> extend) {
        return category(null, site, tid, pg, filter, extend);
    }

    public JsonNode categoryLocal(SiteDefinition site, String tid, String pg, boolean filter, Map<String, String> extend) {
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.category(site, tid, pg, filter, extend);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(null, site, "category", spider -> loadCategoryNode(spider, tid, pg, filter, extend)),
                () -> null,
                false);
    }

    public JsonNode detail(String sessionId, SiteDefinition site, String id) {
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.detail(site, id);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(sessionId, site, "detail", spider -> readJson(invokeDetailContent(spider, id))),
                () -> spiderBridgeService.detail(site, id),
                true);
    }

    public JsonNode detail(SiteDefinition site, String id) {
        return detail(null, site, id);
    }

    public JsonNode detailLocal(SiteDefinition site, String id) {
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.detail(site, id);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(null, site, "detail", spider -> readJson(invokeDetailContent(spider, id))),
                () -> null,
                false);
    }

    public JsonNode search(String sessionId, SiteDefinition site, String wd, boolean quick) {
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.search(site, wd, quick);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(sessionId, site, "search", spider -> readJson(invokeSearchContent(spider, wd, quick))),
                () -> spiderBridgeService.search(site, wd, quick),
                true);
    }

    public JsonNode search(SiteDefinition site, String wd, boolean quick) {
        return search(null, site, wd, quick);
    }

    public JsonNode searchLocal(SiteDefinition site, String wd, boolean quick) {
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.search(site, wd, quick);
        }
        return executeWithFallback(site,
                () -> executeSpiderOperation(null, site, "search", spider -> readJson(invokeSearchContent(spider, wd, quick))),
                () -> null,
                false);
    }

    public JsonNode play(String sessionId, SiteDefinition site, String flag, String id, List<String> vipFlags) {
        String normalizedId = sanitizePlayableUrl(id);
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.play(site, flag, normalizedId, vipFlags);
        }
        JsonNode node = executeWithFallback(site,
                () -> executeSpiderOperation(sessionId, site, "play", spider -> readJson(invokePlayerContent(spider, flag, normalizedId, vipFlags))),
                () -> spiderBridgeService.play(site, flag, normalizedId, vipFlags),
                true);
        if (node != null && node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            if (!obj.has("flag")) {
                obj.put("flag", flag);
            }
            if (!obj.has("key")) {
                obj.put("key", normalizedId);
            }
            if (obj.has("url") && obj.get("url").isTextual()) {
                obj.put("url", sanitizePlayableUrl(obj.get("url").asText()));
            }
        }
        return finalizePlayNode(site, node, flag, normalizedId);
    }

    public JsonNode play(SiteDefinition site, String flag, String id, List<String> vipFlags) {
        return play(null, site, flag, id, vipFlags);
    }

    public JsonNode playLocal(SiteDefinition site, String flag, String id, List<String> vipFlags) {
        String normalizedId = sanitizePlayableUrl(id);
        if (scriptSpiderService.supports(site)) {
            return scriptSpiderService.play(site, flag, normalizedId, vipFlags);
        }
        JsonNode node = executeWithFallback(site,
                () -> executeSpiderOperation(null, site, "play", spider -> readJson(invokePlayerContent(spider, flag, normalizedId, vipFlags))),
                () -> null,
                false);
        if (node != null && node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            if (!obj.has("flag")) {
                obj.put("flag", flag);
            }
            if (!obj.has("key")) {
                obj.put("key", normalizedId);
            }
            if (obj.has("url") && obj.get("url").isTextual()) {
                obj.put("url", sanitizePlayableUrl(obj.get("url").asText()));
            }
        }
        return finalizePlayNode(site, node, flag, normalizedId);
    }

    private JsonNode executeWithFallback(SiteDefinition site, Supplier<JsonNode> localExecutor, Supplier<JsonNode> bridgeExecutor, boolean allowBridgeFallback) {
        try {
            JsonNode result = localExecutor.get();
            // If result is empty/useless and bridge is available, try bridge
            if (isResultEmpty(result) && allowBridgeFallback && spiderBridgeService.enabled()) {
                DiagLog.step(log, "JAR 本地结果为空, 尝试bridge回退");
                try {
                    JsonNode bridgeResult = bridgeExecutor.get();
                    if (!isResultEmpty(bridgeResult)) {
                        DiagLog.step(log, "JAR bridge回退成功");
                        return bridgeResult;
                    }
                } catch (Throwable ex) {
                    DiagLog.step(log, "JAR bridge回退也失败: " + ex.getMessage());
                }
            }
            return result;
        } catch (IllegalStateException ex) {
            if (allowBridgeFallback && spiderBridgeService.enabled()) {
                DiagLog.step(log, "JAR 本地执行异常, 尝试bridge回退");
                try {
                    return bridgeExecutor.get();
                } catch (Throwable bridgeEx) {
                    DiagLog.step(log, "JAR bridge回退失败: " + bridgeEx.getMessage());
                }
            }
            throw ex;
        }
    }

    private boolean isResultEmpty(JsonNode node) {
        if (node == null || !node.isObject()) return true;
        boolean hasClass = node.has("class") && node.get("class").isArray() && node.get("class").size() > 0;
        boolean hasList = node.has("list") && node.get("list").isArray() && node.get("list").size() > 0;
        // Also check for _bridge_raw or raw (non-JSON responses wrapped as objects)
        boolean isRaw = node.has("_bridge_raw") || (node.has("raw") && !node.has("list") && !node.has("class"));
        return !hasClass && !hasList && !isRaw;
    }

    private <T> T executeSpiderOperation(String sessionId, SiteDefinition site, String operationName, Function<Object, T> operation) {
        long t0 = System.currentTimeMillis();
        DiagLog.step(log, "JAR executeSpiderOperation 开始 op=" + operationName + " site=" + site.getKey());
        try {
            Object spider = getOrCreateSpider(sessionId, site, false);
            DiagLog.step(log, "JAR getOrCreateSpider 返回 (正常模式)", t0);
            T result = runSpiderOperationWithTimeout(site, operationName, () -> operation.apply(spider));
            DiagLog.step(log, "JAR executeSpiderOperation 完成 op=" + operationName, t0);
            return result;
        } catch (Throwable ex) {
            if (!isJvmCompatibilityFailure(ex)) {
                DiagLog.step(log, "JAR executeSpiderOperation 失败(非JVM兼容): " + ex.getMessage(), t0);
                throw new IllegalStateException("Spider 调用失败: " + ex.getMessage(), ex);
            }
            DiagLog.step(log, "JAR executeSpiderOperation JVM兼容失败, 重试兼容模式", t0);
            try {
                Object spider = getOrCreateSpider(sessionId, site, true);
                DiagLog.step(log, "JAR getOrCreateSpider 返回 (兼容模式)", t0);
                T result = runSpiderOperationWithTimeout(site, operationName, () -> operation.apply(spider));
                DiagLog.step(log, "JAR executeSpiderOperation 完成(兼容模式) op=" + operationName, t0);
                return result;
            } catch (Throwable retry) {
                if (retry instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException("Spider 调用失败: " + retry.getMessage(), retry);
            }
        }
    }

    private <T> T runSpiderOperationWithTimeout(SiteDefinition site, String operationName, Callable<T> callable) throws Exception {
        ExecutorService executor = spiderOperationExecutor;
        if (executor == null) {
            throw new IllegalStateException("Spider executor not initialized");
        }
        Future<T> future;
        try {
            future = executor.submit(callable);
        } catch (RejectedExecutionException ex) {
            throw new IllegalStateException("Spider executor busy: " + spiderExecutorStats(), ex);
        }
        try {
            long timeoutSeconds = Math.max(1L, spiderOperationTimeoutSeconds);
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            String siteLabel = firstNonBlank(site == null ? null : site.getName(),
                    site == null ? null : site.getKey(),
                    site == null ? null : site.getApi(),
                    "unknown");
            throw new IllegalStateException("Spider 调用超时(" + spiderOperationTimeoutSeconds + "s): " + siteLabel + " / " + operationName, ex);
        } catch (java.util.concurrent.ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Spider 调用失败: " + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Spider 调用被中断", ex);
        }
    }

    private Object getOrCreateSpider(String sessionId, SiteDefinition site) {
        return getOrCreateSpider(sessionId, site, false);
    }

    private Object getOrCreateSpider(String sessionId, SiteDefinition site, boolean forceJvmCompatible) {
        long t0 = System.currentTimeMillis();
        if (!StringUtils.hasText(site.getApi())) {
            throw new IllegalArgumentException("site.api 为空");
        }
        if (site.getApi().endsWith(".js") || site.getApi().contains(".js?")) {
            throw new IllegalStateException("当前站点为 JS Spider，请配置 app.spider-bridge-url 走桥接执行");
        }
        String spiderKey = buildSpiderCacheKey(sessionId, site, forceJvmCompatible);
        String knownRuntimeKey = spiderRuntimeKeyMap.get(spiderKey);
        if (StringUtils.hasText(knownRuntimeKey)) {
            bindSiteRuntimeKey(sessionId, site, knownRuntimeKey);
        }
        Object cached = spiderMap.get(spiderKey);
        if (cached != null) {
            DiagLog.step(log, "JAR getOrCreateSpider 命中缓存", t0);
            return cached;
        }

        DiagLog.step(log, "JAR getOrCreateSpider 缓存未命中  api=" + site.getApi());
        String baseName = site.getApi().replace("csp_", "");

        // Try multiple class name variants for Guard→non-Guard fallback
        String[] classNames = buildClassNameCandidates(baseName);
        Path jarPath = null;
        Path chosenPath = null;
        Object spider = null;
        String lastError = "";
        Throwable lastException = null;

        for (String className : classNames) {
            DiagLog.step(log, "JAR 尝试加载 className=" + className);
            try {
                if (jarPath == null) {
                    jarPath = resolveJar(sessionId, site);
                    DiagLog.step(log, "JAR resolveJar 完成  path=" + jarPath, t0);
                }
                Path loadPath = jarPath;
                if (isDexOnlyJar(jarPath)) {
                    loadPath = ensureDexJarConverted(jarPath, className);
                }
                chosenPath = forceJvmCompatible ? ensureJvmCompatibleJar(loadPath) : loadPath;
                spider = instantiateSpider(chosenPath, className, site);
                DiagLog.step(log, "JAR instantiateSpider 成功  className=" + className, t0);
                break;
            } catch (Throwable ex) {
                String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getName();
                // 截断到 60 字符会把 "java.lang.VerifyError: ..." 这种根因刚好切掉，
                // 排障时完全看不出发生了什么，放宽到 200。
                lastError = className + " -> " + (msg.length() > 200 ? msg.substring(0, 200) : msg);
                lastException = ex;
                DiagLog.step(log, "JAR className尝试失败: " + lastError);
            }
        }

        if (spider == null) {
            // 必须把最后一次异常作为 cause 传下去：instantiateSpider 已经把 VerifyError 这类
            // JVM 兼容性错误包在 cause 里了，这里若只留字符串，executeSpiderOperation 里的
            // isJvmCompatibilityFailure 顺着 cause 链什么也看不到，兼容模式（重写 jar）
            // 就永远不会触发，这个源会永久不可用。
            throw new IllegalStateException("创建 Spider 失败: all classNames failed. Last: " + lastError, lastException);
        }

        String runtimeKey = chosenPath.toString();
        bindSiteRuntimeKey(sessionId, site, runtimeKey);
        spiderMap.put(spiderKey, spider);
        spiderRuntimeKeyMap.put(spiderKey, runtimeKey);
        DiagLog.step(log, "JAR getOrCreateSpider 完成  spiderMapSize=" + spiderMap.size(), t0);
        return spider;
    }

    /**
     * Build class name candidates for spider resolution.
     * e.g. "WoGGGuard" → ["WoGGGuard", "WoGG", "Wogg", "WoGg"]
     * This handles the Guard→non-Guard fallback and case variations.
     */
    private String[] buildClassNameCandidates(String baseName) {
        String pkg = "com.github.catvod.spider.";
        java.util.List<String> names = new java.util.ArrayList<>();
        names.add(pkg + baseName);

        // If name ends with "Guard", try stripping it
        if (baseName.endsWith("Guard")) {
            String stripped = baseName.substring(0, baseName.length() - "Guard".length());
            if (!stripped.isEmpty()) {
                names.add(pkg + stripped);
                // Also try lowercase-first-letter variant (WoGG → Wogg)
                if (stripped.length() > 1 && Character.isUpperCase(stripped.charAt(0))) {
                    String lcFirst = Character.toLowerCase(stripped.charAt(0)) + stripped.substring(1);
                    if (!lcFirst.equals(stripped)) {
                        names.add(pkg + lcFirst);
                    }
                }
            }
        }
        return names.toArray(new String[0]);
    }

    private String buildSpiderKey(String sessionId, SiteDefinition site) {
        return md5(String.join("|",
                normalizeSessionId(sessionId),
                configService.getConfigUrl(sessionId) == null ? "" : configService.getConfigUrl(sessionId),
                site.getUid() == null ? "" : site.getUid(),
                site.getKey() == null ? "" : site.getKey(),
                site.getApi() == null ? "" : site.getApi(),
                site.getJar() == null ? "" : site.getJar(),
                site.getExtText()));
    }

    private String buildSpiderCacheKey(String sessionId, SiteDefinition site, boolean forceJvmCompatible) {
        return buildSpiderKey(sessionId, site) + (forceJvmCompatible ? "|jvm" : "|orig");
    }

    private void bindSiteRuntimeKey(String sessionId, SiteDefinition site, String runtimeKey) {
        if (!StringUtils.hasText(runtimeKey) || site == null) {
            return;
        }
        rememberRecentProxyRuntimeKey(sessionId, runtimeKey);
        putSiteRuntimeKey(sessionId, site.getUid(), runtimeKey);
        putSiteRuntimeKey(sessionId, site.getKey(), runtimeKey);
        putSiteRuntimeKey(sessionId, site.getApi(), runtimeKey);
        putSiteRuntimeKey(sessionId, site.getName(), runtimeKey);
    }

    private void putSiteRuntimeKey(String sessionId, String key, String runtimeKey) {
        if (StringUtils.hasText(key)) {
            siteRuntimeKeyMap.put(siteRuntimeKey(sessionId, key), runtimeKey);
        }
    }

    private Path ensureDexJarConverted(Path jarPath, String requiredClassName) {
        return dexConvertedJarMap.computeIfAbsent(jarPath.toString(), key -> {
            try {
                Path dexDir = configService.getCacheDir().resolve("dex-jars");
                Files.createDirectories(dexDir);
                String token = md5(DEX_PATCH_VERSION + "|" + jarPath.toAbsolutePath() + "|" + Files.getLastModifiedTime(jarPath).toMillis());
                Path outputJar = dexDir.resolve(token + ".jar");
                if (Files.exists(outputJar)
                        && Files.size(outputJar) > 0
                        && jarContainsClass(outputJar, requiredClassName)) {
                    patchConvertedJarIfNeeded(outputJar);
                    return outputJar;
                }
                Files.deleteIfExists(outputJar);

                Path dexFile = extractPrimaryDex(jarPath);
                try {
                    runDex2JarCommand(dexFile, outputJar);
                } finally {
                    Files.deleteIfExists(dexFile);
                }

                if (!Files.exists(outputJar) || Files.size(outputJar) == 0) {
                    throw new IllegalStateException("dex 转换后 jar 为空");
                }
                if (!jarContainsClass(outputJar, requiredClassName)) {
                    Files.deleteIfExists(outputJar);
                    throw new IllegalStateException("dex 转换结果缺少目标类: " + requiredClassName);
                }
                patchConvertedJarIfNeeded(outputJar);
                return outputJar;
            } catch (Exception ex) {
                throw new IllegalStateException("Spider JAR 为 Android dex 格式，本地转换失败: " + ex.getMessage() + "。可配置 app.dex2jar-command 或 app.spider-bridge-url", ex);
            }
        });
    }

    private Path ensureJvmCompatibleJar(Path jarPath) {
        String cacheKey = buildRuntimeJarCacheKey(jarPath);
        return runtimePreparedJarMap.computeIfAbsent(cacheKey, key -> {
            try {
                Path runtimeDir = configService.getCacheDir().resolve("runtime-jars");
                Files.createDirectories(runtimeDir);
                Path outputJar = runtimeDir.resolve(md5(key) + ".jar");
                if (Files.exists(outputJar) && Files.size(outputJar) > 0) {
                    return outputJar;
                }
                rewriteJarForJvm(jarPath, outputJar);
                return outputJar;
            } catch (Exception ex) {
                throw new IllegalStateException("Spider JAR JVM 兼容处理失败: " + ex.getMessage(), ex);
            }
        });
    }

    private Object instantiateSpider(Path jarPath, String className, SiteDefinition site) {
        try {
            URLClassLoader loader = ensureClassLoader(jarPath);
            Class<?> spiderClass = loader.loadClass(className);
            Object spider = spiderClass.getDeclaredConstructor().newInstance();
            initSpiderIfPossible(spiderClass, spider, site);
            initSpiderApiIfPossible(spiderClass, spider);
            patchSpiderStateIfNeeded(spider, site);
            warmUpSpiderIfNeeded(spider, site);
            return spider;
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Throwable ex) {
            Throwable root = unwrapRootCause(ex);
            String detail = root == null ? ex.getClass().getName() : root.getClass().getName();
            String message = root == null ? ex.getMessage() : root.getMessage();
            if (StringUtils.hasText(message)) {
                detail = detail + ": " + message;
            }
            throw new IllegalStateException("创建 Spider 失败: " + className + " -> " + detail, ex);
        }
    }

    private boolean isJvmCompatibilityFailure(Throwable ex) {
        // 沿整条 cause 链找，不能只看最深那一个节点：最深节点没有 cause，
        // 原来那样遍历等于只检查一个元素，中间层包着的 VerifyError 会被漏掉。
        for (Throwable root = ex; root != null; root = root.getCause()) {
            if (root instanceof VerifyError
                    || root instanceof ClassFormatError
                    || root instanceof UnsupportedClassVersionError) {
                return true;
            }
            String message = root.getMessage();
            if (StringUtils.hasText(message)) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("stackmap frame")
                        || lower.contains("illegal modifiers")
                        || lower.contains("bad type on operand stack")
                        || lower.contains("type on operand stack")
                        || lower.contains("inconsistent stackmap")
                        || lower.contains("expecting a stackmap frame")) {
                    return true;
                }
            }
        }
        return false;
    }

    private String buildRuntimeJarCacheKey(Path jarPath) {
        try {
            return RUNTIME_PATCH_VERSION
                    + "|"
                    + jarPath.toAbsolutePath()
                    + "|"
                    + Files.getLastModifiedTime(jarPath).toMillis()
                    + "|"
                    + Files.size(jarPath);
        } catch (IOException ex) {
            return RUNTIME_PATCH_VERSION + "|" + jarPath.toAbsolutePath();
        }
    }

    private void rewriteJarForJvm(Path sourceJar, Path outputJar) throws IOException {
        long t0 = System.currentTimeMillis();
        long sourceSize = Files.size(sourceJar);
        DiagLog.step(log, "JAR rewriteJarForJvm 开始  sourceSize=" + sourceSize);
        Path parent = outputJar.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tempJar = Files.createTempFile(parent, "runtime-", ".jar");
        int classCount = 0;
        try (JarFile jarFile = new JarFile(sourceJar.toFile());
             URLClassLoader resolveLoader = new URLClassLoader(new URL[]{sourceJar.toUri().toURL()}, Thread.currentThread().getContextClassLoader());
             BufferedOutputStream out = new BufferedOutputStream(Files.newOutputStream(tempJar));
             JarOutputStream jarOut = new JarOutputStream(out)) {
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory() || isSignatureEntry(entry.getName())) {
                    continue;
                }

                JarEntry targetEntry = new JarEntry(entry.getName());
                if (entry.getTime() > 0) {
                    targetEntry.setTime(entry.getTime());
                }
                jarOut.putNextEntry(targetEntry);
                try (InputStream in = jarFile.getInputStream(entry)) {
                    if (entry.getName().endsWith(".class")) {
                        jarOut.write(rewriteClassForJvm(in.readAllBytes(), resolveLoader));
                        classCount++;
                    } else {
                        in.transferTo(jarOut);
                    }
                }
                jarOut.closeEntry();
                if (classCount > 0 && classCount % 500 == 0) {
                    DiagLog.step(log, "JAR rewriteJarForJvm 进度  classesRewritten=" + classCount, t0);
                }
            }
        } catch (Throwable ex) {
            Files.deleteIfExists(tempJar);
            throw ex;
        }
        Files.move(tempJar, outputJar, StandardCopyOption.REPLACE_EXISTING);
        DiagLog.step(log, "JAR rewriteJarForJvm 完成  classesRewritten=" + classCount
                + " outputSize=" + Files.size(outputJar), t0);
    }

    private boolean isSignatureEntry(String entryName) {
        if (!StringUtils.hasText(entryName)) {
            return false;
        }
        String upper = entryName.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("META-INF/")) {
            return false;
        }
        String fileName = upper.substring("META-INF/".length());
        return fileName.endsWith(".SF")
                || fileName.endsWith(".RSA")
                || fileName.endsWith(".DSA")
                || fileName.startsWith("SIG-");
    }

    private byte[] rewriteClassForJvm(byte[] classBytes, ClassLoader resolveLoader) {
        Throwable lastFailure = null;
        int[] readerFlags = {ClassReader.SKIP_FRAMES, 0, ClassReader.EXPAND_FRAMES};
        boolean[] writerModes = {false, true};
        for (int readerFlag : readerFlags) {
            for (boolean copyReaderPool : writerModes) {
                try {
                    return rewriteClassForJvm(classBytes, resolveLoader, copyReaderPool, readerFlag);
                } catch (Throwable ex) {
                    lastFailure = ex;
                }
            }
        }
        if (lastFailure != null) {
            lastFailure.printStackTrace();
        }
        return classBytes;
    }

    private byte[] rewriteClassForJvm(byte[] classBytes, ClassLoader resolveLoader, boolean copyReaderPool, int readerFlag) {
        try {
            final Map<String, List<String>> inferredObjectNewTypes = inferObjectNewTypes(classBytes);
            ClassReader reader = new ClassReader(classBytes);
            ClassWriter writer = copyReaderPool
                    ? new SafeFrameClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS, resolveLoader)
                    : new SafeFrameClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS, resolveLoader);
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                private boolean interfaceClass;
                private String className;
                private String superClassName;
                private boolean hasNoArgConstructor;
                private final Set<String> constructorDescriptors = new HashSet<>();

                @Override
                public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                    className = name;
                    superClassName = superName;
                    interfaceClass = (access & Opcodes.ACC_INTERFACE) != 0;
                    super.visit(Math.max(version, Opcodes.V1_8), access, name, signature, superName, interfaces);
                }

                @Override
                public org.springframework.asm.MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                    if ("<init>".equals(name) && "()V".equals(descriptor)) {
                        hasNoArgConstructor = true;
                    }
                    if ("<init>".equals(name)) {
                        constructorDescriptors.add(descriptor);
                    }
                    if (interfaceClass) {
                        access &= ~Opcodes.ACC_BRIDGE;
                    }
                    if ("com/github/catvod/spider/merge/A0/zl".equals(className)
                            && "<init>".equals(name)
                            && "()V".equals(descriptor)) {
                        org.springframework.asm.MethodVisitor replacement = super.visitMethod(access, name, descriptor, signature, exceptions);
                        emitZlNoArgConstructor(replacement);
                        return null;
                    }
                    if ("com/github/catvod/spider/merge/A0/em".equals(className)
                            && "<init>".equals(name)
                            && "(Ljava/lang/String;Ljava/lang/String;)V".equals(descriptor)) {
                        org.springframework.asm.MethodVisitor replacement = super.visitMethod(access, name, descriptor, signature, exceptions);
                        emitEmStringConstructor(replacement);
                        return null;
                    }
                    org.springframework.asm.MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                    String replacementInternalName = runtimeObjectReplacement(className, name, descriptor);
                    Type methodReturnType = Type.getReturnType(descriptor);
                    String methodReturnInternalName = methodReturnType.getSort() == Type.OBJECT ? methodReturnType.getInternalName() : null;
                    boolean constructorMethod = "<init>".equals(name);
                    boolean rewriteFirstOjTokenizer = "com/github/catvod/spider/merge/A0/oj".equals(className)
                            && "a".equals(name)
                            && "(Ljava/lang/String;)Lcom/github/catvod/spider/merge/A0/em;".equals(descriptor);
                    boolean rewriteZlStateConstructor = "com/github/catvod/spider/merge/A0/zl".equals(className)
                            && "<init>".equals(name)
                            && "()V".equals(descriptor);
                    final List<String> inferredNewTypes = inferredObjectNewTypes.getOrDefault(name + descriptor, Collections.emptyList());
                    return new org.springframework.asm.MethodVisitor(Opcodes.ASM9, delegate) {
                        private final Deque<String> pendingNewTypes = new ArrayDeque<>();
                        private int wkNewCount;
                        private int objectNewIndex;

                        /** 本方法里第 n 处 NEW java/lang/Object 的推断类型，没有则 null。 */
                        private String nextInferredObjectNewType() {
                            int i = objectNewIndex;
                            objectNewIndex++;
                            return i < inferredNewTypes.size() ? inferredNewTypes.get(i) : null;
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            if (opcode == Opcodes.NEW) {
                                String resolvedType = type;
                                if ("java/lang/Object".equals(type) && StringUtils.hasText(replacementInternalName)) {
                                    resolvedType = replacementInternalName;
                                    nextInferredObjectNewType();
                                } else if ("java/lang/Object".equals(type)) {
                                    // 没有硬编码规则时，按「这个对象后来被当成什么类的接收者」推断
                                    String inferred = nextInferredObjectNewType();
                                    if (StringUtils.hasText(inferred)) {
                                        resolvedType = inferred;
                                    }
                                } else if ("java/util/ArrayList".equals(type)
                                        && "com/github/catvod/spider/merge/A0/rp".equals(methodReturnInternalName)) {
                                    resolvedType = methodReturnInternalName;
                                } else if (rewriteFirstOjTokenizer && "com/github/catvod/spider/merge/A0/wk".equals(type)) {
                                    wkNewCount += 1;
                                    if (wkNewCount == 1) {
                                        resolvedType = "com/github/catvod/spider/merge/A0/w";
                                    } else if (wkNewCount == 2) {
                                        resolvedType = "com/github/catvod/spider/merge/A0/um";
                                    }
                                } else if (rewriteZlStateConstructor && "com/github/catvod/spider/merge/A0/wk".equals(type)) {
                                    resolvedType = "com/github/catvod/spider/merge/A0/um";
                                }
                                pendingNewTypes.push(resolvedType);
                                super.visitTypeInsn(opcode, resolvedType);
                                return;
                            }
                            super.visitTypeInsn(opcode, type);
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String owner, String methodName, String methodDescriptor, boolean isInterfaceMethod) {
                            if (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(methodName)) {
                                if (constructorMethod
                                        && pendingNewTypes.isEmpty()
                                        && "java/lang/Object".equals(owner)
                                        && "()V".equals(methodDescriptor)
                                        && StringUtils.hasText(superClassName)
                                        && !"java/lang/Object".equals(superClassName)) {
                                    super.visitMethodInsn(opcode, superClassName, methodName, methodDescriptor, false);
                                    return;
                                }
                                if (constructorMethod
                                        && pendingNewTypes.isEmpty()
                                        && "()V".equals(methodDescriptor)
                                        && StringUtils.hasText(superClassName)
                                        && !className.equals(owner)
                                        && !superClassName.equals(owner)) {
                                    super.visitMethodInsn(opcode, superClassName, methodName, methodDescriptor, false);
                                    return;
                                }
                                if (StringUtils.hasText(replacementInternalName)
                                        && "java/lang/Object".equals(owner)
                                        && "()V".equals(methodDescriptor)) {
                                    super.visitMethodInsn(opcode, replacementInternalName, methodName, methodDescriptor, false);
                                    if (!pendingNewTypes.isEmpty()) {
                                        pendingNewTypes.pop();
                                    }
                                    return;
                                }
                                if (!pendingNewTypes.isEmpty()) {
                                    String pendingType = pendingNewTypes.peek();
                                    if (StringUtils.hasText(pendingType)) {
                                        if (!pendingType.equals(owner)) {
                                            super.visitMethodInsn(opcode, pendingType, methodName, methodDescriptor, false);
                                            pendingNewTypes.pop();
                                            return;
                                        }
                                        pendingNewTypes.pop();
                                    }
                                }
                            }
                            if (opcode == Opcodes.INVOKEVIRTUAL
                                    && "java/lang/Exception".equals(owner)
                                    && "printStackTrace".equals(methodName)
                                    && "()V".equals(methodDescriptor)) {
                                super.visitMethodInsn(opcode, "java/lang/Throwable", methodName, methodDescriptor, false);
                                return;
                            }
                            super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterfaceMethod);
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    if ("com/github/catvod/spider/merge/A0/ut".equals(className) && !hasNoArgConstructor) {
                        emitDelegatingConstructor(super.cv, Opcodes.ACC_PUBLIC, "()V", "java/lang/Object", "()V");
                    }
                    if ("com/github/catvod/spider/merge/A0/fw".equals(className) && !hasNoArgConstructor) {
                        emitDelegatingConstructor(super.cv, Opcodes.ACC_PUBLIC, "()V", "java/lang/Object", "()V");
                    }
                    if ("com/github/catvod/spider/merge/A0/cn".equals(className) && !hasNoArgConstructor) {
                        emitDelegatingConstructor(super.cv, Opcodes.ACC_PUBLIC, "()V", "java/lang/Object", "()V");
                    }
                    if ("com/github/catvod/spider/merge/A0/rp".equals(className)) {
                        if (!constructorDescriptors.contains("()V")) {
                            emitDelegatingConstructor(super.cv, Opcodes.ACC_PUBLIC, "()V", "java/util/ArrayList", "()V");
                        }
                        if (!constructorDescriptors.contains("(I)V")) {
                            emitDelegatingConstructor(super.cv, Opcodes.ACC_PUBLIC, "(I)V", "java/util/ArrayList", "(I)V");
                        }
                        if (!constructorDescriptors.contains("(Ljava/util/Collection;)V")) {
                            emitDelegatingConstructor(super.cv, Opcodes.ACC_PUBLIC, "(Ljava/util/Collection;)V", "java/util/ArrayList", "(Ljava/util/Collection;)V");
                        }
                    }
                    if ("com/github/catvod/spider/merge/A0/w".equals(className) && !constructorDescriptors.contains("(ILcom/github/catvod/spider/merge/A0/zl;)V")) {
                        emitDelegatingConstructor(super.cv,
                                Opcodes.ACC_PUBLIC,
                                "(ILcom/github/catvod/spider/merge/A0/zl;)V",
                                "com/github/catvod/spider/merge/A0/wk",
                                "(ILcom/github/catvod/spider/merge/A0/zl;)V");
                    }
                    if ("com/github/catvod/spider/merge/A0/um".equals(className) && !constructorDescriptors.contains("(ILcom/github/catvod/spider/merge/A0/zl;)V")) {
                        emitDelegatingConstructor(super.cv,
                                Opcodes.ACC_PUBLIC,
                                "(ILcom/github/catvod/spider/merge/A0/zl;)V",
                                "com/github/catvod/spider/merge/A0/wk",
                                "(ILcom/github/catvod/spider/merge/A0/zl;)V");
                    }
                    super.visitEnd();
                }
            };
            reader.accept(visitor, readerFlag);
            return writer.toByteArray();
        } catch (Throwable ex) {
            throw new IllegalStateException("ASM rewrite failed (copyReaderPool=" + copyReaderPool + ", readerFlag=" + readerFlag + "): " + ex.getMessage(), ex);
        }
    }

    private void emitDelegatingConstructor(ClassVisitor visitor,
                                           int access,
                                           String descriptor,
                                           String superOwner,
                                           String superDescriptor) {
        org.springframework.asm.MethodVisitor ctor = visitor.visitMethod(access, "<init>", descriptor, null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        int localSlot = 1;
        for (Type argumentType : Type.getArgumentTypes(superDescriptor)) {
            ctor.visitVarInsn(argumentType.getOpcode(Opcodes.ILOAD), localSlot);
            localSlot += argumentType.getSize();
        }
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, superOwner, "<init>", superDescriptor, false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(Math.max(1, localSlot), localSlot);
        ctor.visitEnd();
    }

    private void emitZlNoArgConstructor(org.springframework.asm.MethodVisitor ctor) {
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);

        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitTypeInsn(Opcodes.NEW, "com/github/catvod/spider/merge/A0/um");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitInsn(Opcodes.ICONST_3);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "com/github/catvod/spider/merge/A0/um",
                "<init>",
                "(ILcom/github/catvod/spider/merge/A0/zl;)V",
                false);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/zl",
                "u",
                "Lcom/github/catvod/spider/merge/A0/um;");

        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitInsn(Opcodes.ICONST_1);
        ctor.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitInsn(Opcodes.ICONST_0);
        ctor.visitInsn(Opcodes.ACONST_NULL);
        ctor.visitInsn(Opcodes.AASTORE);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/zl",
                "ag",
                "[Ljava/lang/String;");

        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
    }

    private void emitEmStringConstructor(org.springframework.asm.MethodVisitor ctor) {
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitLdcInsn("#root");
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitFieldInsn(Opcodes.GETSTATIC,
                "com/github/catvod/spider/merge/A0/vz",
                "a",
                "Lcom/github/catvod/spider/merge/A0/vz;");
        ctor.visitMethodInsn(Opcodes.INVOKESTATIC,
                "com/github/catvod/spider/merge/A0/ad",
                "m",
                "(Ljava/lang/String;Ljava/lang/String;Lcom/github/catvod/spider/merge/A0/vz;)Lcom/github/catvod/spider/merge/A0/ad;",
                false);
        ctor.visitVarInsn(Opcodes.ALOAD, 2);
        ctor.visitInsn(Opcodes.ACONST_NULL);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "com/github/catvod/spider/merge/A0/ed",
                "<init>",
                "(Lcom/github/catvod/spider/merge/A0/ad;Ljava/lang/String;Lcom/github/catvod/spider/merge/A0/qh;)V",
                false);

        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitTypeInsn(Opcodes.NEW, "com/github/catvod/spider/merge/A0/ut");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "com/github/catvod/spider/merge/A0/ut", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitFieldInsn(Opcodes.GETSTATIC,
                "com/github/catvod/spider/merge/A0/ff",
                "b",
                "Lcom/github/catvod/spider/merge/A0/ff;");
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/ut",
                "a",
                "Lcom/github/catvod/spider/merge/A0/ff;");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitFieldInsn(Opcodes.GETSTATIC,
                "com/github/catvod/spider/merge/A0/abz",
                "a",
                "Ljava/nio/charset/Charset;");
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/ut",
                "b",
                "Ljava/nio/charset/Charset;");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitInsn(Opcodes.ICONST_1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/ut",
                "c",
                "Z");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitInsn(Opcodes.ICONST_1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/ut",
                "d",
                "I");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitIntInsn(Opcodes.BIPUSH, 30);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/ut",
                "e",
                "I");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitInsn(Opcodes.ICONST_1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/ut",
                "f",
                "I");
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/em",
                "a",
                "Lcom/github/catvod/spider/merge/A0/ut;");

        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitInsn(Opcodes.ICONST_1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/em",
                "am",
                "I");

        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitTypeInsn(Opcodes.NEW, "com/github/catvod/spider/merge/A0/xa");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitTypeInsn(Opcodes.NEW, "com/github/catvod/spider/merge/A0/zl");
        ctor.visitInsn(Opcodes.DUP);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "com/github/catvod/spider/merge/A0/zl", "<init>", "()V", false);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "com/github/catvod/spider/merge/A0/xa", "<init>", "(Lcom/github/catvod/spider/merge/A0/zl;)V", false);
        ctor.visitFieldInsn(Opcodes.PUTFIELD,
                "com/github/catvod/spider/merge/A0/em",
                "al",
                "Lcom/github/catvod/spider/merge/A0/xa;");

        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
    }

    /**
     * dex2jar 在少数情况下会把 {@code new Foo()} 错误地输出成 {@code new java.lang.Object()}，
     * 后面却仍然按 Foo 的方法去调用。这样产出的字节码过不了 JVM 校验：
     * <pre>
     *   NEW java/lang/Object
     *   DUP
     *   INVOKESPECIAL java/lang/Object.&lt;init&gt;()V
     *   ASTORE 5
     *   ALOAD 5
     *   INVOKEVIRTUAL com/github/catvod/spider/merge/c/c.z(Ljava/util/List;)V
     *   -&gt; VerifyError: Bad type on operand stack
     *      Type 'java/lang/Object' is not assignable to 'com/github/catvod/spider/merge/c/c'
     * </pre>
     * 重算栈帧救不了它——栈帧只是如实记录了这个 Object，真正的缺陷是 NEW 的类型丢了。
     *
     * <p>这里从「这个局部变量后来被当成什么类的接收者」反推真实类型：把方法里所有
     * {@code NEW Object; DUP; INVOKESPECIAL Object.&lt;init&gt;; ASTORE n} 找出来，
     * 再看每个局部变量 n 参与过哪些 {@code INVOKEVIRTUAL/INVOKEINTERFACE}（往回看几条
     * 指令找 ALOAD n 作为接收者）。只有当这些调用指向<b>唯一一个</b>非 Object 的类型时才采纳，
     * 拿不准就返回 null 维持原样——推断错最坏也就是保持今天这个 VerifyError，不会更糟。
     *
     * <p>替代了原先 runtimeObjectReplacement 那种按「类名+方法名+描述符」逐条硬编码的做法，
     * 那是一张永远补不完的表（实测有 29 个源挂在同一个共享辅助类 merge/A/a.y 上）。
     *
     * @return 方法签名(name+descriptor) -&gt; 该类中每一处 NEW java/lang/Object 按顺序对应的推断类型，
     *         推断不出来的位置为 null
     */
    private Map<String, List<String>> inferObjectNewTypes(byte[] classBytes) {
        Map<String, List<String>> result = new HashMap<>();
        try {
            ClassReader reader = new ClassReader(classBytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public org.springframework.asm.MethodVisitor visitMethod(int access, String name, String descriptor,
                                                                        String signature, String[] exceptions) {
                    List<String> inferred = new ArrayList<>();
                    result.put(name + descriptor, inferred);
                    return new ObjectNewInferenceVisitor(inferred);
                }
            }, 0);
        } catch (Throwable ignored) {
            // 推断失败就当没有推断结果，保持原有行为
            result.clear();
        }
        return result;
    }

    /** 单方法的指令流水，事后统一分析 NEW Object 的真实类型。 */
    private static final class ObjectNewInferenceVisitor extends org.springframework.asm.MethodVisitor {
        private static final int LOOKBACK = 6;
        private final List<String> inferredOut;
        private final List<Integer> opcodes = new ArrayList<>();
        private final List<String> types = new ArrayList<>();
        private final List<Integer> slots = new ArrayList<>();

        ObjectNewInferenceVisitor(List<String> inferredOut) {
            super(Opcodes.ASM9);
            this.inferredOut = inferredOut;
        }

        private void record(int opcode, String type, Integer slot) {
            opcodes.add(opcode);
            types.add(type);
            slots.add(slot);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            record(opcode, type, null);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            record(opcode, owner, null);
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            record(opcode, null, varIndex);
        }

        @Override
        public void visitInsn(int opcode) {
            record(opcode, null, null);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            record(opcode, owner, null);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            record(opcode, null, null);
        }

        @Override
        public void visitLdcInsn(Object value) {
            record(Opcodes.LDC, null, null);
        }

        @Override
        public void visitJumpInsn(int opcode, org.springframework.asm.Label label) {
            record(opcode, null, null);
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            record(Opcodes.IINC, null, varIndex);
        }

        @Override
        public void visitEnd() {
            // 1) 找出所有 NEW java/lang/Object，并尝试绑定到 ASTORE n
            List<Integer> newPositions = new ArrayList<>();
            List<Integer> newSlots = new ArrayList<>();
            for (int i = 0; i < opcodes.size(); i++) {
                if (opcodes.get(i) == Opcodes.NEW && "java/lang/Object".equals(types.get(i))) {
                    newPositions.add(i);
                    newSlots.add(boundSlot(i));
                }
            }
            // 2) 对每个绑定成功的槽位，收集它被当作接收者调用时的 owner
            for (int i = 0; i < newPositions.size(); i++) {
                int slot = newSlots.get(i);
                inferredOut.add(slot < 0 ? null : soleReceiverOwner(slot));
            }
        }

        /** NEW Object; DUP; INVOKESPECIAL Object.&lt;init&gt;; ASTORE n -&gt; n，否则 -1 */
        private int boundSlot(int newPos) {
            if (newPos + 3 >= opcodes.size()) {
                return -1;
            }
            boolean dup = opcodes.get(newPos + 1) == Opcodes.DUP;
            boolean init = opcodes.get(newPos + 2) == Opcodes.INVOKESPECIAL
                    && "java/lang/Object".equals(types.get(newPos + 2));
            boolean astore = opcodes.get(newPos + 3) == Opcodes.ASTORE && slots.get(newPos + 3) != null;
            return (dup && init && astore) ? slots.get(newPos + 3) : -1;
        }

        /** 该槽位唯一被当作接收者调用的类型；有歧义或没有则 null。 */
        private String soleReceiverOwner(int slot) {
            Set<String> owners = new LinkedHashSet<>();
            for (int j = 0; j < opcodes.size(); j++) {
                int op = opcodes.get(j);
                if (op != Opcodes.INVOKEVIRTUAL && op != Opcodes.INVOKEINTERFACE) {
                    continue;
                }
                String owner = types.get(j);
                if (!StringUtils.hasText(owner) || "java/lang/Object".equals(owner)) {
                    continue;
                }
                int from = Math.max(0, j - LOOKBACK);
                for (int k = j - 1; k >= from; k--) {
                    if (opcodes.get(k) == Opcodes.ALOAD && Integer.valueOf(slot).equals(slots.get(k))) {
                        owners.add(owner);
                        break;
                    }
                }
            }
            return owners.size() == 1 ? owners.iterator().next() : null;
        }
    }

    private String runtimeObjectReplacement(String className, String methodName, String descriptor) {
        if (className != null
                && className.startsWith("com/github/catvod/spider/")
                && !className.startsWith("com/github/catvod/spider/merge/")) {
            if ("categoryContent".equals(methodName)
                    && "(Ljava/lang/String;Ljava/lang/String;ZLjava/util/HashMap;)Ljava/lang/String;".equals(descriptor)) {
                return "com/github/catvod/spider/merge/c/c";
            }
            if ("detailContent".equals(methodName)
                    && "(Ljava/util/List;)Ljava/lang/String;".equals(descriptor)) {
                return "com/github/catvod/spider/merge/c/e";
            }
            if ("playerContent".equals(methodName)
                    && "(Ljava/lang/String;Ljava/lang/String;Ljava/util/List;)Ljava/lang/String;".equals(descriptor)) {
                return "com/github/catvod/spider/merge/c/c";
            }
        }
        if ("com/github/catvod/spider/merge/A0/jo".equals(className)
                && "n".equals(methodName)
                && "(Lcom/github/catvod/spider/merge/A0/aam;ILjava/lang/String;IIIII)Lcom/github/catvod/spider/merge/A0/to;".equals(descriptor)) {
            return "com/github/catvod/spider/merge/A0/to";
        }
        if ("com/github/catvod/spider/AppDrama".equals(className)
                && "categoryContent".equals(methodName)
                && "(Ljava/lang/String;Ljava/lang/String;ZLjava/util/HashMap;)Ljava/lang/String;".equals(descriptor)) {
            return "com/github/catvod/spider/merge/c/c";
        }
        if ("com/github/catvod/spider/AppDrama".equals(className)
                && "detailContent".equals(methodName)
                && "(Ljava/util/List;)Ljava/lang/String;".equals(descriptor)) {
            return "com/github/catvod/spider/merge/c/e";
        }
        if ("com/github/catvod/spider/AppDrama".equals(className)
                && "playerContent".equals(methodName)
                && "(Ljava/lang/String;Ljava/lang/String;Ljava/util/List;)Ljava/lang/String;".equals(descriptor)) {
            return "com/github/catvod/spider/merge/c/c";
        }
        if ("com/github/catvod/spider/merge/c/c".equals(className)
                && "i".equals(methodName)
                && "(Ljava/util/List;)Ljava/lang/String;".equals(descriptor)) {
            return "com/github/catvod/spider/merge/c/c";
        }
        if ("com/github/catvod/spider/merge/A0/rf".equals(className) && "<clinit>".equals(methodName)) {
            return "com/github/catvod/spider/merge/A0/rf";
        }
        if ("com/github/catvod/spider/merge/A0/wj".equals(className) && "<clinit>".equals(methodName)) {
            return "com/github/catvod/spider/merge/A0/wj";
        }
        if ("com/github/catvod/spider/merge/A0/abr".equals(className) && "<clinit>".equals(methodName)) {
            return "com/github/catvod/spider/merge/A0/cn";
        }
        return null;
    }

    private void runDex2JarCommand(Path dexFile, Path outputJar) throws IOException, InterruptedException {
        String command = adaptDex2JarCommand(dex2jarCommand);
        if (!StringUtils.hasText(command)) {
            throw new IllegalStateException("未配置 app.dex2jar-command");
        }
        command = command
                .replace("{input}", quoteShellPath(dexFile))
                .replace("{output}", quoteShellPath(outputJar));

        ProcessBuilder processBuilder;
        if (isWindows()) {
            processBuilder = new ProcessBuilder("cmd", "/c", command);
        } else {
            processBuilder = new ProcessBuilder("sh", "-c", command);
        }
        processBuilder.directory(appPathsService.getBaseDir().toFile());
        processBuilder.redirectErrorStream(true);
        Process process = processBuilder.start();

        String output;
        try (InputStream in = process.getInputStream()) {
            output = new java.io.BufferedReader(new java.io.InputStreamReader(in))
                    .lines()
                    .collect(Collectors.joining(System.lineSeparator()));
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("dex2jar 命令执行失败(exit=" + exitCode + "): " + output);
        }
    }

    private String adaptDex2JarCommand(String configured) {
        String trimmed = configured == null ? "" : configured.trim();
        if (!StringUtils.hasText(trimmed) || "__AUTO__".equalsIgnoreCase(trimmed)) {
            return bundledDex2JarCommand();
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (isWindows() && lower.contains("d2j-dex2jar.sh")) {
            return bundledDex2JarCommand();
        }
        if (!isWindows() && lower.contains("d2j-dex2jar.bat")) {
            return bundledDex2JarCommand();
        }
        return trimmed;
    }

    private String bundledDex2JarCommand() {
        String fileName = isWindows() ? "d2j-dex2jar.bat" : "d2j-dex2jar.sh";
        Path scriptPath = appPathsService.resolveExisting(Path.of("tools", "dex-tools-v2.4", fileName).toString());
        String quotedScript = quoteShellPath(scriptPath);
        if (isWindows()) {
            return quotedScript + " {input} -o {output} --force";
        }
        return "sh " + quotedScript + " {input} -o {output} --force";
    }

    private boolean isWindows() {
        String osName = System.getProperty("os.name", "").toLowerCase();
        return osName.contains("win");
    }

    @Override
    public void destroy() {
        if (spiderOperationExecutor != null) {
            spiderOperationExecutor.shutdownNow();
        }
        if (classLoaderMap != null) classLoaderMap.clear();
        if (spiderMap != null) spiderMap.clear();
        if (dexConvertedJarMap != null) dexConvertedJarMap.clear();
        if (runtimePreparedJarMap != null) runtimePreparedJarMap.clear();
        if (proxyMethodMap != null) proxyMethodMap.clear();
        if (spiderRuntimeKeyMap != null) spiderRuntimeKeyMap.clear();
        if (siteRuntimeKeyMap != null) siteRuntimeKeyMap.clear();
        if (recentProxyRuntimeKeyMap != null) recentProxyRuntimeKeyMap.clear();
    }

    private String spiderExecutorStats() {
        ThreadPoolExecutor executor = spiderOperationThreadPool;
        if (executor == null) {
            return "executor=uninitialized";
        }
        return "active=" + executor.getActiveCount()
                + ", pool=" + executor.getPoolSize()
                + ", queued=" + executor.getQueue().size()
                + ", max=" + executor.getMaximumPoolSize();
    }

    private String quoteShellPath(Path path) {
        return "\"" + path.toAbsolutePath() + "\"";
    }

    private Path extractPrimaryDex(Path jarPath) throws IOException {
        try (JarFile jarFile = new JarFile(jarPath.toFile())) {
            JarEntry dexEntry = jarFile.getJarEntry("classes.dex");
            if (dexEntry == null) {
                throw new IllegalStateException("未找到 classes.dex");
            }
            Path dexFile = Files.createTempFile("tvbox-spider-", ".dex");
            try (InputStream in = jarFile.getInputStream(dexEntry)) {
                Files.copy(in, dexFile, StandardCopyOption.REPLACE_EXISTING);
            }
            return dexFile;
        }
    }

    private boolean isDexOnlyJar(Path jarPath) {
        try (JarFile jarFile = new JarFile(jarPath.toFile())) {
            boolean hasDex = false;
            boolean hasClass = false;
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.endsWith(".dex")) {
                    hasDex = true;
                }
                if (name.endsWith(".class")) {
                    hasClass = true;
                    break;
                }
            }
            return hasDex && !hasClass;
        } catch (Exception ex) {
            return false;
        }
    }

    private void initSpiderIfPossible(Class<?> spiderClass, Object spider, SiteDefinition site) {
        String ext = site.getExtText();
        if (spider instanceof Spider typedSpider) {
            try {
                typedSpider.init(androidContext, ext);
                return;
            } catch (Throwable ignore) {
            }
            try {
                typedSpider.init(androidApplication, ext);
                return;
            } catch (Throwable ignore) {
            }
        }
        for (Method method : spiderClass.getMethods()) {
            if (!"init".equals(method.getName())) {
                continue;
            }
            try {
                if (tryInvokeInitMethod(method, spider, ext)) {
                    return;
                }
            } catch (Exception ignore) {
            }
        }

        try {
            Method m2 = spiderClass.getMethod("init", Object.class, String.class);
            if (tryInvokeInitMethod(m2, spider, ext)) {
                return;
            }
        } catch (Exception ignore) {
        }

        try {
            Method m1 = spiderClass.getMethod("init", Object.class);
            tryInvokeInitMethod(m1, spider, ext);
        } catch (Exception ignore) {
        }
    }

    private void initSpiderApiIfPossible(Class<?> spiderClass, Object spider) {
        SpiderApi spiderApi = new SpiderApi(localBaseAddress(), serverPort);
        for (Method method : spiderClass.getMethods()) {
            if (!"initApi".equals(method.getName()) || method.getParameterCount() != 1) {
                continue;
            }
            try {
                Class<?> parameterType = method.getParameterTypes()[0];
                if (parameterType.isAssignableFrom(SpiderApi.class) || parameterType == Object.class) {
                    method.invoke(spider, spiderApi);
                    return;
                }
            } catch (Exception ignore) {
            }
        }
    }

    private void patchSpiderStateIfNeeded(Object spider, SiteDefinition site) {
        if (spider == null || site == null || !StringUtils.hasText(site.getApi())) {
            return;
        }
        if ("csp_PanWebShare".equals(site.getApi()) || "csp_PanWebShareQY".equals(site.getApi())) {
            patchPanWebShareHost(spider, site);
            return;
        }
        if ("csp_Nox".equals(site.getApi())) {
            patchNoxRuntimeState(spider);
            return;
        }
        if ("csp_AppDrama".equals(site.getApi())) {
            patchAppDramaState(spider, site);
        }
    }

    private void warmUpSpiderIfNeeded(Object spider, SiteDefinition site) {
        if (!(spider instanceof Spider typedSpider) || site == null || !StringUtils.hasText(site.getJar())) {
            return;
        }
        try {
            typedSpider.homeContent(false);
        } catch (Throwable ignore) {
        }
    }

    private void patchPanWebShareHost(Object spider, SiteDefinition site) {
        try {
            java.lang.reflect.Field field = spider.getClass().getDeclaredField("f");
            field.setAccessible(true);
            Object current = field.get(spider);
            if (current instanceof String text && StringUtils.hasText(text)) {
                return;
            }
            String fallback = firstPanSite(site.getExt());
            if (StringUtils.hasText(fallback)) {
                field.set(spider, fallback);
            }
        } catch (Exception ignore) {
        }
    }

    private void patchNoxRuntimeState(Object spider) {
        for (String fieldName : List.of("G9", "OA")) {
            try {
                java.lang.reflect.Field field = spider.getClass().getDeclaredField(fieldName);
                field.setAccessible(true);
                Object value = field.get(spider);
                if (value == null) {
                    field.set(spider, "");
                }
            } catch (Exception ignore) {
            }
        }
    }

    private String firstPanSite(JsonNode extNode) {
        if (extNode == null || extNode.isNull()) {
            return null;
        }
        JsonNode siteNode = extNode.get("site");
        if (siteNode == null || siteNode.isNull()) {
            return null;
        }
        if (siteNode.isTextual()) {
            String text = siteNode.asText();
            return StringUtils.hasText(text) ? text.trim() : null;
        }
        if (siteNode.isArray()) {
            for (JsonNode item : siteNode) {
                if (item != null && item.isTextual() && StringUtils.hasText(item.asText())) {
                    return item.asText().trim();
                }
            }
        }
        return null;
    }

    private void patchAppDramaState(Object spider, SiteDefinition site) {
        String host = resolveAppDramaHost(site);
        if (StringUtils.hasText(host) && !StringUtils.hasText(readStringField(spider, "d"))) {
            reinitAppDramaWithResolvedHost(spider, site, host);
        }
        String publicKey = textOf(site.getExt(), "publicKey");
        String dataKey = textOf(site.getExt(), "dataKey");
        String dataIv = textOf(site.getExt(), "dataIv");
        setFieldIfBlankOrInvalidHost(spider, "a", host);
        setFieldIfBlank(spider, "b", publicKey);
        setStringArrayFieldIfMissing(spider, "f", new String[]{dataKey, dataIv});
    }

    private void reinitAppDramaWithResolvedHost(Object spider, SiteDefinition site, String host) {
        if (spider == null || site == null || !StringUtils.hasText(host)) {
            return;
        }
        try {
            ObjectNode extNode = site.getExt() != null && site.getExt().isObject()
                    ? ((ObjectNode) site.getExt()).deepCopy()
                    : JsonNodeFactory.instance.objectNode();
            extNode.put("host", host);
            String extText = objectMapper.writeValueAsString(extNode);
            initSpiderIfPossible(spider.getClass(), spider, siteWithExt(site, extText));
        } catch (Exception ignore) {
        }
    }

    private SiteDefinition siteWithExt(SiteDefinition original, String extText) throws IOException {
        SiteDefinition copy = new SiteDefinition();
        copy.setUid(original.getUid());
        copy.setKey(original.getKey());
        copy.setName(original.getName());
        copy.setType(original.getType());
        copy.setApi(original.getApi());
        copy.setSearchable(original.getSearchable());
        copy.setQuickSearch(original.getQuickSearch());
        copy.setFilterable(original.getFilterable());
        copy.setPlayUrl(original.getPlayUrl());
        copy.setJar(original.getJar());
        copy.setPlayerType(original.getPlayerType());
        copy.setClickSelector(original.getClickSelector());
        copy.setCategories(new ArrayList<>(original.getCategories()));
        copy.setExt(objectMapper.readTree(extText));
        return copy;
    }

    private String resolveAppDramaHost(SiteDefinition site) {
        String host = normalizeHostUrl(textOf(site.getExt(), "host"));
        if (StringUtils.hasText(host)) {
            return host;
        }

        String siteUrl = textOf(site.getExt(), "site");
        if (!StringUtils.hasText(siteUrl)) {
            return null;
        }

        try {
            HttpURLConnection connection = (HttpURLConnection) URI.create(siteUrl).toURL().openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", "okhttp/3.15");
            connection.connect();
            if (connection.getResponseCode() < 200 || connection.getResponseCode() >= 300) {
                return null;
            }
            try (InputStream inputStream = connection.getInputStream()) {
                JsonNode node = objectMapper.readTree(inputStream);
                return normalizeHostUrl(firstNonBlank(
                        textOf(node, "domain"),
                        textOf(node, "host"),
                        textOf(node, "url")));
            }
        } catch (Exception ignore) {
            return null;
        }
    }

    private void setFieldIfBlank(Object target, String fieldName, String value) {
        if (target == null || !StringUtils.hasText(value)) {
            return;
        }
        try {
            java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            Object current = field.get(target);
            if (current instanceof String text && StringUtils.hasText(text)) {
                return;
            }
            field.set(target, value.trim());
        } catch (Exception ignore) {
        }
    }

    private void setFieldIfBlankOrInvalidHost(Object target, String fieldName, String value) {
        if (target == null || !StringUtils.hasText(value)) {
            return;
        }
        try {
            java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            Object current = field.get(target);
            if (current instanceof String text && startsWithPlayableScheme(text.trim())) {
                return;
            }
            field.set(target, value.trim());
        } catch (Exception ignore) {
        }
    }

    private String readStringField(Object target, String fieldName) {
        if (target == null || !StringUtils.hasText(fieldName)) {
            return null;
        }
        try {
            java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            Object value = field.get(target);
            if (value instanceof String text && StringUtils.hasText(text)) {
                return text.trim();
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    private void setStringArrayFieldIfMissing(Object target, String fieldName, String[] values) {
        if (target == null || !StringUtils.hasText(fieldName) || values == null || values.length == 0) {
            return;
        }
        boolean hasAnyValue = false;
        for (String value : values) {
            if (StringUtils.hasText(value)) {
                hasAnyValue = true;
                break;
            }
        }
        if (!hasAnyValue) {
            return;
        }
        try {
            java.lang.reflect.Field field = findDeclaredField(target.getClass(), fieldName, String[].class);
            field.setAccessible(true);
            Object currentValue = field.get(target);
            if (currentValue instanceof String[] current && current.length >= values.length) {
                boolean complete = true;
                for (int i = 0; i < values.length; i++) {
                    if (!StringUtils.hasText(values[i])) {
                        continue;
                    }
                    if (!StringUtils.hasText(current[i])) {
                        complete = false;
                        break;
                    }
                }
                if (complete) {
                    return;
                }
            }
            String[] patched = new String[values.length];
            if (currentValue instanceof String[] current) {
                System.arraycopy(current, 0, patched, 0, Math.min(current.length, patched.length));
            }
            for (int i = 0; i < values.length; i++) {
                if (!StringUtils.hasText(values[i])) {
                    continue;
                }
                if (!StringUtils.hasText(patched[i])) {
                    patched[i] = values[i].trim();
                }
            }
            field.set(target, patched);
        } catch (Exception ignore) {
        }
    }

    private java.lang.reflect.Field findDeclaredField(Class<?> type, String fieldName, Class<?> expectedType) throws NoSuchFieldException {
        for (java.lang.reflect.Field field : type.getDeclaredFields()) {
            if (!field.getName().equals(fieldName)) {
                continue;
            }
            if (expectedType == null || field.getType().equals(expectedType)) {
                return field;
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + fieldName + ":" + (expectedType == null ? "*" : expectedType.getName()));
    }

    private String normalizeHostUrl(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        String host = value.trim();
        if (host.startsWith("http://") || host.startsWith("https://")) {
            return host;
        }
        if (host.startsWith("//")) {
            return "https:" + host;
        }
        if (host.startsWith("/")) {
            return null;
        }
        return "http://" + host;
    }

    private String textOf(JsonNode node, String fieldName) {
        if (node == null || node.isNull() || !StringUtils.hasText(fieldName)) {
            return null;
        }
        JsonNode field = node.get(fieldName);
        if (field == null || field.isNull() || !field.isTextual()) {
            return null;
        }
        String text = field.asText();
        return StringUtils.hasText(text) ? text.trim() : null;
    }

    private String localBaseAddress() {
        return "http://127.0.0.1:" + serverPort + "/";
    }

    private void patchConvertedJarIfNeeded(Path jarPath) {
        try (java.nio.file.FileSystem jarFs = FileSystems.newFileSystem(URI.create("jar:" + jarPath.toUri()), Map.of())) {
            patchClassAccessFlags(jarFs.getPath("/com/github/catvod/spider/merge/A0/wk.class"));
            patchInterfaceBridgeMethods(jarFs.getPath("/com/google/protobuf/MessageOrBuilder.class"));
            patchInterfaceBridgeMethods(jarFs.getPath("/com/google/protobuf/MessageLiteOrBuilder.class"));
        } catch (Exception ignore) {
        }
    }

    private void patchClassAccessFlags(Path classPath) throws IOException {
        if (classPath == null || !Files.exists(classPath)) {
            return;
        }
        byte[] classBytes = Files.readAllBytes(classPath);
        byte[] patched = clearAbstractFlag(classBytes);
        if (patched != null) {
            Files.write(classPath, patched);
        }
    }

    private void patchObjectBuilderClass(Path classPath, String replacementInternalName) throws IOException {
        if (classPath == null || !Files.exists(classPath) || !StringUtils.hasText(replacementInternalName)) {
            return;
        }
        byte[] classBytes = Files.readAllBytes(classPath);
        byte[] patched = patchNewObjectBuilder(classBytes, replacementInternalName);
        if (patched != null) {
            Files.write(classPath, patched);
        }
    }

    private void patchInterfaceBridgeMethods(Path classPath) throws IOException {
        if (classPath == null || !Files.exists(classPath)) {
            return;
        }
        byte[] classBytes = Files.readAllBytes(classPath);
        byte[] patched = clearInterfaceBridgeFlags(classBytes);
        if (patched != null) {
            Files.write(classPath, patched);
        }
    }

    private byte[] clearAbstractFlag(byte[] classBytes) {
        if (classBytes == null || classBytes.length < 12) {
            return null;
        }
        if (readU4(classBytes, 0) != 0xCAFEBABE) {
            return null;
        }
        int cpCount = readU2(classBytes, 8);
        int offset = 10;
        for (int index = 1; index < cpCount; index++) {
            int tag = classBytes[offset] & 0xFF;
            offset++;
            switch (tag) {
                case 1 -> {
                    int len = readU2(classBytes, offset);
                    offset += 2 + len;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> offset += 4;
                case 5, 6 -> {
                    offset += 8;
                    index++;
                }
                case 7, 8, 16, 19, 20 -> offset += 2;
                case 15 -> offset += 3;
                default -> {
                    return null;
                }
            }
        }
        if (offset + 2 > classBytes.length) {
            return null;
        }
        int accessFlags = readU2(classBytes, offset);
        if ((accessFlags & 0x0400) == 0) {
            return null;
        }
        byte[] patched = classBytes.clone();
        accessFlags &= ~0x0400;
        patched[offset] = (byte) ((accessFlags >>> 8) & 0xFF);
        patched[offset + 1] = (byte) (accessFlags & 0xFF);
        return patched;
    }

    private byte[] clearInterfaceBridgeFlags(byte[] classBytes) {
        if (classBytes == null || classBytes.length < 12) {
            return null;
        }
        if (readU4(classBytes, 0) != 0xCAFEBABE) {
            return null;
        }

        int cpCount = readU2(classBytes, 8);
        int offset = 10;
        for (int index = 1; index < cpCount; index++) {
            int tag = classBytes[offset] & 0xFF;
            offset++;
            switch (tag) {
                case 1 -> {
                    int len = readU2(classBytes, offset);
                    offset += 2 + len;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> offset += 4;
                case 5, 6 -> {
                    offset += 8;
                    index++;
                }
                case 7, 8, 16, 19, 20 -> offset += 2;
                case 15 -> offset += 3;
                default -> {
                    return null;
                }
            }
        }

        if ((readU2(classBytes, offset) & Opcodes.ACC_INTERFACE) == 0) {
            return null;
        }

        offset += 6;
        int interfacesCount = readU2(classBytes, offset);
        offset += 2 + interfacesCount * 2;

        int fieldsCount = readU2(classBytes, offset);
        offset += 2;
        for (int i = 0; i < fieldsCount; i++) {
            offset += 6;
            int attrCount = readU2(classBytes, offset);
            offset += 2;
            for (int j = 0; j < attrCount; j++) {
                offset += 2;
                int attrLen = readU4(classBytes, offset);
                offset += 4 + attrLen;
            }
        }

        int methodsCount = readU2(classBytes, offset);
        offset += 2;
        byte[] patched = null;
        boolean changed = false;
        for (int i = 0; i < methodsCount; i++) {
            int methodAccessOffset = offset;
            int methodAccess = readU2(classBytes, methodAccessOffset);
            if ((methodAccess & Opcodes.ACC_BRIDGE) != 0) {
                if (patched == null) {
                    patched = classBytes.clone();
                }
                writeU2(patched, methodAccessOffset, methodAccess & ~Opcodes.ACC_BRIDGE);
                changed = true;
            }

            offset += 6;
            int attrCount = readU2(classBytes, offset);
            offset += 2;
            for (int j = 0; j < attrCount; j++) {
                offset += 2;
                int attrLen = readU4(classBytes, offset);
                offset += 4 + attrLen;
            }
        }

        return changed ? patched : null;
    }

    private byte[] patchNewObjectBuilder(byte[] classBytes, String replacementInternalName) {
        if (classBytes == null || classBytes.length < 12 || !StringUtils.hasText(replacementInternalName)) {
            return null;
        }
        if (readU4(classBytes, 0) != 0xCAFEBABE) {
            return null;
        }

        int cpCount = readU2(classBytes, 8);
        int[] entryOffsets = new int[cpCount];
        int[] tags = new int[cpCount];
        int javaObjectUtf8Index = -1;
        int replacementUtf8Index = -1;
        int initNameIndex = -1;
        int initTypeIndex = -1;
        int offset = 10;

        for (int index = 1; index < cpCount; index++) {
            entryOffsets[index] = offset;
            int tag = classBytes[offset] & 0xFF;
            tags[index] = tag;
            offset++;
            switch (tag) {
                case 1 -> {
                    int len = readU2(classBytes, offset);
                    String text = readUtf8(classBytes, offset + 2, len);
                    if ("java/lang/Object".equals(text)) {
                        javaObjectUtf8Index = index;
                    } else if (replacementInternalName.equals(text)) {
                        replacementUtf8Index = index;
                    } else if ("<init>".equals(text)) {
                        initNameIndex = index;
                    } else if ("()V".equals(text)) {
                        initTypeIndex = index;
                    }
                    offset += 2 + len;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> offset += 4;
                case 5, 6 -> {
                    offset += 8;
                    index++;
                }
                case 7, 8, 16, 19, 20 -> offset += 2;
                case 15 -> offset += 3;
                default -> {
                    return null;
                }
            }
        }

        if (javaObjectUtf8Index < 0 || replacementUtf8Index < 0 || initNameIndex < 0 || initTypeIndex < 0) {
            return null;
        }

        int objectClassIndex = -1;
        int replacementClassIndex = -1;
        int initNameAndTypeIndex = -1;
        int objectInitMethodRefIndex = -1;

        for (int index = 1; index < cpCount; index++) {
            int entryOffset = entryOffsets[index];
            if (entryOffset <= 0) {
                continue;
            }
            switch (tags[index]) {
                case 7 -> {
                    int nameIndex = readU2(classBytes, entryOffset + 1);
                    if (nameIndex == javaObjectUtf8Index) {
                        objectClassIndex = index;
                    } else if (nameIndex == replacementUtf8Index) {
                        replacementClassIndex = index;
                    }
                }
                case 12 -> {
                    int nameIndex = readU2(classBytes, entryOffset + 1);
                    int descriptorIndex = readU2(classBytes, entryOffset + 3);
                    if (nameIndex == initNameIndex && descriptorIndex == initTypeIndex) {
                        initNameAndTypeIndex = index;
                    }
                }
                case 10 -> {
                    int classIndex = readU2(classBytes, entryOffset + 1);
                    int nameAndTypeIndex = readU2(classBytes, entryOffset + 3);
                    if (classIndex == objectClassIndex && nameAndTypeIndex == initNameAndTypeIndex) {
                        objectInitMethodRefIndex = index;
                    }
                }
                default -> {
                }
            }
        }

        if (objectClassIndex < 0 || replacementClassIndex < 0 || initNameAndTypeIndex < 0 || objectInitMethodRefIndex < 0) {
            return null;
        }

        byte[] patched = classBytes.clone();
        int methodRefOffset = entryOffsets[objectInitMethodRefIndex];
        writeU2(patched, methodRefOffset + 1, replacementClassIndex);

        int oldClassHi = (objectClassIndex >>> 8) & 0xFF;
        int oldClassLo = objectClassIndex & 0xFF;
        int initRefHi = (objectInitMethodRefIndex >>> 8) & 0xFF;
        int initRefLo = objectInitMethodRefIndex & 0xFF;
        int newClassHi = (replacementClassIndex >>> 8) & 0xFF;
        int newClassLo = replacementClassIndex & 0xFF;

        boolean changed = false;
        for (int i = offset; i < patched.length - 6; i++) {
            if ((patched[i] & 0xFF) == 0xBB
                    && (patched[i + 1] & 0xFF) == oldClassHi
                    && (patched[i + 2] & 0xFF) == oldClassLo
                    && (patched[i + 3] & 0xFF) == 0x59
                    && (patched[i + 4] & 0xFF) == 0xB7
                    && (patched[i + 5] & 0xFF) == initRefHi
                    && (patched[i + 6] & 0xFF) == initRefLo) {
                patched[i + 1] = (byte) newClassHi;
                patched[i + 2] = (byte) newClassLo;
                changed = true;
            }
        }

        return changed ? patched : null;
    }

    private int readU2(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    private int readU4(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24)
                | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8)
                | (bytes[offset + 3] & 0xFF);
    }

    private String readUtf8(byte[] bytes, int offset, int length) {
        return new String(bytes, offset, length, java.nio.charset.StandardCharsets.UTF_8);
    }

    private void writeU2(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) ((value >>> 8) & 0xFF);
        bytes[offset + 1] = (byte) (value & 0xFF);
    }

    private Path resolveJar(String sessionId, SiteDefinition site) {
        long t0 = System.currentTimeMillis();
        String jarSpec = site.getJar();
        if (!StringUtils.hasText(jarSpec)) {
            ConfigPayload payload = configService.getPayload(sessionId);
            if (payload != null) {
                jarSpec = payload.getSpider();
            }
        }
        if (!StringUtils.hasText(jarSpec)) {
            throw new IllegalStateException("未找到 spider jar 配置");
        }

        JarSpec resolvedSpec = parseJarSpec(jarSpec);
        String jarUrl = resolvedSpec.url();
        DiagLog.step(log, "JAR resolveJar 开始  jarUrl=" + jarUrl);
        try {
            String hash = md5(jarUrl + "|" + resolvedSpec.expectedMd5() + "|" + resolvedSpec.imageWrapped());
            Path jarDir = configService.getCacheDir().resolve("jars");
            Files.createDirectories(jarDir);
            Path jarPath = jarDir.resolve(hash + ".jar");
            Path legacyJarPath = jarDir.resolve(md5(jarUrl) + ".jar");
            if (Files.exists(jarPath)
                    && Files.size(jarPath) > 0
                    && matchesExpectedMd5(jarPath, resolvedSpec.expectedMd5())
                    && isUsableSpiderJar(jarPath)) {
                DiagLog.step(log, "JAR resolveJar 命中缓存  size=" + Files.size(jarPath), t0);
                return jarPath;
            }
            Files.deleteIfExists(jarPath);
            if (!jarPath.equals(legacyJarPath)
                    && Files.exists(legacyJarPath)
                    && Files.size(legacyJarPath) > 0
                    && matchesExpectedMd5(legacyJarPath, resolvedSpec.expectedMd5())
                    && isUsableSpiderJar(legacyJarPath)) {
                DiagLog.step(log, "JAR resolveJar 命中旧缓存", t0);
                return legacyJarPath;
            }
            if (!jarPath.equals(legacyJarPath)) {
                Files.deleteIfExists(legacyJarPath);
            }

            DiagLog.step(log, "JAR resolveJar 缓存未命中, 开始下载...", t0);
            boolean downloaded = downloadJar(resolvedSpec, jarPath);
            if (!downloaded && jarUrl.contains("/json/jar/")) {
                String fallbackUrl = jarUrl.replace("/json/jar/", "/jar/");
                DiagLog.step(log, "JAR resolveJar 主URL下载失败, 尝试fallback URL", t0);
                downloaded = downloadJar(new JarSpec(fallbackUrl, resolvedSpec.expectedMd5(), resolvedSpec.imageWrapped()), jarPath);
            }
            if (!downloaded) {
                throw new IllegalStateException("下载 jar 失败, status=404");
            }
            DiagLog.step(log, "JAR resolveJar 下载完成  size=" + Files.size(jarPath), t0);
            if (!matchesExpectedMd5(jarPath, resolvedSpec.expectedMd5())) {
                Files.deleteIfExists(jarPath);
                throw new IllegalStateException("jar md5 mismatch: " + resolvedSpec.expectedMd5());
            }
            return jarPath;
        } catch (IOException ex) {
            throw new IllegalStateException("下载 jar 失败: " + ex.getMessage(), ex);
        }
    }

    private boolean downloadJar(JarSpec jarSpec, Path jarPath) {
        long t0 = System.currentTimeMillis();
        try {
            DiagLog.step(log, "JAR downloadJar 开始下载  url=" + jarSpec.url());
            HttpURLConnection conn = (HttpURLConnection) URI.create(jarSpec.url()).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "okhttp/3.15");
            conn.connect();
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                DiagLog.step(log, "JAR downloadJar HTTP状态错误 code=" + code, t0);
                return false;
            }
            try (InputStream inputStream = conn.getInputStream()) {
                byte[] body = inputStream.readAllBytes();
                DiagLog.step(log, "JAR downloadJar 下载完成 bodySize=" + body.length, t0);
                byte[] jarBytes = jarSpec.imageWrapped() ? unwrapImageJar(body) : body;
                if (jarBytes == null || jarBytes.length == 0 || !looksLikeJar(jarBytes)) {
                    DiagLog.step(log, "JAR downloadJar 数据无效(非JAR格式)", t0);
                    return false;
                }
                DiagLog.step(log, "JAR downloadJar 写入磁盘  jarSize=" + jarBytes.length, t0);
                Files.createDirectories(jarPath.getParent());
                Path tempJar = Files.createTempFile(jarPath.getParent(), "spider-", ".jar");
                try {
                    Files.write(tempJar, jarBytes);
                    if (!isUsableSpiderJar(tempJar)) {
                        return false;
                    }
                    Files.move(tempJar, jarPath, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tempJar);
                }
            }
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private JarSpec parseJarSpec(String jarSpec) {
        String spec = jarSpec == null ? "" : jarSpec.trim();
        String jarUrl = spec;
        String expectedMd5 = "";
        if (jarUrl.contains(";md5;")) {
            String[] parts = jarUrl.split(";md5;", 2);
            jarUrl = parts[0];
            expectedMd5 = parts.length > 1 ? parts[1].trim() : "";
        }
        boolean imageWrapped = jarUrl.startsWith("img+");
        jarUrl = jarUrl.replace("img+", "");
        while (jarUrl.startsWith(".")) {
            jarUrl = jarUrl.substring(1);
        }
        return new JarSpec(jarUrl, expectedMd5, imageWrapped);
    }

    private byte[] unwrapImageJar(byte[] body) {
        if (body == null || body.length == 0) {
            return new byte[0];
        }
        String text = new String(body, StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("[A-Za-z0-9]{8}\\*\\*").matcher(text);
        if (matcher.find()) {
            String encoded = text.substring(text.indexOf(matcher.group()) + 10).trim();
            try {
                return Base64.getMimeDecoder().decode(encoded);
            } catch (Exception ignore) {
            }
        }
        return looksLikeJar(body) ? body : new byte[0];
    }

    private boolean looksLikeJar(byte[] body) {
        return body.length >= 4
                && body[0] == 'P'
                && body[1] == 'K'
                && body[2] == 3
                && body[3] == 4;
    }

    private boolean matchesExpectedMd5(Path jarPath, String expectedMd5) {
        if (!StringUtils.hasText(expectedMd5)) {
            return true;
        }
        try {
            return expectedMd5.trim().equalsIgnoreCase(fileMd5Hex(jarPath));
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean isUsableSpiderJar(Path jarPath) {
        if (jarPath == null || !Files.exists(jarPath)) {
            return false;
        }
        try (JarFile jarFile = new JarFile(jarPath.toFile())) {
            boolean hasDex = false;
            boolean hasClass = false;
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.endsWith(".dex")) {
                    hasDex = true;
                }
                if (name.endsWith(".class")) {
                    hasClass = true;
                }
                if (hasDex || hasClass) {
                    return true;
                }
            }
            return false;
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean jarContainsClass(Path jarPath, String className) {
        if (!StringUtils.hasText(className) || !isUsableSpiderJar(jarPath)) {
            return false;
        }
        String entryName = className.replace('.', '/') + ".class";
        try (JarFile jarFile = new JarFile(jarPath.toFile())) {
            return jarFile.getJarEntry(entryName) != null;
        } catch (Exception ex) {
            return false;
        }
    }

    private String fileMd5Hex(Path filePath) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        try (InputStream in = Files.newInputStream(filePath)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    md.update(buffer, 0, read);
                }
            }
        }
        byte[] digest = md.digest();
        StringBuilder builder = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            builder.append(Character.forDigit((b >>> 4) & 0xF, 16));
            builder.append(Character.forDigit(b & 0xF, 16));
        }
        return builder.toString();
    }

    private URLClassLoader ensureClassLoader(Path jarPath) {
        return classLoaderMap.computeIfAbsent(jarPath.toString(), k -> {
            try {
                URL url = jarPath.toUri().toURL();
                // 父加载器必须用本类自己的加载器，不能用线程上下文加载器(TCCL)。
                // 爬虫基类 com.github.catvod.crawler.Spider 由 OnlineFreeVideoPlayHub 提供，位于
                // BOOT-INF/classes，只有 Spring Boot 的 LaunchedURLClassLoader 能看到它。
                // Tomcat 请求线程(io-18080-exec-*)的 TCCL 恰好就是 LaunchedURLClassLoader，
                // 所以页面上点播一切正常；但源健康探测跑在 pool-3-thread-* 上，那些线程的
                // TCCL 看不到 BOOT-INF/classes，于是每个 JAR 爬虫都报
                // NoClassDefFoundError: com/github/catvod/crawler/Spider，
                // 被包成 "创建 Spider 失败: all classNames failed" —— 113 个源里 109 个
                // 被误判为死亡，而它们其实都能用。
                // classLoaderMap 只按 jarPath 缓存，所以一旦由探测线程先加载，
                // 这个坏 loader 会被永久缓存，连 Tomcat 线程之后也跟着失败。
                ClassLoader parent = JarSpiderService.class.getClassLoader();
                // Parent-first for safety: JAR classes reference our stubs.
                // Exception: com.github.catvod.spider.Proxy is child-first, see below.
                URLClassLoader loader = new URLClassLoader(new URL[]{url}, parent) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        synchronized (getClassLoadingLock(name)) {
                            Class<?> c = findLoadedClass(name);
                            if (c != null) return c;
                            // Child-first for com.github.catvod.spider.Proxy: the JAR's real
                            // implementation dispatches do=<spider> to that spider's proxyLocal().
                            // OnlineFreeVideoPlayHub's own stub in that package returns null unconditionally, and
                            // because everything else here is parent-first it always shadowed the
                            // real class, so every spider that hands back a do=<...> proxy URL
                            // ended up in passthroughProxy and failed with "URI is not absolute".
                            // Only Proxy is child-first: Init/Spider still resolve to OnlineFreeVideoPlayHub's
                            // stubs, which is what the rest of this class expects.
                            if (PROXY_CLASS.equals(name)) {
                                try {
                                    c = findClass(name);
                                    if (resolve) resolveClass(c);
                                    return c;
                                } catch (ClassNotFoundException ignored) {
                                    // not in the JAR — fall through to the parent stub
                                }
                            }
                            // Parent-first for everything by default
                            try {
                                c = getParent().loadClass(name);
                                if (c != null) return c;
                            } catch (ClassNotFoundException ignored) {
                            }
                            c = findClass(name);
                            if (resolve) resolveClass(c);
                            return c;
                        }
                    }
                };
                try {
                    initializeJarRuntime(loader, k);
                } catch (Throwable ex) {
                    System.err.println("Skip spider runtime bootstrap: " + ex.getMessage());
                }
                return loader;
            } catch (Exception ex) {
                throw new IllegalStateException("加载 jar 失败: " + ex.getMessage(), ex);
            }
        });
    }

    private void initializeJarRuntime(URLClassLoader loader, String loaderKey) {
        try {
            Class<?> initClass = loader.loadClass("com.github.catvod.spider.Init");
            for (Method method : initClass.getMethods()) {
                if (!"init".equals(method.getName()) || method.getParameterCount() != 1) {
                    continue;
                }
                if (tryInvokeInitMethod(method, null, null)) {
                    patchInitStaticsIfPossible(initClass);
                    break;
                }
            }
        } catch (ClassNotFoundException ignore) {
        } catch (Throwable ex) {
            throw new IllegalStateException("鍒濆鍖?Spider Init 澶辫触: " + ex.getMessage(), ex);
        }

        try {
            Class<?> proxyClass = loader.loadClass("com.github.catvod.spider.Proxy");
            Method proxyMethod = proxyClass.getMethod("proxy", Map.class);
            proxyMethodMap.put(loaderKey, proxyMethod);
        } catch (ClassNotFoundException ignore) {
        } catch (Throwable ex) {
            throw new IllegalStateException("鍔犺浇 Spider Proxy 澶辫触: " + ex.getMessage(), ex);
        }
    }

    private boolean tryInvokeInitMethod(Method method, Object target, String ext) {
        if (method == null) {
            return false;
        }
        Class<?>[] paramTypes = method.getParameterTypes();
        if (paramTypes.length == 1) {
            for (Object candidate : initContextCandidates(paramTypes[0])) {
                try {
                    method.invoke(target, candidate);
                    return true;
                } catch (Exception ignore) {
                }
            }
            return false;
        }
        if (paramTypes.length == 2) {
            for (Object candidate : initContextCandidates(paramTypes[0])) {
                try {
                    method.invoke(target, candidate, ext);
                    return true;
                } catch (Exception ignore) {
                }
            }
        }
        return false;
    }

    private List<Object> initContextCandidates(Class<?> parameterType) {
        List<Object> candidates = new ArrayList<>();
        if (parameterType == null) {
            return candidates;
        }
        if (parameterType.isAssignableFrom(androidContext.getClass())
                || parameterType.isAssignableFrom(android.content.Context.class)
                || parameterType == Object.class) {
            candidates.add(androidContext);
        }
        if (parameterType.isAssignableFrom(androidApplication.getClass())
                || parameterType.isAssignableFrom(android.content.Context.class)
                || parameterType == Object.class) {
            candidates.add(androidApplication);
        }
        return candidates;
    }

    private void patchInitStaticsIfPossible(Class<?> initClass) {
        if (initClass == null) {
            return;
        }
        for (java.lang.reflect.Field field : initClass.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers())) {
                continue;
            }
            try {
                Class<?> fieldType = field.getType();
                field.setAccessible(true);
                if (fieldType.isAssignableFrom(androidContext.getClass())
                        || fieldType.isAssignableFrom(android.content.Context.class)) {
                    if (field.get(null) == null) {
                        field.set(null, androidContext);
                    }
                    continue;
                }
                if (fieldType.isAssignableFrom(androidApplication.getClass()) && field.get(null) == null) {
                    field.set(null, androidApplication);
                }
            } catch (Exception ignore) {
            }
        }
    }

    private JsonNode loadCategoryNode(Object spider, String tid, String pg, boolean filter, Map<String, String> extend) {
        HashMap<String, String> ext = new HashMap<>();
        if (extend != null) {
            ext.putAll(extend);
        }

        RuntimeException firstFailure = null;
        try {
            JsonNode node = readJson(invokeCategoryContent(spider, tid, pg, filter, ext));
            if (isCategoryUsable(node) || !filter) {
                return node;
            }
        } catch (RuntimeException ex) {
            firstFailure = ex;
            if (!filter) {
                throw ex;
            }
        }

        try {
            return readJson(invokeCategoryContent(spider, tid, pg, false, ext));
        } catch (RuntimeException ex) {
            if (firstFailure != null) {
                ex.addSuppressed(firstFailure);
            }
            throw ex;
        }
    }

    private boolean isCategoryUsable(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        return node.has("list") && node.get("list").isArray() && node.get("list").size() > 0;
    }

    private String invokeStringAnyDetailed(Object target, String methodName, Object[]... candidateArgs) {
        Throwable last = null;
        Throwable preferred = null;
        List<String> attempts = new ArrayList<>();
        for (Object[] args : candidateArgs) {
            try {
                return invokeByArgs(target, methodName, args);
            } catch (Throwable ex) {
                last = ex;
                ex.printStackTrace();
                Throwable root = unwrapRootCause(ex);
                attempts.add(args.length + " -> " + root.getClass().getName() + (root.getMessage() == null ? "" : " - " + root.getMessage()));
                if (preferred == null || (isNoSuchMethod(unwrapRootCause(preferred)) && !isNoSuchMethod(root))) {
                    preferred = ex;
                }
            }
        }
        Throwable chosen = preferred != null ? preferred : last;
        Throwable root = unwrapRootCause(chosen);
        String rootType = root == null ? "unknown" : root.getClass().getName();
        String rootMessage = root == null ? "" : root.getMessage();
        String attemptText = attempts.isEmpty() ? "" : " | attempts=" + String.join("; ", attempts);
        throw new IllegalStateException(methodName + " 璋冪敤澶辫触: " + rootType + (rootMessage == null ? "" : " - " + rootMessage) + attemptText, chosen);
    }

    private String invokeHomeContent(Object spider, boolean filter) {
        if (spider instanceof Spider typedSpider) {
            return stringifyResult(typedSpider.homeContent(filter));
        }
        return invokeStringAnyDetailed(spider, "homeContent", new Object[]{filter}, new Object[]{});
    }

    private String invokeHomeVideoContent(Object spider) {
        if (spider instanceof Spider typedSpider) {
            return stringifyResult(typedSpider.homeVideoContent());
        }
        return invokeStringAnyDetailed(spider, "homeVideoContent", new Object[]{});
    }

    private String invokeCategoryContent(Object spider, String tid, String pg, boolean filter, HashMap<String, String> extend) {
        if (spider instanceof Spider typedSpider) {
            return stringifyResult(typedSpider.categoryContent(tid, pg, filter, extend));
        }
        return invokeStringAnyDetailed(spider, "categoryContent",
                new Object[]{tid, pg, filter, extend},
                new Object[]{tid, pg, filter, (Map<String, String>) extend},
                new Object[]{tid, pg, filter},
                new Object[]{tid, pg},
                new Object[]{tid});
    }

    private String invokeDetailContent(Object spider, String id) {
        List<String> ids = new ArrayList<>();
        ids.add(id);
        if (spider instanceof Spider typedSpider) {
            return stringifyResult(typedSpider.detailContent(ids));
        }
        return invokeStringAnyDetailed(spider, "detailContent", new Object[]{ids}, new Object[]{id});
    }

    private String invokeSearchContent(Object spider, String wd, boolean quick) {
        if (spider instanceof Spider typedSpider) {
            return stringifyResult(typedSpider.searchContent(wd, quick));
        }
        return invokeStringAnyDetailed(spider, "searchContent", new Object[]{wd, quick}, new Object[]{wd});
    }

    private String invokePlayerContent(Object spider, String flag, String id, List<String> vipFlags) {
        if (spider instanceof Spider typedSpider) {
            return stringifyResult(typedSpider.playerContent(flag, id, vipFlags));
        }
        return invokeStringAnyDetailed(spider, "playerContent", new Object[]{flag, id, vipFlags}, new Object[]{flag, id});
    }

    private String stringifyResult(Object value) {
        return value == null ? "{}" : String.valueOf(value);
    }

    public ProxyResponse proxy(String sessionId, Map<String, String> params) {
        Map<String, String> requestParams = params == null ? Map.of() : new HashMap<>(params);
        // 央视频这类「地址带票、每次都要现换」的直播源：先换成当次的播放地址，
        // 再走下面那套清单改写 —— 分片行是相对路径，基准必须是换出来的地址，
        // 用 ysp: 原文当基准会拼出一堆 404。换不到票就直接 404，别落到透传
        // 那边拿 ysp: 当绝对 URI 拼，报出来的错看不懂。
        if (YspService.isYsp(requestParams.get("url"))) {
            return yspManifest(requestParams);
        }
        // JS Spider（api 指向 .js）没有 jar、也就没有 catvod 的 Proxy 类可反射，
        // 交给 node 那边的 spider.proxy() 处理；拿不到再走原来的 jar / 透传兜底。
        ProxyResponse scriptResponse = invokeScriptProxy(sessionId, requestParams);
        if (scriptResponse != null) {
            return rewriteManifestSegments(scriptResponse, requestParams);
        }
        String runtimeKey = resolveProxyRuntimeKey(sessionId, requestParams);
        ProxyResponse response = null;
        if (StringUtils.hasText(runtimeKey)) {
            response = invokeProxy(runtimeKey, requestParams);
        }
        if (response == null) {
            response = passthroughProxy(requestParams);
        }
        return rewriteManifestSegments(response, requestParams);
    }

    /**
     * {@code ysp:<slug>} 引用：换一张当次有效的播放地址，取回清单后交给
     * {@link #rewriteManifestSegments} 把分片改写成 {@code /proxy?url=…}。
     *
     * @return 非 ysp 引用、或换票失败时返回 {@code null}（调用方按普通请求走）
     */
    private ProxyResponse yspManifest(Map<String, String> params) {
        String ref = params.get("url");
        if (!YspService.isYsp(ref)) {
            return null;
        }
        YspService.Manifest manifest = YspService.fetchManifest(ref);
        if (manifest == null) {
            // 换不到清单就直说。原来这里 return null，会落到下面透传那条路，拿
            // "ysp:cctv1" 当绝对 URI 去拼，报出来的错播放器看不懂，也不会触发换源。
            // 回 404 才接得上播放器的报错 + 看门狗那套。
            return new ProxyResponse(404, "text/plain; charset=utf-8",
                    new java.io.ByteArrayInputStream(
                            "[YSP] 央视频清单暂时取不到，稍后会自动换源"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    new java.util.HashMap<>());
        }
        // 基准换成真实播放地址，否则相对分片行会拼到 ysp: 上
        Map<String, String> resolved = new HashMap<>(params);
        resolved.put("url", manifest.playUrl());
        ProxyResponse raw = new ProxyResponse(200, "application/vnd.apple.mpegurl",
                new java.io.ByteArrayInputStream(manifest.body().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                new java.util.HashMap<>());
        return rewriteManifestSegments(raw, resolved);
    }

    private ProxyResponse invokeScriptProxy(String sessionId, Map<String, String> params) {
        SiteDefinition site = resolveScriptProxySite(sessionId, params);
        if (site == null || !scriptSpiderService.supports(site)) {
            return null;
        }
        try {
            return scriptSpiderService.proxy(site, params);
        } catch (Throwable ex) {
            log.warn("[PROXY] JS spider 代理失败 key={} : {}", site.getKey(), ex.getMessage());
            return null;
        }
    }

    /**
     * 按 do= / siteKey= 把请求反查回某个 JS Spider 站点。
     * 和 resolveRuntimeKeyByDoParam 的区别是那边比的是 csp_XXX，JS 站点的 api 是 URL，
     * 只能比 key。
     */
    private SiteDefinition resolveScriptProxySite(String sessionId, Map<String, String> params) {
        for (String name : List.of("do", "siteKey", "site", "source", "sourceKey", "key", "uid")) {
            String value = params.get(name);
            if (!StringUtils.hasText(value)) {
                continue;
            }

            SiteDefinition direct = configService.getSite(sessionId, value).orElse(null);
            if (direct != null && scriptSpiderService.supports(direct)) {
                return direct;
            }

            String target = normalizeSpiderName(value);
            if (target.isEmpty()) {
                continue;
            }
            ConfigPayload payload;
            try {
                payload = configService.getPayload(sessionId);
            } catch (Exception ex) {
                continue;
            }
            if (payload == null || payload.getSites() == null) {
                continue;
            }
            for (SiteDefinition site : payload.getSites()) {
                if (site == null || !scriptSpiderService.supports(site)) {
                    continue;
                }
                if (normalizeSpiderName(site.getKey()).equals(target)) {
                    return site;
                }
            }
        }
        return null;
    }

    public ProxyResponse proxy(Map<String, String> params) {
        return proxy(null, params);
    }

    private String resolveProxyRuntimeKey(String sessionId, Map<String, String> params) {
        // FongMi 约定：do=<spider> 直接点名 spider，比 source 参数更直接。
        // 之前不认这个参数，只能落到下面的 recentProxyRuntimeKey 兜底；那个缓存一旦
        // 被别的源挤掉，就退化成 passthroughProxy，拿 do 后面的 base64 当 URL 去解析，
        // 报 "URI is not absolute"，浏览器那边看到的是 400 + JSON 而不是清单。
        String byDoParam = resolveRuntimeKeyByDoParam(sessionId, params.get("do"));
        if (StringUtils.hasText(byDoParam)) {
            rememberRecentProxyRuntimeKey(sessionId, byDoParam);
            return byDoParam;
        }

        for (String keyName : List.of("site", "source", "sourceKey", "key", "uid", "api")) {
            String value = params.get(keyName);
            if (!StringUtils.hasText(value)) {
                continue;
            }
            String cachedRuntimeKey = siteRuntimeKeyMap.get(siteRuntimeKey(sessionId, value));
            if (StringUtils.hasText(cachedRuntimeKey)) {
                rememberRecentProxyRuntimeKey(sessionId, cachedRuntimeKey);
                return cachedRuntimeKey;
            }

            SiteDefinition site = configService.getSite(sessionId, value).orElse(null);
            if (site != null) {
                getOrCreateSpider(sessionId, site);
                String runtimeKey = siteRuntimeKeyMap.get(siteRuntimeKey(sessionId, value));
                if (StringUtils.hasText(runtimeKey)) {
                    rememberRecentProxyRuntimeKey(sessionId, runtimeKey);
                    return runtimeKey;
                }
            }
        }
        return recentProxyRuntimeKey(sessionId);
    }

    /**
     * 用 do=&lt;name&gt; 里的名字反查 spider。约定里 do 写的是 spider 名，站点 api 写成
     * csp_XXX，所以两边都归一化（转小写、去掉 csp_ 前缀）后比对，do=hxq 才能对上
     * api=csp_Hxq。
     */
    private String resolveRuntimeKeyByDoParam(String sessionId, String doName) {
        if (!StringUtils.hasText(doName)) {
            return null;
        }
        String target = normalizeSpiderName(doName);
        if (target.isEmpty()) {
            return null;
        }

        ConfigPayload payload;
        try {
            payload = configService.getPayload(sessionId);
        } catch (Exception ex) {
            return null;
        }
        if (payload == null || payload.getSites() == null) {
            return null;
        }

        for (SiteDefinition site : payload.getSites()) {
            if (site == null || !StringUtils.hasText(site.getApi())) {
                continue;
            }
            if (!normalizeSpiderName(site.getApi()).equals(target)) {
                continue;
            }
            try {
                getOrCreateSpider(sessionId, site);
                String runtimeKey = siteRuntimeKeyMap.get(siteRuntimeKey(sessionId, site.getUid()));
                if (StringUtils.hasText(runtimeKey)) {
                    return runtimeKey;
                }
            } catch (Exception ignore) {
                // 这个站点起不来就试下一个，别让一个坏源拖垮整条解析
            }
        }
        return null;
    }

    private static String normalizeSpiderName(String value) {
        if (!StringUtils.hasText(value)) {
            return "";
        }
        String name = value.trim().toLowerCase(Locale.ROOT);
        return name.startsWith("csp_") ? name.substring(4) : name;
    }

    private ProxyResponse invokeProxy(String runtimeKey, Map<String, String> params) {
        Method proxyMethod = proxyMethodMap.get(runtimeKey);
        if (proxyMethod == null) {
            return null;
        }
        try {
            Object value = proxyMethod.invoke(null, params);
            if (!(value instanceof Object[] response) || response.length < 3) {
                return null;
            }

            int status = response[0] instanceof Number number ? number.intValue() : 200;
            String contentType = response[1] instanceof String text && StringUtils.hasText(text)
                    ? text
                    : "application/octet-stream";
            Object payload = response[2];
            InputStream body;
            if (payload instanceof InputStream inputStream) {
                body = inputStream;
            } else if (payload instanceof byte[] bytes) {
                body = new ByteArrayInputStream(bytes);
            } else if (payload instanceof String text) {
                body = new ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } else {
                body = InputStream.nullInputStream();
            }
            return new ProxyResponse(status, contentType, body);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private ProxyResponse passthroughProxy(Map<String, String> params) {
        String target = firstNonBlank(params.get("url"), params.get("ext"));
        if (!StringUtils.hasText(target)) {
            return null;
        }

        try {
            URI targetUri = URI.create(target);
            String range = params.get(RANGE_PARAM);

            HttpURLConnection chosen = null;
            int status = 0;
            String contentType = null;

            // 最多自己跟 5 跳重定向。HttpURLConnection 默认只跟**同协议**的 3xx，
            // https -> http 会把 302 原样吐回来（京东的 iptv.php 就是 302 到 http CDN），
            // 浏览器把那坨 HTML 当清单解析，hls.js 直接 DEMUXER_ERROR。
            for (int hop = 0; hop < 6; hop++) {
                // 两轮试：先不带 Referer，被挡了再补上目标自己的 origin。
                // 固定带 Referer 会撞死一类源 —— 稀饭的 mp4（apn.moedot.net）对**任何**
                // Referer 都回 400，连它自己的 origin 也拒，实测不带 Referer 时才 200；
                // 反过来 maowushi 那类不带 Referer 只给 404 或「电影下载中！」的 HTML 提示页。
                // 两边都实测过，所以只能两轮都试。
                HttpURLConnection noRef = openProxyConnection(targetUri, false, range);
                status = noRef.getResponseCode();
                contentType = noRef.getContentType();
                chosen = noRef;

                if (shouldRetryWithReferer(status, contentType)) {
                    String origin = originOf(targetUri);
                    if (StringUtils.hasText(origin)) {
                        HttpURLConnection withRef = openProxyConnection(targetUri, true, range);
                        int retryStatus = withRef.getResponseCode();
                        // 补了 Referer 反而变 4xx 的，留第一轮的 2xx，别把能用的换成不能用的。
                        if (status >= 200 && status < 400 && retryStatus >= 400) {
                            withRef.disconnect();
                        } else {
                            noRef.disconnect();
                            chosen = withRef;
                            status = retryStatus;
                            contentType = withRef.getContentType();
                        }
                    }
                }

                // 403 且两轮 Referer 都救不回来，多半是 UA 被 CDN 拉黑。
                // 换浏览器 UA 再试（先不带 Referer，再带），成了就换掉这一跳的结果。
                if (status == 403) {
                    for (int uaRound = 0; uaRound < 2; uaRound++) {
                        HttpURLConnection uaTry = openProxyConnection(
                                targetUri, uaRound == 1, range, PROXY_UA_BROWSER);
                        int uaStatus = uaTry.getResponseCode();
                        if (uaStatus >= 200 && uaStatus < 400) {
                            chosen.disconnect();
                            chosen = uaTry;
                            status = uaStatus;
                            contentType = uaTry.getContentType();
                            break;
                        }
                        uaTry.disconnect();
                    }
                }

                if (status < 300 || status >= 400) {
                    break;
                }
                String location = chosen.getHeaderField("Location");
                if (!StringUtils.hasText(location)) {
                    break;
                }
                URI next;
                try {
                    next = targetUri.resolve(location.trim());
                } catch (Exception bad) {
                    break;
                }
                chosen.disconnect();
                targetUri = next;
            }

            InputStream inputStream = status >= 200 && status < 300
                    ? chosen.getInputStream()
                    : chosen.getErrorStream();
            if (!StringUtils.hasText(contentType)) {
                contentType = "application/octet-stream";
            }
            Map<String, String> headers = rangeHeaders(chosen, status);
            // 跟完重定向后的**最终**地址要带出去：清单里的相对分片是按它拼的。
            // 旺旺的清单在 svip.xgplay17.com 上 302 到 svip17.dibgrt.com，分片行是
            // /redirect/xxx.ts，按原始地址拼成 svip.xgplay17.com/redirect/xxx.ts 全是 404 ——
            // 表现就是「清单 200 检测通过，一集都放不出来」。
            // HttpURLConnection 自动跟同协议 3xx，跟完之后 getURL() 才是最终地址
            // （targetUri 只在我们自己手动跟跨协议那一跳时才更新）。
            headers.put(EFFECTIVE_URL_HEADER, effectiveUrlOf(chosen, targetUri));
            return new ProxyResponse(status, contentType,
                    inputStream == null ? InputStream.nullInputStream() : inputStream,
                    headers);
        } catch (Exception ex) {
            throw new IllegalStateException("proxy passthrough 澶辫触: " + ex.getMessage(), ex);
        }
    }

    /** 控制器把浏览器的 Range 头塞进查询参数用的键名（不是 URL 的一部分）。 */
    public static final String RANGE_PARAM = "__range";

    /**
     * 透传跟完重定向之后的最终地址，塞在响应头里带给 {@link #rewriteManifestSegments}。
     * 相对分片必须按它解析 —— 按请求时的原始地址解析会拼到已被 302 掉的旧域名上。
     */
    static final String EFFECTIVE_URL_HEADER = "X-Playhub-Effective-Url";

    /**
     * 把上游的分片信息带回给浏览器。少了这三个头，<video> 就退化成「从头顺序读」：
     * moov 在文件尾的 mp4（稀饭的 JOJO01 就是 ftyp→free→mdat 693MB→moov）必须先拉完
     * 整个文件才能起播，实测 4.5MB/s 要 150 秒；而直连 CDN 带 Accept-Ranges，
     * Chrome 会直接 range 取末尾的 moov 秒开。
     */
    private static Map<String, String> rangeHeaders(HttpURLConnection conn, int status) {
        Map<String, String> out = new HashMap<>();
        String contentRange = conn.getHeaderField("Content-Range");
        if (StringUtils.hasText(contentRange)) {
            out.put("Content-Range", contentRange);
        }
        String acceptRanges = conn.getHeaderField("Accept-Ranges");
        if (StringUtils.hasText(acceptRanges)) {
            out.put("Accept-Ranges", acceptRanges);
        } else if (status == 206) {
            out.put("Accept-Ranges", "bytes");
        }
        String contentLength = conn.getHeaderField("Content-Length");
        if (StringUtils.hasText(contentLength)) {
            out.put("Content-Length", contentLength);
        }
        return out;
    }

    /**
     * 这次请求实际落在哪个地址上。清单里的相对分片按它解析 —— 源站把清单 302 到另一个
     * 域名是常态（旺旺 svip.xgplay17.com → svip17.dibgrt.com），按请求时的原始地址拼
     * 分片会 404。同协议的跳转 HttpURLConnection 会自己跟，跟完 {@code getURL()} 就是
     * 最终地址；跨协议那一跳是我们手动跟的，落在 {@code fallback} 上。
     */
    private static String effectiveUrlOf(HttpURLConnection conn, URI fallback) {
        try {
            URL url = conn == null ? null : conn.getURL();
            if (url != null) {
                String text = url.toString();
                if (text.startsWith("http://") || text.startsWith("https://")) {
                    return text;
                }
            }
        } catch (Exception ignore) {
            // 拿不到就退回请求时的地址，和改版前的行为一致
        }
        return fallback == null ? "" : fallback.toString();
    }

    private static String originOf(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(uri.getScheme()).append("://").append(uri.getHost());
        if (uri.getPort() > 0) {
            sb.append(':').append(uri.getPort());
        }
        return sb.toString();
    }

    /** 爬虫接口惯用的 UA，部分源站的 API 只认它。 */
    private static final String PROXY_UA_OKHTTP = "okhttp/3.15";

    /**
     * 浏览器 UA。CDN 常按 UA 拉黑爬虫客户端 —— mgtv 的 Tengine 直接回
     * {@code denied by UA ACL = blacklist}，而 {@code /api/live/health} 用浏览器 UA
     * 探是 200，于是「检测通过、点开播不出来」。
     */
    private static final String PROXY_UA_BROWSER =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    /**
     * @param withReferer true 时带上目标地址自己的 origin 当 Referer
     * @param range       浏览器的 Range 头，原样转给上游；空表示不带
     */
    private static HttpURLConnection openProxyConnection(URI targetUri, boolean withReferer, String range)
            throws java.io.IOException {
        return openProxyConnection(targetUri, withReferer, range, PROXY_UA_OKHTTP);
    }

    private static HttpURLConnection openProxyConnection(URI targetUri, boolean withReferer, String range,
                                                        String userAgent) throws java.io.IOException {
        HttpURLConnection connection = (HttpURLConnection) targetUri.toURL().openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("User-Agent", userAgent);
        if (StringUtils.hasText(range)) {
            connection.setRequestProperty("Range", range);
        }
        // B 站 CDN（DASH 分片）只认「UA + Referer 双全」，缺一个就 403：实测
        // 无 Referer 403、只有 Referer 403、UA+Referer 才 206。这类站必须第一轮
        // 就带上，不能等两轮试错 —— 两轮试的第二轮补的是目标自己的 origin，
        // 对 bilivideo 同样是 403。
        String forced = hotlinkReferer(targetUri.getHost());
        if (StringUtils.hasText(forced)) {
            connection.setRequestProperty("Referer", forced);
            return connection;
        }
        if (withReferer) {
            String origin = originOf(targetUri);
            if (StringUtils.hasText(origin)) {
                connection.setRequestProperty("Referer", origin + "/");
            }
        }
        return connection;
    }

    /** 源站要求固定 Referer 才给分片的域名；返回 null 表示走原来的两轮试错。 */
    private static String hotlinkReferer(String host) {
        if (!StringUtils.hasText(host)) {
            return null;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".bilivideo.com") || h.endsWith(".bilibili.com")
                || h.endsWith(".hdslb.com") || h.endsWith(".biliapi.com")) {
            return "https://www.bilibili.com/";
        }
        return null;
    }

    /**
     * 第一轮该不该换带 Referer 的再来一次。
     * <p>
     * 4xx 直接换；2xx 但吐的是 HTML 也要换 —— 防盗链站不给 Referer 时常常回 200 加一页
     * 「电影下载中！」，只看状态码会把它当成正常响应交给播放器。
     */
    private static boolean shouldRetryWithReferer(int status, String contentType) {
        if (status >= 400) {
            return true;
        }
        if (status >= 200 && status < 400 && contentType != null) {
            return contentType.toLowerCase(Locale.ROOT).contains("text/html");
        }
        return false;
    }

    /**
     * Rewrite HLS manifests so every segment URI points back at /proxy?url=... instead of the
     * origin CDN.
     * <p>
     * Without this the browser fetches segments straight from the CDN. Most TVBox CDNs do not send
     * Access-Control-Allow-Origin on the .ts responses, so hls.js fails every fragment with
     * networkError and the player sits at readyState 0 forever. The manifest itself loads fine
     * because it came through this endpoint, which makes the failure look like the stream is dead
     * when it is not.
     * <p>
     * The spider-generated base64 URLs (do=&lt;name&gt;) already go through proxyLocal, but those
     * return a manifest whose segments still point at the CDN, so the same rewrite is needed there
     * too.
     */
    private ProxyResponse rewriteManifestSegments(ProxyResponse response, Map<String, String> params) {
        if (response == null || response.body() == null) {
            return response;
        }

        String contentType = response.contentType() == null ? "" : response.contentType().toLowerCase(Locale.ROOT);
        boolean manifestByType = contentType.contains("mpegurl") || contentType.contains("m3u8")
                || contentType.contains("dash");

        // 只窥前 16 字节就够认 #EXTM3U。原来无条件 readAllBytes()，清单只有几 KB
        // 没关系，但防盗链 CDN 的直连 mp4 会整块进堆（bdstatic 短剧 45MB，
        // 容器 -Xmx2g，多开几个就顶满），而且要等整个文件下完才吐第一个字节。
        InputStream body = response.body();
        byte[] head;
        try {
            head = body.readNBytes(16);
        } catch (IOException ex) {
            return response;
        }
        String headText = new String(head, StandardCharsets.UTF_8);
        boolean manifest = manifestByType
                || headText.startsWith("#EXTM3U")
                || headText.contains("<MPD");

        if (!manifest) {
            // 非清单把窥到的头和剩余原样接回去透传 —— 字节内容与「整块读再包一层」
            // 完全一致，只是不再占堆、也不用等下完。
            return new ProxyResponse(response.status(), response.contentType(),
                    new SequenceInputStream(new ByteArrayInputStream(head), body), response.headers());
        }

        byte[] rest;
        try {
            rest = body.readAllBytes();
        } catch (IOException ex) {
            return response;
        }
        byte[] raw = new byte[head.length + rest.length];
        System.arraycopy(head, 0, raw, 0, head.length);
        System.arraycopy(rest, 0, raw, head.length, rest.length);

        // 基准优先取「跟完重定向后的最终地址」：清单里的相对分片行是按最终地址算的，
        // 拿请求时的原始地址当基准，会拼到 302 之前那个已经不收请求的域名上（旺旺就是
        // svip.xgplay17.com 302 到 svip17.dibgrt.com，按原地址拼出来的分片全是 404）。
        // jar / JS spider 那两条路拿不到最终地址，退回原始地址（和改版前一致）。
        String base = firstNonBlank(
                response.headers() == null ? null : response.headers().get(EFFECTIVE_URL_HEADER),
                params.get("url"),
                params.get("ext"));

        // DASH：要改写的是 <BaseURL> 而不是逐行的分片 URI。
        // B 站的 MPD 里 BaseURL 是 upos-*.bilivideo.com 直链，浏览器跨源取会被
        // CORS 拦掉（分片不回 Access-Control-Allow-Origin），和 m3u8 一个毛病。
        if (isDashManifest(contentType, raw)) {
            String xml = rewriteDashBaseUrls(new String(raw, StandardCharsets.UTF_8), base);
            return new ProxyResponse(response.status(), response.contentType(),
                    new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)),
                    withoutStaleLength(response.headers()));
        }

        List<String> out = new ArrayList<>();
        List<Integer> segIdx = new ArrayList<>();      // 分片行在 out 里的下标
        List<Boolean> segSuspect = new ArrayList<>();  // 与 segIdx 一一对应
        for (String line : new String(raw, StandardCharsets.UTF_8).split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                out.add(line);
                continue;
            }
            if (trimmed.startsWith("#")) {
                out.add(rewriteTagUri(line, base));
                continue;
            }
            String absolute = resolveSegmentUrl(base, trimmed);
            if (absolute == null) {
                out.add(line);
                segIdx.add(out.size() - 1);
                segSuspect.add(noExtension(absolute));
                continue;
            }
            out.add("/proxy?url=" + URLEncoder.encode(absolute, StandardCharsets.UTF_8));
            segIdx.add(out.size() - 1);
            segSuspect.add(noExtension(absolute));
        }
        dropTrailingBrokenSegment(out, segIdx, segSuspect);
        String joined = String.join("\n", out);
        return new ProxyResponse(response.status(), response.contentType(),
                new ByteArrayInputStream(joined.getBytes(StandardCharsets.UTF_8)),
                withoutStaleLength(response.headers()));
    }

    /**
     * 去掉上游带下来的 Content-Length / Content-Encoding。
     *
     * <p>改写后的清单比原始的长得多（每条分片都要加 {@code /proxy?url=} 前缀再百分号
     * 编码），可响应头里还挂着<b>上游原始</b>的 Content-Length。客户端读够那个数就停，
     * 末行被砍在半截 —— 实测 xfyvideo 的清单上游 908 条 / 117245 字节，代理出去只剩
     * 742 条，最后一条变成 {@code /proxy?url=https%3A%2F%2Fxfyvideo.online%2Fxfy%2F20}
     * 这种截断地址，必然 404，于是每集都卡死在最后两三秒，连播也永远等不到 ended。
     *
     * <p>只对改写过的清单动手：mp4/ts 透传的响应体没变，Content-Length 和 Content-Range
     * 必须原样留着，否则 Range 续传就废了。
     */
    private static Map<String, String> withoutStaleLength(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return headers;
        }
        Map<String, String> copy = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey();
            if (k.equalsIgnoreCase("Content-Length")
                    || k.equalsIgnoreCase("Content-Encoding")
                    || k.equalsIgnoreCase("Transfer-Encoding")) {
                continue;
            }
            copy.put(k, e.getValue());
        }
        return copy;
    }

    private static final java.util.regex.Pattern BASE_URL_TAG =
            java.util.regex.Pattern.compile("<BaseURL>(.*?)</BaseURL>", java.util.regex.Pattern.DOTALL);

    private static boolean isDashManifest(String contentType, byte[] raw) {
        if (contentType != null && contentType.contains("dash")) {
            return true;
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        return text.contains("<MPD") && text.contains("</MPD>");
    }

    /**
     * 把 MPD 里的 &lt;BaseURL&gt; 改写成走本服务的 /proxy，分片请求才是同源的。
     * 顺带把 XML 实体还原再百分号编码 —— 原地址里满是 &amp;amp;，直接编码会变成 %26amp%3B。
     */
    private String rewriteDashBaseUrls(String xml, String base) {
        java.util.regex.Matcher m = BASE_URL_TAG.matcher(xml);
        StringBuffer sb = new StringBuffer(xml.length() + 1024);
        while (m.find()) {
            String original = m.group(1);
            String decoded = xmlUnescape(original).trim();
            String absolute = decoded.startsWith("http://") || decoded.startsWith("https://")
                    ? decoded
                    : resolveSegmentUrl(base, decoded);
            if (!StringUtils.hasText(absolute)) {
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                        "<BaseURL>" + original + "</BaseURL>"));
                continue;
            }
            String rewritten = "<BaseURL>/proxy?url="
                    + URLEncoder.encode(absolute, StandardCharsets.UTF_8) + "</BaseURL>";
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(rewritten));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String xmlUnescape(String v) {
        if (!StringUtils.hasText(v)) {
            return v;
        }
        return v.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /** 分片路径的最后一段没有扩展名 —— 正常分片都是 .ts/.m4s/.png/.aac 这类。 */
    private static boolean noExtension(String url) {
        if (!StringUtils.hasText(url)) {
            return true;
        }
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) {
            path = path.substring(0, q);
        }
        int slash = path.lastIndexOf('/');
        String last = slash >= 0 ? path.substring(slash + 1) : path;
        return last.isEmpty() || last.lastIndexOf('.') < 0;
    }

    /**
     * 丢掉清单末尾那条地址被截断的分片。
     *
     * <p>实测咕噜（xfyvideo.online）的清单：741 条 .png 分片全部正常，最后一条却是
     * {@code https://xfyvideo.online/xfy/20} 这种被截断的绝对地址，必然 404。它覆盖
     * 2229.2~2232.2，而用户的续播位置正好是 2229 —— 每次点开都卡死在最后 3 秒，
     * 从头放也永远看不完这一集。
     *
     * <p>触发条件收得很紧：分片要够多、只有最后一条没扩展名、其余全都带扩展名。
     * 分片本身不带扩展名的源（最后一片同样没扩展名）不会命中，不会误删。
     */
    private void dropTrailingBrokenSegment(List<String> out, List<Integer> segIdx, List<Boolean> segSuspect) {
        if (segIdx.size() < 11) {
            return;
        }
        int last = segSuspect.size() - 1;
        if (!segSuspect.get(last)) {
            return;
        }
        for (int i = 0; i < last; i++) {
            if (segSuspect.get(i)) {
                return;   // 不只最后一条可疑，说明这个源就是不用扩展名，别动
            }
        }
        int uriAt = segIdx.get(last);
        out.remove(uriAt);
        for (int i = uriAt - 1; i >= 0; i--) {
            String line = out.get(i);
            if (line.startsWith("#EXTINF")) {
                out.remove(i);
                continue;
            }
            if (line.startsWith("#EXT-X-DISCONTINUITY")) {
                out.remove(i);
                continue;
            }
            break;
        }
        log.warn("[PROXY] dropped trailing broken segment, {} segments left", segIdx.size() - 1);
    }

    /**
     * Rewrite the URI attribute of #EXT-X-KEY / #EXT-X-MAP / #EXT-X-MEDIA tags.
     * They are comment lines, so the loop above used to pass them through untouched — but their
     * URI still points at the origin. hls.js resolves a relative URI against the manifest's own
     * URL, and by now that URL is /proxy?url=..., so the key request lands back on OnlineFreeVideoPlayHub and
     * 404s. Without the key an AES-128 stream has segments but cannot decode them, which shows up
     * as an endless spinner rather than an error.
     */
    private String rewriteTagUri(String line, String base) {
        if (!StringUtils.hasText(base) || !URI_ATTR.matcher(line).find()) {
            return line;
        }
        Matcher matcher = URI_ATTR.matcher(line);
        StringBuilder rebuilt = new StringBuilder(line.length() + 64);
        int cursor = 0;
        while (matcher.find()) {
            String absolute = resolveSegmentUrl(base, matcher.group(1));
            rebuilt.append(line, cursor, matcher.start(1));
            if (absolute == null) {
                rebuilt.append(matcher.group(1));
            } else {
                rebuilt.append("/proxy?url=")
                        .append(URLEncoder.encode(absolute, StandardCharsets.UTF_8));
            }
            cursor = matcher.end(1);
        }
        rebuilt.append(line, cursor, line.length());
        return rebuilt.toString();
    }

    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");

    /**
     * Resolve a segment URI against the manifest's own URL. Absolute URIs are returned as-is;
     * relative ones need a base, so a non-absolute `url` param (the do=&lt;name&gt; form) yields null
     * and the line is left untouched.
     */
    private String resolveSegmentUrl(String base, String ref) {
        try {
            URI uri = URI.create(ref);
            if (uri.isAbsolute()) {
                return ref;
            }
            if (!StringUtils.hasText(base) || !URI.create(base).isAbsolute()) {
                return null;
            }
            return URI.create(base).resolve(uri).toString();
        } catch (Exception ex) {
            return null;
        }
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (StringUtils.hasText(value)) {
                return value.trim();
            }
        }
        return null;
    }

    private Throwable unwrapRootCause(Throwable throwable) {
        if (throwable == null) {
            return new IllegalStateException("unknown");
        }
        Throwable root = throwable;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root;
    }

    private boolean isNoSuchMethod(Throwable throwable) {
        return throwable instanceof NoSuchMethodException
                || (throwable != null
                && throwable.getMessage() != null
                && throwable.getMessage().contains("鏈壘鍒板吋瀹圭鍚"));
    }

    private String invokeStringAny(Object target, String methodName, Object[]... candidateArgs) {
        Throwable last = null;
        Throwable preferred = null;
        List<String> attempts = new ArrayList<>();
        for (Object[] args : candidateArgs) {
            try {
                return invokeByArgs(target, methodName, args);
            } catch (Throwable ex) {
                last = ex;
                Throwable root = unwrapRootCause(ex);
                attempts.add(args.length + " -> " + root.getClass().getName() + (root.getMessage() == null ? "" : " - " + root.getMessage()));
                if (preferred == null || (isNoSuchMethod(unwrapRootCause(preferred)) && !isNoSuchMethod(root))) {
                    preferred = ex;
                }
            }
        }
        Throwable chosen = preferred != null ? preferred : last;
        Throwable root = unwrapRootCause(chosen);
        String rootType = root == null ? "unknown" : root.getClass().getName();
        String rootMessage = root == null ? "" : root.getMessage();
        throw new IllegalStateException(methodName + " 调用失败: " + rootType + (rootMessage == null ? "" : " - " + rootMessage), last);
    }

    private String invokeByArgs(Object target, String methodName, Object[] args) throws Exception {
        try {
            for (Method method : target.getClass().getMethods()) {
                if (!methodName.equals(method.getName())) {
                    continue;
                }
                if (method.getParameterCount() != args.length) {
                    continue;
                }

                Object[] converted = convertArguments(method.getParameterTypes(), args);
                if (converted == null) {
                    continue;
                }

                Object result = method.invoke(target, converted);
                return result == null ? "{}" : String.valueOf(result);
            }
            throw new NoSuchMethodException("未找到兼容签名: " + methodName + "/" + args.length);
        } catch (Exception ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IllegalStateException(ex.getMessage(), ex);
        }
    }

    private Object[] convertArguments(Class<?>[] paramTypes, Object[] args) {
        if (paramTypes.length != args.length) {
            return null;
        }
        Object[] converted = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object value = convertArgument(paramTypes[i], args[i]);
            if (value == ConversionFailure.INSTANCE) {
                return null;
            }
            converted[i] = value;
        }
        return converted;
    }

    private Object convertArgument(Class<?> targetType, Object value) {
        if (value == null) {
            return targetType.isPrimitive() ? ConversionFailure.INSTANCE : null;
        }

        Class<?> boxedType = boxType(targetType);
        if (boxedType.isInstance(value)) {
            return value;
        }

        if (boxedType == String.class) {
            if (value instanceof List<?> list) {
                return list.isEmpty() ? "" : String.valueOf(list.get(0));
            }
            return String.valueOf(value);
        }

        if (List.class.isAssignableFrom(boxedType)) {
            if (value instanceof List<?>) {
                return value;
            }
            if (value instanceof String text) {
                List<String> list = new ArrayList<>();
                list.add(text);
                return list;
            }
            return ConversionFailure.INSTANCE;
        }

        if (Map.class.isAssignableFrom(boxedType)) {
            if (value instanceof Map<?, ?>) {
                return value;
            }
            return ConversionFailure.INSTANCE;
        }

        if (boxedType == Boolean.class) {
            if (value instanceof Boolean) {
                return value;
            }
            if (value instanceof String text) {
                return Boolean.parseBoolean(text);
            }
            return ConversionFailure.INSTANCE;
        }

        if (Number.class.isAssignableFrom(boxedType) && value instanceof Number num) {
            if (boxedType == Integer.class) {
                return num.intValue();
            }
            if (boxedType == Long.class) {
                return num.longValue();
            }
            if (boxedType == Double.class) {
                return num.doubleValue();
            }
            if (boxedType == Float.class) {
                return num.floatValue();
            }
            if (boxedType == Short.class) {
                return num.shortValue();
            }
            if (boxedType == Byte.class) {
                return num.byteValue();
            }
        }

        return boxedType.isAssignableFrom(value.getClass()) ? value : ConversionFailure.INSTANCE;
    }

    private Class<?> boxType(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == int.class) {
            return Integer.class;
        }
        if (type == long.class) {
            return Long.class;
        }
        if (type == boolean.class) {
            return Boolean.class;
        }
        if (type == double.class) {
            return Double.class;
        }
        if (type == float.class) {
            return Float.class;
        }
        if (type == short.class) {
            return Short.class;
        }
        if (type == byte.class) {
            return Byte.class;
        }
        if (type == char.class) {
            return Character.class;
        }
        return type;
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

    private JsonNode finalizePlayNode(SiteDefinition site, JsonNode node, String flag, String normalizedId) {
        ObjectNode output = node != null && node.isObject()
                ? (ObjectNode) node
                : JsonNodeFactory.instance.objectNode();
        if (!output.has("flag")) {
            output.put("flag", flag);
        }
        if (!output.has("key")) {
            output.put("key", normalizedId);
        }
        if (output.has("url") && output.get("url").isTextual()) {
            output.put("url", sanitizePlayableUrl(output.get("url").asText()));
        }
        if (hasUsablePlayTarget(output)) {
            return output;
        }

        ObjectNode fallback = buildEmbeddedPlayFallback(site, flag, normalizedId);
        return fallback != null ? fallback : output;
    }

    private boolean hasUsablePlayTarget(ObjectNode node) {
        if (node.has("url")
                && node.get("url").isTextual()
                && StringUtils.hasText(node.get("url").asText())
                && startsWithPlayableScheme(node.get("url").asText().trim())) {
            return true;
        }
        return node.has("parse")
                && node.get("parse").isNumber()
                && node.get("parse").asInt() == 1
                && node.has("playUrl")
                && node.get("playUrl").isTextual()
                && StringUtils.hasText(node.get("playUrl").asText());
    }

    private ObjectNode buildEmbeddedPlayFallback(SiteDefinition site, String flag, String id) {
        if (!StringUtils.hasText(id)) {
            return null;
        }

        String text = id.trim();
        if (startsWithPlayableScheme(text)) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("parse", 0);
            node.put("playUrl", "");
            node.put("url", sanitizePlayableUrl(text));
            node.put("flag", flag);
            node.put("key", text);
            return node;
        }

        int marker = text.indexOf("qiaoji");
        if (marker < 0) {
            return null;
        }

        String rawUrl = text.substring(0, marker).trim();
        String parserUrl = text.substring(marker + "qiaoji".length()).trim();
        if (parserUrl.endsWith("@end")) {
            parserUrl = parserUrl.substring(0, parserUrl.length() - 4).trim();
        }

        if (!StringUtils.hasText(rawUrl)) {
            return null;
        }

        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("flag", flag);
        node.put("key", text);
        node.put("url", sanitizePlayableUrl(rawUrl));

        if (startsWithPlayableScheme(rawUrl)) {
            node.put("parse", 0);
            node.put("playUrl", "");
            return node;
        }

        if (!StringUtils.hasText(parserUrl) && site != null && StringUtils.hasText(site.getPlayUrl())) {
            parserUrl = site.getPlayUrl().trim();
        }
        if (!StringUtils.hasText(parserUrl)) {
            return null;
        }

        node.put("parse", 1);
        node.put("playUrl", parserUrl);
        return node;
    }

    private static final class SafeFrameClassWriter extends ClassWriter {

        private final ClassLoader resolveLoader;

        private SafeFrameClassWriter(int flags, ClassLoader resolveLoader) {
            super(flags);
            this.resolveLoader = resolveLoader;
        }

        private SafeFrameClassWriter(ClassReader classReader, int flags, ClassLoader resolveLoader) {
            super(classReader, flags);
            this.resolveLoader = resolveLoader;
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            if (type1 == null || type2 == null) {
                return "java/lang/Object";
            }
            if (type1.equals(type2)) {
                return type1;
            }
            try {
                ClassLoader loader = resolveLoader == null ? Thread.currentThread().getContextClassLoader() : resolveLoader;
                Class<?> class1 = Class.forName(type1.replace('/', '.'), false, loader);
                Class<?> class2 = Class.forName(type2.replace('/', '.'), false, loader);
                if (class1.isAssignableFrom(class2)) {
                    return type1;
                }
                if (class2.isAssignableFrom(class1)) {
                    return type2;
                }
                if (class1.isInterface() || class2.isInterface()) {
                    return "java/lang/Object";
                }
                do {
                    class1 = class1.getSuperclass();
                } while (class1 != null && !class1.isAssignableFrom(class2));
                return class1 == null ? "java/lang/Object" : class1.getName().replace('.', '/');
            } catch (Throwable ignore) {
                return "java/lang/Object";
            }
        }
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

    private enum ConversionFailure {
        INSTANCE
    }

    private JsonNode readJson(String json) {
        try {
            if (!StringUtils.hasText(json)) {
                return objectMapper.createObjectNode();
            }
            return objectMapper.readTree(json);
        } catch (Exception ex) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("raw", json);
            node.put("error", "返回不是标准 JSON");
            return node;
        }
    }

    public record ProxyResponse(int status, String contentType, InputStream body, Map<String, String> headers) {
        public ProxyResponse(int status, String contentType, InputStream body) {
            this(status, contentType, body, Map.of());
        }
    }

    private record JarSpec(String url, String expectedMd5, boolean imageWrapped) {
    }

    private String md5(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(text.getBytes());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception ex) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
