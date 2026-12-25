# syntax=docker/dockerfile:1

FROM node:22-bookworm-slim

LABEL org.opencontainers.image.title="OnlineFreeVideoPlayHub"
LABEL org.opencontainers.image.description="TVBox Web frontend/backend runtime image"

# CFG_PORT：并进来的配置服务器（原 cfgserver 容器）监听端口。
# JAVA_OPTS 直接给够 2g —— 运行时再用 -e 传带 / 开头的值会被 Git Bash 的
# MSYS 路径转换改写成 C:/Program Files/Git/opt/...，缓存目录就跑偏了。
ENV APP_PORT=18080 \
    CFG_PORT=18100 \
    APP_CACHE_DIR=/opt/playhub/data/cache \
    APP_LOG_FILE=/opt/playhub/logs/playhub.log \
    DEX2JAR_COMMAND=__AUTO__ \
    NODE_COMMAND=node \
    PYTHON_COMMAND=python3 \
    JAVA_OPTS="-Xms256m -Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/opt/playhub/logs/ -Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8" \
    APP_SPIDER_OPERATION_MAX_CONCURRENCY=2 \
    APP_SCRIPT_MAX_CONCURRENCY=2

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        bash \
        ca-certificates \
        curl \
        ffmpeg \
        nginx \
        openjdk-17-jre-headless \
        procps \
        python3 \
        python3-pip \
        python3-venv \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /opt/playhub

COPY target/playhub-*.jar app/playhub.jar
COPY scripts/ scripts/
COPY tools/dex-tools-v2.4/ tools/dex-tools-v2.4/
COPY docker/application.yml config/application.yml
COPY docker/nginx.conf config/nginx.conf

# /srv/cfg 是配置目录的挂载点（原 cfgserver 的 /usr/share/nginx/html）
RUN mkdir -p data/cache logs run /srv/cfg .cache/android-cache .cache/android-external .cache/android-files \
    && chmod +x tools/dex-tools-v2.4/*.sh \
    && find scripts -type d -name __pycache__ -prune -exec rm -rf {} + \
    && find scripts -type f -name "*.pyc" -delete \
    && groupadd -r playhub \
    && useradd -r -g playhub -d /opt/playhub playhub \
    && chown -R playhub:playhub /opt/playhub

USER playhub

EXPOSE 18080 18100

HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:${APP_PORT}/api/health" >/dev/null && curl -s -o /dev/null "http://127.0.0.1:${CFG_PORT}/" || exit 1

# -c 必须给绝对路径：nginx 会把相对路径按自己的 --prefix（Debian 是 /usr/share/nginx）
# 解析，写成 config/nginx.conf 会去找 /usr/share/nginx/config/nginx.conf。
# 起完配置服务器（nginx 默认 daemon 化，起完就返回），再把 java 顶成 PID 1。
# nginx 起不来就整个容器不起来 —— 配置拉不到，应用也是废的，宁可 fail fast。
ENTRYPOINT ["sh", "-c", "nginx -c /opt/playhub/config/nginx.conf && exec java ${JAVA_OPTS} -jar app/playhub.jar --spring.config.additional-location=file:config/application.yml \"$@\"", "--"]
