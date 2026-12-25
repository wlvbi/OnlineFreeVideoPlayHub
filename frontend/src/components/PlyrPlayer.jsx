import React, { useCallback, useEffect, useRef, useState, useImperativeHandle, forwardRef } from 'react'
import Hls from 'hls.js'
import Plyr from 'plyr'
import 'plyr/dist/plyr.css'
import { startSegmentPrefetch } from '../utils/prefetch'

// 网页全屏的图标：四角向外，和 Plyr 自带的全屏图标（四角框）区分开
const WEBFS_ICON =
  '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
  '<polyline points="15 3 21 3 21 9"/><polyline points="9 21 3 21 3 15"/>' +
  '<line x1="21" y1="3" x2="14" y2="10"/><line x1="3" y1="21" x2="10" y2="14"/></svg>'

// 下载图标：向下箭头落到托盘上
const DOWNLOAD_ICON =
  '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
  '<line x1="12" y1="3" x2="12" y2="15"/><polyline points="7 10 12 15 17 10"/>' +
  '<path d="M4 19h16"/></svg>'

// 判断是不是 DASH。B 站的 spider（csp_Bili）只吐 MPD —— 实测 type=mp4 / type=hls
// 传进去它一概不理，恒定回 application/dash+xml。浏览器原生不认 MPD，
// 不起 dash.js 的话 video.src 直接抛 MEDIA_ERR_SRC_NOT_SUPPORTED，画面永远黑屏。
function isDashUrl(url) {
  const u = String(url || '')
  if (/\.mpd(\?|$)/i.test(u)) return true
  const q = u.indexOf('?')
  if (q < 0) return false
  try {
    const params = new URLSearchParams(u.slice(q + 1))
    return (params.get('type') || '').toLowerCase() === 'mpd'
  } catch {
    return false
  }
}

// 判断一段播放地址是不是 HLS。.m3u8 有两种藏法：
//   · 直链里明晃晃写着：https://cdn/x.m3u8
//   · OnlineFreeVideoPlayHub 代理把它 base64 塞进 url= 参数：/proxy?do=hxq&type=hls&url=aHR0cHM6…
//     base64 字母表里没有 `.`，字符串上一个点都找不到。
// 只认前者会让 hls.js 完全不启动，退回 video.src 走浏览器原生 HLS ——
// canPlayType 只回 maybe，能力残缺：同一部剧第 1 集侥幸解出来，
// 第 2 集直接 DEMUXER_ERROR … not in DTS sequence，后面的集全废。
function isHlsUrl(url) {
  const u = String(url || '')
  if (u.includes('.m3u8')) return true
  const q = u.indexOf('?')
  if (q < 0) return false
  try {
    const params = new URLSearchParams(u.slice(q + 1))
    // OnlineFreeVideoPlayHub 自己的代理标记，说明后端正在吐清单
    if ((params.get('type') || '').toLowerCase() === 'hls') return true
    const inner = params.get('url')
    if (!inner) return false
    const b64 = inner.replace(/-/g, '+').replace(/_/g, '/')
    const pad = b64.length % 4 ? '='.repeat(4 - (b64.length % 4)) : ''
    return atob(b64 + pad).includes('.m3u8')
  } catch {
    return false
  }
}

// Plyr 的 controls 只认字符串，自定义按钮只能建好之后自己插进控制条，
// 放在系统全屏按钮左边，几个自定义按钮挨在一起。
function insertControlButton(player, key, icon, label, onClick, attempt = 0) {
  const bar = player?.elements?.controls
  if (!bar) {
    // Plyr 是异步建 UI 的，构造返回时控制条可能还没有，隔一会儿再试
    if (attempt < 10) {
      setTimeout(() => insertControlButton(player, key, icon, label, onClick, attempt + 1), 200)
    }
    return null
  }
  const existed = bar.querySelector(`[data-plyr="${key}"]`)
  if (existed) return existed
  const btn = document.createElement('button')
  btn.type = 'button'
  btn.className = 'plyr__controls__item plyr__control'
  btn.setAttribute('data-plyr', key)
  btn.setAttribute('aria-label', label)
  btn.title = label
  btn.innerHTML = icon
  btn.addEventListener('click', onClick)
  const fsBtn = bar.querySelector('[data-plyr="fullscreen"]')
  bar.insertBefore(btn, fsBtn || null)
  return btn
}

