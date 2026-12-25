export function normalizeList(payload) {
  if (!payload) return []
  if (Array.isArray(payload.list)) return payload.list
  if (payload.data && Array.isArray(payload.data.list)) return payload.data.list
  if (Array.isArray(payload.videoList)) return payload.videoList
  if (Array.isArray(payload.data)) return payload.data
  if (Array.isArray(payload.videos)) return payload.videos
  return []
}

export function normalizeClasses(payload) {
  if (!payload) return []
  if (Array.isArray(payload.class)) return payload.class
  if (Array.isArray(payload.classes)) return payload.classes
  if (payload.classes && Array.isArray(payload.classes.sortList)) return payload.classes.sortList
  return []
}

export function extractPageMeta(payload, fallbackPage = 1, fallbackSize = 24) {
  const list = normalizeList(payload)
  const limitCandidates = [payload?.limit, payload?.pageSize, payload?.pagesize, payload?.size, list.length, fallbackSize]
  const limit = limitCandidates
    .map((v) => Number(v))
    .find((v) => Number.isFinite(v) && v > 0 && v < 500)

  const pageCandidates = [payload?.page, payload?.pg, fallbackPage]
  const page = pageCandidates
    .map((v) => Number(v))
    .find((v) => Number.isFinite(v) && v > 0)

  const totalCandidates = [payload?.total, payload?.totalCount]
  const total = totalCandidates
    .map((v) => Number(v))
    .find((v) => Number.isFinite(v) && v > 0)

  let pageCount = [payload?.pagecount, payload?.pageCount]
    .map((v) => Number(v))
    .find((v) => Number.isFinite(v) && v > 0 && v <= 999)

  if (!pageCount && total && limit) {
    pageCount = Math.ceil(total / limit)
  }

  return {
    page: page || fallbackPage,
    pageSize: limit || fallbackSize,
    total: total || list.length,
    pageCount: Math.max(1, pageCount || (list.length ? 1 : fallbackPage || 1)),
  }
}

export function normalizeVideoCard(raw, source) {
  return {
    id: String(raw?.vod_id || raw?.id || ''),
    name: String(raw?.vod_name || raw?.name || '').trim() || '未命名',
    pic: raw?.vod_pic || raw?.pic || '',
    remarks: String(raw?.vod_remarks || raw?.remarks || raw?.vod_score || '').trim(),
    sourceUid: raw?.source_uid || raw?.source_key || raw?.sourceKey || source?.uid || '',
    sourceName: String(raw?.source_name || raw?.sourceName || source?.name || '').trim(),
  }
}

export function classIdOf(item) {
  return String(item?.type_id || item?.typeId || item?.id || '')
}

export function classNameOf(item) {
  return String(item?.type_name || item?.typeName || item?.name || '').trim() || '未命名'
}

export function sanitizePlayableUrl(value) {
  if (!value) return ''
  const raw = String(value).trim()
  if (!raw) return raw

  if (/^(https?:\/\/|rtmp:\/\/|rtsp:\/\/|ftp:\/\/|magnet:|thunder:|ed2k:\/\/|\/\/)/i.test(raw) && raw.includes('/')) {
    return raw
  }

  const separators = ['@', ',', '，', '#', '|', ';', '~']
  for (const sep of separators) {
    if (!raw.includes(sep)) continue
    const parts = raw.split(sep)
    for (const part of parts) {
      const trimmed = part.trim()
      if (trimmed && /^(https?:\/\/|rtmp:\/\/|rtsp:\/\/|\/\/)/i.test(trimmed) && trimmed.includes('/')) {
        return trimmed
      }
    }
  }

  return raw
}

function hasPlayableScheme(value) {
  return /^(https?:\/\/|rtmp:\/\/|rtsp:\/\/|ftp:\/\/|magnet:|thunder:|ed2k:\/\/|\/\/)/i.test(value || '')
}

function joinPlayableUrl(baseUrl, targetUrl) {
  const base = sanitizePlayableUrl(baseUrl)
  const target = sanitizePlayableUrl(targetUrl)
  if (!base) return target
  if (!target) return base
  if (hasPlayableScheme(target)) return target.startsWith('//') ? `https:${target}` : target
  if (target.startsWith('/')) {
    try { return new URL(target, base).toString() } catch { return `${base}${target}` }
  }
  return `${base}${target}`
}

