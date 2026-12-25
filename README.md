<p align="center">
  <img src="https://img.shields.io/badge/Java-17+-orange?logo=openjdk" alt="Java 17+">
  <img src="https://img.shields.io/badge/Spring_Boot-3.3-green?logo=springboot" alt="Spring Boot">
  <img src="https://img.shields.io/badge/React-18.x-61DAFB?logo=react" alt="React 18">
  <img src="https://img.shields.io/badge/Ant_Design-5.x-1677FF?logo=antdesign" alt="Ant Design">
  <img src="https://img.shields.io/badge/Plyr-hls.js-95DE64" alt="Plyr + hls.js">
  <img src="https://img.shields.io/badge/Docker-Ready-2496ED?logo=docker" alt="Docker">
</p>

<h1 align="center">
  <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f3ac.svg" width="40" />
  OnlineFreeVideoPlayHub
</h1>

<p align="center">
  <strong>多源聚合 · 直播 EPG · 影视播放平台</strong>
</p>

![首页](docs/screenshot-home.png)

<p align="center">
  <a href="#-端口一览">端口</a> •
  <a href="#-快速部署">快速部署</a> •
  <a href="#-从源码构建">源码构建</a> •
  <a href="#-配置说明">配置</a> •
  <a href="#-管理端">管理端</a> •
  <a href="#-使用指南">使用指南</a>
</p>

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/2728.svg" width="24" /> 核心功能

| | |
|---|---|
| **多源聚合** | 后端并发搜索所有数据源，前端实时进度；AI 可把同名影片的多个源合并成一条 |
| **直播 + EPG** | M3U 直播源自动合并同名频道、多源互为备份，节目单按时间轴展示 |
| **播放器** | hls.js + Plyr；**分片预取**把整集提前铺进浏览器缓存，拖进度条不用等；顶栏常显网速与并发连接数 |
| **管理端** | 独立端口，看在线客户端、批量踢掉 / 禁用 / 解除 |
| **分享 & 记录** | 一键生成局域网分享链接；观看进度按剧按集保存，下次接着看 |

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f4e6.svg" width="24" /> 端口一览

| 端口 | 用途 |
|---|---|
| **18090** | Web 应用主入口（`http://localhost:18090`） |
| **18098** | **管理端口**：在线客户端 / 踢人 / 禁用只在这里放行，应用端口访问会被挡 |
| **18100** | 配置站 + `spider.jar`（原 cfgserver，容器内由 nginx 托管） |

容器内部：应用监听 `18080`，镜像里同时跑一个 nginx 出 `18100`，**一个容器顶原来三个**。

> 管理端口要改必须**三处同步**：`application.yml` 的 `playhub.admin-port`、
> `frontend/src/App.jsx` 的 `ADMIN_PORT`、`docker-compose.yml` 的端口映射。

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f4e6.svg" width="24" /> 快速部署

前置：Docker + Docker Compose。

### 1. 建数据卷（external，必须先建）

```bash
docker volume create playhub-data
```

> 不先建的话 compose 会另起一个 `<项目名>_playhub-data` 空卷，spider 的 jar 缓存和
> dex 转换结果全丢，每次启动都要重新下一遍。

### 2. 写 `.env`

```dotenv
# 分享链接要填的宿主机局域网地址（容器里只有 172.20.0.2，算不出来）
HOST_LAN_IP=192.168.31.198

# 镜像标签，用来回滚
TAG=latest

# 站点配置 + spider.jar 目录（可选）：默认就是仓库里的 ./cand，
# 只有想把配置放到别处时才需要写这一行，会只读挂进 /srv/cfg
# CFG_DIR=/path/to/your/cfg
```

### 3. 启动

```bash
docker compose up -d
```

| | |
|---|---|
| 应用 | http://localhost:18090 |
| 管理端 | http://localhost:18098 |
| 配置站 | http://localhost:18100 |

### 4. 换版本 / 回滚

```bash
TAG=dx286 DOCKER_BUILDKIT=0 docker compose build   # 打镜像
TAG=dx286 docker compose up -d                     # 切过去
docker compose logs -f                             # 看日志
docker compose down                                # 停掉
```

> `DOCKER_BUILDKIT=0` 要带上：镜像里要按顺序打进 jar、脚本、dex 工具、nginx 配置，
> classic builder 才严格按 Dockerfile 的步骤走。

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f6e0.svg" width="24" /> 从源码构建

```bash
# 1) 前端 —— 产物直接落到 src/main/resources/static/
cd frontend
npm install
npm run build

# 2) 后端 —— 打出的 jar 会被 Dockerfile COPY 进镜像
mvn -o package -DskipTests

# 3) 镜像 + 起容器
TAG=dx286 DOCKER_BUILDKIT=0 docker compose build
TAG=dx286 docker compose up -d
```