// 清晰度选择：Plyr 的 settings 菜单只认 speed，自定义项塞不进去，所以单独做一个
// 按钮加浮层。档位列表由上层给（TVBox 的 [清晰度, 地址, …] 交替数组），只有一档时
// 整个按钮隐藏 —— 控制条上多一个点不动的东西只会让人以为坏了。
function mountQualityControl(player, stateRef, onSelectRef, attempt = 0) {
  const bar = player?.elements?.controls
  if (!bar) {
    // Plyr 是异步建 UI 的，构造返回时控制条可能还没有，隔一会儿再试
    if (attempt < 10) setTimeout(() => mountQualityControl(player, stateRef, onSelectRef, attempt + 1), 200)
    return null
  }
  const existed = bar.querySelector('[data-plyr="quality"]')
  if (existed) return existed

  const btn = document.createElement('button')
  btn.type = 'button'
  btn.className = 'plyr__controls__item plyr__control'
  btn.setAttribute('data-plyr', 'quality')
  btn.setAttribute('aria-label', '清晰度')
  btn.title = '清晰度'
  const span = document.createElement('span')
  span.style.cssText = 'font-size:12px;line-height:1;padding:0 3px;font-variant-numeric:tabular-nums'
  btn.appendChild(span)

  let menu = null
  const closeMenu = () => { if (menu) { menu.remove(); menu = null } }
  const openMenu = () => {
    const state = stateRef.current
    if (!state.variants.length) return
    closeMenu()
    menu = document.createElement('div')
    menu.style.cssText = 'position:fixed;z-index:10000;background:rgba(18,18,18,0.96);'
      + 'border:1px solid rgba(255,255,255,0.14);border-radius:8px;padding:4px;min-width:96px;'
      + 'box-shadow:0 6px 20px rgba(0,0,0,0.45)'
    state.variants.forEach((variant, i) => {
      const item = document.createElement('button')
      item.type = 'button'
      const active = i === state.activeIndex
      item.style.cssText = 'display:flex;width:100%;align-items:center;justify-content:space-between;gap:10px;'
        + 'background:transparent;border:0;border-radius:6px;cursor:pointer;text-align:left;'
        + 'font-size:13px;padding:6px 8px;color:' + (active ? '#4da3ff' : 'rgba(255,255,255,0.85)')
      const text = document.createElement('span')
      text.textContent = variant.label || ('档位 ' + (i + 1))
      item.appendChild(text)
      if (active) {
        const tick = document.createElement('span')
        tick.textContent = '✓'
        item.appendChild(tick)
      }
      item.addEventListener('click', (e) => {
        e.stopPropagation()
        closeMenu()
        onSelectRef.current?.(i)
      })
      menu.appendChild(item)
    })
    document.body.appendChild(menu)
    const rect = btn.getBoundingClientRect()
    let top = rect.top - menu.offsetHeight - 8
    if (top < 8) top = rect.bottom + 8
    let left = rect.left
    if (left + menu.offsetWidth > window.innerWidth - 8) {
      left = window.innerWidth - menu.offsetWidth - 8
    }
    menu.style.top = top + 'px'
    menu.style.left = left + 'px'
  }

  btn.addEventListener('click', (e) => {
    e.stopPropagation()
    if (menu) closeMenu()
    else openMenu()
  })
  document.addEventListener('click', closeMenu)

  const fsBtn = bar.querySelector('[data-plyr="fullscreen"]')
  bar.insertBefore(btn, fsBtn || null)
  return btn
}

function updateQualityLabel(btn, stateRef) {
  if (!btn) return
  const state = stateRef.current
  const span = btn.querySelector('span')
  if (!span) return
  // 只有一档时藏起来，多档才露出来
  btn.style.display = state.variants.length > 1 ? '' : 'none'
  const active = state.variants[state.activeIndex]
  span.textContent = active && active.label ? active.label : '清晰度'
  btn.title = '清晰度'
}

const WEBFS_CSS = `
.plyr--webfs {
  position: fixed !important;
  top: 0 !important; left: 0 !important; right: 0 !important; bottom: 0 !important;
  width: 100vw !important; height: 100vh !important; height: 100dvh !important;
  max-width: none !important; max-height: none !important;
  border-radius: 0 !important;
  margin: 0 !important;
  z-index: 9999 !important;
}
.plyr--webfs video { width: 100% !important; height: 100% !important; object-fit: contain !important; }
.plyr--webfs .plyr__video-wrapper { width: 100% !important; height: 100% !important; padding-top: 0 !important; }
.plyr--webfs .plyr__poster { background-size: contain !important; }

`

// —— 悬停进度条时浮出的缓冲波纹（B 站那套）——
// 平时整条只是 Plyr 自带的浅色缓冲条；鼠标移上去，已缓冲到的时间段画成绿色正弦波，
// 没下到的地方保持平线，一眼看出「哪一段下完了、哪一段还在等」。
// 标签放在进度条**上方 30px**：Plyr 自己的 seek tooltip 就贴在条上，
// 摆同一高度会叠在一起；再往上是画面，.plyr 没有 overflow:hidden，不会被裁掉。
const WAVE_CSS = `
.plyr__progress { position: relative; }
.ph-wave { position: absolute; left: 0; right: 0; top: 0; bottom: 0; z-index: 1;
  pointer-events: none; opacity: 0; transition: opacity .12s ease; }
.plyr__progress:hover .ph-wave, .plyr__progress.ph-wave-on .ph-wave { opacity: 1; }
.ph-wave canvas { display: block; width: 100%; height: 100%; }
.ph-wave__label { position: absolute; left: 0; bottom: calc(100% + 30px);
  transform: translateX(-50%); padding: 3px 9px; border-radius: 6px;
  background: rgba(18,18,18,.94); border: 1px solid rgba(255,255,255,.14);
  box-shadow: 0 4px 14px rgba(0,0,0,.45); font-size: 11px; line-height: 1.6;
  white-space: nowrap; font-variant-numeric: tabular-nums; display: none; }
.plyr__progress:hover .ph-wave__label, .plyr__progress.ph-wave-on .ph-wave__label { display: block; }
`

