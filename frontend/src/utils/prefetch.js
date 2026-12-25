/**
 * 分片预取：把整条时间轴上的分片提前拉进浏览器的 HTTP 缓存。
 *
 * 为什么要自己做：
 *   hls.js 一个档位内是**按顺序一段一段下**的（1.6.16 里没有 maxConcurrent、
 *   也没有越序取段），所以它永远只顾播放头前面那一小截，中间和后面是空的 ——
 *   拖进度条就得从头等。想「前面、中间、后面同时在下」，只能我们自己去拉。
 *
 * 为什么拉进 HTTP 缓存、而不是自己存一份：
 *   存自己手里就得改 hls.js 的 loader 才能喂给它，而且几百 MB 全占 JS 堆。
 *   走 HTTP 缓存是浏览器自己管的磁盘缓存，hls.js 原生那条 XHR 直接命中，
 *   一行 loader 代码都不用写，mp4 / DASH 也一样吃得到。
 *   前提是 /proxy 必须回 Cache-Control —— dx268 加的，实测第 2 次起
 *   transferSize 就是 0（加之前三次都是满值，压根没缓存）。
 *
 * 四条纪律：
 *   1. **管道段永远拉**。紧跟在 buffered 之后的那 30 秒是 hls.js 下一秒就要用的，
 *      而 hls.js 自己一条一条下只有 0.13 MB/s、片子要 0.24 MB/s，单靠它必然被吃穿。
 *      这几段提前放进缓存，hls.js 一要就是秒回。**不能因为缓冲薄就停** ——
 *      缓冲薄恰恰是最需要它的时候（早期版本在这里整个 return，等于卡的时候关加速）。
 *   2. **远段只在有余量时拉**。缓冲领先不到 MIN_AHEAD 秒说明链路跟不上播放，
 *      这时候再去拉中间/后面就是跟播放抢带宽，纯帮倒忙。
 *   3. **一直铺到整集铺完，不设流量预算**。早期有个 320 MB 上限，可一集 38 分钟
 *      按 0.24 MB/s 算要 547 MB —— 半路就停了，正好停在你跳不到的地方。
 *      响应体读完就丢，落的是浏览器磁盘缓存不是 JS 堆，无上限也撑得住。
 *   4. **并发不是定死的，是量出来的**。每 3 秒量一次这段时间真下了多少：
 *      低于 2 MB/s 就加线程，一直加到高于 2 MB/s 为止；高于目标 1.5 倍才往回退。
 *      线程数从 3 起步、按速度加减，**但天花板 MAX_CONC 由浏览器定**：
 *      Chrome 对单域名只给 6 条连接（HTTP/1.1），第 7 条开始只是排队，不并行。
 *      留 1 条给 hls.js，所以预取最多 5 条 —— 再多不是加速，是把上游和播放一起拖死
 *      （dx275 实测：15 条时 18.9 KB/s，5 条时 7.9 MB/s）。
 */

// 每 250 ms 补一轮槽位。以前是 1500 ms —— 实测一轮 5 条请求 0.1~0.3 秒就全回来了，
// 剩下 1.2 秒干等下一轮，速率就被这个节拍卡死在 5 条/1.5 秒 ≈ 1.3 MB/s，
// 和顶栏读数完全对得上（那会儿正好卡在 2 MB/s 目标下面）。
// 并发数管「同时几条」，这个节拍管「补得多快」，两个是独立的旋钮。
const TICK_MS = 250
const MIN_AHEAD = 15        // 缓冲领先少于这么多秒，停止拉远段（只拉管道段）
const PIPELINE_S = 30       // 紧跟 buffered 之后要预拉多少秒
// 超时。实测这条片子的分片 1.93 MB / 6.5 秒，单连接只有 105 KB/s，**下一个分片就要
// 18~26 秒** —— 原来 20 秒超时等于每次都把快下完的分片掐掉重来，白扔的带宽全是从
// 正在播的那段嘴里抢的。宁可多等，也别把 90% 的下载丢掉。
const PREFETCH_TIMEOUT_MS = 45000

// —— 自适应并发：3 秒量一次，不够 2 MB/s 就加线程 ——
const TARGET_BPS = 2 * 1024 * 1024 * 8  // 2 MB/s = 16 Mbps，低于这个会卡
const RATE_WINDOW_MS = 3000           // 检测间隔：3 秒
const START_CONC = 3                  // 起手 3 条，之后全靠量出来调
const MIN_CONC = 1
// 上限 5 = Chrome 对单域名的连接预算（6 条）减去留给 hls.js 的 1 条。
// 这不是拍脑袋的数，是撞出来的：dx275 把上限放到 15 实测，15 条全部 inFlight、
// rateBps 掉到 0、顶栏 18.9 KB/s、缓冲死死卡在 62 秒不长；回到 5 条时
// rateBps 冲到 63 Mbps（7.9 MB/s）。超出 6 条的请求只是在 Chrome 的队列里排队，
// 不但不并行，还会因为上游要重试（补 Referer、换 UA）把并发进一步放大，
// 把 CDN 惹毛了全体变慢。
// 所以线程数仍然是**动态的**（3 条起、按速度加减），只是天花板由浏览器定。
const MAX_CONC = 5
const RAMP_STEP = 2                   // 低于目标时每个检测窗加几条
const ADAPT_MIN_LAUNCH = 2            // 这一窗至少发出去这么多条才谈得上「测速」

