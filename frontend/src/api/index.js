import client, { getJson, postJson } from './client'

export function loadConfig(url) {
  return postJson('/api/config/load', { url })
}

export function getConfig() {
  return getJson('/api/config')
}

export function sourceHealth() {
  return getJson('/api/config/health')
}

export function getHealth() {
  return getJson('/api/health')
}

export function sourceHome(key) {
  return getJson(`/api/source/${encodeURIComponent(key)}/home`, {
    params: { filter: true },
  })
}

export function sourceCategory(key, tid, pg = 1, extend = {}) {
  return postJson(`/api/source/${encodeURIComponent(key)}/category`, {
    tid,
    pg: String(pg),
    filter: true,
    extend,
  })
}

export function sourceSearch(key, wd, quick = false, config = {}) {
  return getJson(`/api/source/${encodeURIComponent(key)}/search`, {
    params: { wd, quick },
    // 聚合搜索会同时打几十个源，其中死源报错是常态，逐个弹 toast 只会刷屏。
    // 失败已经被 searchWithTimeout 吞掉返回空列表，这里静默即可。
    silent: true,
    ...config,
  })
}

export function sourceDetail(key, id, config = {}) {
  return getJson(`/api/source/${encodeURIComponent(key)}/detail`, {
    params: { id },
    ...config,
  })
}

// refresh=true 让后端跳过播放地址缓存、强制回源重新解一次。
// 签名地址几分钟就过期，播放失败点「重试」必须走这条，否则拿到的还是同一条死链。
export function sourcePlay(key, flag, id, { refresh = false } = {}) {
  return getJson(`/api/source/${encodeURIComponent(key)}/play`, {
    params: { flag, id, refresh: refresh ? 'true' : 'false' },
  })
}

// spider 源的剧集 id 是不透明 token，前端没法直接探，让后端解成真地址再取一次清单
export function probePlayLine(key, flag, id) {
  return getJson(`/api/source/${encodeURIComponent(key)}/probe`, {
    params: { flag, id },
  })
}

// 搜索结果只给得出片名，能不能播得走一遍播放链才知道
export function probeVod(key, id) {
  return getJson(`/api/source/${encodeURIComponent(key)}/probe-vod`, {
    params: { id },
  })
}

// 逐集可用性：只在首尾探测结果对不上（有的集能放、有的不能放）时才问，
// 后端按播放地址缓存 60 秒，前端 120 秒后再问就是重新探的
export function epStatus(key, flag, id) {
  return getJson(`/api/source/${encodeURIComponent(key)}/ep-status`, {
    params: { flag, id },
  })
}

// 一条线路牵涉到的资源主机名 —— 给用户拿去 Clash 加直连规则。
// 有些 CDN 架在境外却只认国内 IP，清单取得到、分片被按地区 404，播放黑屏；
// 每一集都扫（只解首尾两集会漏掉中间的集：首尾同 CDN、仙逆 94 集却在 v.fengbao8.com）。
// refresh 绕开 5 分钟缓存重扫 —— 源站会把分片换到别的域名上，清单是快照。
export function resourceDomains(key, flag, id, scanAll = true, refresh = false) {
  return getJson(`/api/source/${encodeURIComponent(key)}/resource-domains`, {
    params: { flag, id, scanAll: scanAll ? 'true' : 'false', refresh: refresh ? 'true' : 'false' },
    silent: true,
  })
}

// 本机局域网 IPv4 —— 分享链接要把 localhost 换成它（见 utils/share.js）
export function lan() {
  return getJson('/api/lan', { silent: true })
}

export function searchAll(wd, quick = false) {
  return getJson('/api/search/all', {
    params: { wd, quick },
  })
}

export function liveBootstrap(playlistUrl, epgUrl) {
  return postJson('/api/live/bootstrap', { playlistUrl, epgUrl })
}

// 卡住时问后端一句源还活着吗：活着就别乱切，真 502 了才换源
export function liveHealth(url) {
  return getJson('/api/live/health', { params: { url } })
}

export function batchDetail(items) {
  return postJson('/api/batch/detail', { items })
}

export function getProgress(id) {
  return getJson(`/api/progress/${id}`)
}

// —— 网速检测 ——
// 两段分开量：浏览器→播放服务器（本地回 0 字节），播放服务器→源站（服务端自己掐表）。
// 合在一起只能得出「慢」，分开才说得清慢在哪一环。
export function speedtestLocal(bytes = 8 * 1024 * 1024) {
  return client.get('/api/speedtest/local', {
    params: { bytes },
    responseType: 'arraybuffer',
    timeout: 60000,
  })
}

export function speedtestUpstream(url, bytes = 4 * 1024 * 1024) {
  return getJson('/api/speedtest/upstream', { params: { url, bytes }, timeout: 60000, silent: true })
}

// —— 在线客户端（管理接口，只在管理端口 18098 上放行，普通入口会被 403）——
export function listSessions() {
  return getJson('/api/sessions', { silent: true })
}

export function killSession(id) {
  return client.delete(`/api/sessions/${encodeURIComponent(id)}`).then((res) => res.data)
}

// 批量：勾一排一次踢掉，后端一趟处理完，比分批发 DELETE 快得多
export function killSessions(ids) {
  return postJson('/api/sessions/kill', { ids }, { silent: true })
}

// 禁用 = 踢掉 + 拉黑会话 id，之后它带着同一颗 cookie 来一律 403
// id 可以是单个字符串，也可以是数组（批量）
export function blockSession(id, label) {
  return postJson('/api/sessions/block', { id, label }, { silent: true })
}

export function blockSessions(ids, label) {
  return postJson('/api/sessions/block', { ids, label }, { silent: true })
}

export function unblockSession(id) {
  return client.delete(`/api/sessions/block/${encodeURIComponent(id)}`).then((res) => res.data)
}

export function unblockSessions(ids) {
  return postJson('/api/sessions/unblock', { ids }, { silent: true })
}