// 播放器里一律报 **MB/s** —— 和迅雷、浏览器下载框同一个单位。Mbps 得在脑子里
// 除以 8 才知道够不够，看不懂。内部仍然存 bit/s，只在显示这一步换算。
const fmtSpeed = (bps) => {
  if (bps == null) return '—'
  const B = bps / 8
  if (B < 1024) return `${Math.round(B)} B/s`
  if (B < 1024 * 1024) return `${(B / 1024).toFixed(1)} KB/s`
  return `${(B / 1024 / 1024).toFixed(1)} MB/s`
}

// 阈值按用户实测定：**低于 2 MB/s 就开始卡**，所以 2 MB/s 是红线。
// 2~4 MB/s 能播但没余量（一抖动就掉），4 MB/s 以上才算稳。
const netColor = (bps) => {
  if (bps == null) return 'rgba(255,255,255,0.45)'
  if (bps < 16e6) return '#ff7875'   // < 2 MB/s：卡
  if (bps < 32e6) return '#faad14'   // 2~4 MB/s：能播，没余量
  return '#95de64'                   // >= 4 MB/s：稳
}

const fmtClock = (s) => {
  if (!isFinite(s) || s < 0) return '0:00'
  const t = Math.round(s)
  const h = Math.floor(t / 3600)
  const m = Math.floor((t % 3600) / 60)
  const sec = t % 60
  const mm = h ? String(m).padStart(2, '0') : String(m)
  return `${h ? `${h}:` : ''}${mm}:${String(sec).padStart(2, '0')}`
}

