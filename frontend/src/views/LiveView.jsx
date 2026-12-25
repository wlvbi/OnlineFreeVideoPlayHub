import React, { useEffect, useState, useCallback, useRef } from 'react'
import { Typography, Button, Empty, Spin, Tag, Space, message, Progress } from 'antd'
import { VideoCameraOutlined, ReloadOutlined, SoundOutlined, WarningOutlined, ClockCircleOutlined } from '@ant-design/icons'
import { motion } from 'framer-motion'
import { useStore } from '../stores/useStore'
import PlyrPlayer from '../components/PlyrPlayer'
import { toProxiedUrl } from '../utils'
import * as api from '../api'

const { Title, Text } = Typography

const pageVariants = {
  initial: { opacity: 0, y: 16 },
  animate: { opacity: 1, y: 0, transition: { duration: 0.35, ease: [0.4, 0, 0.2, 1] } },
  exit: { opacity: 0, y: -8, transition: { duration: 0.2 } },
}

function formatClock(ts) {
  if (!ts) return '--:--'
  const d = new Date(Number(ts) || ts)
  return d.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false })
}

function getCurrentProgramme(programmes) {
  if (!programmes?.length) return null
  const now = Date.now()
  return programmes.find((p) => {
    const start = new Date(p.start).getTime()
    const end = new Date(p.end).getTime()
    return now >= start && now <= end
  }) || null
}

function getNextProgramme(programmes) {
  if (!programmes?.length) return null
  const now = Date.now()
  return programmes.find((p) => new Date(p.start).getTime() > now) || null
}

function getVisibleProgrammes(programmes) {
  if (!programmes?.length) return []
  const now = Date.now()
  const idx = programmes.findIndex((p) => new Date(p.end).getTime() > now)
  const start = idx > 1 ? idx - 1 : Math.max(idx, 0)
  return programmes.slice(start, start + 10)
}

function programmeState(p) {
  const now = Date.now()
  const start = new Date(p.start).getTime()
  const end = new Date(p.end).getTime()
  if (start <= now && end > now) return 'live'
  if (start > now) return 'upcoming'
  return 'past'
}

