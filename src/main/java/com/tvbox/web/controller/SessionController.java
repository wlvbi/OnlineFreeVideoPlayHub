package com.tvbox.web.controller;

import com.tvbox.web.service.ClientBlocklist;
import com.tvbox.web.service.SessionTracker;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 在线客户端管理，只在管理端口（playhub.admin-port，默认 18098）上放行，
 * 由 AdminAccessFilter 把普通入口的请求挡在外面 —— 界面藏起来不算权限。
 *
 * 列表按最后活跃倒序，最上面是正在用的，下面那些开在后台不动的可以直接踢掉。
 * 踢的不是进程也不是容器，是那个浏览器持有的会话；禁用则是在踢掉的基础上把
 * 会话 id 记进黑名单，它不换 cookie 就一直进不来。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final SessionTracker tracker;
    private final ClientBlocklist blocklist;

    public SessionController(SessionTracker tracker, ClientBlocklist blocklist) {
        this.tracker = tracker;
        this.blocklist = blocklist;
    }

    @GetMapping
    public Map<String, Object> list(HttpSession session, HttpServletRequest request) {
        // 先给自己补一笔再列：SessionTouchFilter 是在响应写完之后才 touch 的，
        // 不在这里补的话，管理页刚打开时列表会是空的（ua 还没记上，list() 会把它滤掉），
        // 要等下一轮 10 秒轮询才看得见自己。
        try {
            tracker.touch(request);
        } catch (Exception ignore) {
            // 登记失败不影响读列表
        }
        // 带上 HttpSession 是为了保证会话一定存在 —— 否则第一次调用会把 self 报成 null，
        // 界面上就分不清哪一行是自己了。
        String selfId = session == null ? null : session.getId();
        List<Map<String, Object>> clients = new ArrayList<>();
        for (SessionTracker.Client client : tracker.list()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", client.id);
            row.put("ip", client.ip);
            row.put("ua", client.ua);
            row.put("lastPath", client.lastPath);
            row.put("createdAt", client.createdAt);
            row.put("lastSeen", client.lastSeen);
            row.put("idleMs", client.idleMs());
            row.put("self", client.id.equals(selfId));
            // IP 在 Docker 下全是网关地址，真正的对人依据是这几项自报身份
            row.put("deviceId", client.deviceId);
            row.put("screen", client.screen);
            row.put("dpr", client.dpr);
            row.put("lang", client.lang);
            row.put("tz", client.tz);
            row.put("touch", client.touch);
            row.put("cores", client.cores);
            row.put("mem", client.mem);
            clients.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("self", selfId);
        out.put("clients", clients);
        out.put("blocked", blocklist.list());
        return out;
    }

    /**
     * 批量踢掉：一次传一串会话 id。
     * 单个的 DELETE /{id} 还留着（前端单行按钮在用），但勾选一排之后逐个发请求
     * 要来回 130 次，所以列表页的批量操作走这里，一趟把剩下的都断掉。
     */
    @PostMapping("/kill")
    public Map<String, Object> killBatch(@RequestBody(required = false) Map<String, Object> body,
                                         HttpSession session) {
        String selfId = session == null ? null : session.getId();
        int killed = 0;
        List<String> skipped = new ArrayList<>();
        for (String id : idsOf(body)) {
            if (id.equals(selfId)) {
                // 踢自己 = 把管理页一起踢下线，批量里最危险的就是这个，直接跳过。
                skipped.add(id);
                continue;
            }
            if (tracker.kill(id)) {
                killed++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("killed", killed);
        out.put("skipped", skipped);
        return out;
    }

    /** 踢掉：会话立刻失效，那个浏览器下一次请求会重新领一个。 */
    @DeleteMapping("/{id}")
    public Map<String, Object> kill(@PathVariable("id") String id, HttpSession session) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (session != null && id.equals(session.getId())) {
            // 踢自己等于把管理页一起踢下线，界面上那颗按钮本来也该是灰的，这里兜个底。
            out.put("ok", false);
            out.put("error", "不能踢掉自己");
            return out;
        }
        out.put("ok", tracker.kill(id));
        return out;
    }

    /**
     * 禁用：踢掉 + 拉黑，之后带着这颗 cookie 的请求一律 403。
     * 接受单个 id（老用法）或 ids 数组（批量用法），label 对整批共用一条备注。
     */
    @PostMapping("/block")
    public Map<String, Object> block(@RequestBody(required = false) Map<String, Object> body,
                                     HttpSession session) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> ids = idsOf(body);
        if (ids.isEmpty()) {
            out.put("ok", false);
            out.put("error", "缺少 id");
            return out;
        }
        String label = body == null ? "" : String.valueOf(body.getOrDefault("label", ""));
        String selfId = session == null ? null : session.getId();
        int blocked = 0;
        List<String> skipped = new ArrayList<>();
        for (String id : ids) {
            if (id.equals(selfId)) {
                // 禁自己 = 管理页把自己关在门外，界面上那颗按钮是灰的，这里再兜一次。
                skipped.add(id);
                continue;
            }
            blocklist.block(id, label);
            tracker.kill(id);
            blocked++;
        }
        out.put("ok", true);
        out.put("blocked", blocked);
        out.put("skipped", skipped);
        return out;
    }

    @DeleteMapping("/block/{id}")
    public Map<String, Object> unblock(@PathVariable("id") String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        blocklist.unblock(id);
        out.put("ok", true);
        return out;
    }

    /** 批量解除禁用：黑名单和在线列表一样会长，一个个点同样很慢。 */
    @PostMapping("/unblock")
    public Map<String, Object> unblockBatch(@RequestBody(required = false) Map<String, Object> body) {
        List<String> ids = idsOf(body);
        for (String id : ids) {
            blocklist.unblock(id);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("count", ids.size());
        return out;
    }

    /** 兼容 {id:"..."} 和 {ids:[...]} 两种写法，去掉空串和 null。 */
    private static List<String> idsOf(Map<String, Object> body) {
        List<String> out = new ArrayList<>();
        if (body == null) {
            return out;
        }
        Object raw = body.get("ids");
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    out.add(String.valueOf(o));
                }
            }
            return out;
        }
        Object one = body.get("id");
        if (one != null && !String.valueOf(one).isBlank()) {
            out.add(String.valueOf(one));
        }
        return out;
    }
}