> `src/main/resources/static/` 下的 `index.html` 带 `Cache-Control: no-cache`，
> 带内容哈希的 `assets/*` 缓存一年 —— 改完前端重新部署，浏览器刷新就能拿到新版，
> 不会出现「服务端更新了、手机还在跑旧 JS」。

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/2699.svg" width="24" /> 配置说明

### 环境变量（compose 里传给容器）

| 变量 | 默认 | 说明 |
|---|---|---|
| `HOST_LAN_IP` | 空 | 分享链接里的宿主机地址 |
| `CFG_DIR` | `./cand`（仓库里的 `cand/`） | 站点配置目录，只读挂到 `/srv/cfg` |
| `TAG` | `latest` | 镜像标签 |
| `BRIDGE_PORT` | `false` | 关掉 spider 桥接：容器里下不到 bridge 端口，开着会因 SSL 下载失败直接崩 |

### 容器内可覆盖项（`docker/application.yml`）

| 变量 | 默认 | 说明 |
|---|---|---|
| `APP_PORT` | `18080` | 应用监听端口 |
| `APP_CACHE_DIR` | `/opt/playhub/data/cache` | 配置 / spider 缓存 |
| `APP_LOG_FILE` | `/opt/playhub/logs/…` | 日志文件 |
| `JAVA_OPTS` | `-Xmx2g …` | JVM 参数 |
| `NODE_COMMAND` / `PYTHON_COMMAND` | `node` / `python3` | 跑脚本用的解释器 |
| `DEX2JAR_COMMAND` | `__AUTO__` | 自动探测 dex→jar 工具 |
| `APP_SPIDER_OPERATION_MAX_CONCURRENCY` | `2` | spider 并发 |
| `APP_DOWNLOAD_MAX_CONCURRENT` | `2` | 下载并发（一条 = 一个 ffmpeg 进程） |

### 本地裸跑（不走 Docker）

用的是 `src/main/resources/application.yml`，里面 `python-command`、`dex2jar-command`
是**写死的 Windows 路径**，换机器要自己改。日常开发直接用 Docker 更省事。

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f6e1.svg" width="24" /> 管理端

**只有 `http://localhost:18098` 打得开**，应用端口 18090 访问 `/api/sessions*` 会直接 403。

![管理端](docs/screenshot-admin.png)

- **在线客户端**：应用 · 系统 + 标识 + 屏幕尺寸 + 最后访问路径 + 闲置时长，每 10 秒自动刷新
- **批量操作**：全选 → 批量踢掉 / 批量禁用 / 批量解除
- **踢掉** = 断开会话，刷新页面就回来；**禁用** = 踢掉并拉黑，不换 cookie 就一直进不来

> 为什么按**标识**认人、不按 IP：Docker 端口转发下所有请求的源 IP 都是网关
> `172.20.0.1`，按 IP 点会全点成同一个。标识由客户端自己上报
> （`X-Playhub-Client` 头 + `phdid` cookie），跟端口无关。

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f3ac.svg" width="24" /> 播放器

- **顶栏常显网速**：MB/s，低于 2 MB/s 变红（这个值是会卡的红线）
- **并发连接数可调**：点「并发 N 条」改 1–6，可开自动调节 —— 每 3 秒实测一次速度，
  不够 2 MB/s 就加线程，够了就退回来
- **分片预取**：把整条时间轴的分片提前拉进浏览器 HTTP 缓存，拖进度条不用从头等，
  一直铺到整集铺完
- **悬停进度条**出现绿色波形，标出缓冲到哪、此刻多快
- 长按 3x 倍速、空格暂停、集数名超长自动截断

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f4d6.svg" width="24" /> 使用指南

### 1. 加载配置

设置面板里填 TVBox 配置 JSON 地址（支持历史记录自动保存）。

### 2. 搜索

搜索框输入关键词，并行搜所有数据源，进度条实时反馈。

### 3. 播放

详情页选线路和集数 → 播放 → 观看进度自动保存，下次直接跳回原位。

### 4. 直播

设置面板填 M3U 直播源地址，自动合并同名频道并加载 EPG 节目单。

### 5. 分享

「分享链接」把当前地址转成局域网可访问的 URL —— 地址取自 `.env` 里的 `HOST_LAN_IP`，
换网了改它再 `docker compose up -d` 一次。

---

## <img src="https://raw.githubusercontent.com/twitter/twemoji/master/assets/svg/1f31f.svg" width="24" /> 致谢

- [takagen99/TVBoxOSC](https://github.com/takagen99/TVBoxOSC) — 灵感与核心逻辑来源
- [HurryBy/Playhub](https://github.com/HurryBy/Playhub) — 上游仓库

<p align="center">
  <br />
  <sub>如果 OnlineFreeVideoPlayHub 对你有用，欢迎给个 ⭐</sub>
</p>
