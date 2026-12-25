import React, { useEffect, useState, useCallback, useRef } from 'react'
import { Typography, Button, Tag, Divider, Empty, message, Spin, Space, Select, Progress, Dropdown } from 'antd'
import {
  ArrowLeftOutlined, PlayCircleOutlined, CloudServerOutlined,
  ReloadOutlined, CheckCircleOutlined, WarningOutlined,
  CopyOutlined, DownOutlined, GlobalOutlined,
} from '@ant-design/icons'
import { motion } from 'framer-motion'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { useStore } from '../stores/useStore'
import { formatMeta, buildPlayableUrl, resumePosition } from '../utils'
import { copyText } from '../utils/share'
import * as api from '../api'

const { Title, Text, Paragraph } = Typography

// 后端逐集探只回 ok/bad/warn，不带文案 —— 这条是给 warn 用的通用提醒
const WARN_REASON = '时长过短，疑似源站给的是占位片'

async function cleanUrlWithAI(url, settings) {
  const prompt = `你是一个URL清理助手。请分析以下播放地址，去掉所有无关参数和路径，只保留最核心的可以直接播放的视频URL。

规则：
1. 如果URL本身就简洁且可播放（如 .m3u8 .mp4 结尾），直接返回
2. 去掉追踪参数（如 ?from=xxx&ref=xxx）
3. 保留必要的鉴权参数（如 ?token=xxx）
4. 将拼接格式的URL（如 url1#url2）拆分，只返回第一个可播放的
5. 只返回纯URL，不要任何解释

输入URL: ${url}

输出: 只输出清洗后的URL，不要其他内容`

  try {
    const res = await fetch(`${settings.aiUrl}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${settings.aiKey}` },
      body: JSON.stringify({ model: settings.aiModel || 'gpt-4o-mini', messages: [{ role: 'user', content: prompt }], max_tokens: 200, temperature: 0 }),
    })
    const data = await res.json()
    const content = data.choices?.[0]?.message?.content?.trim() || ''
    // Extract URL from response
    const urlMatch = content.match(/https?:\/\/[^\s]+/)
    return urlMatch ? urlMatch[0] : null
  } catch {
    return null
  }
}

const pageVariants = {
  initial: { opacity: 0, y: 16 },
  animate: { opacity: 1, y: 0, transition: { duration: 0.35, ease: [0.4, 0, 0.2, 1] } },
  exit: { opacity: 0, y: -8, transition: { duration: 0.2 } },
}

