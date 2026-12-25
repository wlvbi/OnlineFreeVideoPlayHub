package com.tvbox.web.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 被管理端禁用的客户端。
 *
 * 按会话 id 认人，不按 IP：docker 端口转发下所有连接在容器里都来自网关 172.20.0.1，
 * 拿 IP 做黑名单会把整个局域网一起拦掉。会话 id 不一样 —— 每个浏览器一颗
 * JSESSIONID，踢掉之后它还会继续带着那颗 cookie 来，直接 403；不换 cookie 就一直
 * 进不来，换 cookie（新窗口 / 清缓存）等于自己承认是个新客户端。
 */
@Service
public class ClientBlocklist {

    private final Map<String, Entry> blocked = new ConcurrentHashMap<>();

    public static final class Entry {
        public final String id;
        public final String label;
        public final long since;

        Entry(String id, String label, long since) {
            this.id = id;
            this.label = label;
            this.since = since;
        }
    }

    public void block(String id, String label) {
        if (id == null || id.isBlank()) {
            return;
        }
        blocked.put(id, new Entry(id, label == null ? "" : label, System.currentTimeMillis()));
    }

    public void unblock(String id) {
        if (id != null) {
            blocked.remove(id);
        }
    }

    public boolean contains(String id) {
        return id != null && !id.isBlank() && blocked.containsKey(id);
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : blocked.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", e.id);
            row.put("label", e.label);
            row.put("since", e.since);
            out.add(row);
        }
        return out;
    }
}
