package com.tvbox.web.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 在线客户端登记表。
 *
 * <p>先说清楚一件事：<b>浏览器不是服务器上的进程，更不是容器</b>。三个手机/电脑打开分享链接，
 * 后端看到的只是三个 {@link HttpSession} —— 共享同一个 playhub 容器、同一份代码，
 * 没有什么可以「删掉」的独立进程。真正会累积、也真的能删的是会话：
 * 每个会话自带一份配置快照、一份资源域名缓存、一份死源名单，会话过期了这些才跟着走。
 *
 * <p>所以这里做的是「踢客户端」：把某个会话 invalidate 掉，那个浏览器下一次请求就会
 * 拿到全新会话、重新拉配置；它占的那份缓存随之作废。
 *
 * <p><b>关于 IP：</b>Docker Desktop 的端口转发会把真实源地址吃掉 —— 不管从 localhost
 * 还是从局域网地址 192.168.31.198 打进来，容器里看到的一律是网关 172.20.0.1。
 * 拿 IP 认人必然认错，所以真正的身份靠前端自报的 {@code X-Playhub-Client}：
 * 持久设备号 + 屏幕 + 语言 + 时区，这些才分得开「管理页那台 Windows」和「微信里那台 iPhone」。
 */
@Component
public class SessionTracker implements HttpSessionListener {

    /** 一台设备上的一个浏览器 = 一行。 */
    public static final class Client {
        public String id;
        public String ip;
        public String ua;
        /** 最后一次命中的接口，用来区分「还在翻页」和「开在后台不管了」。 */
        public String lastPath;
        public long createdAt;
        public long lastSeen;

        // —— 前端自报的身份，IP 分不出设备时靠这些认人 ——
        /** localStorage 里的持久设备号，刷新/重启后端都在，是唯一稳定的对人依据。 */
        public String deviceId;
        /** "390x844"，手机和桌面一眼就能分开。 */
        public String screen;
        public double dpr;
        public String lang;
        public String tz;
        public int touch;
        public int cores;
        public int mem;

        public long idleMs() {
            return Math.max(0, System.currentTimeMillis() - lastSeen);
        }
    }

    private final Map<String, Client> clients = new ConcurrentHashMap<>();
    private final Map<String, HttpSession> live = new ConcurrentHashMap<>();
    private final ObjectMapper mapper;

    public SessionTracker(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void sessionCreated(HttpSessionEvent event) {
        HttpSession session = event.getSession();
        Client client = new Client();
        client.id = session.getId();
        client.createdAt = System.currentTimeMillis();
        client.lastSeen = client.createdAt;
        clients.put(client.id, client);
        live.put(client.id, session);
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent event) {
        String id = event.getSession().getId();
        clients.remove(id);
        live.remove(id);
    }

    /**
     * 每个 /api 请求收尾时补一笔。只认浏览器 UA：脚本、curl、我自己的探测每次都新开
     * 一个会话，全记下来列表会被自己刷爆。
     */
    public void touch(HttpServletRequest request) {
        String ua = request.getHeader("User-Agent");
        if (ua == null || !ua.startsWith("Mozilla")) return;
        HttpSession session = request.getSession(false);
        if (session == null) return;
        Client client = clients.computeIfAbsent(session.getId(), id -> {
            Client created = new Client();
            created.id = id;
            created.createdAt = System.currentTimeMillis();
            created.lastSeen = created.createdAt;
            return created;
        });
        live.putIfAbsent(session.getId(), session);
        client.lastSeen = System.currentTimeMillis();
        client.ua = ua;
        client.ip = clientIp(request);
        client.lastPath = request.getRequestURI();
        applyProfile(request.getHeader("X-Playhub-Client"), client);
    }

    /**
     * 读前端自报的身份。base64(JSON)，失败就当没有 —— 这是锦上添花的展示字段，
     * 解析炸了绝不能连累正常请求。
     */
    private void applyProfile(String header, Client client) {
        if (header == null || header.isBlank()) return;
        try {
            JsonNode n = mapper.readTree(Base64.getDecoder().decode(header.trim()));
            String id = text(n, "id");
            if (id != null) client.deviceId = id.length() > 64 ? id.substring(0, 64) : id;
            int w = n.path("w").asInt(0);
            int h = n.path("h").asInt(0);
            if (w > 0 && h > 0) client.screen = w + "x" + h;
            client.dpr = n.path("dpr").asDouble(0);
            client.lang = text(n, "lang");
            client.tz = text(n, "tz");
            client.touch = n.path("touch").asInt(0);
            client.cores = n.path("cores").asInt(0);
            client.mem = n.path("mem").asInt(0);
        } catch (Exception ignore) {
            // 自报信息解析失败不影响登记
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) return null;
        String s = v.asText("").trim();
        return s.isEmpty() ? null : (s.length() > 64 ? s.substring(0, 64) : s);
    }

    /**
     * 按最后活跃倒序 —— 排最前面的就是还在用的，往下的基本是可以踢的。
     * 只回浏览器：脚本、curl、探测命令每次都会新开一个会话，全列出来列表会被自己刷爆。
     */
    public List<Client> list() {
        List<Client> out = new ArrayList<>();
        for (Client client : clients.values()) {
            if (client.ua != null && client.ua.startsWith("Mozilla")) out.add(client);
        }
        out.sort(Comparator.comparingLong((Client c) -> c.lastSeen).reversed());
        return out;
    }

    /** 踢掉一个客户端。会话没了，它那份配置/域名缓存也跟着作废，下次进来重新拉。 */
    public boolean kill(String id) {
        Client removed = clients.remove(id);
        HttpSession session = live.remove(id);
        if (session == null) return removed != null;
        try {
            session.invalidate();
            return true;
        } catch (IllegalStateException alreadyDead) {
            // 超时已经被容器回收了，结果一样
            return true;
        }
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        String real = request.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) return real.trim();
        // Docker Desktop 的端口转发会让所有连接看起来都来自网关，这时 IP 只是个参考
        return request.getRemoteAddr();
    }
}