/**
 * 用户在播放器顶栏能改的那两个旋钮。
 *   max  —— 并发上限。自动模式下它是「最多加到几条」，手动模式下它就是「跑几条」。
 *   auto —— 每 3 秒按实测速度加减；关掉就固定用 max。
 * 存 localStorage，换集、刷新都还在。上限被 MAX_CONC 卡死，再大也只是排队。
 */
export const prefetchConfig = { auto: true, max: MAX_CONC }

const CFG_LS_KEY = 'playhub:prefetch'
try {
  const raw = typeof localStorage !== 'undefined' ? localStorage.getItem(CFG_LS_KEY) : null
  if (raw) {
    const j = JSON.parse(raw)
    if (j && typeof j.auto === 'boolean') prefetchConfig.auto = j.auto
    if (j && typeof j.max === 'number' && isFinite(j.max)) prefetchConfig.max = j.max
  }
} catch { /* 隐私模式写不了就算了，用默认值 */ }

export function setPrefetchCfg(patch) {
  Object.assign(prefetchConfig, patch)
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(CFG_LS_KEY, JSON.stringify({ auto: prefetchConfig.auto, max: prefetchConfig.max }))
    }
  } catch { /* 同上 */ }
}

/** 当前生效的并发上限：用户设的值，再被浏览器的连接预算夹一次。 */
function concurrencyCap() {
  const want = Number(prefetchConfig.max)
  if (!isFinite(want)) return MAX_CONC
  return Math.min(MAX_CONC, Math.max(MIN_CONC, Math.round(want)))
}

/**
 * 已预取覆盖到的时间区间，给进度条画「整集铺到哪了」。
 * 单独一个模块级引用，免得播放器那边为了拿它去翻 window。
 */
export const prefetchState = { coverage: null, conc: 0 }

/** 当前在播的那一档的分片表；hls.js 的 currentLevel 在自动档下是 -1。 */
function activeFragments(hls) {
  if (!hls || !hls.levels) return null
  const candidates = []
  if (hls.currentLevel >= 0) candidates.push(hls.currentLevel)
  if (hls.loadLevel >= 0) candidates.push(hls.loadLevel)
  for (let i = 0; i < hls.levels.length; i++) candidates.push(i)
  for (const i of candidates) {
    const frags = hls.levels[i]?.details?.fragments
    if (frags && frags.length) return frags
  }
  return null
}

function bufferedCovers(video, start, end) {
  const b = video.buffered
  for (let i = 0; i < b.length; i++) {
    if (b.start(i) <= start + 0.5 && b.end(i) >= end - 0.5) return true
  }
  return false
}

/**
 * @param {{hls: object, video: HTMLVideoElement, onBytes?: (n: number) => void}} opts
 * @returns {() => void} 停止函数
 */
