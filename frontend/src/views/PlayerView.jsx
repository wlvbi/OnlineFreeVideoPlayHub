import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Button, Checkbox, Popover, Slider, Spin, Switch, Typography, message, Tooltip } from 'antd'
import { ArrowLeftOutlined, InfoCircleOutlined, LeftOutlined, RightOutlined, MenuFoldOutlined, MenuUnfoldOutlined, WarningOutlined } from '@ant-design/icons'
import { motion } from 'framer-motion'
import { useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import PlyrPlayer, { fmtSpeed, netColor } from '../components/PlyrPlayer'
import * as api from '../api'
import { buildPlayableUrl, playUrlVariants, resumePosition, findHistoryEntry } from '../utils'
import { prefetchConfig, prefetchState, setPrefetchCfg } from '../utils/prefetch'
import { useStore } from '../stores/useStore'

const { Text } = Typography

// 后端逐集探只回 ok/bad/warn，不带文案 —— 这条是给 warn 用的通用提醒
const WARN_REASON = '时长过短，疑似源站给的是占位片'

// 上一次**真解出来**的那档。按源记，换源不共享：这台机器能解 1280 不代表
// 别的源也能解，反过来也一样。
function readBestVariant(source) {
  if (!source) return ''
  try { return localStorage.getItem(`playhub:variant:${source}`) || '' } catch { return '' }
}

function writeBestVariant(source, label) {
  if (!source || !label) return
  try { localStorage.setItem(`playhub:variant:${source}`, label) } catch { /* 隐私模式写不了就算了 */ }
}

/**
 * 顶栏常显的网速。
 *
 * 数据由 PlyrPlayer 每秒推一次、**只写进 ref**：播放器那边每秒 setState 会把右边
 * 那上百个选集按钮一起重渲染，播放中平白多掉几帧。所以这里自己轮询 ref，
 * 值没变时 setState 被 Object.is 挡掉，重渲染只发生在数字真的变了的那一下。
 */
function NetSpeedBadge({ read }) {
  const [st, setSt] = useState(null)
  useEffect(() => {
    const t = setInterval(() => setSt(read()), 700)
    return () => clearInterval(t)
  }, [read])
  const bps = st?.bps
  const text = fmtSpeed(bps)
  const color = netColor(bps)
  return (
    <Tooltip title="这条流此刻的下载速度（MB/s，和迅雷一个单位）。低于 2 MB/s 变红 = 会卡；没在下时显示最近一次量到的速度">
      <span
        style={{
          marginLeft: 14,
          padding: '2px 9px',
          borderRadius: 999,
          background: 'rgba(255,255,255,0.10)',
          color,
          fontSize: 12,
          fontVariantNumeric: 'tabular-nums',
          fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
          whiteSpace: 'nowrap',
          letterSpacing: 0.2,
          cursor: 'help',
          flexShrink: 0,
        }}
      >
        ↓ {text}
      </span>
    </Tooltip>
  )
}

/**
 * 顶栏的「加速并发」控制：左边显示此刻实际跑着几条，点开能改上限、切自动/手动。
 *
 * 数字直接读模块里的 prefetchState（预取每个 tick 写一次），这里 700 ms 轮一次 ——
 * 和网速徽章同一个理由：进 state 会把右边上百个选集按钮一起重渲染。
 */
function ConcControl() {
  const [, force] = useState(0)
  useEffect(() => {
    const t = setInterval(() => force((x) => x + 1), 700)
    return () => clearInterval(t)
  }, [])
  const conc = prefetchState.conc || 0
  const auto = prefetchConfig.auto
  const max = prefetchConfig.max
  const content = (
    <div style={{ width: 252 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', marginBottom: 2 }}>
        <span style={{ fontSize: 13, color: 'rgba(0,0,0,0.85)' }}>加速并发连接数</span>
        <span style={{ fontSize: 15, fontWeight: 600, fontVariantNumeric: 'tabular-nums' }}>{max}</span>
      </div>
      <Slider min={1} max={6} value={max} onChange={(v) => setPrefetchCfg({ max: v })} style={{ margin: '4px 0 2px' }} />
      <div style={{ fontSize: 11, color: 'rgba(0,0,0,0.45)', marginTop: -2 }}>
        当前实际跑着 <b style={{ color: 'rgba(0,0,0,0.65)' }}>{conc || '—'}</b> 条
      </div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: 6 }}>
        <span style={{ fontSize: 13, color: 'rgba(0,0,0,0.85)' }}>自动调节</span>
        <Switch size="small" checked={auto} onChange={(v) => setPrefetchCfg({ auto: v })} />
      </div>
      <div style={{ fontSize: 11, lineHeight: 1.7, color: 'rgba(0,0,0,0.45)', marginTop: 8 }}>
        开着：每 3 秒量一次速度，低于 2 MB/s 就往上加，够了就退回来，最多加到上面这个数。
        关着：固定用上面这个数。
        <br />
        上限是 6 —— Chrome 对单域名只给 6 条连接，调再高也只是排队，不会更快。
      </div>
    </div>
  )
  return (
    <Popover content={content} trigger="click" placement="bottomLeft">
      <span
        style={{
          marginLeft: 8,
          padding: '2px 9px',
          borderRadius: 999,
          background: 'rgba(255,255,255,0.10)',
          color: 'rgba(255,255,255,0.85)',
          fontSize: 12,
          fontVariantNumeric: 'tabular-nums',
          fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
          whiteSpace: 'nowrap',
          letterSpacing: 0.2,
          cursor: 'pointer',
          flexShrink: 0,
          userSelect: 'none',
        }}
        title="加速用的并发连接数，点开可以改"
      >
        {auto ? '并发' : '固定'} {conc || '—'} 条
      </span>
    </Popover>
  )
}

// 用一个游离的 video 元素试某一档**能不能真解出来**。
// 只看 readyState>=2 不够：围观·短剧那两档能读到元数据（时长、1922×1080 都出来了），
// 却在第一帧就 PIPELINE_ERROR_DECODE，所以 error 和超时都算不通过。
function canDecode(src) {
  return new Promise((resolve) => {
    const probe = document.createElement('video')
    probe.muted = true
    probe.playsInline = true
    probe.preload = 'auto'
    let done = false
    const finish = (ok) => {
      if (done) return
      done = true
      clearTimeout(timer)
      probe.removeEventListener('loadeddata', onLoaded)
      probe.removeEventListener('error', onError)
      probe.removeAttribute('src')
      try { probe.load() } catch { /* 已经拆了 */ }
      probe.remove()
      resolve(ok)
    }
    const onLoaded = () => finish(!probe.error && probe.readyState >= 2)
    const onError = () => finish(false)
    const timer = setTimeout(() => finish(probe.readyState >= 2), 10000)
    probe.addEventListener('loadeddata', onLoaded)
    probe.addEventListener('error', onError)
    // 必须挂进文档：游离的 video 在部分浏览器里根本不发起加载，会一路等到超时
    probe.style.cssText = 'position:fixed;left:-99999px;width:2px;height:2px;opacity:0'
    document.body.appendChild(probe)
    probe.src = src
    probe.load()
  })
}

const pageVariants = {
  initial: { opacity: 0 },
  animate: { opacity: 1, transition: { duration: 0.3 } },
  exit: { opacity: 0, transition: { duration: 0.2 } },
}

export default function PlayerView() {
  const navigate = useNavigate()
  const location = useLocation()
  const [params] = useSearchParams()
  const store = useStore()
  // 同一集可能有几档清晰度（TVBox 的 url 是 [清晰度, 地址, …] 交替数组）。
  // 档位从低到高排：默认先放最低档，再**逐级往上**试解码 —— 围观·短剧的 1280 在这
  // 台机器解不动，但别的源 1280 是能解的，所以不能按「某档解不动」一刀切，只能
  // 一级一级试。试通了记下来当默认档，试不通就停在当前档；播放器里也能手动选。
  const [variants, setVariants] = useState([])
  const [variantIdx, setVariantIdx] = useState(0)
  const variantIdxRef = useRef(0)
  variantIdxRef.current = variantIdx
  const variantsRef = useRef([])
  variantsRef.current = variants
  // 每集只取一次档位、只往上试一轮：换集靠 key 判断，不看 videoUrl ——
  // 换档正是靠改 videoUrl 实现的，把它算进依赖会自己触发自己。
  const variantsKeyRef = useRef('')
  const probedKeyRef = useRef('')
  // 无选择器的 useStore() 每次 state 变化都返回新对象，放进 useEffect 依赖会让
  // effect 反复重跑、cleanup 反复触发。选函数引用，它们是稳定的。
  const ensureDetail = useStore((s) => s.ensureDetail)
  const videoUrl = params.get('url') || ''
  const title = params.get('title') || ''
  const episode = params.get('ep') || ''
  const source = params.get('source') || ''
  const vod = params.get('vod') || ''
  const isGroup = params.get('group') === '1'
  const seekTime = parseFloat(params.get('seek') || '0') || 0
  const flag = params.get('flag') || ''
  const epIndex = parseInt(params.get('epIndex') || '0', 10) || 0

  // 网速只走 ref 不走 state：顶栏标签自己轮询，见 NetSpeedBadge 的注释
  const netRef = useRef(null)
  const readNet = useCallback(() => netRef.current, [])
  const pushNet = useCallback((bps) => { netRef.current = bps }, [])
  // 换集 / 换档会重挂播放器，上一集的速度不能赖在顶栏不走
  useEffect(() => { netRef.current = null }, [videoUrl])

  const [speedBoost, setSpeedBoost] = useState(false)
  const [playerKey, setPlayerKey] = useState(0)
  const [isLoading, setIsLoading] = useState(true)
  const [playError, setPlayError] = useState(null)
  const [epNav, setEpNav] = useState(null) // { episodes: [{name}], index }
  // 当前这条线里哪几集源站故障（index -> true）。详情页标红后随 state 带过来，
  // 侧边栏跟着标红；刷新/直连没有 state 就自己问一次后端。
  const [epBad, setEpBad] = useState({})
  // 整条线给的都是占位片时，详情页直接把这条提醒带过来 —— 侧边栏全部标红，
  // 不必再逐集探一遍（195 集的剧会把预算吃光）。
  const [lineWarn, setLineWarn] = useState('')
  // 手机上 260px 的选集栏会挤掉半个画面，窄屏默认收起
  const [sidebarOpen, setSidebarOpen] = useState(() => {
    if (typeof window === 'undefined') return true
    return window.innerWidth >= 900
  })
  // 一集放完自动接下一集。全局设置，设置页和播放页的勾选是同一个值。
  const autoNext = store.settings.autoNext !== false
  // 续播：开着就从上次进度接着放，关掉每集都从第一帧开始。全局设置。
  const resumeHistory = store.settings.resumeHistory !== false
  const toggleResume = useCallback((e) => {
    store.updateSettings({ resumeHistory: e.target.checked })
  }, [store])
  // 同一集重试过一次还起不来，第二次就丢掉续播位置从头放。
  // 续播位置可能正好压在源站清单的坏分片上（实测云初令最后一段
  // 2229.2~2232.2 的地址是截断的垃圾，seek=2229 每次都卡死在那儿）。
  const retryCountRef = useRef(0)
  // 兜底超时是「可能还没好」，不是「确定坏了」。源站慢的时候 20 秒到了先摊牌，
  // 再过几秒首帧其实到了、视频照常播 —— 这条提示必须跟着消失，否则它会一直
  // 盖在正在放的画面上。只有超时那条提示才由它负责撤掉，播放中途的真错误
  // （readyState 本来就是 2）不能被一起清掉。
  const timedOutRef = useRef(false)

  // 重试不能只是把播放器重新挂一遍：缓存里那条地址往往就是已经过期的那条，
  // 原样再放一次还是 404。这里带 refresh=true 让后端跳过缓存回源重新解地址。
  const handleRetry = useCallback(async () => {
    variantIdxRef.current = 0
    setVariantIdx(0)
    const target = epNav?.episodes?.[epIndex]
    const raw = target?.id || target?.url
    if (!source || !flag || !raw) {
      setPlayerKey((k) => k + 1)
      return
    }
    try {
      setPlayError(null)
      setIsLoading(true)
      const payload = await api.sourcePlay(source, flag, raw, { refresh: true })
      const url = buildPlayableUrl(payload, raw)
      if (!url) throw new Error('empty url')
      const retrySeek = retryCountRef.current === 0 ? seekTime : 0
      retryCountRef.current += 1
      navigate(
        `/player?url=${encodeURIComponent(url)}` +
        `&title=${encodeURIComponent(title)}` +
        `&ep=${encodeURIComponent(target.name || '')}` +
        `&source=${source}&vod=${vod}${isGroup ? '&group=1' : ''}` +
        `&flag=${encodeURIComponent(flag)}&epIndex=${epIndex}&seek=${retrySeek}`,
        { replace: true, state: { episodes: epNav.episodes, epBad, lineWarn } }
      )
    } catch {
      setIsLoading(false)
      setPlayError('重新获取播放地址失败')
    }
  }, [epNav, epIndex, source, flag, title, vod, isGroup, seekTime, lineWarn, navigate])

  const longPressTimer = useRef(null)
  const seekedRef = useRef(false)
  const activeEpRef = useRef(null)

  // 换集要重新定位。seekedRef 挂在组件上，而切集时 PlayerView 不会重新挂载
  // （只有 PlyrPlayer 换了 key），不复位的话第二次之后的 seek 会被「已经 seek
  // 过了」直接跳过 —— 切回第 1 集 URL 里写着 seek=901，画面却从第 0 帧开始。
  // 必须排在下面那个 seek effect 之前：同一次提交里 React 按声明顺序跑 effect。
  useEffect(() => { seekedRef.current = false }, [videoUrl, epIndex, playerKey])

  // 清晰度档位归零：换集、重试都该从最高档重新试起。降档走的是改 videoUrl，
  // 不在这几个依赖里 —— 否则刚降下去又被拉回第一档，在两档之间无限打转。
  useEffect(() => {
    variantIdxRef.current = 0
    setVariantIdx(0)
  }, [epIndex, flag, vod, source, playerKey])

  // Auto-seek to last position
  useEffect(() => {
    if (seekTime <= 0 || seekedRef.current) return

    const doSeek = () => {
      if (seekedRef.current) return
      const video = document.querySelector('video')
      if (!video) {
        setTimeout(doSeek, 500)
        return
      }

      const trySetTime = () => {
        if (seekedRef.current) return
        if (video.duration > 0 && !isNaN(video.duration) && video.readyState >= 2) {
          video.currentTime = Math.min(seekTime, video.duration - 1)
          seekedRef.current = true
        }
      }

      video.addEventListener('loadeddata', trySetTime, { once: true })
      video.addEventListener('canplay', trySetTime, { once: true })
      setTimeout(() => {
        if (!seekedRef.current && video.readyState >= 1) {
          video.currentTime = seekTime
          seekedRef.current = true
        }
      }, 2000)
    }

    const timer = setTimeout(doSeek, 800)
    return () => clearTimeout(timer)
  }, [seekTime, videoUrl, playerKey])

  // Save currentTime periodically
  // 依赖必须带上 epIndex：原来闭包里锁的是首次渲染那一集，切集之后 interval 还在往
  // 历史里写旧集号，于是出现「集号 0、剧集名却是第 2 集」这种对不上的条目 —— 回详情
  // 页点第 1 集就会跳到第 2 集的进度。
  const saveTime = useCallback(() => {
    const video = document.querySelector('video')
    if (video && video.currentTime > 0) {
      store.updateHistoryTime(source, vod, video.currentTime, isGroup, title, epIndex)
    }
  }, [source, vod, isGroup, title, epIndex, store])
  const saveTimeRef = useRef(saveTime)
  saveTimeRef.current = saveTime

  useEffect(() => {
    const id = setInterval(() => saveTimeRef.current(), 5000)
    return () => clearInterval(id)
  }, [saveTime])

  // 只在真正离开播放页时落一次盘。换集时上面那个 effect 只是换闭包，这里不能跟着
  // 走 cleanup —— 那一刻 epIndex 还是上一集，会把 jumpToEpisode 刚写好的新集号改回去。
  useEffect(() => () => { saveTimeRef.current() }, [])

  // 加载中状态：起播前是一整块黑，没有任何反馈。
  // 直接读 video 自己的 readyState，而不是只靠事件 —— 换集时播放器会被整体
  // 重新挂载，事件监听很容易绑到已经被换掉的旧 video 上，结果就是「声音已经
  // 在放、界面还一直转圈」。轮询读状态不会有这个问题。
  useEffect(() => {
    setIsLoading(true)
    setPlayError(null)
    timedOutRef.current = false
    const tick = () => {
      const v = document.querySelector('video')
      // HAVE_CURRENT_DATA(2) 以上说明首帧已经有了
      const ready = !!v && v.readyState >= 2
      setIsLoading(!ready)
      if (ready) {
        retryCountRef.current = 0
        // 超时报过、但后来真起来了 —— 撤掉提示，别让它压在画面上
        if (timedOutRef.current) { timedOutRef.current = false; setPlayError(null) }
      }
    }
    tick()
    const t = setInterval(tick, 400)
    // 兜底：源站地址失效时 hls 可能一直不报错（代理那边还在按超时重试），
    // 界面就永远转「加载中」，连个能点的重试都没有。20 秒还没首帧就摊牌。
    const giveUp = setTimeout(() => {
      const v = document.querySelector('video')
      if (!v || v.readyState < 2) {
        setIsLoading(false)
        timedOutRef.current = true
        setPlayError('加载超时：源站地址可能已失效')
      }
    }, 20000)
    return () => { clearInterval(t); clearTimeout(giveUp) }
  }, [videoUrl, playerKey])

  // 剧集列表：只有拿到它才知道上一集/下一集是哪一集。两个来源：
  //   1. 详情页跳转时通过 router state 直接带过来 —— 零请求，最可靠。
  //   2. 刷新或直连分享链接时没有 state，回退到详情接口。源站的详情接口会
  //      偶发返回空 list（实测同一条 URL 前一秒 14KB、后一秒 45 字节），所以
  //      这里重试几次再放弃，而不是一次拿不到就不显示按钮。
  useEffect(() => {
    const passed = location.state?.episodes
    const passedBad = location.state?.epBad
    if (Array.isArray(passed) && passed.length) {
      setEpNav({ episodes: passed, index: epIndex })
      setEpBad(passedBad && typeof passedBad === 'object' ? passedBad : {})
      setLineWarn(typeof location.state?.lineWarn === 'string' ? location.state.lineWarn : '')
      return
    }
    if (isGroup || !source || !vod || !flag) { setEpNav(null); setEpBad({}); setLineWarn(''); return }

    let alive = true
    const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
    const load = async () => {
      for (let attempt = 0; attempt < 3 && alive; attempt++) {
        if (attempt) await sleep(700 * attempt)
        if (!alive) return
        // force：失败过的空结果会被写进 detailCache，不绕开缓存的话重试没意义
        const detail = await ensureDetail(source, vod, { force: attempt > 0 })
        if (!alive) return
        const group = (detail?.playGroups || []).find((g) => g.flag === flag)
        if (group?.episodes?.length) {
          setEpNav({ episodes: group.episodes, index: epIndex })
          // 刷新/直连进来没有 state，故障标记得自己问一次。后端按播放地址缓存 60 秒，
          // 8 路并发，不阻塞播放，标红是随后到的。
          api.epStatus(source, flag, vod)
            .then((r) => {
              if (!alive || !Array.isArray(r?.status)) return
              const bad = {}
              r.status.forEach((s, i) => {
                if (s === 'bad') bad[i] = true
                else if (s === 'warn') bad[i] = WARN_REASON
              })
              setEpBad(bad)
            })
            .catch(() => {})
          return
        }
      }
      if (alive) setEpNav(null)
    }
    load()
    return () => { alive = false }
  }, [location.state, isGroup, source, vod, flag, epIndex, ensureDetail])

  // 侧边栏一格只有 50 来像素：「第120集」放得下，「预告及花絮_01」这种就被省略号截断了。
  // 按实测宽度等比缩字号（数字和中文宽度不一样，按字符数猜不准），缩到 9px 还放不下
  // 才退回省略号。只回流真正放不下的那几个，195 个按钮不会整体抖。
  const epGridRef = useRef(null)
  useLayoutEffect(() => {
    const grid = epGridRef.current
    if (!grid) return
    const buttons = Array.from(grid.querySelectorAll('button'))
    if (!buttons.length) return
    // 先统一复位再量，免得上一轮缩过的字号污染这一轮的判断
    buttons.forEach((b) => { b.style.fontSize = '12px' })
    const measured = buttons.map((b) => ({ b, cw: b.clientWidth, sw: b.scrollWidth }))
    measured.forEach(({ b, cw, sw }) => {
      if (sw <= cw || cw <= 0) return
      let size = Math.max(9, Math.floor((12 * cw) / sw))
      b.style.fontSize = `${size}px`
      // 字宽不完全等比（省略号、字距），最多再兜 3 档
      for (let i = 0; i < 3 && size > 9 && b.scrollWidth > b.clientWidth; i++) {
        size -= 1
        b.style.fontSize = `${size}px`
      }
      // 缩到底还放不下就保持原样，交给省略号 —— 不能为了塞下把字缩到看不清
      if (b.scrollWidth > b.clientWidth) b.style.fontSize = '12px'
    })
  }, [epNav, epBad, sidebarOpen])

  const jumpToEpisode = useCallback(async (next) => {
    if (!epNav) return
    const target = epNav.episodes[next]
    if (!target || next === epNav.index) return
    try {
      const raw = target.id || target.url
      if (!raw) return
      const payload = await api.sourcePlay(source, flag, raw)
      const url = buildPlayableUrl(payload, raw)
      if (!url) return
      // 换集要把历史的 episodeIndex 一起挪到下一集，否则 updateHistoryTime 还会
      // 拿着上一集的集号继续写，回详情页点第 1 集就会跳到第 2 集的位置。
      // 进度不写 0：先算出目标集自己的位置，切回来时从那儿接着放。
      const hist = findHistoryEntry(store.history, { sourceUid: source, vodId: vod, isGroup, title })
      // 进度按集记，不比对线路 flag：换线路不该让记录失效。
      const seek = store.settings.resumeHistory !== false
        ? resumePosition(hist, next) : 0
      // 再把「当前这一集」的进度写进 epTimes[epIndex]，然后才挪 episodeIndex。
      // 少了这一步就只能靠 5 秒定时器兜底 —— 拖到 15:00 立刻点下一集，
      // 那 5 秒里的进度就丢了，切回来会从上一个 tick 的位置开始。
      saveTimeRef.current()
      store.upsertHistory({
        sourceUid: source, vodId: vod, title,
        flagName: flag, episodeIndex: next,
        episodeName: target.name || '', url,
        ...(isGroup ? { isGroup: true } : {}),
      })
      navigate(
        `/player?url=${encodeURIComponent(url)}` +
        `&title=${encodeURIComponent(title)}` +
        `&ep=${encodeURIComponent(target.name || '')}` +
        `&source=${source}&vod=${vod}${isGroup ? '&group=1' : ''}` +
        `&flag=${encodeURIComponent(flag)}&epIndex=${next}&seek=${seek}`,
        { state: { episodes: epNav.episodes, epBad, lineWarn } }
      )
    } catch {
      message.error('切换剧集失败')
    }
  }, [epNav, source, vod, flag, isGroup, title, store, lineWarn, navigate])

  const gotoEpisode = useCallback(
    (delta) => { if (epNav) jumpToEpisode(epNav.index + delta) },
    [epNav, jumpToEpisode]
  )

  const toggleAutoNext = useCallback((e) => {
    store.updateSettings({ autoNext: e.target.checked })
  }, [store])

  // 放完自动接下一集。换集时 PlyrPlayer 会被整个换掉（key 里有 videoUrl），
  // 原来的监听随旧 video 一起没了，所以要跟着 url 重绑。video 元素是异步建出来
  // 的，绑之前先等它出现。
  useEffect(() => {
    if (!autoNext) return
    let disposed = false
    let detach = null
    const attach = () => {
      if (disposed) return
      const video = document.querySelector('video')
      if (!video) {
        setTimeout(attach, 300)
        return
      }
      const onEnded = () => {
        // 最后一集放完不回头，避免整部循环播放
        if (epNav && epNav.index < epNav.episodes.length - 1) gotoEpisode(1)
      }
      video.addEventListener('ended', onEnded)
      detach = () => video.removeEventListener('ended', onEnded)
    }
    attach()
    return () => {
      disposed = true
      if (detach) detach()
    }
  }, [autoNext, videoUrl, epNav, gotoEpisode])

  // 下载当前集。边下边转是后端的事，前端只负责把这个地址丢给浏览器 —— 直接用
  // <a> 点一下，几百 MB 的流交给浏览器自己落盘，页面不占内存也不卡。
  const handleDownload = useCallback(() => {
    if (!source || !flag) return
    const target = epNav?.episodes?.[epNav.index]
    const token = target?.id || target?.url || ''
    if (!token) {
      message.warning('拿不到当前剧集的下载标识')
      return
    }
    const qs = new URLSearchParams({ flag, id: token, name: [title, episode].filter(Boolean).join(' ') }).toString()
    const a = document.createElement('a')
    a.href = `/api/source/${encodeURIComponent(source)}/download?${qs}`
    a.rel = 'noopener'
    document.body.appendChild(a)
    a.click()
    a.remove()
    message.info('已开始下载，服务端正在转码，请稍候')
  }, [source, flag, title, episode, epNav])

  // 换集时把当前集滚进可视区。只在 index 变了才滚 —— 放在 ref 回调里的话，
  // 上面那个 400ms 的加载轮询每跑一次就会把列表拽回去。
  useEffect(() => {
    activeEpRef.current?.scrollIntoView({ block: 'nearest' })
  }, [epNav?.index])

  const handleBack = useCallback(() => {
    const video = document.querySelector('video')
    if (video && video.currentTime > 0) {
      store.updateHistoryTime(source, vod, video.currentTime, isGroup, title, epIndex)
    }
    if (isGroup) {
      navigate(`/detail?source=${source}&vod=${vod}&group=1`)
    } else if (source && vod) {
      navigate(`/detail?source=${source}&vod=${vod}`)
    } else {
      navigate(-1)
    }
  }, [source, vod, isGroup, title, epIndex, store, navigate])

  // Keyboard shortcuts
  useEffect(() => {
    const handleKeyDown = (e) => {
      if (e.code === 'Space') {
        e.preventDefault()
        const video = document.querySelector('video')
        if (video) {
          if (video.paused) video.play()
          else video.pause()
        }
      }
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [])

  // Long press for speed boost
  const handleMouseDown = useCallback(() => {
    longPressTimer.current = setTimeout(() => {
      const video = document.querySelector('video')
      if (video) {
        video.playbackRate = 3
        setSpeedBoost(true)
        // 松手时浏览器会补一个 click，Plyr 把它当成切换播放/暂停，结果长按
        // 加速完一松手就暂停了。吞掉这一次 click。
        const swallow = (e) => { e.stopPropagation(); e.preventDefault() }
        video.addEventListener('click', swallow, { capture: true, once: true })
        setTimeout(() => video.removeEventListener('click', swallow, { capture: true }), 400)
      }
    }, 500)
  }, [])

  const handleMouseUp = useCallback(() => {
    if (longPressTimer.current) {
      clearTimeout(longPressTimer.current)
      longPressTimer.current = null
    }
    if (speedBoost) {
      const video = document.querySelector('video')
      if (video) video.playbackRate = 1
      setSpeedBoost(false)
    }
  }, [speedBoost])

  useEffect(() => {
    return () => {
      if (longPressTimer.current) clearTimeout(longPressTimer.current)
    }
  }, [])

  // 跳到指定档位。换档就是改 videoUrl —— PlyrPlayer 的 key 里有它，会整个重挂，
  // 比原地换 src 干净（Plyr 的 destroy() 会把 video.src 复位成空串再 load()，
  // 和新建的 hls 抢同一个 video 元素，结果是 MEDIA_ERR_SRC_NOT_SUPPORTED）。
  const gotoVariant = useCallback((list, idx) => {
    const target = epNav?.episodes?.[epIndex]
    const raw = target?.id || target?.url
    if (!source || !flag || !raw || !list || !list[idx]) return false
    variantIdxRef.current = idx
    setVariantIdx(idx)
    navigate(
      `/player?url=${encodeURIComponent(list[idx].url)}` +
      `&title=${encodeURIComponent(title)}` +
      `&ep=${encodeURIComponent(target.name || '')}` +
      `&source=${source}&vod=${vod}${isGroup ? '&group=1' : ''}` +
      `&flag=${encodeURIComponent(flag)}&epIndex=${epIndex}&seek=${seekTime}`,
      { state: { episodes: epNav.episodes, epBad, lineWarn } }
    )
    return true
  }, [epNav, epIndex, source, flag, vod, isGroup, title, seekTime, epBad, lineWarn, navigate])

  // 取本集的档位列表，并对齐到「该从哪一档开始」：记住上次真解出来的那档，
  // 没有就从最低档开始。videoUrl 故意不进依赖 —— 换档正是靠改它实现的，
  // 算进去 effect 会自己触发自己。
  useEffect(() => {
    if (!source || !flag || !epNav) return undefined
    const target = epNav.episodes?.[epIndex]
    const raw = target?.id || target?.url
    if (!raw) return undefined
    const key = `${source}|${flag}|${vod}|${epIndex}|${raw}`
    if (variantsKeyRef.current === key) return undefined
    variantsKeyRef.current = key
    probedKeyRef.current = ''
    let alive = true
    api.sourcePlay(source, flag, raw)
      .then((payload) => {
        if (!alive) return
        const list = playUrlVariants(payload, raw)
        if (!list.length) { setVariants([]); return }
        setVariants(list)
        const stored = readBestVariant(source)
        let start = stored ? list.findIndex((v) => v.label === stored) : -1
        if (start < 0) start = 0
        variantIdxRef.current = start
        setVariantIdx(start)
        if (list[start].url !== videoUrl) gotoVariant(list, start)
      })
      .catch(() => { if (alive) setVariants([]) })
    return () => { alive = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [source, flag, vod, epIndex, epNav, gotoVariant])

  // 逐级往上试解码：从当前档开始一档一档往高清走，试通了就往上换，试不通就停在
  // 当前档。每集只跑一轮（probedKeyRef），换档本身不重跑 —— 否则换上去又试一遍
  // 更高的，来回打转。每集只试到第一个失败为止，省得每集都去拉满三档。
  useEffect(() => {
    const list = variantsRef.current
    const key = variantsKeyRef.current
    if (!list.length || !key || probedKeyRef.current === key) return undefined
    probedKeyRef.current = key
    const start = variantIdxRef.current
    if (start >= list.length - 1) return undefined
    let alive = true
    ;(async () => {
      let best = start
      for (let i = start + 1; i < list.length; i++) {
        const ok = await canDecode(list[i].url)
        if (!alive) return
        if (!ok) break
        best = i
      }
      if (!alive || best === start) return
      writeBestVariant(source, list[best].label)
      gotoVariant(list, best)
    })()
    return () => { alive = false }
  }, [variants, source, gotoVariant])

  // 真的播起来了才把这一档记成默认。只看 loadedmetadata 不够：解不动的那两档
  // 照样能读出时长和分辨率，记下来下次还会默认选它，等于每次都失败一次。
  useEffect(() => {
    const video = document.querySelector('video')
    if (!video || !variants.length) return undefined
    const onCanPlay = () => {
      const list = variantsRef.current
      const current = list[variantIdxRef.current]
      if (current && current.label) writeBestVariant(source, current.label)
      // 网速检测要拿「刚才真播起来的那条地址」当测试对象 —— 测的就该是会卡的那条链路。
      // 只在 canplay 里记：详情页那些没播成的地址存进去，测出来是 404，白误导。
      try {
        localStorage.setItem('playhub:lastPlay', JSON.stringify({ url: videoUrl, t: Date.now() }))
      } catch {
        // 隐私模式/存储写不进去就算了，检测时退回默认测试地址
      }
    }
    video.addEventListener('canplay', onCanPlay)
    if (video.readyState >= 2) onCanPlay()
    return () => video.removeEventListener('canplay', onCanPlay)
  }, [videoUrl, variants, source])

  const selectVariant = useCallback((idx) => {
    const list = variantsRef.current
    if (!list[idx] || idx === variantIdxRef.current) return
    if (gotoVariant(list, idx)) message.info('已切换清晰度')
  }, [gotoVariant])

  // code 3 = MEDIA_ERR_DECODE：地址通、文件也下得下来，是这一档的编码浏览器啃不动
  // （围观·短剧 1080P/720P 在 Chrome 直接 PIPELINE_ERROR_DECODE，480P 才能解）。
  // 后端 probe 只看地址通不通，所以会出现「检测通过了还是放不出来」。
  // 这种情况重试同一档没有意义 —— 往低一档退，退到底了才把错误摊给用户。
  const handlePlayError = useCallback((msg, code) => {
    setIsLoading(false)
    if (code === 3) {
      const list = variantsRef.current
      const current = variantIdxRef.current
      if (current > 0 && gotoVariant(list, current - 1)) {
        message.info('这一档的编码当前浏览器解不了，已退回低一档')
        return
      }
    }
    setPlayError(msg || '播放出错')
  }, [gotoVariant])

  return (
    <motion.div
      variants={pageVariants}
      initial="initial"
      animate="animate"
      exit="exit"
      style={{ background: '#000', height: '100vh', display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
    >
      <div style={{ padding: '12px 16px', display: 'flex', alignItems: 'center', gap: 12, background: 'rgba(0,0,0,0.8)', flexShrink: 0 }}>
        <Button type="text" icon={<ArrowLeftOutlined />} onClick={handleBack} style={{ color: '#fff' }} />
        <div style={{ flex: 1, display: 'flex', alignItems: 'center', minWidth: 0 }}>
          {/* 标题：空间不够时从右边裁掉（minWidth:0 才允许 flex 收缩到比内容窄，
              否则 CJK 最小宽度是一个字，会把整行顶爆）。 */}
          <Text
            style={{
              color: '#fff',
              fontSize: 15,
              fontWeight: 500,
              minWidth: 0,
              overflow: 'hidden',
              textOverflow: 'ellipsis',
              whiteSpace: 'nowrap',
            }}
          >
            {title}
          </Text>
          {/* 集数名最多露 5 个字：有些源的集名是「第165集(国语)未删减版」这种长串，
              不裁会把右边的网速徽章和并发设置一起挤出顶栏。em 跟着它自己的 13px 走，
              5em 正好 5 个汉字。
              flexShrink:0 是给手机留的 —— 窄屏上这一行挤，flex 默认会把它压到
              min-content（CJK 的 min-content = 一个字宽），字就一个一个竖着排下来了。
              锁死不许收缩，宽度只会由 max-width 说了算。 */}
          {episode && (
            <Text
              title={episode}
              style={{
                color: 'rgba(255,255,255,0.7)',
                fontSize: 13,
                marginLeft: 8,
                maxWidth: '5em',
                flexShrink: 0,
                display: 'inline-block',
                verticalAlign: 'bottom',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
            >
              {episode}
            </Text>
          )}
          <NetSpeedBadge read={readNet} />
          <ConcControl />
        </div>
        {source && vod && (
          <Button type="text" icon={<InfoCircleOutlined />} onClick={handleBack} style={{ color: 'rgba(255,255,255,0.7)' }}>
            详情
          </Button>
        )}
        {epNav && epNav.episodes.length > 1 && (
          <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
            <Button
              size="small"
              icon={<LeftOutlined />}
              disabled={epNav.index <= 0}
              onClick={() => gotoEpisode(-1)}
              style={{ color: '#fff', background: 'rgba(255,255,255,0.12)', border: 'none' }}
            >
              上一集
            </Button>
            <Text style={{ color: 'rgba(255,255,255,0.65)', fontSize: 12, fontVariantNumeric: 'tabular-nums' }}>
              {epNav.index + 1} / {epNav.episodes.length}
            </Text>
            <Button
              size="small"
              disabled={epNav.index >= epNav.episodes.length - 1}
              onClick={() => gotoEpisode(1)}
              style={{ color: '#fff', background: 'rgba(255,255,255,0.12)', border: 'none' }}
            >
              下一集
              <RightOutlined />
            </Button>
            <Checkbox
              checked={autoNext}
              onChange={toggleAutoNext}
              style={{ color: 'rgba(255,255,255,0.75)', fontSize: 12, marginLeft: 6, whiteSpace: 'nowrap' }}
            >
              连播
            </Checkbox>
          </div>
        )}
        {source && vod && (
          <Checkbox
            checked={resumeHistory}
            onChange={toggleResume}
            style={{ color: 'rgba(255,255,255,0.75)', fontSize: 12, whiteSpace: 'nowrap' }}
          >
            续播
          </Checkbox>
        )}
      </div>

      <div style={{ flex: 1, display: 'flex', gap: 16, padding: 16, overflow: 'hidden', minHeight: 0 }}>
        <div
          style={{ flex: 1, minWidth: 0, display: 'flex', alignItems: 'center', justifyContent: 'center' }}
          onMouseDown={handleMouseDown}
          onMouseUp={handleMouseUp}
          onMouseLeave={handleMouseUp}
          onTouchStart={handleMouseDown}
          onTouchEnd={handleMouseUp}
        >
          {videoUrl ? (
            <div
              style={{
                position: 'relative',
                width: '100%',
                // 16:9 的播放器按宽度算出来的高度会超出视口，把 Plyr 的控制条
                // 顶到折叠线以下（全屏/音量/倍速按钮全看不见）。这里让宽度跟着
                // 可用高度走，保证 16:9 的画面整体放得下。
                maxWidth: 'min(1200px, calc((100vh - 190px) * 16 / 9))',
              }}
            >
            <PlyrPlayer
              // 换集时换掉整个组件：Plyr 的 destroy() 会把 video.src 复位成空串
              // 再 load()，和新建的 hls 抢同一个 video 元素，结果是
              // MEDIA_ERR_SRC_NOT_SUPPORTED、画面卡住不动。重新挂载最干净。
              key={`${playerKey}:${videoUrl}`}
              url={videoUrl}
              onError={handlePlayError}
              variants={variants}
              activeVariantIndex={variantIdx}
              onSelectVariant={selectVariant}
              onDownload={handleDownload}
              onNetStats={pushNet}
              style={{ borderRadius: 12, overflow: 'hidden' }}
            />
            {playError && (
              <div
                style={{
                  position: 'absolute',
                  inset: 0,
                  display: 'flex',
                  flexDirection: 'column',
                  alignItems: 'center',
                  justifyContent: 'center',
                  gap: 12,
                  background: 'rgba(0,0,0,0.72)',
                  borderRadius: 12,
                  zIndex: 9,
                }}
              >
                <Text style={{ color: '#ff7875', fontSize: 15 }}>{playError}</Text>
                <Button
                  size="small"
                  onClick={handleRetry}
                  style={{ color: '#fff', background: 'rgba(255,255,255,0.16)', border: 'none' }}
                >
                  重试
                </Button>
              </div>
            )}
            {isLoading && !playError && (
              <div
                style={{
                  position: 'absolute',
                  inset: 0,
                  display: 'flex',
                  flexDirection: 'column',
                  alignItems: 'center',
                  justifyContent: 'center',
                  gap: 12,
                  background: 'rgba(0,0,0,0.55)',
                  borderRadius: 12,
                  zIndex: 9,
                  pointerEvents: 'none',
                }}
              >
                <Spin size="large" />
                <Text style={{ color: 'rgba(255,255,255,0.8)', fontSize: 13 }}>加载中…</Text>
              </div>
            )}
            {speedBoost && (
              <div style={{
                position: 'absolute',
                top: 16,
                right: 16,
                background: 'rgba(255, 77, 79, 0.9)',
                color: '#fff',
                padding: '6px 16px',
                borderRadius: 8,
                fontSize: 14,
                fontWeight: 600,
                zIndex: 10,
              }}>
                3x 倍速
              </div>
            )}
          </div>
        ) : (
          <Text style={{ color: '#fff' }}>无可用播放地址</Text>
        )}
        </div>

        {epNav && epNav.episodes.length > 1 && (
          sidebarOpen ? (
            <aside
              style={{
                width: 260,
                flexShrink: 0,
                display: 'flex',
                flexDirection: 'column',
                minHeight: 0,
                background: 'rgba(255,255,255,0.04)',
                borderRadius: 12,
                padding: '12px 10px',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 10, padding: '0 4px' }}>
                <Text style={{ color: '#fff', fontSize: 14, fontWeight: 600 }}>选集</Text>
                <div style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                  <Text style={{ color: 'rgba(255,255,255,0.45)', fontSize: 12 }}>共 {epNav.episodes.length} 集</Text>
                  {lineWarn && (
                    <Text title={lineWarn} style={{ color: '#ff9c96', fontSize: 12 }}>
                      <WarningOutlined style={{ marginRight: 2 }} />疑似占位片
                    </Text>
                  )}
                  <Button
                    size="small"
                    type="text"
                    icon={<MenuFoldOutlined />}
                    title="收起选集"
                    onClick={() => setSidebarOpen(false)}
                    style={{ color: 'rgba(255,255,255,0.55)', width: 24, padding: 0 }}
                  />
                </div>
              </div>
              <div ref={epGridRef} style={{ overflowY: 'auto', display: 'grid', gridTemplateColumns: 'repeat(4, 1fr)', gap: 8, padding: '0 4px' }}>
                {epNav.episodes.map((ep, i) => {
                  const active = i === epNav.index
                  // 故障/可疑的集标红，但照常可点 —— 和详情页一致，颜色区分而不是禁用
                  const mark = epBad[i]
                  const dead = !!mark || !!lineWarn
                  const why = lineWarn || (typeof mark === 'string' ? mark : '源站故障')
                  return (
                    <button
                      key={i}
                      onClick={() => jumpToEpisode(i)}
                      title={dead ? `${ep.name}（${why}）` : ep.name}
                      ref={active ? activeEpRef : undefined}
                      style={{
                        // outline 而不是 border：不改变盒子尺寸，195 个按钮不会整体抖一下
                        outline: dead ? '1px solid rgba(255,77,79,0.55)' : 'none',
                        outlineOffset: '-1px',
                        cursor: 'pointer',
                        borderRadius: 8,
                        // 定高 + flex 居中：先保证文字在框正中，再由下面的 useLayoutEffect 缩字号
                        boxSizing: 'border-box',
                        height: 30,
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'center',
                        lineHeight: 1.2,
                        padding: '0 4px',
                        fontSize: 12,
                        color: dead ? '#ff9c96' : (active ? '#fff' : 'rgba(255,255,255,0.75)'),
                        background: dead
                          ? 'rgba(255,77,79,0.22)'
                          : (active ? '#1677ff' : 'rgba(255,255,255,0.08)'),
                        boxShadow: active && dead ? '0 0 0 2px rgba(255,77,79,0.75)' : undefined,
                        fontVariantNumeric: 'tabular-nums',
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                      }}
                    >
                      {ep.name}
                    </button>
                  )
                })}
              </div>
            </aside>
          ) : (
            // 收起后留一条窄轨，随时能展开
            <div
              style={{
                width: 40,
                flexShrink: 0,
                display: 'flex',
                alignItems: 'flex-start',
                justifyContent: 'center',
                paddingTop: 8,
                background: 'rgba(255,255,255,0.04)',
                borderRadius: 12,
              }}
            >
              <Button
                type="text"
                icon={<MenuUnfoldOutlined />}
                title="展开选集"
                onClick={() => setSidebarOpen(true)}
                style={{ color: 'rgba(255,255,255,0.55)', width: 32, padding: 0 }}
              />
            </div>
          )
        )}
      </div>

      <div style={{ padding: '8px 16px', background: 'rgba(0,0,0,0.6)', textAlign: 'center', flexShrink: 0 }}>
        <Text style={{ color: 'rgba(255,255,255,0.5)', fontSize: 12 }}>
          长按屏幕加速播放 · 空格键暂停/播放
        </Text>
      </div>
    </motion.div>
  )
}