const PlyrPlayer = forwardRef(({ url, poster, onTimeUpdate, onError, onReady, onDownload, onNetStats, style, isLive = false,
                                 variants = [], activeVariantIndex = 0, onSelectVariant }, ref) => {
  const videoRef = useRef(null)
  const playerRef = useRef(null)
  // 直连失败时改走 /proxy 重试一次。记下是为哪个 url 覆盖的，
  // 换了播放地址自动失效，不用手动清。
  const [srcOverride, setSrcOverride] = useState({ url: '', value: '' })
  // 档位状态和回调都走 ref：浮层是用户点开那一刻才建的，闭包里读 props 会拿到旧列表
  const qualityStateRef = useRef({ variants: [], activeIndex: 0 })
  qualityStateRef.current = { variants, activeIndex: activeVariantIndex }
  const onSelectVariantRef = useRef(onSelectVariant)
  onSelectVariantRef.current = onSelectVariant
  const qualityBtnRef = useRef(null)
  const hlsRef = useRef(null)
  const dashRef = useRef(null)
  // 下载回调每次渲染都可能是新函数，用 ref 兜住，免得按钮插上去之后拿到的是旧闭包
  const onDownloadRef = useRef(onDownload)
  onDownloadRef.current = onDownload

  // 网速：每 1 秒算一次这段时间真下了多少字节，交给上层顶栏常显。
  // 单位是 bit/s，和设置里那个「网速检测」对得上。
  const onNetStatsRef = useRef(onNetStats)
  onNetStatsRef.current = onNetStats
  // 载荷是 {bps}：bps=null 表示「这一窗没量到过任何速度」（刚进页面、还没下过东西），
  // 真卡住时是 0。**没有「空闲」这个状态** —— 缓冲够、暂时不下时，沿用上一次量到的
  // 速度，显示成「这条流最近跑多快」，比一个恒定的「空闲」有用。
  const netRef = useRef({ bps: null })
  // 波纹层的 DOM 和悬停状态。canvas/label 是 Plyr 建好控制条之后才插进去的，
  // 所以只能挂在 ref 上，不能进 state —— 进 state 会触发整棵播放器重渲染。
  const waveRef = useRef({ hovered: false, x: 0, cv: null, label: null })

  // 画波纹：video.buffered 给的就是「哪几段下完了」，比按分片数更通用 ——
  // 直链 mp4 / DASH 一样有 buffered，只是画不出分片粒度而已。
  const drawWave = useCallback(() => {
    const { cv, label, hovered, x } = waveRef.current
    const video = videoRef.current
    if (!cv || !video) return
    const dur = video.duration
    const rect = cv.getBoundingClientRect()
    if (!rect.width || !isFinite(dur) || dur <= 0) return

    const dpr = window.devicePixelRatio || 1
    const W = Math.round(rect.width * dpr)
    const H = Math.round(rect.height * dpr)
    if (cv.width !== W || cv.height !== H) { cv.width = W; cv.height = H }
    const g = cv.getContext('2d')
    if (!g) return
    g.clearRect(0, 0, W, H)

    const mid = H / 2
    const amp = Math.max(3 * dpr, Math.min(H * 0.34, 6 * dpr))

    // 底线：没下到的地方就是一条平线，和上面的波纹形成对比
    g.strokeStyle = 'rgba(255,255,255,0.20)'
    g.lineWidth = 1.4 * dpr
    g.beginPath()
    g.moveTo(0, mid)
    g.lineTo(W, mid)
    g.stroke()

    const br = video.buffered
    g.strokeStyle = '#52c41a'
    g.lineWidth = 1.6 * dpr
    g.lineJoin = 'round'
    const halfWave = 7 * dpr // 半个波长（px）
    for (let i = 0; i < br.length; i++) {
      const x0 = Math.max(0, (br.start(i) / dur) * W)
      const x1 = Math.min(W, (br.end(i) / dur) * W)
      if (x1 - x0 < 1) continue
      g.beginPath()
      for (let px = x0; px <= x1; px += 1) {
        const phase = ((px - x0) / (halfWave * 2)) * Math.PI * 2
        const y = mid - Math.sin(phase) * amp
        if (px === x0) g.moveTo(px, y)
        else g.lineTo(px, y)
      }
      g.stroke()
    }

    if (!hovered || !label) return
    // 标签补 Plyr 的 seek tooltip 没有的两样：已缓冲多少、此刻网速多少。
    // 时间它自己会显示，这里也带一份是为了让标签单看就成立。
    let buffered = 0
    for (let i = 0; i < br.length; i++) buffered += br.end(i) - br.start(i)
    const st = netRef.current || {}
    const t = Math.min(Math.max(x / rect.width, 0), 1) * dur
    label.style.left = `${Math.min(Math.max(x, 70), rect.width - 70)}px`
    label.textContent = ''
    const a = document.createElement('span')
    a.style.color = 'rgba(255,255,255,0.88)'
    a.textContent = `${fmtClock(t)} · 缓冲 ${Math.round(buffered)}s`
    const b = document.createElement('span')
    b.style.color = netColor(st.bps)
    b.style.marginLeft = '7px'
    b.textContent = fmtSpeed(st.bps)
    label.appendChild(a)
    label.appendChild(b)
  }, [])

  // 把波纹层插进 Plyr 的 .plyr__progress（它是 position:relative，插进去就是绝对定位）。
  // 只在 control 是 progress 且 Plyr 建完 UI 之后才调，和自定义按钮同一时机。
  const mountNetWave = useCallback((player) => {
    const bar = player?.elements?.progress
    if (!bar || bar.querySelector('.ph-wave')) return
    const box = document.createElement('div')
    box.className = 'ph-wave'
    const cv = document.createElement('canvas')
    const label = document.createElement('div')
    label.className = 'ph-wave__label'
    box.appendChild(cv)
    box.appendChild(label)
    bar.appendChild(box)
    waveRef.current.cv = cv
    waveRef.current.label = label
    // 用 pointer 而不是 mouse：拖进度条时指针被 range input 捕获，
    // mousemove 会断，pointermove 照样冒泡上来。
    const onEnter = () => { waveRef.current.hovered = true; drawWave() }
    const onLeave = () => { waveRef.current.hovered = false }
    const onMove = (e) => {
      waveRef.current.x = e.clientX - bar.getBoundingClientRect().left
      drawWave()
    }
    bar.addEventListener('pointerenter', onEnter)
    bar.addEventListener('pointermove', onMove)
    bar.addEventListener('pointerleave', onLeave)
    bar.addEventListener('pointerdown', onEnter)
  }, [drawWave])

  // 网页全屏：把播放器撑满浏览器视口，Plyr 自己的控制条照常用。
  // 和「屏幕全屏」是两回事 —— 后者走设备全屏。
  const toggleWebFullscreen = useCallback(() => {
    const el = playerRef.current?.elements?.container
    if (!el) return
    const on = el.classList.toggle('plyr--webfs')
    document.body.style.overflow = on ? 'hidden' : ''
  }, [])

  // Expose video element to parent
  useImperativeHandle(ref, () => ({
    getVideoElement: () => videoRef.current,
    seekTo: (time) => {
      const video = videoRef.current
      if (video && time > 0) {
        if (video.readyState >= 2 && video.duration > 0) {
          video.currentTime = Math.min(time, video.duration - 1)
        } else {
          const onCanPlay = () => {
            video.currentTime = Math.min(time, video.duration - 1 || time)
            video.removeEventListener('canplay', onCanPlay)
          }
          video.addEventListener('canplay', onCanPlay)
          setTimeout(() => {
            video.currentTime = time
            video.removeEventListener('canplay', onCanPlay)
          }, 3000)
        }
      }
    },
  }))

  // 直连被防盗链挡掉时改成走 /proxy 的地址。算在 effect 外面 ——
  // 依赖数组要用它，声明在里面就是 ReferenceError，整页白屏。
  const mediaUrl = srcOverride.url === url ? srcOverride.value : url

  useEffect(() => {
    if (!mediaUrl || !videoRef.current) return
    const video = videoRef.current

    if (hlsRef.current) { hlsRef.current.destroy(); hlsRef.current = null }
    if (dashRef.current) { dashRef.current.destroy(); dashRef.current = null }
    if (playerRef.current) { playerRef.current.destroy(); playerRef.current = null }

    const isDash = isDashUrl(mediaUrl)
    const isHls = isHlsUrl(mediaUrl)
    // 源站按 Referer 防盗链：浏览器跨域取 mp4 默认带 Origin-only 的 Referer
    // （strict-origin-when-cross-origin），有些站直接 403；而后端探活不带 Referer
    // 又是 206 —— 于是「检测通过却播不出来」。直连失败就改走 /proxy，让后端
    // 不带 Referer 去取，和 LibreTV 的「直连失败，改用代理重试」一个思路。
    const retryViaProxy = () => {
      if (destroyed || mediaUrl.startsWith('/proxy?')) return false
      setSrcOverride({ url, value: `/proxy?url=${encodeURIComponent(mediaUrl)}` })
      return true
    }
    let destroyed = false
    // 分片预取的停止句柄。放在这里而不是组件 ref：预取跟的是本次 effect 里的
    // hls 实例，换了播放地址整个 effect 重跑，旧的必须跟着停。
    let stopPrefetch = () => {}

    // —— 网速：最近 NET_WINDOW_MS 的滑动窗口内真下了多少字节 ——
    // 刻意**不用 1 秒**：hls.js 是突发式下载，把缓冲填到阈值就停手，实测两次下载
    // 之间点播隔 4 秒、直播隔 4~6 秒。按 1 秒算，窗口里绝大多数时候一个字节都没有，
    // 读数恒为 0 —— 那不是网速，那是「这一秒恰好没轮到它下」。
    // 10 秒能盖住 10 秒一个分片的直播流。窗口长只会让「正常播放」更稳，
    // 不会掩盖卡顿：真卡住时 buffered 见底，走的是 stalled 那条 0 bps 红色路径。
    //
    // 字节一律从 Resource Timing 的 transferSize 拿。以前 HLS 走 FRAG_LOADED 的
    // frag.stats.total，接上预取之后那就是错的：分片被预取进 HTTP 缓存之后，
    // hls.js 再取到它 stats.total 仍是整个分片的大小，会把「早就下好的」算成
    // 现在下的。transferSize 只有真走了网络才非 0，缓存命中正好是 0 —— 天然不重复计。
    // 跨域又没有 Timing-Allow-Origin 时 transferSize 恒为 0，那种环境一个字节
    // 都量不到，才退回浏览器的解码字节数增量。
    const NET_WINDOW_MS = 10000
    const net = {
      samples: [],       // [{t, bytes}]，只留窗口内的
      startAt: performance.now(),
      lastTick: 0,
      ever: false,       // 有没有真收到过字节
      resEver: false,    // Resource Timing 有没有量到过字节（量不到才用解码量兜底）
      pending: 0,        // 观察器攒着、还没进窗口的字节
      dec: 0,
      lastRate: 0,       // 上一次量到的 bps，这一窗没量到时沿用它（代替「空闲」）
    }
    netRef.current = { bps: null }

    const pushNet = (n) => {
      if (!(n > 0)) return
      net.samples.push({ t: performance.now(), bytes: n })
      net.ever = true
    }

    const tickNet = () => {
      if (destroyed) return
      const now = performance.now()
      if (now - net.lastTick < 900) return
      net.lastTick = now

      if (net.pending > 0) { net.resEver = true; pushNet(net.pending); net.pending = 0 }
      while (net.samples.length && now - net.samples[0].t > NET_WINDOW_MS) net.samples.shift()

      const windowBytes = () => {
        let s = 0
        for (let i = 0; i < net.samples.length; i++) s += net.samples[i].bytes
        return s
      }
      let bytes = windowBytes()
      if (bytes === 0 && !net.resEver && typeof video.webkitVideoDecodedByteCount === 'number') {
        const cur = video.webkitVideoDecodedByteCount
        if (net.dec > 0 && cur > net.dec) pushNet(cur - net.dec)
        net.dec = cur
        bytes = windowBytes()
      }

      const span = Math.min(NET_WINDOW_MS, now - net.startAt)
      // 同样是「这一窗没下到字节」，含义完全相反：
      //   缓冲还剩好几秒 → hls.js 主动歇着，是好事，报 0 bps 红的会被读成「卡了」；
      //   缓冲见底又没数据 → 才是真的卡住。
      let ahead = 0
      try {
        const b = video.buffered
        if (b.length) ahead = b.end(b.length - 1) - video.currentTime
      } catch { ahead = 0 }
      const stalled = ahead < 4 && video.readyState < 3

      let payload
      if (bytes > 0) {
        const bps = span > 0 ? Math.round((bytes * 8000) / span) : null
        if (bps) net.lastRate = bps
        payload = { bps }
      } else if (!net.ever) {
        payload = { bps: null }
      } else if (stalled) {
        payload = { bps: 0 }
      } else {
        // 这一窗没有新字节、但也没卡 —— 报「最近一次量到的速度」，不是「空闲」
        payload = { bps: net.lastRate || null }
      }
      netRef.current = payload
      onNetStatsRef.current?.(payload)
      // 只在悬停时重画波纹：没悬停画了也没人看，白白占 CPU
      if (waveRef.current.hovered) drawWave()
    }
    const netTimer = setInterval(tickNet, 1000)

    // Resource Timing 是唯一能同时覆盖「hls.js / 分片预取 / 直链 mp4」的字节来源，
    // 所以所有引擎都挂。只认 transferSize：它是真走了网络的字节数，缓存命中正好是 0
    // —— 预取塞进缓存的分片不会被重复计一遍（改用 encodedBodySize 就会重复计）。
    let resObs = null
    if (typeof PerformanceObserver !== 'undefined') {
      try {
        resObs = new PerformanceObserver((list) => {
          for (const e of list.getEntries()) {
            const media = e.initiatorType === 'video'
              || e.name.indexOf('/proxy?') >= 0
              || /\.(m3u8|ts|m4s|mp4|m4a|flv|mpd|cmfv|cmfa)(\?|$)/i.test(e.name)
            if (!media) continue
            const n = e.transferSize || 0
            if (n > 0) net.pending += n
          }
        })
        resObs.observe({ type: 'resource', buffered: false })
      } catch { resObs = null }
    }
    // 起播前的网络错误才值得换代理通道；播上了再出错说明源本身在抖，
    // 换通道没用，交给退避重试
    let playbackStarted = false
    let errorCount = 0
    // 连续失败计数（照 LibreTV 的 playback-recovery）：
    //  · 收到 FRAG_LOADED 就清零，但动作后 3s 静默窗内的成功不清零 —— 偶发抖动
    //    不会被当成「源已死」，源真挂了计数才会一路涨到上限；
    //  · 网络错误按 2^(n-1) 指数退避（800ms → 8s）再 startLoad()，不是无脑立刻重试，
    //    否则遇到拿不到的分片就是「无限重试同一个分片」，画面永远停在加载中。
    // 原来这里成功后也不清零，两次偶发抖动就把 2 次额度用光，之后随便一个网络
    // 错误直接判死 —— 直播挂一晚上就是这么来的。
    const recovery = {
      net: 0,
      media: 0,
      maxNet: 3,
      maxMedia: 2,
      lastActionAt: 0,
      reset() {
        if (this.lastActionAt && Date.now() - this.lastActionAt < 3000) return
        this.net = 0
        this.media = 0
      },
      // 返回退避毫秒；null = 超上限，该换源了。
      // 第一次立刻重试（0ms），和改之前一样；后面才指数退避，避免对拿不到的
      // 分片无脑连打。
      nextDelay() {
        this.lastActionAt = Date.now()
        this.net += 1
        if (this.net > this.maxNet) return null
        return this.net === 1 ? 0 : Math.min(800 * 2 ** (this.net - 2), 8000)
      },
      nextMedia() {
        this.lastActionAt = Date.now()
        this.media += 1
        return this.media <= this.maxMedia
      },
    }

    const handleError = (msg, code) => {
      if (!destroyed) {
        errorCount++
        // code 透给上层：3 = MEDIA_ERR_DECODE，是「地址通、文件也完整，但这个编码
        // 浏览器解不了」，和取不到数据是两回事，上层要据此降一档清晰度而不是重试。
        if (errorCount <= 3) onError?.(msg || '播放出错', code)
      }
    }

    const initPlayer = () => {
      if (destroyed || playerRef.current) return
      playbackStarted = true
      try {
        playerRef.current = new Plyr(video, {
          controls: [
            'play-large', 'play', 'progress', 'current-time', 'duration',
            'mute', 'volume', 'settings', 'pip', 'fullscreen',
          ],
          settings: ['speed'],
          speed: { selected: 1, options: [0.5, 0.75, 1, 1.25, 1.5, 2] },
          ratio: '16:9',
          tooltips: { controls: true, seek: true },
          keyboard: { focused: true, global: false },
          fullscreen: {
            enabled: true,
            // iOS Safari 不支持 Element.requestFullscreen，Plyr 的 CSS 兜底只能把
            // 播放器撑满浏览器视口 —— 那是「网页全屏」不是设备全屏。iosNative 会改成
            // 调 video.webkitEnterFullscreen()，走的才是系统播放器全屏。
            iosNative: true,
            fallback: true,
          },
        })
        // Plyr 的 controls 数组只认字符串（源码里是 if (control === 'restart') 这种
        // 逐个比较），传 {name, icon, click} 对象会被整个忽略。自定义按钮只能自己插。
        // elements.controls 是 Plyr 建 UI 时才有，构造完成的那一刻还没有，所以 ready 后
        // 再插一次。
        const mountControls = () => {
          insertControlButton(playerRef.current, 'webfs', WEBFS_ICON, '网页全屏', toggleWebFullscreen)
          insertControlButton(playerRef.current, 'download', DOWNLOAD_ICON, '下载本集', () => onDownloadRef.current?.())
          qualityBtnRef.current = mountQualityControl(playerRef.current, qualityStateRef, onSelectVariantRef)
          updateQualityLabel(qualityBtnRef.current, qualityStateRef)
          mountNetWave(playerRef.current)
        }
        playerRef.current.on('ready', mountControls)
        mountControls()
        // 自动播放。原来只有 HLS 分支在 MANIFEST_PARSED 里调 play()，直链 mp4
        // （稀饭动漫全是 mp4）走 loadedmetadata → initPlayer 就没下文了：实测
        // readyState 已经是 4、时长 1516s 都读出来了，视频仍然 paused 停在 0 秒。
        // 放在这里两条路径都覆盖；HLS 那边再调一次是幂等的。
        // 被浏览器自动播放策略挡掉就认了，让用户点一下 —— 不吞掉也只会变成未处理 rejection。
        video.play().catch(() => {})
        onReady?.()
      } catch {}
    }

    video.addEventListener('error', () => {
      // 直连的 mp4/flv 被防盗链挡掉（403）会走到这里；先试着换代理通道再报错
      if (!isHls && !isDash && retryViaProxy()) return
      handleError('视频加载失败', video.error ? video.error.code : 0)
    })
    video.addEventListener('loadedmetadata', initPlayer)

    if (isDash) {
      // DASH：分片是 fMP4 字节范围（SegmentBase indexRange），交给 dash.js 拉。
      // 分片地址已经由后端改写成 /proxy?url=…（同源），否则 bilivideo 的跨源
      // 响应不带 Access-Control-Allow-Origin，dash.js 每个分片都取不到。
      // 动态 import：dash.js 整包 800KB+，静态引进来会把首屏 chunk 从 260KB 撑到
      // 1.1MB，而绝大多数源是 HLS/mp4，根本用不着它。
      import('dashjs')
        .then(({ MediaPlayer, supportsMediaSource }) => {
          if (destroyed) return
          if (!supportsMediaSource()) { handleError('当前浏览器不支持 DASH'); return }
          if (dashRef.current) { dashRef.current.destroy(); dashRef.current = null }
          const dash = MediaPlayer().create()
          dashRef.current = dash
          dash.initialize(video, mediaUrl, false)
          dash.on(MediaPlayer.events.STREAM_INITIALIZED, () => { initPlayer(); video.play().catch(() => {}) })
          dash.on(MediaPlayer.events.ERROR, (evt) => {
            if (destroyed) return
            const code = evt?.error?.code
            // 1000~2999 = 清单/下载失败，真的取不到数据；3000+ 是编解码能力问题，
            // dash.js 自己会降级重试，抛上来只会变成一个点不动的「播放失败」。
            if (typeof code === 'number' && code >= 1000 && code < 3000) {
              destroyed = true
              if (dashRef.current) { dashRef.current.destroy(); dashRef.current = null }
              handleError('DASH 清单或分片加载失败')
            }
          })
        })
        .catch(() => { if (!destroyed) handleError('DASH 播放器加载失败') })
    } else if (isHls && Hls.isSupported()) {
      // 这里刻意**不给直播单独一套参数**：dx203 照 LibreTV 把 maxBufferLength 砍到
      // 20s、backBufferLength 砍到 30、lowLatencyMode 关掉，结果缓冲只剩 20 秒，
      // 播到边缘就被 liveSyncDuration 拉回直播边缘 —— 看起来像进度条自己往回跳、
      // 「加载一点就播不完」。昨天能一直往下加载用的就是下面这套（点播默认值），
      // 实测直播也正常，先退回来。
      // maxBufferLength = 播放头前方最多囤多少秒。默认 30s，网络一抖就顶到边；
      // 提到 60s 多一层缓冲。也不能无限加大 —— 预取要缓冲领先 15 秒才肯开工，
      // 60s 足够它跑，再大反而把带宽全占在「离播放头很近」的那一段上。
      const hls = new Hls({
        enableWorker: true,
        lowLatencyMode: true,
        backBufferLength: 90,
        maxBufferLength: 60,
      })
      hlsRef.current = hls
      // 分片预取：hls.js 只顾播放头前面那一小截，中间和后面得我们自己去拉
      stopPrefetch = startSegmentPrefetch({ hls, video })
      hls.loadSource(mediaUrl)
      hls.attachMedia(video)
      hls.on(Hls.Events.MANIFEST_PARSED, () => { recovery.reset(); initPlayer(); video.play().catch(() => {}) })
      // 分片真的进来了才算链路恢复：连续失败计数清零。
      // 字节**不在这里计** —— 走 Resource Timing 的 transferSize，
      // 否则预取进缓存的分片会被当成「现在下的」再算一遍。
      hls.on(Hls.Events.FRAG_LOADED, () => recovery.reset())
      hls.on(Hls.Events.ERROR, (_, data) => {
        if (destroyed || !data.fatal) return
        if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
          // 起播前的网络错误先试一次代理通道（清单改由后端不带 Referer 取）
          if (!playbackStarted && retryViaProxy()) return
          const delay = recovery.nextDelay()
          if (delay === null) {
            destroyed = true
            hls.destroy()
            hlsRef.current = null
            handleError('分片加载失败（源站跨域拦截或地址已失效）')
            return
          }
          setTimeout(() => { if (!destroyed) hls.startLoad() }, delay)
          return
        }
        if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
          // 第 2 次按 hls.js 官方推荐链补 swapAudioCodec，再超就别耗了
          if (!recovery.nextMedia()) {
            destroyed = true
            hls.destroy()
            hlsRef.current = null
            handleError('直播流解码失败，该频道编码可能不受浏览器支持')
            return
          }
          if (recovery.media >= 2) hls.swapAudioCodec?.()
          hls.recoverMediaError()
          return
        }
        handleError('播放出错')
      })
    } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
      video.src = mediaUrl
    } else {
      video.src = mediaUrl
    }

    // 尽早起播。Chrome 只给点击后 5 秒的用户激活窗口，而从点「播放」到这一步中间
    // 隔了 sourcePlay（要过一遍 spider）→ 跳转 → 取元数据；等到 loadedmetadata
    // 再调 play() 常常已经过窗，拿到 NotAllowedError，视频就停在加载完的状态。
    // 这里立刻调，策略在调用那一刻判定，promise 等数据到了自己 resolve。
    // initPlayer 里还会再调一次当兜底。
    video.play().catch(() => {})

    const onTime = () => { if (video.currentTime > 0) onTimeUpdate?.(video.currentTime, video.duration || 0) }
    video.addEventListener('timeupdate', onTime)

    return () => {
      destroyed = true
      stopPrefetch()
      clearInterval(netTimer)
      if (resObs) { try { resObs.disconnect() } catch { /* 已经断了就算了 */ } }
      waveRef.current.hovered = false
      waveRef.current.cv = null
      waveRef.current.label = null
      video.removeEventListener('timeupdate', onTime)
      video.removeEventListener('error', () => {})
      video.removeEventListener('loadedmetadata', initPlayer)
      if (playerRef.current) { playerRef.current.destroy(); playerRef.current = null }
      if (hlsRef.current) { hlsRef.current.destroy(); hlsRef.current = null }
      if (dashRef.current) { dashRef.current.destroy(); dashRef.current = null }
    }
  }, [mediaUrl, srcOverride, url])

  useEffect(() => {
    // 网页全屏时锁住页面滚动；ESC 退出，离开页面也要把 body 的滚动还回去
    const onKey = (e) => {
      if (e.key !== 'Escape') return
      const el = playerRef.current?.elements?.container
      if (el?.classList.contains('plyr--webfs')) {
        el.classList.remove('plyr--webfs')
        document.body.style.overflow = ''
      }
    }
    window.addEventListener('keydown', onKey)
    return () => {
      window.removeEventListener('keydown', onKey)
      document.body.style.overflow = ''
    }
  }, [])

  // 档位列表是异步拿到的（要过一遍 sourcePlay），Plyr 往往已经挂好了；
  // 这里补一次挂载，并把按钮上的档位文字刷成当前选中的那档。
  useEffect(() => {
    if (!qualityBtnRef.current && playerRef.current) {
      qualityBtnRef.current = mountQualityControl(playerRef.current, qualityStateRef, onSelectVariantRef)
    }
    updateQualityLabel(qualityBtnRef.current, qualityStateRef)
  }, [variants, activeVariantIndex])

  return (
    <div style={{ width: '100%', background: '#000', borderRadius: 12, overflow: 'hidden', ...style }}>
      <style>{WEBFS_CSS + WAVE_CSS}</style>
      <video ref={videoRef} poster={poster} style={{ width: '100%', display: 'block' }} playsInline crossOrigin="anonymous" />
    </div>
  )
})

PlyrPlayer.displayName = 'PlyrPlayer'

// 顶栏那个常显网速要和波纹标签用同一套格式化，别在两处各写一遍
export { fmtSpeed, netColor }

export default PlyrPlayer