function splitPlaylistRow(row) {
  const index = row.indexOf('$')
  if (index < 0) return { name: row.trim() || '立即播放', id: sanitizePlayableUrl(row) }
  return { name: row.slice(0, index).trim() || '立即播放', id: sanitizePlayableUrl(row.slice(index + 1)) }
}

export function parsePlayGroups(vod) {
  const flags = String(vod?.vod_play_from || '')
    .split('$$$')
    .map((s) => s.trim())
    .filter(Boolean)

  const lines = String(vod?.vod_play_url || '')
    .split('$$$')
    .map((s) => s.trim())

  return flags.map((flagName, flagIndex) => ({
    flag: flagName,
    name: flagName,
    index: flagIndex,
    episodes: String(lines[flagIndex] || '')
      .split('#')
      .map((s) => s.trim())
      .filter(Boolean)
      .map(splitPlaylistRow),
  }))
}

export function normalizeDetail(payload, source) {
  const vod = normalizeList(payload)[0]
  if (!vod) return null

  return {
    id: String(vod?.vod_id || vod?.id || ''),
    name: String(vod?.vod_name || vod?.name || '').trim() || '未命名',
    pic: vod?.vod_pic || vod?.pic || '',
    desc: String(vod?.vod_content || vod?.vod_blurb || vod?.remarks || '').replace(/<[^>]+>/g, '').trim(),
    remarks: String(vod?.vod_remarks || '').trim(),
    type: String(vod?.type_name || vod?.vod_class || '').trim(),
    year: String(vod?.vod_year || '').trim(),
    area: String(vod?.vod_area || '').trim(),
    director: String(vod?.vod_director || '').trim(),
    actor: String(vod?.vod_actor || '').trim(),
    lang: String(vod?.vod_lang || '').trim(),
    sourceUid: source?.uid || '',
    sourceName: String(source?.name || '').trim(),
    sourceKey: source?.key || '',
    playGroups: parsePlayGroups(vod),
  }
}

// 源站 CDN 的分片几乎都不带 Access-Control-Allow-Origin（实测清单带、分片不带），
// hls.js 直接跨源取分片会被浏览器拦掉：清单能解析、时长也对，但画面永远停在
// 「加载中」，hls.js 还在原地反复重试同一个分片。改走 OnlineFreeVideoPlayHub 的 /proxy 之后，
// 后端会拉清单并把里面每个分片地址也改写成 /proxy?url=…，分片就变成同源请求了。
// 很多源的搜索接口并不做关键词过滤，返回的是热门推荐或全站列表。
// 实测搜「21世纪大君夫人」时 9 个源回了 145 条，只有 4 条标题真的对得上。
// 这里按标题兜一层，否则 97% 的结果都是噪音。
export function filterRelevant(videos, keyword) {
  const needle = normalizeForMatch(keyword)
  if (!needle) return videos || []
  return (videos || []).filter((v) => {
    const hay = normalizeForMatch(v?.name || v?.vod_name || '')
    return hay !== '' && hay.includes(needle)
  })
}

function normalizeForMatch(value) {
  return String(value || '').toLowerCase().replace(/[\s\p{P}·—–　]+/gu, '')
}

// 播放地址走不走 /proxy，按域名声明，配置里写 proxyRules：
//   "proxyRules": { "moedot.net": "proxy", "example.com": "direct" }
//   proxy  = 必须走代理（源站拒浏览器直连）
//   direct = 必须直链，别代理
//   auto   = 不指定，按默认规则（清单走代理，其余直连）
// 按配置声明而不是每次启动探一遍：探测要真拉一次才知道，而结论本来就是稳定的。
//
// 下面是配置没加载时的兜底，取值与 default-config.json 里的 proxyRules 一致。
// 实测依据：
//  · bdstatic.com —— 带 Referer: localhost 回 403 HTML，Chrome 报
//    MEDIA_ELEMENT_ERROR: Format error；不带 Referer 才 200 video/mp4。
//  · moedot.net（稀饭动漫的 mp4）更狠：带 Referer → 400，带 Origin（<video
//    crossOrigin="anonymous"> 会带）→ 403，两种头都不带才 200，而且从不回
//    Access-Control-Allow-Origin，所以直连彻底没戏，只能走 /proxy。
const BUILTIN_PROXY_RULES = {
  'bdstatic.com': 'proxy',
  'moedot.net': 'proxy',
}

let proxyRules = { ...BUILTIN_PROXY_RULES }