// 直播清单和分片几乎都不带 Access-Control-Allow-Origin，hls.js 跨源取会全挂在
// 「加载中」。统一走 OnlineFreeVideoPlayHub 的 /proxy：后端拉清单时会把里面每个分片也改写成
// /proxy?url=…，分片就变成同源请求了。
// 有些源的地址没有 .m3u8 后缀（php?id=cctv1 这种），toProxiedUrl 的 auto 规则认不出来，
// 这里直接补上代理；同时带上 type=hls，让 PlyrPlayer 走 hls.js 而不是 video.src。
function livePlayUrl(raw) {
  const u = String(raw || '')
  // 央视频官方源：m3u 里写 ysp:cctv1 这种引用，实际地址每次由后端现换（带票）。
  // 它不是 http 开头，上面的规则认不出来，这里单独送到 /proxy 并标明走 hls.js。
  if (/^ysp:/i.test(u)) {
    return `/proxy?url=${encodeURIComponent(u)}&type=hls`
  }
  if (!/^https?:\/\//i.test(u)) return u
  // 明确是渐进式下载的（mp4/flv）别硬套 HLS 清单改写
  if (/\.(mp4|flv|mkv)(\?|$)/i.test(u)) return u
  const proxied = toProxiedUrl(u)
  const target = proxied.indexOf('/proxy?') === 0 ? proxied : `/proxy?url=${encodeURIComponent(u)}`
  return target.indexOf('type=') >= 0 ? target : `${target}&type=hls`
}

export default function LiveView() {
  const store = useStore()
  const { liveChannels, liveGroups, currentLiveChannelId, currentLiveSourceIndex, settings } = store
  const [loading, setLoading] = useState(false)
  const [selectedGroup, setSelectedGroup] = useState('')
  const [playerFailed, setPlayerFailed] = useState(false)
  const [streamReady, setStreamReady] = useState(false)
  // 每条源的体检结果：index -> { ok, reason }。清单 200 但**最新分片** 502/404 的源
  // 探活会过、播到缓冲耗尽才断，所以这里必须按「清单 + 最新分片」一起判。
  const [srcHealth, setSrcHealth] = useState({})
  // 换源的回调要读体检结果，但回调挂在各种 effect 里，state 会过期 —— 走 ref。
  const srcHealthRef = useRef({})
  srcHealthRef.current = srcHealth
  const [now, setNow] = useState(Date.now())
  const failoverTimer = useRef(null)
  // 闭包里直接读 streamReady 拿到的永远是建 effect 那一刻的值，判断「起了播没有」
  // 必须走 ref
  const streamReadyRef = useRef(false)
  // 这两个每渲染都会变（useStore 无 selector 返回整份状态、换源会改索引），
  // 直接放进体检 effect 的依赖里会让它每秒重跑一次，setSrcHealth({}) 把结果冲掉，
  // 按钮永远停在「正在探测…」。体检只该在换频道时跑，值从 ref 里读。
  const srcIndexRef = useRef(currentLiveSourceIndex)
  srcIndexRef.current = currentLiveSourceIndex
  const storeRef = useRef(store)
  storeRef.current = store

  const handleLoad = useCallback(async () => {
    const url = settings.liveSourceUrl
    if (!url) { message.warning('请先在设置中配置直播源地址'); return }
    setLoading(true)
    try {
      const count = await store.loadLiveData(url, settings.liveEpgUrl)
      message.success(`直播源已刷新：${count} 个频道`)
    } catch (err) { message.error('加载直播源失败：' + (err?.message || err)) }
    finally { setLoading(false) }
  }, [settings.liveSourceUrl, settings.liveEpgUrl, store])

  // 依赖 liveSourceUrl：默认直播地址是 bootstrap 里从配置的 lives 异步补上的，
  // 冷启动直接开 #/live 时这里拿的还是空串，写死 [] 会永远不加载。
  useEffect(() => { if (liveChannels.length === 0 && settings.liveSourceUrl) handleLoad() }, [settings.liveSourceUrl])

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 30000)
    return () => clearInterval(timer)
  }, [])

  const currentChannel = liveChannels.find((c) => c.id === currentLiveChannelId)
  const currentSource = currentChannel?.sources?.[currentLiveSourceIndex]
  const programmes = currentChannel?.programmes || []
  const currentProgramme = getCurrentProgramme(programmes)
  const nextProgramme = getNextProgramme(programmes)
  const visibleProgrammes = getVisibleProgrammes(programmes)

  const progressPercent = currentProgramme ? (() => {
    const start = new Date(currentProgramme.start).getTime()
    const end = new Date(currentProgramme.end).getTime()
    if (end <= start) return 0
    return Math.min(100, Math.max(0, Math.round(((now - start) / (end - start)) * 100)))
  })() : 0

  // 换源：优先跳到已知可用的，其次没探过的，最后才轮到已知坏的。
  // 原来 selectNextLiveSource 是无脑 +1，会一头扎进刚标红的源，然后
  // 「当前源响应超时 → 所有源均无法播放」来回打转。
  const switchSource = useCallback(() => {
    const ch = liveChannels.find((c) => c.id === currentLiveChannelId)
    const srcs = ch?.sources || []
    if (srcs.length < 2) return false
    const cur = srcIndexRef.current
    const health = srcHealthRef.current
    const rank = (i) => (health[i]?.ok === true ? 0 : (health[i]?.ok === false ? 2 : 1))
    const next = srcs.map((_, i) => i)
      .filter((i) => i !== cur)
      .sort((a, b) => rank(a) - rank(b))[0]
    if (next === undefined) return false
    storeRef.current.selectLiveSource(next)
    return true
  }, [liveChannels, currentLiveChannelId])

  const markSrcBad = useCallback((idx, r) => {
    setSrcHealth((prev) => ({
      ...prev,
      [idx]: { ok: false, reason: (r && (r.reason || r.segmentStatus)) || '最新分片异常' },
    }))
  }, [])

  // 设置里把「源异常自动切换」关掉之后的统一出口：只标红 + 提示一次，绝不切走。
  // 看门狗每 2 秒查一轮，不去重的话 toast 会一直刷屏，反而把真正的报错盖掉。
  const noSwitchWarnedRef = useRef('')
  const notifyNoSwitch = useCallback((why) => {
    if (noSwitchWarnedRef.current === why) return
    noSwitchWarnedRef.current = why
    message.warning(why + '（自动切换已关闭，可在设置里打开）')
  }, [])
  // 手动读设置：回调挂在各种 effect 里，闭包里的 settings 会过期
  const autoSwitchOn = useCallback(() => storeRef.current.settings.autoSwitchSource !== false, [])

  // 换频道时把整条线路挨个探一遍：给按钮标红，同时把起播源换成第一条真能用的。
  // 不探的话，坏源会一直当默认源，用户看到的就是「点了没反应 / 播一会就断」。
  useEffect(() => {
    const ch = liveChannels.find((c) => c.id === currentLiveChannelId)
    const srcs = ch?.sources || []
    setSrcHealth({})
    if (!srcs.length) return undefined
    let alive = true
    const probeOne = (s, i) => api.liveHealth(s.url)
      .then((r) => ({ i, ok: !!(r && r.ok), reason: (r && (r.reason || r.segmentStatus)) || '' }))
      .catch(() => ({ i, ok: false, reason: '探测失败' }))
    // 超过 5 条基本轮不到，探了也是白花钱
    Promise.all(srcs.slice(0, 5).map(probeOne)).then((list) => {
      if (!alive) return
      const map = {}
      list.forEach((x) => { map[x.i] = { ok: x.ok, reason: x.reason } })
      setSrcHealth(map)
      // 默认源（index 0）是坏的、又还有能用的 → 立刻切过去，别等 4 秒超时。
      // 用户手动点过的源不强行切走，标红提醒就够了，想试让他试。
      if (srcIndexRef.current !== 0 || map[0]?.ok !== false) return
      if (!autoSwitchOn()) {
        notifyNoSwitch('默认源最新分片异常')
        return
      }
      const good = list.find((x) => x.ok)
      if (good) {
        storeRef.current.selectLiveSource(good.i)
        message.warning('默认源最新分片异常，已切到能用的源')
      }
    })
    return () => { alive = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [currentLiveChannelId, liveChannels])

  useEffect(() => {
    setPlayerFailed(false)
    setStreamReady(false)
    streamReadyRef.current = false
    // 换了频道/源就重新给一次提示机会，别把上一条源的提示去重带过来
    noSwitchWarnedRef.current = ''
    if (failoverTimer.current) { clearTimeout(failoverTimer.current); failoverTimer.current = null }
    const url = currentSource?.url
    if (!url) return undefined
    let cancelled = false

    // 起播前先让后端判一次：源是死的（清单 404 / 最新分片 502）立刻换下一条，
    // 别让前端干等 12 秒超时 —— 后端能判断的就不该让前端猜。
    // 后端说还活着就继续等，交给下面的超时兜底。
    const probeTimer = setTimeout(() => {
      if (cancelled || streamReadyRef.current) return
      api.liveHealth(url)
        .then((r) => {
          if (cancelled || !r) return
          if (!r.ok) markSrcBad(currentLiveSourceIndex, r)
          if (streamReadyRef.current || r.ok) return
          if (!autoSwitchOn()) {
            notifyNoSwitch('这条源已失效（' + (r.reason || r.segmentStatus || '未知') + '）')
            return
          }
          const switched = switchSource()
          if (switched) {
            message.warning('这条源已失效（' + (r.reason || r.segmentStatus || '未知') + '），已换到下一条')
          } else {
            setPlayerFailed(true)
            message.error('所有源均无法播放')
          }
        })
        .catch(() => {})
    }, 4000)

    // 兜底：后端说活着但 15 秒还没起播（浏览器侧 CORS / 编码问题后端复现不了）
    failoverTimer.current = setTimeout(() => {
      if (cancelled || streamReadyRef.current) return
      if (!autoSwitchOn()) { notifyNoSwitch('当前源 15 秒还没起播'); return }
      const switched = switchSource()
      if (switched) message.warning('当前源响应超时，已自动切换')
      else { setPlayerFailed(true); message.error('所有源均无法播放') }
    }, 15000)

    return () => {
      cancelled = true
      clearTimeout(probeTimer)
      if (failoverTimer.current) { clearTimeout(failoverTimer.current); failoverTimer.current = null }
    }
  }, [currentLiveChannelId, currentLiveSourceIndex, currentSource?.url, store, switchSource])

  const handlePlayerReady = useCallback(() => {
    setStreamReady(true)
    streamReadyRef.current = true
    if (failoverTimer.current) { clearTimeout(failoverTimer.current); failoverTimer.current = null }
  }, [])

  const handlePlayerError = useCallback(() => {
    setStreamReady(false)
    if (failoverTimer.current) { clearTimeout(failoverTimer.current); failoverTimer.current = null }
    if (!autoSwitchOn()) { notifyNoSwitch('当前源播放出错'); return }
    const switched = switchSource()
    if (switched) { message.warning('当前源不可播放，已自动切换'); setPlayerFailed(false) }
    else { setPlayerFailed(true); message.error('当前频道的可用源都播放失败了') }
  }, [store, switchSource, autoSwitchOn, notifyNoSwitch])

  // 播着播着冻住是常态：中转站的**最新**分片时不时 502，hls.js 取不到就停在那儿，
  // 既不抛 error 也不推进进度 —— handlePlayerError 抓不到，上面那个 12 秒计时器
  // 只管起播阶段，起了播就撤了。实测卡住时 currentTime 冻在 3.8s、buffered 冻在
  // 19.99s（正好前两条分片的时长），6 秒内一个分片请求都不再发。
  // 所以再补一层看门狗：先让**后端**按播放器同一条链路重放清单 + 最新分片，
  // 真是 502 才换源；后端说还活着就只是缓冲慢，别为一次抖动乱切。
  // 用户自己点暂停的不能碰 —— 手点出来的 pause 是可信事件，播放器自己停的不可信。
  const stallRef = useRef({ lastT: -1, lastAt: 0, checking: false, alive: 0, userPaused: false, stopped: false })
  useEffect(() => {
    stallRef.current = { lastT: -1, lastAt: 0, checking: false, alive: 0, userPaused: false, stopped: false }
    if (!currentSource?.url || playerFailed) return undefined

    const findVideo = () => document.querySelector('video')
    const onPause = (e) => { if (e.isTrusted) stallRef.current.userPaused = true }
    const onPlay = () => { stallRef.current.userPaused = false }
    findVideo()?.addEventListener('pause', onPause)
    findVideo()?.addEventListener('play', onPlay)

    const id = setInterval(() => {
      const v = findVideo()
      if (!v) return
      const s = stallRef.current
      if (s.userPaused || s.stopped) return
      const now = Date.now()

      // 直播不该有 ended。上游清单一旦冻住（刷新失败还继续发旧清单），hls.js 发现
      // 媒体序列不再推进，就把流判成点播 —— 时长变成那 17 秒，放完就 ended。原来这里是
      // `if (v.ended) return`，看门狗从此每次都跳过，于是卡在 00:16/00:16，
      // 不报错、不标红、也不换源，正是最难查的那种死法。
      if (v.ended) {
        s.stopped = true
        handlePlayerError()
        return
      }

      if (v.currentTime > s.lastT + 0.3) {
        s.lastT = v.currentTime
        s.lastAt = now
        s.alive = 0
        return
      }
      if (s.lastT < 0) { s.lastT = v.currentTime; s.lastAt = now; return }
      if (now - s.lastAt < 5000 || s.checking) return
      s.lastAt = now

      s.checking = true
      api.liveHealth(currentSource.url)
        .then((r) => {
          s.checking = false
          if (r && r.ok) {
            // 源还活着，只是这一下没跟上：多给几轮，别为一次抖动就换源
            s.alive += 1
            if (s.alive < 3) return
          } else if (r) {
            markSrcBad(currentLiveSourceIndex, r)
          }
          if (!autoSwitchOn()) {
            const why = r && !r.ok ? ('（' + (r.reason || r.segmentStatus || '未知') + '）') : ''
            notifyNoSwitch('当前源' + (r && r.ok ? '跟不上' : '已失效') + why)
            return
          }
          const switched = switchSource()
          if (switched) {
            s.alive = 0
            const why = r && !r.ok ? ('（' + (r.reason || r.segmentStatus || '未知') + '）') : ''
            message.warning('当前源' + (r && r.ok ? '跟不上' : '已失效') + why + '，已自动切换')
          } else {
            setPlayerFailed(true)
            message.error('所有源均无法播放')
          }
        })
        .catch(() => { s.checking = false })
    }, 2000)

    return () => {
      clearInterval(id)
      const v = findVideo()
      v?.removeEventListener('pause', onPause)
      v?.removeEventListener('play', onPlay)
    }
  }, [currentLiveChannelId, currentLiveSourceIndex, playerFailed, currentSource?.url, store, switchSource, autoSwitchOn, notifyNoSwitch, handlePlayerError])

  const filteredChannels = selectedGroup ? liveChannels.filter((c) => c.group === selectedGroup) : liveChannels

  if (!settings.liveSourceUrl) {
    return (
      <motion.div variants={pageVariants} initial="initial" animate="animate" exit="exit" style={{ padding: '24px', maxWidth: 1400, margin: '0 auto' }}>
        <div style={{ background: '#fff', borderRadius: 20, padding: '60px 32px', textAlign: 'center', border: '1px solid #f0f0f0' }}>
          <VideoCameraOutlined style={{ fontSize: 48, color: '#d9d9d9', marginBottom: 16 }} />
          <Title level={4} style={{ color: '#999' }}>未配置直播源</Title>
          <Text type="secondary">请在设置中添加 M3U 直播源地址</Text>
        </div>
      </motion.div>
    )
  }

  return (
    <motion.div variants={pageVariants} initial="initial" animate="animate" exit="exit" style={{ padding: '24px', maxWidth: 1400, margin: '0 auto' }}>
      <div style={{ background: '#fff', borderRadius: 20, padding: '20px 24px', marginBottom: 20, border: '1px solid #f0f0f0', display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <VideoCameraOutlined style={{ fontSize: 24, color: '#1677ff' }} />
          <div>
            <Title level={4} style={{ margin: 0 }}>电视直播</Title>
            <Text type="secondary" style={{ fontSize: 13 }}>{liveChannels.length} 个频道 · {liveGroups.length} 个分组</Text>
          </div>
        </div>
        <Button icon={<ReloadOutlined />} onClick={handleLoad} loading={loading}>刷新</Button>
      </div>

      {loading && liveChannels.length === 0 ? (
        <div style={{ textAlign: 'center', padding: '80px 0' }}><Spin size="large" /><Text style={{ display: 'block', marginTop: 16, color: '#999' }}>加载中...</Text></div>
      ) : liveChannels.length === 0 ? (
        <Empty description="暂无频道" />
      ) : (
        <div style={{ display: 'flex', gap: 20, flexWrap: 'wrap' }}>
          {/* Channel List */}
          <div style={{ flex: '0 0 300px', background: '#fff', borderRadius: 16, border: '1px solid #f0f0f0', overflow: 'hidden', maxHeight: 'calc(100vh - 200px)', display: 'flex', flexDirection: 'column' }}>
            {liveGroups.length > 0 && (
              <div style={{ padding: '12px 16px', borderBottom: '1px solid #f0f0f0', display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                <Tag color={!selectedGroup ? 'blue' : 'default'} style={{ cursor: 'pointer', borderRadius: 6 }} onClick={() => setSelectedGroup('')}>全部</Tag>
                {liveGroups.map((g) => (
                  <Tag key={g.name} color={selectedGroup === g.name ? 'blue' : 'default'} style={{ cursor: 'pointer', borderRadius: 6 }} onClick={() => setSelectedGroup(g.name)}>{g.name} ({g.count})</Tag>
                ))}
              </div>
            )}
            <div style={{ flex: 1, overflow: 'auto' }}>
              {filteredChannels.map((ch) => {
                const prog = getCurrentProgramme(ch.programmes)
                return (
                  <div key={ch.id} onClick={() => store.selectLiveChannel(ch.id)} style={{ padding: '12px 16px', cursor: 'pointer', borderBottom: '1px solid #f0f0f0', background: currentLiveChannelId === ch.id ? '#e6f4ff' : 'transparent', transition: 'all 0.2s ease', display: 'flex', alignItems: 'center', gap: 12 }}>
                    <div style={{ width: 36, height: 36, borderRadius: 10, background: currentLiveChannelId === ch.id ? '#1677ff' : '#f5f5f5', display: 'flex', alignItems: 'center', justifyContent: 'center', flexShrink: 0 }}>
                      <SoundOutlined style={{ fontSize: 16, color: currentLiveChannelId === ch.id ? '#fff' : '#999' }} />
                    </div>
                    <div style={{ flex: 1, minWidth: 0 }}>
                      <Text strong={currentLiveChannelId === ch.id} style={{ display: 'block', color: currentLiveChannelId === ch.id ? '#1677ff' : '#333', fontSize: 14 }}>{ch.name}</Text>
                      <Text type="secondary" style={{ fontSize: 12 }} ellipsis>{ch.group}{ch.sources?.length > 1 && ` · ${ch.sources.length}源`}{prog && ` · ${prog.title}`}</Text>
                    </div>
                  </div>
                )
              })}
            </div>
          </div>

          {/* Player + EPG */}
          <div style={{ flex: 1, minWidth: 0 }}>
            {currentChannel && currentSource?.url && !playerFailed ? (
              <PlyrPlayer key={`${currentLiveChannelId}-${currentLiveSourceIndex}`} isLive url={livePlayUrl(currentSource.url)} onError={handlePlayerError} onReady={handlePlayerReady} style={{ borderRadius: 16, overflow: 'hidden' }} />
            ) : currentChannel && playerFailed ? (
              <div style={{ background: '#fff2f0', borderRadius: 16, aspectRatio: '16/9', display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center', gap: 12, border: '1px solid #ffccc7' }}>
                <WarningOutlined style={{ fontSize: 40, color: '#ff4d4f' }} />
                <Text style={{ fontSize: 16, color: '#ff4d4f' }}>所有源均无法播放</Text>
                <Button onClick={() => { setPlayerFailed(false); store.selectLiveSource(0) }}>重试</Button>
              </div>
            ) : (
              <div style={{ background: '#f5f5f5', borderRadius: 16, aspectRatio: '16/9', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
                <Empty description="选择频道开始观看" />
              </div>
            )}

            {/* Source Switcher */}
            {currentChannel && currentChannel.sources?.length > 1 && (
              <div style={{ background: '#fff', borderRadius: 12, marginTop: 12, padding: '12px 16px', border: '1px solid #f0f0f0', display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                <Text style={{ fontSize: 13, color: '#666', marginRight: 4 }}>频道源:</Text>
                {currentChannel.sources.map((src, i) => {
                  const h = srcHealth[i]
                  const bad = !!h && h.ok === false
                  const good = !!h && h.ok === true
                  const why = bad
                    ? (String(h.reason || '').indexOf('清单') === 0
                        ? `这条源的清单取不到（${h.reason}），换台/刷新才会好，尽量别用`
                        : `这条源的最新分片异常（${h.reason || '未知'}），播一会就会断，尽量别用`)
                    : (good ? '清单和最新分片都正常' : '正在探测…')
                  return (
                    <Button
                      key={i}
                      type={currentLiveSourceIndex === i ? 'primary' : 'default'}
                      danger={bad}
                      size="small"
                      title={why}
                      onClick={() => { store.selectLiveSource(i); setPlayerFailed(false) }}
                      style={{
                        borderRadius: 6,
                        // 选中的那条用 primary 底色，标红靠 danger + 边框，别把选中态糊掉
                        ...(bad && currentLiveSourceIndex !== i
                          ? { color: '#ff4d4f', borderColor: '#ffa39e', background: '#fff1f0' }
                          : {}),
                      }}
                    >
                      {src.label || `源${i + 1}`}
                      {bad && <WarningOutlined style={{ marginLeft: 4 }} />}
                    </Button>
                  )
                })}
                {Object.values(srcHealth).some((h) => h && h.ok === false) ? (
                  <Text style={{ fontSize: 11, color: '#ff4d4f', marginLeft: 'auto' }}>
                    <WarningOutlined style={{ marginRight: 3 }} />标红的源最新分片异常，尽量别用
                  </Text>
                ) : (
                  <Text type="secondary" style={{ fontSize: 11, marginLeft: 'auto' }}>失败会自动换到下一源</Text>
                )}
              </div>
            )}

            {/* Now Playing */}
            {currentChannel && (
              <div style={{ background: '#fff', borderRadius: 16, marginTop: 12, padding: '16px 20px', border: '1px solid #f0f0f0' }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8 }}>
                  <Title level={5} style={{ margin: 0 }}>{currentChannel.name}</Title>
                  <Tag color="blue">{currentChannel.group}</Tag>
                </div>

                {currentProgramme && (
                  <div style={{ marginBottom: 12, padding: '10px 14px', background: '#f6ffed', borderRadius: 10, border: '1px solid #b7eb8f' }}>
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 6 }}>
                      <Text style={{ fontSize: 14, color: '#52c41a', fontWeight: 600 }}>
                        <ClockCircleOutlined style={{ marginRight: 6 }} />
                        {currentProgramme.title}
                      </Text>
                      <Text type="secondary" style={{ fontSize: 12 }}>{formatClock(currentProgramme.start)} - {formatClock(currentProgramme.end)}</Text>
                    </div>
                    <Progress percent={progressPercent} strokeColor="#52c41a" size="small" showInfo={false} />
                    {currentProgramme.desc && <Text type="secondary" style={{ display: 'block', fontSize: 12, marginTop: 6 }}>{currentProgramme.desc}</Text>}
                  </div>
                )}

                {nextProgramme && (
                  <div style={{ padding: '8px 12px', background: '#f0f5ff', borderRadius: 8, marginBottom: 12 }}>
                    <Text style={{ fontSize: 13, color: '#1677ff' }}>下一档: {nextProgramme.title}</Text>
                    <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>{formatClock(nextProgramme.start)} - {formatClock(nextProgramme.end)}</Text>
                  </div>
                )}
              </div>
            )}

            {/* EPG Timeline */}
            {visibleProgrammes.length > 0 && (
              <div style={{ background: '#fff', borderRadius: 16, marginTop: 12, padding: '16px 20px', border: '1px solid #f0f0f0' }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 12 }}>
                  <Title level={5} style={{ margin: 0 }}>节目单</Title>
                  <Tag color={settings.liveEpgUrl ? 'green' : 'default'}>{settings.liveEpgUrl ? 'EPG 已接入' : '未配置 EPG'}</Tag>
                </div>
                <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  {visibleProgrammes.map((p, i) => {
                    const state = programmeState(p)
                    return (
                      <div key={i} style={{ display: 'flex', gap: 12, padding: '10px 12px', borderRadius: 10, background: state === 'live' ? '#f6ffed' : state === 'upcoming' ? '#f0f5ff' : '#fafafa', border: state === 'live' ? '1px solid #b7eb8f' : '1px solid transparent' }}>
                        <div style={{ width: 100, flexShrink: 0, textAlign: 'right' }}>
                          <Text strong style={{ fontSize: 13, color: state === 'live' ? '#52c41a' : state === 'upcoming' ? '#1677ff' : '#999' }}>{formatClock(p.start)}</Text>
                          <Text type="secondary" style={{ display: 'block', fontSize: 11 }}>{formatClock(p.end)}</Text>
                        </div>
                        <div style={{ flex: 1 }}>
                          <Text style={{ fontSize: 13, fontWeight: state === 'live' ? 600 : 400, color: state === 'live' ? '#52c41a' : state === 'upcoming' ? '#1677ff' : '#666' }}>{p.title}</Text>
                          {p.desc && <Text type="secondary" style={{ display: 'block', fontSize: 12, marginTop: 2 }} ellipsis>{p.desc}</Text>}
                        </div>
                        <Tag color={state === 'live' ? 'success' : state === 'upcoming' ? 'processing' : 'default'} style={{ flexShrink: 0, borderRadius: 4, fontSize: 11 }}>
                          {state === 'live' ? '直播中' : state === 'upcoming' ? '即将' : '已播'}
                        </Tag>
                      </div>
                    )
                  })}
                </div>
              </div>
            )}
          </div>
        </div>
      )}
    </motion.div>
  )
}