export default function DetailView() {
  const navigate = useNavigate()
  const [params] = useSearchParams()
  const store = useStore()
  const sourceUid = params.get('source') || ''
  const vodId = params.get('vod') || ''
  const isGroup = params.get('group') === '1'

  const [selectedLine, setSelectedLine] = useState(0)
  const [selectedEp, setSelectedEp] = useState(-1)
  const [loadingEpIdx, setLoadingEpIdx] = useState(-1)
  const [autoPlaying, setAutoPlaying] = useState(false)
  const [groupLines, setGroupLines] = useState([])
  const [groupDetail, setGroupDetail] = useState(null)
  const [groupLoading, setGroupLoading] = useState(false)
  const [aiDetailProcessing, setAiDetailProcessing] = useState(false)
  const [loadError, setLoadError] = useState(null)
  const [fetchProgress, setFetchProgress] = useState({ done: 0, total: 0 })
  // 线路可用性：flag -> 'ok' | 'bad'。剧集地址在请求前只是一串字符串，同一部剧的
  // 两条线可能一条给 HTML 播放页一条给清单，长得都像地址，只能真请求一次才知道。
  const [probe, setProbe] = useState({})
  const [probing, setProbing] = useState(null) // { done, total } | null
  // 逐集可用性：flag -> { [episodeIndex]: true }。只在「有的集能放、有的不能放」时才有值，
  // 比如 U酷把同一部剧的集数分散在 ukubf4(502) 和 ukubf3(正常) 两个域上。
  const [epBad, setEpBad] = useState({})
  // 能播但内容可疑的线路：flag -> 提醒文案。时长短得不像正片（源站拿十几秒的
  // 占位片顶配额）时给的，只标红提醒 —— 短不代表放不出来，不判死也不自动切走。
  const [lineWarn, setLineWarn] = useState({})
  // 当前线路牵涉到的资源主机名：flag -> { domains, rules, mixed, complete }。
  // 有些 CDN 架在境外却只认国内 IP，清单取得到、分片被按地区 404，播放黑屏；
  // 走直连还是走代理由系统代理按规则决定，应用层改不了，只能把域名摊给用户自己加。
  const [lineDomains, setLineDomains] = useState({})
  const [domainLoading, setDomainLoading] = useState({})
  // 首尾探测对不上的线路，以及播放时才发现不行的集 —— 这些要周期性重探，等源站恢复翻绿
  const mixedRef = useRef([])
  const loadKeyRef = useRef('')

  const detail = store.currentDetail

  // 每条线探测第 1 集，一律交后端：能不能播取决于 play() 解出来的地址，前端拿剧集
  // id 自己去请求看到的只是 id 本身（spider 源给的是不透明 token，稀饭动漫给的是一张
  // 网页），嗅探只会把能播的线判死。
  // 这两个 hook 必须放在上面的 early return 之前 —— 放到后面 React 会因为每次
  // render 的 hook 数量不一致直接抛错，整页白屏。
  const probeKey = `${detail?.sourceUid || ''}:${detail?.id || ''}`

  // 逐集探一遍：只在首尾结果对不上的线路上跑，齐活的线不花这个钱。
  // 后端按播放地址缓存 60 秒，这里 120 秒重问一次，源站恢复了灰掉的集会自己翻回来。
  const loadEpBad = useCallback(async () => {
    const list = mixedRef.current
    const uid = detail?.sourceUid
    const vid = detail?.id
    if (!list.length || !uid || !vid) return
    const next = {}
    await Promise.all(list.map(async (t) => {
      try {
        const r = await api.epStatus(uid, t.flag, vid)
        const st = Array.isArray(r?.status) ? r.status : []
        const bad = {}
        st.forEach((s, i) => {
          if (s === 'bad') bad[i] = true
          else if (s === 'warn') bad[i] = WARN_REASON
        })
        next[t.flag] = bad
      } catch {
        // 探失败就别动现状：宁可多灰一会儿，也不能把真挂了的集当好的显示
      }
    }))
    // 只覆盖这次真探过的线路：整体替换会把别的线路上刚标好的警告抹掉
    setEpBad((prev) => ({ ...prev, ...next }))
  }, [detail?.sourceUid, detail?.id])

  // 播放时才暴露出来的死集，直接标上并纳入周期重探
  const markEpBad = useCallback((flag, episodeIndex) => {
    if (!flag) return
    setEpBad((prev) => ({ ...prev, [flag]: { ...(prev[flag] || {}), [episodeIndex]: true } }))
    if (!mixedRef.current.some((t) => t.flag === flag)) {
      mixedRef.current = [...mixedRef.current, { flag }]
    }
  }, [])

  // 当前线路的资源主机名 —— 每一集都扫，不再拿首尾两集当代表：首尾恰好落在同一个
  // CDN 上时，中间那些集（仙逆 94 集在 v.fengbao8.com）就一个都看不见，抄出去的
  // Clash 规则自然盖不住。拿不到就整块不显示，不拿错误文案占地方。
  // refresh 绕开后端 5 分钟缓存重扫 —— 源站会把分片换到别的域名上，清单是快照。
  const loadDomains = useCallback(async (uid, vid, flag, { refresh = false } = {}) => {
    if (!uid || !vid || !flag) return
    setDomainLoading((p) => ({ ...p, [flag]: true }))
    const apply = (r) => {
      setLineDomains((p) => ({
        ...p,
        [flag]: {
          ...r,
          domains: Array.isArray(r?.domains) ? r.domains : [],
          rules: Array.isArray(r?.rules) ? r.rules : [],
          extraRules: Array.isArray(r?.extraRules) ? r.extraRules : [],
        },
      }))
    }
    try {
      apply(await api.resourceDomains(uid, flag, vid, true, refresh))
    } catch {
      // 探失败就别动现状，红框整块不出现
    } finally {
      setDomainLoading((p) => ({ ...p, [flag]: false }))
    }
  }, [])

  // 源站改了就把分片挪到别的域名上，扫出来的清单只是某一时刻的快照 —— 手动刷一次
  const rescanDomains = useCallback(() => {
    if (isGroup) return
    const g = (detail?.playGroups || [])[selectedLine]
    const uid = detail?.sourceUid
    const vid = detail?.id
    if (!g?.flag || !uid || !vid) return
    loadDomains(uid, vid, g.flag, { refresh: true })
  }, [isGroup, detail, selectedLine, loadDomains])

  useEffect(() => {
    if (isGroup) return
    const g = (detail?.playGroups || [])[selectedLine]
    const uid = detail?.sourceUid
    const vid = detail?.id
    if (!g?.flag || !uid || !vid) return
    if (lineDomains[g.flag] || domainLoading[g.flag]) return
    loadDomains(uid, vid, g.flag)
  }, [probeKey, selectedLine, detail, isGroup, loadDomains, lineDomains, domainLoading])

  useEffect(() => {
    // 多源模式下 selectedLine 索引的是 groupLines 而不是 playGroups，这两个
    // effect 会把线路号改乱，所以只在单源模式跑。
    if (isGroup) { setProbing(null); setProbe({}); return }
    const groups = detail?.playGroups || []
    // 能不能播取决于后端 play() 解出来的地址，前端不再自己嗅探：spider 源的剧集 id
    // 是不透明 token（稀饭动漫给的是一张 https://…/play/203869 网页），自己去请求
    // 只会下回 HTML 判否，把一条明明能播的线标成死线。
    //
    // 一条线只探第 1 集同样会误杀：遮天第 1 集分在 ukubf4（源站 502），最后一集却在
    // ukubf3 上好好的，结果整条线被判死，195 集全被「剧集地址都取不到」挡住。
    // 取首尾两集，只要有一集能播就算这条线活着；只有一集时自然只探一次。
    const targets = groups
      .map((g) => {
        const eps = g.episodes || []
        if (!eps.length) return null
        const idxs = [...new Set([0, eps.length - 1])]
        const ids = idxs.map((i) => eps[i]?.id).filter(Boolean)
        return ids.length ? { flag: g.flag, ids } : null
      })
      .filter(Boolean)
    if (!targets.length) { setProbing(null); setProbe({}); setEpBad({}); mixedRef.current = []; return }

    let alive = true
    let done = 0
    const perLine = {}
    setProbe({})
    setEpBad({})
    setLineWarn({})
    mixedRef.current = []
    setProbing({ done: 0, total: targets.length })
    ;(async () => {
      // 每条线的首尾两集并行探，线与线之间也并行 —— 串行要等死站的超时一轮轮熬
      await Promise.all(targets.map(async (t) => {
        const results = []
        let warn = ''
        for (const id of t.ids) {
          if (!alive) return
          try {
            const r = await api.probePlayLine(detail.sourceUid, t.flag, id)
            results.push(!!r?.playable)
            if (!warn && r?.warn) warn = String(r.warn)
          } catch {
            results.push(false)
          }
        }
        if (!alive) return
        perLine[t.flag] = results
        done += 1
        // playable 和 warn 是两回事：地址取不到才判死，内容可疑只标红
        setProbe((prev) => ({ ...prev, [t.flag]: results.some(Boolean) ? 'ok' : 'bad' }))
        if (warn) {
          setLineWarn((prev) => ({ ...prev, [t.flag]: warn }))
          // 首尾两集都是占位片，这条线的每一集都跑不掉 —— 整条线标红，
          // 不必再逐集探一遍（195 集的剧会把预算吃光）。
          const g = groups.find((x) => x.flag === t.flag)
          const all = {}
          ;(g?.episodes || []).forEach((_, i) => { all[i] = warn })
          setEpBad((prev) => ({ ...prev, [t.flag]: { ...(prev[t.flag] || {}), ...all } }))
        }
        setProbing({ done, total: targets.length })
      }))
      if (!alive) return
      setProbing(null)
      // 首尾一好一坏 = 这部剧有的集能放有的不能放（U酷把集数分散在两个 CDN 域上），
      // 只看首尾猜不出中间哪几集挂了，逐集问后端才知道。
      mixedRef.current = targets.filter((t) => {
        const r = perLine[t.flag] || []
        return r.length > 1 && r.some(Boolean) && !r.every(Boolean)
      }).map((t) => ({ flag: t.flag }))
      if (!mixedRef.current.length) return
      await loadEpBad()
    })()
    return () => { alive = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [probeKey, isGroup])

  // 有灰集就周期性重探，等源站恢复自动翻回来
  useEffect(() => {
    if (isGroup) return
    const hasBad = Object.values(epBad).some((m) => m && Object.keys(m).length > 0)
    if (!hasBad || !mixedRef.current.length) return
    const timer = setInterval(() => { loadEpBad() }, 120000)
    return () => clearInterval(timer)
  }, [epBad, isGroup, loadEpBad])

  // 探测结果出来后，如果当前选中的线被判死，自动跳到第一条能用的。
  useEffect(() => {
    if (isGroup) return
    const groups = detail?.playGroups || []
    const cur = groups[selectedLine]
    if (cur && probe[cur.flag] === 'bad') {
      const firstOk = groups.findIndex((g) => probe[g.flag] !== 'bad')
      if (firstOk >= 0 && firstOk !== selectedLine) {
        setSelectedLine(firstOk)
        setSelectedEp(-1)
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [probe, isGroup])

  const wallVideo = store.wallVideos.find((v) => v.id === vodId || v.sources?.some((s) => s.vodId === vodId))

  // Get history entry
  const historyEntry = isGroup
    ? store.history.find((h) => h.isGroup && h.sources?.some((s) => s.vodId === vodId || s.uid === sourceUid))
    : store.history.find((h) => !h.isGroup && h.sourceUid === sourceUid && h.vodId === vodId)

  const groupSources = wallVideo?.sources || historyEntry?.sources || []

  // Load group lines
  useEffect(() => {
    if (!isGroup) return
    if (groupSources.length === 0) return

    const loadKey = groupSources.map((s) => s.uid).sort().join(',')
    if (loadKeyRef.current === loadKey) return
    loadKeyRef.current = loadKey

    setLoadError(null)
    setGroupLoading(true)
    setGroupLines([])
    setGroupDetail(null)

    store.ensureGroupLines(
      groupSources,
      (done, total) => setFetchProgress({ done, total }),
      (processing) => setAiDetailProcessing(processing)
    ).then((result) => {
      if (result.lines.length === 0) {
        setLoadError('无可用线路')
      } else {
        setGroupLines(result.lines)
        setGroupDetail(result.detail)
        restoreFromHistory(result.lines, historyEntry)
      }
    }).catch(() => {
      setLoadError('加载失败')
    }).finally(() => {
      setGroupLoading(false)
      setAiDetailProcessing(false)
    })
  }, [isGroup, sourceUid, vodId])

  // Load single source detail
  useEffect(() => {
    if (isGroup || !sourceUid || !vodId) return

    const loadKey = `${sourceUid}::${vodId}`
    if (loadKeyRef.current === loadKey) return
    loadKeyRef.current = loadKey

    setLoadError(null)
    store.ensureDetail(sourceUid, vodId).then((d) => {
      if (!d) {
        setLoadError('加载失败')
      } else if (historyEntry) {
        // Find line by flagName
        if (historyEntry.flagName) {
          const lineIdx = d.playGroups?.findIndex((g) => g.flag === historyEntry.flagName) ?? -1
          if (lineIdx >= 0) {
            setSelectedLine(lineIdx)
            setSelectedEp(historyEntry.episodeIndex ?? -1)
          }
        } else {
          setSelectedLine(historyEntry.lineIndex ?? 0)
          setSelectedEp(historyEntry.episodeIndex ?? -1)
        }
      }
    })
  }, [sourceUid, vodId, isGroup])

  const handleGroupPlay = useCallback(
    (lineIndex, episodeIndex = 0) => {
      const line = groupLines[lineIndex]
      if (!line) return
      const ep = line.episodes[episodeIndex]
      if (!ep) return

      setLoadingEpIdx(episodeIndex)
      setSelectedEp(episodeIndex)

      // Check if same episode with saved time
      const lastEntry = store.history.find((h) => h.isGroup && h.title === (groupDetail?.name || wallVideo?.name || ''))
      // 续播关掉就一律从第一帧开始，不看历史进度。
      // 不再比对 flagName：探测判定当前线路坏了会自动换线路，一换 flag 就对不上，
      // 记录明明在却静默变成 seek=0 —— 表现就是「切换没有记录」。进度是按集记的，
      // 跟走哪条线路无关。
      const seekTime = store.settings.resumeHistory !== false
        ? resumePosition(lastEntry, episodeIndex) : 0

      api.sourcePlay(line.sourceUid, line.groupName, ep.id || ep.url).then(async (playPayload) => {
        let playUrl = buildPlayableUrl(playPayload, ep.id || ep.url)

        // AI URL cleaning
        if (store.settings.aiEnabled && store.settings.aiUrl && store.settings.aiKey && playUrl) {
          try {
            const cleaned = await cleanUrlWithAI(playUrl, store.settings)
            if (cleaned) playUrl = cleaned
          } catch {}
        }

        store.upsertHistory({
          sourceUid: line.sourceUid,
          vodId: wallVideo?.id || historyEntry?.vodId || '',
          title: groupDetail?.name || wallVideo?.name || historyEntry?.title || '',
          poster: groupDetail?.pic || wallVideo?.pic || historyEntry?.poster || '',
          flagName: line.groupName,
          episodeIndex,
          episodeName: ep.name,
          url: playUrl,
          sources: groupSources,
          isGroup: true,
          lineIndex,
        })
        navigate(
          `/player?url=${encodeURIComponent(playUrl)}&title=${encodeURIComponent(groupDetail?.name || wallVideo?.name || '')}&ep=${encodeURIComponent(ep.name)}&source=${line.sourceUid}&vod=${wallVideo?.id || ''}&group=1&flag=${encodeURIComponent(line.groupName)}&epIndex=${episodeIndex}&seek=${seekTime}`,
          { state: { episodes: line.episodes } }
        )
      }).catch(() => message.error('获取播放地址失败'))
      .finally(() => setLoadingEpIdx(-1))
    },
    [groupLines, wallVideo, groupDetail, groupSources, store, navigate]
  )

  const handleDetailPlay = useCallback(
    (groupIndex, episodeIndex, isMainBtn = false) => {
      const d = store.currentDetail
      if (!d) return
      const group = d.playGroups[groupIndex]
      if (!group) return
      setLoadingEpIdx(episodeIndex)
      setSelectedEp(episodeIndex)
      if (isMainBtn) setAutoPlaying(true)

      const lastEntry = store.history.find((h) => !h.isGroup && h.sourceUid === d.sourceUid && h.vodId === d.id)
      // 同上：进度按集记，不看线路 flag。
      const seekTime = store.settings.resumeHistory !== false
        ? resumePosition(lastEntry, episodeIndex) : 0

      store.playEpisode(d.sourceUid, d.id, group.flag, episodeIndex).then(async (playback) => {
        if (playback?.url) {
          let playUrl = playback.url
          if (store.settings.aiEnabled && store.settings.aiUrl && store.settings.aiKey) {
            try { const cleaned = await cleanUrlWithAI(playUrl, store.settings); if (cleaned) playUrl = cleaned } catch {}
          }
          store.upsertHistory({ ...playback, lineIndex: groupIndex, url: playUrl })
          // 剧集列表随导航一起传过去：播放页不必再打一次详情接口，也就不会因为
          // 源站详情接口偶发返回空列表而把「上一集/下一集」弄丢。
          // 逐集故障标记也一起带过去，播放页侧边栏不用再探一遍。
          navigate(
            `/player?url=${encodeURIComponent(playUrl)}&title=${encodeURIComponent(playback.title)}&ep=${encodeURIComponent(playback.episodeName)}&source=${d.sourceUid}&vod=${d.id}&flag=${encodeURIComponent(group.flag)}&epIndex=${episodeIndex}&seek=${seekTime}`,
            { state: { episodes: group.episodes, epBad: epBad[group.flag] || {}, lineWarn: lineWarn[group.flag] || '' } }
          )
        } else {
          // 拿到响应但没有地址 —— 这一集的源就是挂的，直接标红并纳入周期重探
          markEpBad(group.flag, episodeIndex)
        }
      }).catch((err) => {
        markEpBad(group.flag, episodeIndex)
        message.error('播放失败: ' + err.message)
      })
      .finally(() => { setLoadingEpIdx(-1); if (isMainBtn) setAutoPlaying(false) })
    },
    [store, navigate, markEpBad, lineWarn]
  )

  const handleRetry = useCallback(() => {
    loadKeyRef.current = ''
    if (isGroup) {
      setGroupLines([])
      setGroupDetail(null)
    } else {
      store.ensureDetail(sourceUid, vodId, { force: true })
    }
  }, [isGroup, sourceUid, vodId])

  // Go back to home if coming from search/wall, otherwise go back
  const handleBack = useCallback(() => {
    if (isGroup || store.wallMode === 'search') {
      navigate('/')
    } else {
      navigate(-1)
    }
  }, [isGroup, navigate])

  // Group mode
  if (isGroup) {
    return (
      <motion.div variants={pageVariants} initial="initial" animate="animate" exit="exit" style={{ padding: '24px', maxWidth: 1200, margin: '0 auto' }}>
        <Button type="text" icon={<ArrowLeftOutlined />} onClick={handleBack} style={{ marginBottom: 16 }}>返回</Button>

        <div style={{ background: '#fff', borderRadius: 20, overflow: 'hidden', border: '1px solid #f0f0f0', boxShadow: '0 1px 3px rgba(0,0,0,0.04)' }}>
          <div style={{ display: 'flex', gap: 0, flexWrap: 'wrap' }}>
            <div style={{ width: 280, minHeight: 400, position: 'relative', overflow: 'hidden', flexShrink: 0, background: '#f5f5f5' }}>
              {(wallVideo?.pic || groupDetail?.pic || historyEntry?.poster) ? (
                <img src={wallVideo?.pic || groupDetail?.pic || historyEntry?.poster} alt="" style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }} onError={(e) => { e.target.style.display = 'none' }} />
              ) : (
                <div style={{ width: '100%', height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
                  <PlayCircleOutlined style={{ fontSize: 48, color: '#d9d9d9' }} />
                </div>
              )}
              {groupSources.length > 1 && (
                <div style={{ position: 'absolute', top: 12, left: 12, background: 'rgba(82, 196, 26, 0.9)', color: '#fff', padding: '4px 10px', borderRadius: 6, fontSize: 12, fontWeight: 500 }}>
                  {groupSources.length} 源
                </div>
              )}
            </div>

            <div style={{ flex: 1, minWidth: 300, padding: '28px 32px' }}>
              <Title level={2} style={{ margin: '0 0 12px', fontWeight: 700 }}>{groupDetail?.name || wallVideo?.name || historyEntry?.title || ''}</Title>
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginBottom: 16 }}>
                {groupDetail?.type && <Tag color="processing" style={{ borderRadius: 6 }}>{groupDetail.type}</Tag>}
                {groupDetail?.year && <Tag style={{ borderRadius: 6 }}>{groupDetail.year}</Tag>}
                {groupDetail?.area && <Tag style={{ borderRadius: 6 }}>{groupDetail.area}</Tag>}
                <Tag color="cyan" style={{ borderRadius: 6 }}>{groupLines.length} 条线路</Tag>
              </div>

              {groupDetail?.desc && (
                <Paragraph type="secondary" ellipsis={{ rows: 3, expandable: true, symbol: '展开' }} style={{ marginBottom: 16, fontSize: 14 }}>
                  {groupDetail.desc}
                </Paragraph>
              )}

              {(groupDetail?.director || groupDetail?.actor) && (
                <div style={{ marginBottom: 16 }}>
                  {groupDetail.director && <Text type="secondary" style={{ display: 'block', fontSize: 13 }}>导演: {groupDetail.director}</Text>}
                  {groupDetail.actor && <Text type="secondary" style={{ display: 'block', fontSize: 13 }}>演员: {groupDetail.actor}</Text>}
                </div>
              )}

              {groupLoading && !aiDetailProcessing && (
                <div style={{ padding: '14px 18px', background: '#e6f4ff', borderRadius: 12, border: '1px solid #91caff', display: 'flex', alignItems: 'center', gap: 12 }}>
                  <Spin size="small" />
                  <div style={{ flex: 1 }}>
                    <Text style={{ fontWeight: 500 }}>正在获取源信息 {fetchProgress.done}/{fetchProgress.total}...</Text>
                    {fetchProgress.total > 0 && <Progress percent={Math.round((fetchProgress.done / fetchProgress.total) * 100)} size="small" strokeColor="#1677ff" showInfo={false} style={{ marginTop: 4 }} />}
                  </div>
                </div>
              )}

              {aiDetailProcessing && (
                <div className="rainbow-border" style={{ padding: '14px 18px', background: '#fff', borderRadius: 12, display: 'flex', alignItems: 'center', gap: 12 }}>
                  <Spin size="small" />
                  <span className="rainbow-text" style={{ fontWeight: 600, fontSize: 14 }}>AI 正在整合视频详情...</span>
                </div>
              )}
            </div>
          </div>

          {/* Lines */}
          {groupLines.length > 0 && (
            <>
              <Divider style={{ margin: 0 }} />
              <div style={{ padding: '24px 32px' }}>
                <Title level={5} style={{ margin: '0 0 16px' }}>播放线路</Title>
                <Select
                  value={selectedLine}
                  onChange={(v) => { setSelectedLine(v); setSelectedEp(-1) }}
                  style={{ width: '100%' }}
                  size="large"
                >
                  {groupLines.map((line, i) => (
                    <Select.Option key={i} value={i}>
                      <CloudServerOutlined style={{ marginRight: 8 }} />
                      {line.displayName} ({line.episodes?.length || 0}集)
                    </Select.Option>
                  ))}
                </Select>
              </div>
            </>
          )}

          {/* Episodes */}
          {groupLines[selectedLine]?.episodes?.length > 0 && (
            <>
              <Divider style={{ margin: 0 }} />
              <div style={{ padding: '24px 32px' }}>
                <Title level={5} style={{ margin: '0 0 16px' }}>选集</Title>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
                  {groupLines[selectedLine].episodes.map((ep, i) => (
                    <Button
                      key={i}
                      type={selectedEp === i ? 'primary' : 'default'}
                      loading={loadingEpIdx === i}
                      onClick={() => handleGroupPlay(selectedLine, i)}
                      style={{ borderRadius: 8, minWidth: 80, height: 40, fontWeight: 500, position: 'relative' }}
                    >
                      {ep.name}
                      {store.settings.resumeHistory !== false && resumePosition(historyEntry, i) > 0 && (
                        <span style={{ position: 'absolute', top: -6, right: -6, background: '#faad14', color: '#fff', borderRadius: 8, padding: '0 4px', fontSize: 10, lineHeight: '16px' }}>上次</span>
                      )}
                    </Button>
                  ))}
                </div>
              </div>
            </>
          )}

          {/* Error state */}
          {!groupLoading && !aiDetailProcessing && groupLines.length === 0 && (
            <div style={{ padding: '40px 32px', textAlign: 'center' }}>
              <Empty description={loadError || '无可用线路'}>
                <Button icon={<ReloadOutlined />} onClick={handleRetry}>重试</Button>
              </Empty>
            </div>
          )}
        </div>
      </motion.div>
    )
  }

  // Single source mode
  if (store.loading.detail && !detail) {
    return (
      <motion.div variants={pageVariants} initial="initial" animate="animate" exit="exit" style={{ padding: '24px', maxWidth: 1200, margin: '0 auto' }}>
        <div style={{ display: 'flex', gap: 32, padding: '40px 0' }}>
          <div className="skeleton-shimmer" style={{ width: 300, height: 450, borderRadius: 20, flexShrink: 0 }} />
          <div style={{ flex: 1 }}>
            <div className="skeleton-shimmer" style={{ height: 36, width: '60%', borderRadius: 8, marginBottom: 16 }} />
            <div className="skeleton-shimmer" style={{ height: 16, width: '40%', borderRadius: 4, marginBottom: 24 }} />
            <div className="skeleton-shimmer" style={{ height: 100, width: '100%', borderRadius: 12 }} />
          </div>
        </div>
      </motion.div>
    )
  }

  if (!detail) {
    return (
      <motion.div variants={pageVariants} initial="initial" animate="animate" exit="exit" style={{ padding: '24px', maxWidth: 1200, margin: '0 auto' }}>
        <Button type="text" icon={<ArrowLeftOutlined />} onClick={handleBack} style={{ marginBottom: 16 }}>返回</Button>
        <Empty description={loadError || '未找到视频信息'} style={{ padding: '80px 0', background: '#fff', borderRadius: 20 }}>
          <Space>
            <Button type="primary" onClick={() => navigate('/')}>返回首页</Button>
            <Button icon={<ReloadOutlined />} onClick={handleRetry}>重试</Button>
          </Space>
        </Empty>
      </motion.div>
    )
  }

  const meta = formatMeta(detail)
  const playGroups = detail.playGroups || []
  const isDead = (g) => probe[g.flag] === 'bad'
  const lineItems = playGroups.map((g, i) => ({ g, i })).filter(({ g }) => !isDead(g))
  const currentGroup = playGroups[selectedLine]
  // 标记值 true = 源站故障，字符串 = 可播但可疑的提醒文案，两种计数要分开说
  const marks = epBad[currentGroup?.flag] || {}
  const deadCount = Object.values(marks).filter((v) => v === true).length
  const warnCount = Object.values(marks).filter((v) => typeof v === 'string').length

  return (
    <motion.div variants={pageVariants} initial="initial" animate="animate" exit="exit" style={{ padding: '24px', maxWidth: 1200, margin: '0 auto' }}>
      <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate(-1)} style={{ marginBottom: 16 }}>返回</Button>

      <div style={{ background: '#fff', borderRadius: 20, overflow: 'hidden', border: '1px solid #f0f0f0', boxShadow: '0 1px 3px rgba(0,0,0,0.04)' }}>
        <div style={{ display: 'flex', gap: 0, flexWrap: 'wrap' }}>
          <div style={{ width: 280, minHeight: 400, position: 'relative', overflow: 'hidden', flexShrink: 0, background: '#f5f5f5' }}>
            {detail.pic ? (
              <img src={detail.pic} alt={detail.name} style={{ width: '100%', height: '100%', objectFit: 'cover' }} onError={(e) => { e.target.style.display = 'none' }} />
            ) : (
              <div style={{ width: '100%', height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
                <PlayCircleOutlined style={{ fontSize: 48, color: '#d9d9d9' }} />
              </div>
            )}
          </div>

          <div style={{ flex: 1, minWidth: 300, padding: '28px 32px' }}>
            <Title level={2} style={{ margin: '0 0 12px', fontWeight: 700 }}>{detail.name}</Title>
            {meta && <Text type="secondary" style={{ display: 'block', marginBottom: 16 }}>{meta}</Text>}
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginBottom: 20 }}>
              {detail.sourceName && <Tag color="blue"><CloudServerOutlined style={{ marginRight: 4 }} />{detail.sourceName}</Tag>}
              {detail.year && <Tag>{detail.year}</Tag>}
              {detail.area && <Tag>{detail.area}</Tag>}
              {detail.type && <Tag color="processing">{detail.type}</Tag>}
              {lineItems.length > 0 && <Tag color="cyan">{lineItems.length} 条线路</Tag>}
            </div>
            {detail.desc && <Paragraph type="secondary" ellipsis={{ rows: 3, expandable: true }} style={{ marginBottom: 20 }}>{detail.desc}</Paragraph>}
            {(detail.director || detail.actor) && (
              <div style={{ marginBottom: 20 }}>
                {detail.director && <Text type="secondary" style={{ display: 'block', fontSize: 13 }}>导演: {detail.director}</Text>}
                {detail.actor && <Text type="secondary" style={{ display: 'block', fontSize: 13 }}>演员: {detail.actor}</Text>}
              </div>
            )}
            <Button type="primary" size="large" icon={<PlayCircleOutlined />} loading={autoPlaying} onClick={() => handleDetailPlay(selectedLine, Math.max(0, selectedEp), true)} style={{ borderRadius: 10, height: 48, fontWeight: 600 }}>
              {selectedEp >= 0 ? `播放 ${currentGroup?.episodes?.[selectedEp]?.name || ''}` : '立即播放'}
            </Button>
          </div>
        </div>

        {playGroups.length > 0 && (
          <>
            <Divider style={{ margin: 0 }} />
            <div style={{ padding: '24px 32px' }}>
              <Title level={5} style={{ margin: '0 0 16px' }}>
                播放线路
                {probing && (
                  <Text type="secondary" style={{ marginLeft: 10, fontWeight: 400, fontSize: 12 }}>
                    <Spin size="small" style={{ marginRight: 6 }} />
                    正在检测可用性 {probing.done}/{probing.total}
                  </Text>
                )}
              </Title>
              {lineItems.length === 0 ? (
                <Text type="secondary">这条线路的剧集地址都取不到，试试其他源。</Text>
              ) : (
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
                  {lineItems.map(({ g, i }) => {
                    const warnMsg = lineWarn[g.flag]
                    return (
                      <Tag
                        key={i}
                        color={selectedLine === i ? 'blue' : (warnMsg ? 'red' : 'default')}
                        style={{ cursor: 'pointer', padding: '4px 12px', borderRadius: 8 }}
                        title={warnMsg || undefined}
                        onClick={() => { setSelectedLine(i); setSelectedEp(-1) }}
                      >
                        <CloudServerOutlined style={{ marginRight: 4 }} />
                        {g.flag}
                        {warnMsg && <WarningOutlined style={{ marginLeft: 4 }} />}
                      </Tag>
                    )
                  })}
                </div>
              )}
              {(() => {
                const flag = currentGroup?.flag
                const info = lineDomains[flag]
                const loading = !!domainLoading[flag]
                if (!info && !loading) return null
                if (!info && loading) {
                  return (
                    <div style={{ marginTop: 10 }}>
                      <Spin size="small" />
                      <Text type="secondary" style={{ marginLeft: 6, fontSize: 12 }}>
                        正在统计 {flag} 的资源域名…
                      </Text>
                    </div>
                  )
                }
                const domains = info?.domains || []
                const rules = info?.rules || []
                const extraRules = info?.extraRules || []
                // copyRules 是后端剔过重复的最终清单：被词根盖住的 DOMAIN-SUFFIX 不在里面
                const allRules = Array.isArray(info?.copyRules) && info.copyRules.length
                  ? info.copyRules
                  : [...rules, ...extraRules]
                // 下拉里除了逐条域名，把词根规则也列出来：源站换号时那条才盖得住
                const menuItems = [
                  ...domains.map((d, i) => ({
                    key: `d${i}`,
                    label: (
                      <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                        <code style={{ fontSize: 12 }}>{d}</code>
                        <Text type="secondary" style={{ fontSize: 11 }}>{rules[i] || ''}</Text>
                      </div>
                    ),
                    onClick: () => {
                      message.success(copyText(d) ? `已复制 ${d}` : '复制失败，请手动选中')
                    },
                  })),
                  ...(extraRules.length
                    ? [
                        { type: 'divider' },
                        ...extraRules.map((r, i) => ({
                          key: `k${i}`,
                          label: (
                            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                              <code style={{ fontSize: 12, color: '#1677ff' }}>{r}</code>
                              <Text type="secondary" style={{ fontSize: 11 }}>词根规则，盖住同族换号</Text>
                            </div>
                          ),
                          onClick: () => {
                            message.success(copyText(r) ? `已复制 ${r}` : '复制失败，请手动选中')
                          },
                        })),
                      ]
                    : []),
                ]
                return (
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 10, flexWrap: 'wrap' }}>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      <GlobalOutlined style={{ marginRight: 4 }} />
                      {flag} 资源域名
                    </Text>
                    {domains.length > 0 && (
                      <Dropdown trigger={['click']} placement="bottomLeft" menu={{ items: menuItems }}>
                        <Button size="small" loading={loading}>
                          {domains.length} 个 <DownOutlined style={{ fontSize: 10, marginLeft: 2 }} />
                        </Button>
                      </Dropdown>
                    )}
                    {allRules.length > 0 && (
                      <Button
                        size="small"
                        icon={<CopyOutlined />}
                        onClick={() => {
                          const text = allRules.join('\n')
                          message.success(copyText(text) ? `已复制 ${allRules.length} 条 Clash 直连规则` : '复制失败')
                        }}
                      >
                        复制 Clash 规则
                      </Button>
                    )}
                    <Button
                      size="small"
                      icon={<ReloadOutlined />}
                      loading={loading}
                      onClick={rescanDomains}
                      title="源站可能把分片换到别的域名上了，重新扫一遍全部剧集"
                    >
                      重新扫描
                    </Button>
                    {domains.length === 0 ? (
                      <Text type="secondary" style={{ fontSize: 12 }}>没扫到资源域名，点「重新扫描」再试</Text>
                    ) : (
                      <Text
                        type={info?.mixed ? undefined : 'secondary'}
                        style={{ fontSize: 12, ...(info?.mixed ? { color: '#faad14' } : {}) }}
                      >
                        {info?.mixed
                          ? `各集分片分散在 ${domains.length} 个域名上${info?.complete ? '' : '，正在全量扫描'}`
                          : '清单和分片都在这些域名上；被按地区拦时加进 Clash 直连'}
                        {extraRules.length ? `；另可加 ${extraRules.length} 条词根规则，换号也盖得住` : ''}
                      </Text>
                    )}
                  </div>
                )
              })()}
            </div>
          </>
        )}

        {currentGroup?.episodes?.length > 0 && (
          <>
            <Divider style={{ margin: 0 }} />
            <div style={{ padding: '24px 32px' }}>
              <Title level={5} style={{ margin: '0 0 16px' }}>
                选集 ({currentGroup.flag})
                {deadCount > 0 && (
                  <Text type="secondary" style={{ marginLeft: 10, fontWeight: 400, fontSize: 12 }}>
                    {deadCount} 集源站故障（标红），恢复后会自动变回正常
                  </Text>
                )}
                {warnCount > 0 && (
                  <Text style={{ marginLeft: 10, fontWeight: 400, fontSize: 12, color: '#ff4d4f' }}>
                    <WarningOutlined style={{ marginRight: 4 }} />
                    {lineWarn[currentGroup.flag] || `${warnCount} 集时长过短，疑似占位片`}，已标红但可照常点击
                  </Text>
                )}
              </Title>
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
                {currentGroup.episodes.map((ep, i) => {
                  const mark = epBad[currentGroup.flag]?.[i]
                  // 红色只做提醒、不禁用：源站可能在探测之后又活了，想试就让他试，
                  // 真放不出来会再标一次红并弹错误提示。
                  const flagged = !!mark
                  const why = typeof mark === 'string' ? mark : '这一集源站故障，可能放不出来'
                  const selected = selectedEp === i
                  return (
                    <Button
                      key={i}
                      type={!flagged && selected ? 'primary' : 'default'}
                      title={flagged ? why : undefined}
                      loading={loadingEpIdx === i}
                      onClick={() => handleDetailPlay(selectedLine, i, false)}
                      style={{
                        borderRadius: 8, minWidth: 80, height: 40, fontWeight: 500,
                        position: 'relative',
                        ...(flagged ? {
                          color: '#ff4d4f',
                          borderColor: '#ffa39e',
                          background: '#fff1f0',
                          ...(selected ? { boxShadow: '0 0 0 2px rgba(255,77,79,0.35)' } : {}),
                        } : {}),
                      }}
                    >
                      {ep.name}
                      {!flagged && store.settings.resumeHistory !== false && resumePosition(historyEntry, i) > 0 && (
                        <span style={{ position: 'absolute', top: -6, right: -6, background: '#faad14', color: '#fff', borderRadius: 8, padding: '0 4px', fontSize: 10, lineHeight: '16px' }}>上次</span>
                      )}
                    </Button>
                  )
                })}
              </div>
            </div>
          </>
        )}
      </div>
    </motion.div>
  )
}
