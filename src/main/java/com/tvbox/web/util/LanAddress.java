package com.tvbox.web.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * 本机的局域网 IPv4 —— 「分享链接」要把 {@code localhost} 换成它，手机才打得开。
 *
 * <p>自己是算不出来的：跑在 docker 里时只有 {@code eth0}(172.20.0.2)，看不到宿主机
 * 网卡；浏览器那侧 Chrome 又把 WebRTC 的 host 候选用 mDNS 掩成 {@code <uuid>.local}。
 * 所以 docker-compose 把宿主机地址注进 {@code HOST_LAN_IP}，这里优先读它；
 * 不在容器里跑（本地 mvn spring-boot:run）时才退回扫自己的网卡。
 */
public final class LanAddress {

    private LanAddress() {
    }

    public static String resolve() {
        String env = System.getenv("HOST_LAN_IP");
        if (env != null && !env.trim().isEmpty()) {
            return env.trim();
        }
        return fromInterfaces();
    }

    private static String fromInterfaces() {
        List<String> found = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address)) {
                        continue;
                    }
                    if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()) {
                        continue;
                    }
                    found.add(a.getHostAddress());
                }
            }
        } catch (Exception ignore) {
            // 拿不到就算了，前端会退回 localStorage / 提示
        }
        String best = "";
        int bestScore = -1;
        for (String ip : found) {
            int score = score(ip);
            if (score > bestScore) {
                best = ip;
                bestScore = score;
            }
        }
        return best;
    }

    /** 家用路由段优先，docker / WSL 那些 172.16-31 排最后。 */
    private static int score(String ip) {
        String[] parts = ip.split("\\.");
        if (parts.length != 4) {
            return -1;
        }
        int a;
        int b;
        try {
            a = Integer.parseInt(parts[0]);
            b = Integer.parseInt(parts[1]);
        } catch (NumberFormatException ex) {
            return -1;
        }
        if (a == 192 && b == 168) {
            return 4;
        }
        if (a == 10) {
            return 3;
        }
        if (a == 172 && b >= 16 && b <= 31) {
            return 1;
        }
        return 2;
    }
}