export function setProxyRules(rules) {
  proxyRules = { ...BUILTIN_PROXY_RULES, ...(rules || {}) }
}

export function getProxyRules() {
  return { ...proxyRules }
}

function proxyModeOf(url) {
  let host
  try {
    host = new URL(url).hostname.toLowerCase()
  } catch {
    return 'auto'
  }
  for (const [key, mode] of Object.entries(proxyRules)) {
    const k = String(key || '').trim().toLowerCase().replace(/^\./, '')
    if (!k) continue
    if (host === k || host.endsWith('.' + k)) {
      const m = String(mode || 'auto').trim().toLowerCase()
      return m === 'proxy' || m === 'direct' ? m : 'auto'
    }
  }
  return 'auto'
}

export function toProxiedUrl(url) {
  const u = String(url || '')
  if (!/^https?:\/\//i.test(u)) return u
  // spider 返回的代理地址是它「以为」的本机地址：实测咕噜给出的是
  // http://127.0.0.1:-1/proxy?do=…（端口靠扫 9978~10000 探测，OnlineFreeVideoPlayHub 跑在
  // 18080 上探测不到，端口就成了 0/-1）。它指的就是 OnlineFreeVideoPlayHub 自己的 /proxy，
  // 换成同源相对路径即可，顺带绕开容器内外的端口映射差异。
  const proxyAt = u.indexOf('/proxy?')
  if (proxyAt >= 0) return u.slice(proxyAt)

  const mode = proxyModeOf(u)
  if (mode === 'direct') return u
  // auto 走默认规则：清单必须代理（源站 CDN 的分片不带 Access-Control-Allow-Origin，
  // hls.js 跨源取会全挂），其余保持直连 —— 抽样 39 个源里 24 个返回直连地址，
  // 全量改会动掉六成源的行为。
  // 有些源站把清单写成 m.php?data=…&xxx.m3u8，所以只认「URL 里出现过 .m3u8」。
  if (mode !== 'proxy' && !/\.m3u8/i.test(u)) return u

  try {
    if (typeof window !== 'undefined' && new URL(u).origin === window.location.origin) return u
  } catch {
    return u
  }
  return `/proxy?url=${encodeURIComponent(u)}`
}

// —— 线路可用性探测 ——
// 全部交后端 /source/{key}/probe：能不能播取决于 play() 解出来的地址，前端拿剧集
// id 自己去请求看到的只是 id 本身。spider 源给的是不透明 token（稀饭动漫给的是一
// 张 https://…/play/203869 网页），直接请求只会下回 HTML，嗅探判否，整条能播的线
// 被标死，页面上就成了「这条线路的剧集地址都取不到」。直接源的剧集 id 碰巧是媒体
// 地址，但那也只是碰巧 —— 判据在后端才有，前端不该再抄一份。

// 一次 play 可能给出多档清晰度：TVBox 约定 url 是 [清晰度, 地址, 清晰度, 地址, …]，
// 标签和地址交替。围观·短剧三档都是 H.265，1080P/720P 在 Chrome 里
// PIPELINE_ERROR_DECODE，只有 480P 能解；但**别的源 1280 是能解的**，所以不能拿
// 「这一档解不动」去判所有源 —— 只能逐级往上试：默认先放最低档，能解就往上换。
// 这里按清晰度从低到高排好返回 {label, url}，供播放器升/降档和手动选档用。
const URL_LIKE = /^(https?:\/\/|rtmp:\/\/|rtsp:\/\/|ftp:\/\/|magnet:|thunder:|ed2k:\/\/|\/\/)/i

function looksPlayable(value) {
  return URL_LIKE.test(value) && value.includes('/')
}

// 「1080P」「1080」「高清」→ 1080；认不出的按 0 算，排序时靠前（sort 稳定，同为 0 保持原序）
function qualityOf(label) {
  const matched = String(label || '').match(/(\d{3,4})/)
  return matched ? parseInt(matched[1], 10) : 0
}

export function playUrlVariants(playPayload, fallbackId) {
  const raw = playPayload?.url
  const playUrl = sanitizePlayableUrl(playPayload?.playUrl || '')
  const isParse = Number(playPayload?.parse || 0) === 1 && !!playUrl

  let pool = []
  if (Array.isArray(raw)) {
    const items = raw.map((item) => String(item == null ? '' : item).trim())
    const urlIdx = []
    items.forEach((item, i) => { if (looksPlayable(sanitizePlayableUrl(item))) urlIdx.push(i) })
    if (urlIdx.length) {
      // 成对结构：标签紧跟在地址前面
      pool = urlIdx.map((i) => ({
        label: i > 0 && !looksPlayable(sanitizePlayableUrl(items[i - 1])) ? items[i - 1] : '',
        value: items[i],
      }))
    } else {
      // 不是标签+地址的成对结构，退回原样按顺序取，别把整组丢掉
      pool = items.map((value) => ({ label: '', value }))
    }
  } else {
    const one = sanitizePlayableUrl(raw || fallbackId || '')
    if (one) pool = [{ label: '', value: one }]
  }
  if (!pool.length) pool = [{ label: '', value: String(fallbackId || '').trim() }]

  const out = []
  pool.forEach(({ label, value }) => {
    if (!value) return
    const cleaned = sanitizePlayableUrl(value)
    if (!cleaned) return
    const final = isParse ? sanitizePlayableUrl(joinPlayableUrl(playUrl, cleaned)) : cleaned
    if (!final || out.some((v) => v.url === final)) return
    out.push({ label: label || '', url: final })
  })
  if (!out.length) return []

  // 从低到高：默认档取最低的，往上逐级试
  out.sort((a, b) => qualityOf(a.label) - qualityOf(b.label))
  if (isParse) return out
  return out.map((v) => ({
    label: v.label,
    url: v.url.startsWith('//') ? toProxiedUrl(`https:${v.url}`) : toProxiedUrl(v.url),
  }))
}

export function playUrlCandidates(playPayload, fallbackId) {
  return playUrlVariants(playPayload, fallbackId).map((v) => v.url)
}

export function buildPlayableUrl(playPayload, fallbackId) {
  return playUrlCandidates(playPayload, fallbackId)[0] || ''
}

export function formatMeta(detail) {
  return [detail?.type, detail?.year, detail?.area, detail?.remarks].filter(Boolean).join(' · ')
}

export function formatHistoryTime(ts) {
  if (!ts) return ''
  const d = new Date(ts)
  const now = new Date()
  const diff = now - d
  if (diff < 60000) return '刚刚'
  if (diff < 3600000) return `${Math.floor(diff / 60000)}分钟前`
  if (diff < 86400000) return `${Math.floor(diff / 3600000)}小时前`
  if (diff < 172800000) return '昨天'
  return `${d.getMonth() + 1}/${d.getDate()}`
}

// 每集各自的进度。历史条目是一部剧一条，切集时只挪 episodeIndex、不动 epTimes，
// 所以「第 1 集看到 15 分钟」必须从 epTimes[0] 取，不能用条目上的 currentTime ——
// 那个字段在切到第 2 集之后已经被写成第 2 集的进度了。
export function resumePosition(entry, episodeIndex) {
  if (!entry) return 0
  const perEp = entry.epTimes && entry.epTimes[episodeIndex]
  if (Number.isFinite(perEp) && perEp > 0) return perEp
  // 老数据没有 epTimes，退回条目本身（只在条目还停在这一集时才算数）
  if (entry.episodeIndex === episodeIndex && entry.currentTime > 0) return entry.currentTime
  return 0
}

export function findHistoryEntry(history, { sourceUid, vodId, isGroup, title }) {
  if (!Array.isArray(history)) return null
  if (isGroup) return history.find((h) => h.isGroup && h.title === title) || null
  return history.find((h) => !h.isGroup && h.sourceUid === sourceUid && h.vodId === vodId) || null
}

export function mergeVideosByName(videos, aiMapping) {
  const map = new Map()
  for (const v of videos) {
    const rawName = v.name?.trim()
    if (!rawName) continue
    const key = aiMapping?.[rawName] || rawName
    if (!map.has(key)) {
      map.set(key, {
        id: `group-${key}`,
        name: key,
        pic: v.pic || '',
        remarks: v.remarks || '',
        year: v.year || '',
        type: v.type || '',
        isGroup: true,
        sources: [{ uid: v.sourceUid, name: v.sourceName, vodId: v.id }],
      })
    } else {
      const existing = map.get(key)
      existing.sources.push({ uid: v.sourceUid, name: v.sourceName, vodId: v.id })
      if (!existing.pic && v.pic) existing.pic = v.pic
      if (!existing.remarks && v.remarks) existing.remarks = v.remarks
    }
  }
  return Array.from(map.values())
}
