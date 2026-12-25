package com.tvbox.web.service;

/**
 * 上游源站返回了非 2xx，或者根本连不上。这是网关侧的失败，不是调用方参数有问题 ——
 * 之前这种异常走 IllegalStateException 被映射成 400，浏览器只看到「status code 400」，
 * 既不知道是哪个源，也不知道为什么。
 */
public class UpstreamException extends RuntimeException {

    private final int upstreamStatus;

    public UpstreamException(String message, int upstreamStatus) {
        super(message);
        this.upstreamStatus = upstreamStatus;
    }

    public int getUpstreamStatus() {
        return upstreamStatus;
    }
}