export function startSegmentPrefetch({ hls, video, onBytes }) {
  let stopped = false
  let inFlight = 0
  let bytes = 0
  let conc = START_CONC
  // 跳转期间整个停下。跳转那一刻 hls.js 要 flush + 重新拉目标段，
  // 预取还占着连接抢带宽的话，本来 300ms 能到的会拖到几秒。
  // 注意 seeking 必须在 seeked 里清掉 —— 只设不清的话，页面一进来那句
  // seek=22 的初始跳转就会把预取永久关死（dx270 就是这么废掉的）。
  let seeking = false
  let seekingAt = 0
  let resumeAt = 0
  // seeking 卡死的兜底：页面一进来的 seek=22 会在 duration 还是 NaN 时就触发
  // seeking，而这条 seek 可能永远等不到 seeked（媒体还没加载出来、或加载失败）。
  // 只认 seeked 的话预取会被永久关掉 —— dx270 修过一次，但那次只在 seeked 里
  // 清标志，遇到「seek 根本完不成」还是会挂。所以再加一条：seeking 超过 8 秒
  // 就当它已经过去了，最多损失 8 秒预取，好过整条时间轴都不铺。
  const SEEK_STICKY_MS = 8000
  const onSeeking = () => { seeking = true; seekingAt = performance.now() }
  const onSeeked = () => { seeking = false; resumeAt = performance.now() + 1500 }
  video?.addEventListener('seeking', onSeeking)
  video?.addEventListener('seeked', onSeeked)
  const pending = new Set()
  const done = new Set()
  // 测速窗口：只统计**预取自己**下到的字节，用来驱动并发数增减
  const rateWin = { bytes: 0, at: performance.now(), launched: 0, samples: 0, bps: 0 }
  // 调试用：预取是「看不见的后台活」，不给个读数就没法判断它到底是没跑、
  // 还是跑得慢、还是被什么条件挡住了。挂在 window 上只为排查，不参与任何逻辑。
  const stats = {
    ticks: 0, noFragments: 0, pausedBuffer: 0, pausedSeeking: 0, pausedStarting: 0,
    empty: 0, launched: 0, finished: 0, failed: 0, bytes: 0, covered: 0,
    conc, rateBps: 0, hlsErr: '', hlsErrAt: 0,
  }
  if (typeof window !== 'undefined') window.__phPrefetch = stats

  // 已预取的分片按时间轴合并成区间，给进度条画「铺到哪了」
  const coverage = () => {
    const frags = activeFragments(hls)
    if (!frags) return []
    const out = []
    for (const f of frags) {
      if (!f || !f.url || !done.has(f.url)) continue
      const s = f.start ?? 0
      const e = s + (f.duration ?? 4)
      const last = out[out.length - 1]
      if (last && s <= last[1] + 0.6) { if (e > last[1]) last[1] = e } else out.push([s, e])
    }
    return out
  }
  prefetchState.coverage = coverage

  const tick = () => {
    if (stopped || !video) return
    stats.ticks += 1
    // 并发数先定下来再往下走：手动模式直接用用户设的值，两种模式都受 cap 约束。
    // 放在 seeking 那些 early return **之前** —— 跳转中也得让顶栏那个数字是对的。
    const cap = concurrencyCap()
    if (!prefetchConfig.auto) conc = cap
    if (conc > cap) conc = cap
    stats.conc = conc
    prefetchState.conc = conc
    stats.inFlight = inFlight
    stats.covered = done.size
    if (seeking && performance.now() - seekingAt > SEEK_STICKY_MS) seeking = false
    if (seeking) { stats.pausedSeeking += 1; return }
    if (resumeAt && performance.now() < resumeAt) { stats.pausedSeeking += 1; return }

    // 起步阶段一条连接都别抢。readyState<2 = 还没有可播放的数据，这时候 hls.js 正在
    // 拿清单、拿密钥、拿下第一段 —— 它自己就一条一条下，预取这时候开 5 条只会把它
    // 挤到应用自己的「加载超时」后面去（实测这条片子第一段要 18 秒，超时一到整个
    // 播放器就报「源站地址可能已失效」然后停住）。等它真出画面了再开始铺。
    if (video.readyState < 2) { stats.pausedStarting += 1; return }

    // —— 自适应并发：每 3 秒量一次，不够 2 MB/s 就加线程 ——
    // 刻意放在所有 early return **之前**。以前它排在 `inFlight >= conc` 后面，
    // 而「并发已经打满」恰恰是最该量速度、最该决定加不加线程的时候 ——
    // 那个位置等于慢的时候永远不调参，快的时候才调，方向正好反了。
    const tNow = performance.now()
    const dtRate = tNow - rateWin.at
    if (dtRate >= RATE_WINDOW_MS) {
      const bps = dtRate > 0 ? (rateWin.bytes * 8000) / dtRate : 0
      rateWin.bytes = 0
      rateWin.at = tNow
      rateWin.bps = bps
      stats.rateBps = Math.round(bps)
      // 手动模式不参与调节：用户说了几条就是几条。
      // 这一窗没发出去过请求的也不调：整集铺完之后 rate 恒为 0，
      // 拿它去比目标只会一路加到上限白占连接。
      if (prefetchConfig.auto && rateWin.launched >= ADAPT_MIN_LAUNCH) {
        if (bps < TARGET_BPS) {
          // 低于 2 MB/s 就加线程，一直加到够、或加到用户设的上限。
          // 一个字节都没下来 = 请求根本没跑通（挂起、被拦、对端不回），
          // 这是代码问题不是带宽问题 —— 不一窗一窗爬，直接拉满。
          conc = bps <= 0 ? cap : Math.min(cap, conc + RAMP_STEP)
        } else if (bps > TARGET_BPS * 1.5 && conc > MIN_CONC) {
          // 够了还富余 50% 才往回退，避免在目标线上来回抖
          conc -= 1
        }
      }
      rateWin.launched = 0
    }

    // 找**播放头所在那一段**缓冲的尾巴。不能直接用 end(last)：跳转之后 buffered
    // 会是两截不连续的区间，end(last) 会跳到很远的另一截上去，管道段就算错了。
    const b = video.buffered
    const now = video.currentTime
    let bufferedEnd = now
    for (let i = 0; i < b.length; i++) {
      if (b.start(i) <= now && now < b.end(i)) { bufferedEnd = b.end(i); break }
    }
    const ahead = bufferedEnd - now
    stats.bufferedAhead = ahead

    if (inFlight >= conc) return

    const frags = activeFragments(hls)
    if (!frags || !frags.length) { stats.noFragments += 1; return }

    const total = video.duration && isFinite(video.duration) && video.duration > 0
      ? video.duration
      : (frags[frags.length - 1].start ?? 0) + (frags[frags.length - 1].duration ?? 0)

    // 缓冲有余量才拉远段；没余量时**只**拉管道段 —— 但绝不整轮停下。
    // 早期版本是 `ahead < 15s 就 return`，等于卡的时候把加速关掉。
    const farOk = ahead >= MIN_AHEAD
    if (!farOk) stats.pausedBuffer += 1

    const jobs = []
    for (const f of frags) {
      if (!f || !f.url) continue
      if (done.has(f.url) || pending.has(f.url)) continue
      const s = f.start ?? 0
      const e = s + (f.duration ?? 4)
      if (bufferedCovers(video, s, e)) { done.add(f.url); continue }
      // 管道段 = 紧跟在缓冲尾巴之后的那 30 秒。刻意**从 bufferedEnd 之后**开始算：
      // hls.js 正在下的是「缓冲尾巴上那一段」，我们从它后面起拉，就不会和它撞车。
      const isPipe = s > bufferedEnd - 1 && s <= bufferedEnd + PIPELINE_S
      if (!isPipe && !farOk) continue
      let dist
      if (isPipe) {
        dist = s - bufferedEnd
      } else {
        // 远段按「从播放头往前绕一圈」排序：先补前方，绕回来补开头，再补中间，
        // 并发槽位沿时间轴推进，而不是挤在同一小段上。
        dist = total > 0 ? (s - now) % total : s - now
        if (dist < 0) dist += total
      }
      jobs.push({ url: f.url, rank: isPipe ? 0 : 1, dist })
    }
    if (!jobs.length) { stats.empty += 1; return }
    jobs.sort((a, c) => (a.rank - c.rank) || (a.dist - c.dist))

    while (inFlight < conc && jobs.length) {
      const job = jobs.shift()
      const { url } = job
      pending.add(url)
      inFlight++
      stats.launched += 1
      rateWin.launched += 1
      // 每个预取都挂超时。fetch 挂住不返回的话 finally 永远不跑，
      // 并发槽位被占死，预取就整个停了 —— 实测三次跑分别只下了 7/53/79 个
      // 分片，差别就是有没有踩到这种悬挂。预取失败本来就不该影响播放，超时就丢。
      // 超时随并发数放大：并发高时前面会排着几条请求，固定超时会把
      // 还在队列里没轮到的请求误杀掉。
      const ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null
      const timeoutMs = Math.max(PREFETCH_TIMEOUT_MS, conc * 4000)
      const killer = ctrl ? setTimeout(() => ctrl.abort(), timeoutMs) : null
      // 全部标 low：hls.js 的 XHR 是默认优先级，会排在预取前面。
      // Chrome 单域名只有 6 条连接，预取占满时 hls.js 得等一个分片下完才能拿到
      // 连接 —— 这时谁排前面就直接决定播放卡不卡。dx275 试过把管道段标 high，
      // 结果 hls.js 被压在后面，缓冲 62 秒原地不动。救急靠的是**少占连接**，
      // 不是抢连接。
      fetch(url, { priority: 'low', credentials: 'same-origin', signal: ctrl?.signal })
        .then((r) => (r && r.ok ? r.arrayBuffer() : null))
        .then((buf) => {
          if (!stopped && buf && buf.byteLength > 0) {
            bytes += buf.byteLength
            rateWin.bytes += buf.byteLength
            done.add(url)
            onBytes?.(buf.byteLength)
            stats.finished += 1
            stats.bytes = bytes
            stats.covered = done.size
          } else {
            stats.failed += 1
          }
        })
        .catch(() => { stats.failed += 1 })
        .finally(() => {
          if (killer) clearTimeout(killer)
          pending.delete(url)
          inFlight -= 1
        })
    }
  }

  const timer = setInterval(tick, TICK_MS)
  tick()
  return () => {
    stopped = true
    clearInterval(timer)
    video?.removeEventListener('seeking', onSeeking)
    video?.removeEventListener('seeked', onSeeked)
    if (prefetchState.coverage === coverage) prefetchState.coverage = null
    if (prefetchState.conc === conc) prefetchState.conc = 0
    pending.clear()
    done.clear()
  }
}
