import { create } from 'zustand'
import * as api from '../api'
import {
  normalizeList, normalizeClasses, normalizeVideoCard, normalizeDetail,
  buildPlayableUrl, mergeVideosByName, classIdOf, filterRelevant, setProxyRules,
} from '../utils'

const HISTORY_KEY = 'playhub:history'
const SETTINGS_KEY = 'playhub:settings'
const CONFIG_HISTORY_KEY = 'playhub:config-history'
const SEARCH_HISTORY_KEY = 'playhub:search-history'
const LIVE_HISTORY_KEY = 'playhub:live-history'
const MAX_HISTORY = 120
const MAX_SEARCH_HISTORY = 20
const groupLinesCache = new Map()

// 系统自带的配置 —— 跟平台直播源一个道理：不是用户粘进来的，所以不进历史、删不掉，
// 在下拉里排在最前面。第一条是默认：浏览器里没存过配置地址时就加载它。
export const BUILTIN_CONFIGS = [
  { name: '师兄 · 本地配置', url: 'http://host.docker.internal:18100/wlvbi.json' },
  { name: 'TVBox 完整配置', url: 'https://raw.githubusercontent.com/zhw350442248/tvbox-source/main/tvbox-config-full.json' },
]

function groupKey(entry) {
  if (!entry.isGroup) return `${entry.sourceUid}::${entry.vodId}`
  const sources = entry.sources || []
  const sourceHash = sources.map((s) => s.uid || s.key || '').sort().join(',')
  return `group::${entry.title}::${sourceHash}`
}

function configHistoryKey(url) {
  const raw = String(url || '').trim()
  if (!raw) return HISTORY_KEY
  let h = 0
  for (let i = 0; i < raw.length; i++) {
    h = ((h << 5) - h + raw.charCodeAt(i)) | 0
  }
  return `${HISTORY_KEY}:${Math.abs(h).toString(36)}`
}

function loadLS(key, fallback) {
  try {
    const raw = localStorage.getItem(key)
    return raw ? JSON.parse(raw) : fallback
  } catch {
    return fallback
  }
}

function saveLS(key, value) {
  try { localStorage.setItem(key, JSON.stringify(value)) } catch {}
}

const SETTINGS_DEFAULTS = {
  searchScope: 'all', liveSourceUrl: '', liveEpgUrl: '',
  aiEnabled: false, aiUrl: '', aiKey: '', aiModel: '',
  // 续播 / 连播 / 源异常自动切换：全局播放偏好，都记在设置里，设置页能改。
  resumeHistory: true,
  autoNext: true,
  autoSwitchSource: true,
}

function loadSettings() {
  let saved = null
  try {
    const raw = localStorage.getItem(SETTINGS_KEY)
    if (raw) saved = JSON.parse(raw)
  } catch { saved = null }
  const rest = (saved && typeof saved === 'object') ? { ...saved } : {}
  // 老版本把连播单独记在 playhub:autoNext，搬进统一设置里，搬完就不再读那个 key
  if (!('autoNext' in rest)) {
    try { if (localStorage.getItem('playhub:autoNext') === '0') rest.autoNext = false } catch { /* 读不到就用默认值 */ }
  }
  return { ...SETTINGS_DEFAULTS, ...rest }
}

function saveSettings(settings) {
  saveLS(SETTINGS_KEY, settings || {})
}

async function aiMergeVideos(videos, settings, keyword) {
  const names = [...new Set(videos.map((v) => v.name).filter(Boolean))]
  if (!names.length) return null

  const prompt = `你是视频分析助手。用户搜索了"${keyword}"。

请完成以下任务：
1. 分析下面的视频列表，将"同一部影片"的不同源合并（名字相似有细微差异如"流浪地球2"和"流浪地球2 4K"）
2. 注意区分：vlog、演唱会、复盘、番外、特别篇、续集、不同季数 不算同一部影片
3. 只有正片内容才算同一部，如"流浪地球2"和"流浪地球2 高清版"算同一部，但"流浪地球2"和"流浪地球2番外"不算
4. 从所有合并后的影片中，选出"一个"最符合用户搜索"${keyword}"的影片
5. 没有相似名称的视频映射到自己

只输出JSON：{"mapping": {"原名": "标准名", ...}, "best": "最符合的标准名"}

视频列表：
${names.map((n, i) => `${i + 1}. ${n}`).join('\n')}`

  try {
    const res = await fetch(`${settings.aiUrl}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${settings.aiKey}` },
      body: JSON.stringify({ model: settings.aiModel || 'gpt-4o-mini', messages: [{ role: 'user', content: prompt }], temperature: 0.1 }),
    })
    const data = await res.json()
    const content = data.choices?.[0]?.message?.content || ''
    const jsonMatch = content.match(/\{[\s\S]*\}/)
    if (!jsonMatch) return null
    const parsed = JSON.parse(jsonMatch[0])
    return { mapping: parsed.mapping || parsed, best: parsed.best || '' }
  } catch (err) {
    console.error('AI merge error:', err)
    return null
  }
}

async function aiMergeDetails(details, settings) {
  const validDetails = details.filter((d) => d && (d.desc || d.director || d.actor))
  if (validDetails.length === 0) return null
  if (validDetails.length === 1) return validDetails[0]

  const prompt = `你是视频信息整合助手。下面是同一部影片从不同源获取的详细信息，请整合成一个最完整的版本。

规则：
1. 保留所有有用的信息（导演、演员、简介、类型、年份、地区等）
2. 如果不同源的信息有冲突，选择最详细、最准确的那个
3. 简介要完整，不要截断
4. 只输出JSON格式

输出格式：
{"name": "影片名", "desc": "完整简介", "director": "导演", "actor": "演员", "type": "类型", "year": "年份", "area": "地区"}

源信息：
${validDetails.map((d, i) => `源${i + 1}: ${JSON.stringify({ name: d.name, desc: d.desc?.substring(0, 200), director: d.director, actor: d.actor, type: d.type, year: d.year, area: d.area })}`).join('\n')}`

  try {
    const res = await fetch(`${settings.aiUrl}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${settings.aiKey}` },
      body: JSON.stringify({ model: settings.aiModel || 'gpt-4o-mini', messages: [{ role: 'user', content: prompt }], temperature: 0.1 }),
    })
    const data = await res.json()
    const content = data.choices?.[0]?.message?.content || ''
    const jsonMatch = content.match(/\{[\s\S]*\}/)
    if (!jsonMatch) return validDetails[0]
    const parsed = JSON.parse(jsonMatch[0])
    return { ...validDetails[0], ...parsed }
  } catch {
    return validDetails[0]
  }
}

export const useStore = create((set, get) => ({
  configUrl: '',
  config: null,
  configHistory: loadLS(CONFIG_HISTORY_KEY, []),
  liveHistory: loadLS(LIVE_HISTORY_KEY, []),
  bootstrapped: false,

  sources: [],
  // uid -> {alive, ms, error}，由 checkSourceHealth 后台填
  sourceHealth: {},
  sourceHealthLoading: false,
  // 搜索结果的可播性探测进度
  playProbeToken: 0,
  playProbe: { done: 0, total: 0, running: false },
  // 换关键词重新搜索时自增，旧一轮的搜索结果全部作废
  searchToken: 0,
  // 搜索结果的暂存区：先放这里，验过可播才交给 wallVideos（控件的数据源）
  searchBuffer: [],
  selectedSourceUid: '',

  classes: [],
  activeClassId: '',

  wallVideos: [],
  wallMode: 'home',
  wallTitle: '',
  wallPagination: { page: 1, pageCount: 1, total: 0 },
  searchKeyword: '',
  searchProgress: { active: false, total: 0, completed: 0, aiProcessing: false },
  searchCache: null,
  searchHistory: loadLS(SEARCH_HISTORY_KEY, []),

  currentDetail: null,
  detailCache: {},

  currentPlayback: null,

  history: loadLS(configHistoryKey(localStorage.getItem('playhub:configUrl') || ''), []),

  liveGroups: [],
  liveChannels: [],
  currentLiveChannelId: '',
  currentLiveSourceIndex: 0,
  liveSummary: null,
  // 配置里 lives 声明的平台直播源：设置页当成「平台默认提供的选项」列出来，
  // 和用户自己粘的「历史直播源」分开——前者删不掉，后者是个人的。
  configLives: [],

  settings: loadSettings(),

  loading: { config: false, wall: false, detail: false, player: false },

  getSelectedSource() {
    return get().sources.find((x) => x.uid === get().selectedSourceUid) || get().sources[0] || null
  },

  async bootstrap() {
    try {
      const settings = loadSettings()
      const configUrl = localStorage.getItem('playhub:configUrl') || ''
      const selectedSourceUid = localStorage.getItem('playhub:selectedSourceUid') || ''
      set({ settings, configUrl, selectedSourceUid, bootstrapped: true })
      if (configUrl) {
        try {
          await get().loadConfig(configUrl)
        } catch (err) {
          console.error('loadConfig error in bootstrap:', err)
        }
      } else {
        // 浏览器里没存过配置地址 —— 先加载系统自带的那条（师兄本地配置）。
        // host.docker.internal 只有本机解析得了，手机上把它换成本机地址再试一次；
        // 两条都打不开才退回服务端内置的默认配置。
        let loaded = false
        const builtin = BUILTIN_CONFIGS[0].url
        const alt = builtin.replace('host.docker.internal', window.location.hostname)
        for (const url of [builtin, alt]) {
          try {
            await get().loadConfig(url)
            if (get().sources.length > 0) {
              loaded = true
              break
            }
          } catch (err) {
            console.error('builtin config error in bootstrap:', err)
          }
        }
        if (!loaded) {
          try {
            const res = await api.getConfig()
            const cfg = res && (res.config || res)
            if (cfg && (cfg.sites || []).length) {
              await get().adoptConfig(cfg, '', { persist: false })
            }
          } catch (err) {
            console.error('default config error in bootstrap:', err)
          }
        }
      }
    } catch (err) {
      console.error('bootstrap error:', err)
      set({ bootstrapped: true })
    }
  },

  async loadConfig(url) {
    set((s) => ({ loading: { ...s.loading, config: true } }))
    try {
      const res = await api.loadConfig(url)
      const cfg = res.config || res
      await get().adoptConfig(cfg, url)
    } catch (err) {
      console.error('loadConfig error:', err)
      throw err
    } finally {
      set((s) => ({ loading: { ...s.loading, config: false } }))
    }
  },

  /**
   * Apply a config payload that is already in hand — either one we just loaded from a URL, or the
   * server's bundled default. `persist` is false for the bundled default: its origin is a
   * classpath location, not something loadConfig() could ever fetch again, so storing it would
   * break the next bootstrap.
   */
  async adoptConfig(cfg, url, { persist = true } = {}) {
    const sites = (cfg.sites || []).filter((s) => s.searchable !== 0)
    const classes = normalizeClasses(cfg)
    // 播放走代理还是直链按配置声明，别再每次启动探一遍。
    setProxyRules(cfg.proxyRules)

    const skipApis = new Set(['csp_Config', 'csp_LocalFile', 'csp_YGP', 'csp_Push', 'csp_Market', 'csp_Douban'])
    const prevUid = get().selectedSourceUid
    let selectedUid = ''
    if (prevUid) {
      const prev = sites.find((s) => s.uid === prevUid)
      if (prev && !skipApis.has(prev.api)) selectedUid = prevUid
    }
    if (!selectedUid) {
      const rec = sites.find((s) => s.searchable !== 0 && !skipApis.has(s.api)) || sites[0]
      selectedUid = rec?.uid || ''
    }

    set({
      configUrl: url, config: cfg, sources: sites, selectedSourceUid: selectedUid,
      classes: classes.length ? classes : get().classes,
      activeClassId: '', searchCache: null, bootstrapped: true,
      history: loadLS(configHistoryKey(url), []),
      // 配置里 lives 声明的平台直播源，设置页的直播源下拉会把它们列在最前面
      configLives: (cfg.lives || []).filter((l) => /^https?:\/\//i.test(String((l && l.api) || '').trim())),
    })
    if (persist && url) {
      localStorage.setItem('playhub:configUrl', url)
      localStorage.setItem('playhub:selectedSourceUid', selectedUid)
      get().addConfigHistory(url)
    }

    // 直播源的默认地址来自配置里的 lives：从没在设置里配过就用它，
    // 配过就尊重用户的选择（换配置也不该把人家手动填的地址冲掉）。
    get().applyDefaultLiveSource(cfg)

    if (selectedUid) await get().loadHome()

    // 体检放后台跑，不挡着用户看首页。结果出来之前搜索照常，出来之后死源自动
    // 从聚合搜索里排除（后端按会话记住），列表上也会标出来。
    get().checkSourceHealth()
  },

  /**
   * 把配置里的 lives[0].api 当作默认直播源。
   * 只在「从没配过」时生效 —— liveSourceUrl 空字符串就等于没配过；
   * 用户在设置里换过源之后，这条再也不会覆盖他。
   */
  applyDefaultLiveSource(cfg) {
    if (get().settings.liveSourceUrl) return
    const lives = (cfg && cfg.lives) || []
    const entry = lives.find((l) => /^https?:\/\//i.test(String((l && l.api) || '').trim()))
    if (!entry) return
    get().updateSettings({ liveSourceUrl: String(entry.api).trim() })
  },

  async checkSourceHealth() {
    if (get().sourceHealthLoading || !get().sources.length) return
    set({ sourceHealthLoading: true, sourceHealth: {} })
    // 64 个源全跑完要一分多钟，等全量返回再标记的话要干等。走 SSE 收到一条标一条。
    const es = new EventSource('/api/config/health/stream')
    const finish = () => {
      es.close()
      set({ sourceHealthLoading: false })
    }
    es.addEventListener('source', (e) => {
      try {
        const row = JSON.parse(e.data)
        set((s) => ({ sourceHealth: { ...s.sourceHealth, [row.uid]: row } }))
      } catch {}
    })
    es.addEventListener('done', finish)
    // EventSource 断线会自动重连，这里是一次性任务，出错直接收工
    es.onerror = () => { if (es.readyState === 2) finish() }
  },

  addConfigHistory(url) {
    const list = get().configHistory.filter((u) => u !== url)
    list.unshift(url)
    const trimmed = list.slice(0, 10)
    set({ configHistory: trimmed })
    saveLS(CONFIG_HISTORY_KEY, trimmed)
  },

  removeConfigHistory(url) {
    const list = get().configHistory.filter((u) => u !== url)
    set({ configHistory: list })
    saveLS(CONFIG_HISTORY_KEY, list)
  },

  addLiveHistory(url) {
    const list = get().liveHistory.filter((u) => u !== url)
    list.unshift(url)
    const trimmed = list.slice(0, 10)
    set({ liveHistory: trimmed })
    saveLS(LIVE_HISTORY_KEY, trimmed)
  },

  removeLiveHistory(url) {
    const list = get().liveHistory.filter((u) => u !== url)
    set({ liveHistory: list })
    saveLS(LIVE_HISTORY_KEY, list)
  },

  clearLiveHistory() {
    set({ liveHistory: [] })
    saveLS(LIVE_HISTORY_KEY, [])
  },

  /**
   * 加载直播源。**成功之后才写设置和历史** —— 地址填错了不能把能用的那条冲掉，
   * 而且要让调用方拿到频道数，界面上才说得出「生效了没」。
   */
  async loadLiveSource(url, epgUrl) {
    const target = String(url || '').trim()
    if (!target) throw new Error('请输入直播源地址')
    const count = await get().loadLiveData(target, epgUrl ?? get().settings.liveEpgUrl)
    if (!count) throw new Error('这份直播源里一个频道都没解析出来')
    get().updateSettings({ liveSourceUrl: target })
    get().addLiveHistory(target)
    return count
  },

  addSearchHistory(keyword) {
    const list = get().searchHistory.filter((k) => k !== keyword)
    list.unshift(keyword)
    const trimmed = list.slice(0, MAX_SEARCH_HISTORY)
    set({ searchHistory: trimmed })
    saveLS(SEARCH_HISTORY_KEY, trimmed)
  },

  removeSearchHistory(keyword) {
    const list = get().searchHistory.filter((k) => k !== keyword)
    set({ searchHistory: list })
    saveLS(SEARCH_HISTORY_KEY, list)
  },

  clearSearchHistory() {
    set({ searchHistory: [] })
    saveLS(SEARCH_HISTORY_KEY, [])
  },

  async selectSource(uid) {
    set({ selectedSourceUid: uid, searchCache: null, wallVideos: [], wallMode: 'home' })
    localStorage.setItem('playhub:selectedSourceUid', uid)
    await get().loadHome()
  },

  async loadHome() {
    const source = get().getSelectedSource()
    if (!source) {
      set({ wallVideos: [], loading: { ...get().loading, wall: false } })
      return
    }
    set((s) => ({ loading: { ...s.loading, wall: true }, wallMode: 'home', wallTitle: source.name, searchCache: null }))
    try {
      const payload = await api.sourceHome(source.uid)
      const classes = normalizeClasses(payload)
      if (classes.length) set({ classes })
      const list = normalizeList(payload).map((v) => normalizeVideoCard(v, source))
      set({ wallVideos: list, wallPagination: { page: 1, pageCount: 1, total: list.length } })
      if (!list.length && classes.length) await get().loadCategory(classIdOf(classes[0]))
    } catch (err) {
      console.error('loadHome error:', err)
      set({ wallVideos: [] })
    } finally {
      set((s) => ({ loading: { ...s.loading, wall: false } }))
    }
  },

  async loadCategory(tid, page = 1) {
    const source = get().getSelectedSource()
    if (!source) return
    set((s) => ({ loading: { ...s.loading, wall: true }, wallMode: 'category', activeClassId: tid, wallTitle: get().classes.find((c) => classIdOf(c) === tid)?.type_name || tid }))
    try {
      const payload = await api.sourceCategory(source.uid, tid, page)
      const list = normalizeList(payload).map((v) => normalizeVideoCard(v, source))
      set({
        wallVideos: page === 1 ? list : [...get().wallVideos, ...list],
        wallPagination: { page: Number(payload.page || payload.pg || 1), pageCount: Number(payload.pagecount || payload.pageCount || 1), total: Number(payload.total || list.length) },
      })
    } catch (err) {
      console.error('loadCategory error:', err)
    } finally {
      set((s) => ({ loading: { ...s.loading, wall: false } }))
    }
  },

  async searchVideos(keyword) {
    if (!keyword?.trim()) return
    // 搜索进行中再点搜索 = 换一次搜索，上一次的作废。不拦着，否则只能干等。
    const token = get().searchToken + 1

    const kw = keyword.trim()
    const scope = get().settings.searchScope
    const { settings } = get()
    const useAI = settings.aiEnabled && settings.aiUrl && settings.aiKey

    get().addSearchHistory(kw)

    set({
      searchToken: token,
      wallMode: 'search', searchKeyword: kw, wallTitle: `搜索: ${kw}`,
      wallVideos: [], searchBuffer: [], searchCache: null,
      searchProgress: { active: true, total: 0, completed: 0, aiProcessing: false },
      // total 随各源陆续回来累加，探测进度从 0 开始涨
      playProbe: { done: 0, total: 0, running: true },
      loading: { ...get().loading, wall: true },
    })

    const targetSources = scope === 'current'
      ? [get().getSelectedSource()].filter(Boolean)
      : get().sources.filter((s) => s.searchable !== 0)

    const total = targetSources.length
    set((s) => ({ searchProgress: { ...s.searchProgress, total } }))

    const searchWithTimeout = async (src) => {
      const controller = new AbortController()
      const timeout = setTimeout(() => controller.abort(), 5000)
      try {
        const payload = await api.sourceSearch(src.uid, kw, false, { signal: controller.signal })
        clearTimeout(timeout)
        return normalizeList(payload).map((v) => normalizeVideoCard(v, src))
      } catch {
        clearTimeout(timeout)
        return []
      }
    }

    // Use backend multi-threaded searchAll for AI mode
    if (useAI) {
      try {
        const response = await api.searchAll(kw)
        const progressId = response.progressId

        if (progressId) {
          // Poll progress until done
          const results = await new Promise((resolve) => {
            const poll = async () => {
              try {
                const progress = await api.getProgress(progressId)
                if (progress.found) {
                  set((s) => ({ searchProgress: { ...s.searchProgress, completed: progress.completed, total: progress.total } }))
                  if (progress.done) {
                    resolve(progress.results || [])
                  } else {
                    setTimeout(poll, 300)
                  }
                } else {
                  setTimeout(poll, 300)
                }
              } catch { setTimeout(poll, 300) }
            }
            poll()
          })

          const allCards = filterRelevant(
            results.map((v) => normalizeVideoCard(v, { uid: v.source_uid || v.key, name: v.source_name || v.name })),
            kw
          )

          set((s) => ({ searchProgress: { ...s.searchProgress, aiProcessing: true } }))
          const aiResult = await aiMergeVideos(allCards, settings, kw)
          let finalVideos = allCards
          if (aiResult) {
            finalVideos = mergeVideosByName(allCards, aiResult.mapping)
            if (aiResult.best) {
              const bestIdx = finalVideos.findIndex((v) => v.name === aiResult.best)
              if (bestIdx >= 0) finalVideos[bestIdx].isBestMatch = true
            }
          }
          set({
            searchBuffer: finalVideos,
            searchCache: { keyword: kw, videos: finalVideos },
            searchProgress: { active: false, total, completed: total, aiProcessing: false },
            loading: { ...get().loading, wall: false },
          })
          get().probeSearchPlayable()
          return
        }
      } catch (err) {
        console.log('searchAll failed, falling back to frontend:', err.message)
      }
    }

    // Frontend concurrent search (fallback or AI mode)
    const allCards = []
    let completed = 0
    const queue = [...targetSources]
    const concurrency = useAI ? 4 : 4

    // 边搜边验：某个源一回来，它那批结果立刻送去探测，验过的直接进显示列表。
    // 不用等所有源都搜完才开始验，否则最慢的那个源会拖住整批结果的出现时机。
    const probeToken = ++get().playProbeToken
    const probeQueue = []
    const seqOf = new Map()
    let searchDone = false

    const probeWorker = async () => {
      while (true) {
        const card = probeQueue.shift()
        if (!card) {
          if (searchDone) return
          await new Promise((r) => setTimeout(r, 120))
          continue
        }
        let playable = false
        try {
          playable = !!(await api.probeVod(card.sourceUid, card.id))?.playable
        } catch {
          playable = false
        }
        // 期间又发起了一次新搜索，这次的结果全部作废
        if (get().playProbeToken !== probeToken || get().searchToken !== token) return
        set((s) => {
          const kept = playable ? [...s.wallVideos, card] : s.wallVideos
          // 探测是并发的，完成顺序和搜索结果的顺序不一致，按原顺序排回去
          kept.sort((a, b) => (seqOf.get(`${a.sourceUid}:${a.id}`) ?? 0) - (seqOf.get(`${b.sourceUid}:${b.id}`) ?? 0))
          return {
            playProbe: { ...s.playProbe, done: s.playProbe.done + 1 },
            wallVideos: kept,
          }
        })
      }
    }

    const worker = async () => {
      while (queue.length > 0) {
        // 换了一次搜索就立刻停手，别继续把旧关键词的结果写进暂存区
        if (get().searchToken !== token) return
        const src = queue.shift()
        if (!src) break
        const cards = await searchWithTimeout(src)
        if (get().searchToken !== token) return
        const fresh = filterRelevant(cards, kw)
        for (const c of fresh) {
          seqOf.set(`${c.sourceUid}:${c.id}`, allCards.length)
          allCards.push(c)
        }
        completed++
        if (!useAI) {
          // 只进暂存区，不动 wallVideos —— wallVideos 是控件的数据源，
          // 直接往里写就等于一搜到就显示，没验过的也会露出来。
          set((s) => ({
            searchBuffer: [...allCards],
            searchProgress: { ...s.searchProgress, completed },
            playProbe: { ...s.playProbe, total: s.playProbe.total + fresh.length },
          }))
          probeQueue.push(...fresh)
        } else {
          set((s) => ({ searchProgress: { ...s.searchProgress, completed } }))
        }
      }
    }

    // 探测线程先于搜索线程起，这样第一个源一回来就能立刻开验
    const probeWorkers = useAI ? [] : Array.from({ length: 4 }, () => probeWorker())
    const workers = Array.from({ length: Math.min(concurrency, queue.length) }, () => worker())
    await Promise.allSettled(workers)
    searchDone = true
    await Promise.allSettled(probeWorkers)
    // 搜到一半换了关键词，后面的收尾和 AI 合并都不用做了
    if (get().searchToken !== token) return
    if (get().playProbeToken === probeToken && !useAI) {
      set((s) => ({
        playProbe: { ...s.playProbe, running: false },
        searchBuffer: [],
        searchCache: { ...(s.searchCache || {}), videos: s.wallVideos },
      }))
    }

    if (useAI) {
      set((s) => ({ searchProgress: { ...s.searchProgress, aiProcessing: true } }))
      try {
        const aiResult = await aiMergeVideos(allCards, settings, kw)
        let finalVideos = allCards
        if (aiResult) {
          finalVideos = mergeVideosByName(allCards, aiResult.mapping)
          if (aiResult.best) {
            const bestIdx = finalVideos.findIndex((v) => v.name === aiResult.best)
            if (bestIdx >= 0) finalVideos[bestIdx].isBestMatch = true
          }
        }
        set({
          searchBuffer: finalVideos,
          searchCache: { keyword: kw, videos: finalVideos },
          searchProgress: { active: false, total, completed, aiProcessing: false },
          loading: { ...get().loading, wall: false },
        })
      } catch (err) {
        console.error('AI merge error:', err)
        set({
          searchBuffer: allCards,
          searchCache: { keyword: kw, videos: allCards },
          searchProgress: { active: false, total, completed, aiProcessing: false },
          loading: { ...get().loading, wall: false },
        })
      }
    } else {
      // 非 AI 路径已经边搜边验完了，这里只收尾，不再回填暂存区
      set({
        searchProgress: { active: false, total, completed, aiProcessing: false },
        loading: { ...get().loading, wall: false },
      })
      return
    }

    get().probeSearchPlayable()
  },

  // 搜索结果只给得出片名，能不能播得实际走一遍播放链才知道（师兄•APP 首页正常，
  // 播放地址跳到 aibox.eu.org 却是 402）。所以先验后显：探过一条显示一条，不先铺
  // 一屏再往回删 —— 那样闪一下又消失，比慢更难受。
  async probeSearchPlayable() {
    const token = ++get().playProbeToken
    const cards = get().searchBuffer || []
    if (!cards.length) return
    const order = new Map(cards.map((c, i) => [`${c.sourceUid}:${c.id}`, i]))
    set({ wallVideos: [], playProbe: { done: 0, total: cards.length, running: true } })

    const queue = [...cards]
    const workers = Array.from({ length: Math.min(4, queue.length) }, async () => {
      while (queue.length) {
        const card = queue.shift()
        if (!card) break
        let playable = false
        try {
          const r = await api.probeVod(card.sourceUid, card.id)
          playable = !!r?.playable
        } catch {
          playable = false
        }
        // 期间又发起了一次新搜索，这次的结果全部作废
        if (get().playProbeToken !== token) return
        set((s) => {
          const kept = playable ? [...s.wallVideos, card] : s.wallVideos
          // 探测是并发的，完成顺序和搜索结果的顺序不一致，按原顺序排回去
          kept.sort((a, b) => (order.get(`${a.sourceUid}:${a.id}`) ?? 0) - (order.get(`${b.sourceUid}:${b.id}`) ?? 0))
          return {
            playProbe: { ...s.playProbe, done: s.playProbe.done + 1 },
            wallVideos: kept,
          }
        })
      }
    })
    await Promise.allSettled(workers)
    if (get().playProbeToken === token) {
      set((s) => ({
        playProbe: { ...s.playProbe, running: false },
        searchBuffer: [],
        searchCache: { ...(s.searchCache || {}), videos: s.wallVideos },
      }))
    }
  },

  async ensureDetail(sourceUid, vodId, options = {}) {
    const cacheKey = `${sourceUid}::${vodId}`
    if (!options.force && get().detailCache[cacheKey]) {
      set({ currentDetail: get().detailCache[cacheKey] })
      return get().detailCache[cacheKey]
    }
    set((s) => ({ loading: { ...s.loading, detail: true } }))
    try {
      const payload = await api.sourceDetail(sourceUid, vodId)
      const source = get().sources.find((s) => s.uid === sourceUid)
      const detail = normalizeDetail(payload, source)
      if (!detail) throw new Error('详情数据为空')
      // 有的源（稀饭动漫）detail 里根本不回 vod_id，normalizeDetail 只能拿到空串。
      // id 空了会连锁两处：播放页的「详情」按钮渲染条件是 source && vod，直接消失；
      // groupKey 退化成 `<uid>::`，同源所有片共用一条历史。
      if (!detail.id) detail.id = vodId
      set((s) => ({ currentDetail: detail, detailCache: { ...s.detailCache, [cacheKey]: detail } }))
      return detail
    } catch (err) {
      console.error('ensureDetail error:', err)
      return null
    } finally {
      set((s) => ({ loading: { ...s.loading, detail: false } }))
    }
  },

  async ensureGroupDetail(sources) {
    set((s) => ({ loading: { ...s.loading, detail: true } }))
    try {
      for (const src of sources) {
        try {
          const payload = await api.sourceDetail(src.uid, src.vodId)
          const source = get().sources.find((s) => s.uid === src.uid) || src
          const detail = normalizeDetail(payload, source)
          if (detail && detail.playGroups?.length > 0) {
            set((s) => ({ currentDetail: detail }))
            return detail
          }
        } catch { continue }
      }
      return null
    } finally {
      set((s) => ({ loading: { ...s.loading, detail: false } }))
    }
  },

  async ensureGroupLines(sources, onProgress, onAiProcessing) {
    const cacheKey = sources.map((s) => `${s.uid}:${s.vodId}`).sort().join('|')
    const cached = groupLinesCache.get(cacheKey)
    if (cached && Date.now() - cached.time < 86400000) return cached

    const allLines = []
    const allDetails = []
    const total = sources.length

    onProgress?.(0, total)

    try {
      const items = sources.map((src) => ({ key: src.uid, id: src.vodId }))
      const response = await api.batchDetail(items)
      const progressId = response.progressId

      if (progressId) {
        // Poll progress until done
        const results = await new Promise((resolve, reject) => {
          const poll = async () => {
            try {
              const progress = await api.getProgress(progressId)
              if (progress.found) {
                onProgress?.(progress.completed, progress.total)
                if (progress.done) {
                  resolve(progress.results || [])
                } else {
                  setTimeout(poll, 300)
                }
              } else {
                setTimeout(poll, 300)
              }
            } catch (err) {
              reject(err)
            }
          }
          poll()
        })

        // Process results
        for (const r of results) {
          if (r.detail) {
            const source = get().sources.find((s) => s.uid === r.key) || { uid: r.key, name: r.key }
            const detail = normalizeDetail(r.detail, source)
            if (detail?.playGroups?.length) {
              allDetails.push(detail)
              for (const group of detail.playGroups) {
                allLines.push({
                  sourceUid: r.key,
                  sourceName: source.name,
                  groupName: group.flag,
                  displayName: `${source.name}-${group.flag}`,
                  episodes: group.episodes || [],
                })
              }
            }
          }
        }
      } else {
        // No progressId, use results directly
        const results = response.results || response
        for (let i = 0; i < results.length; i++) {
          const r = results[i]
          if (r.detail) {
            const source = get().sources.find((s) => s.uid === r.key) || { uid: r.key, name: r.key }
            const detail = normalizeDetail(r.detail, source)
            if (detail?.playGroups?.length) {
              allDetails.push(detail)
              for (const group of detail.playGroups) {
                allLines.push({
                  sourceUid: r.key,
                  sourceName: source.name,
                  groupName: group.flag,
                  displayName: `${source.name}-${group.flag}`,
                  episodes: group.episodes || [],
                })
              }
            }
          }
          onProgress?.(i + 1, total)
        }
      }
    } catch (err) {
      console.error('batchDetail error, falling back:', err)
      let done = 0
      for (const src of sources) {
        try {
          const payload = await api.sourceDetail(src.uid, src.vodId)
          const source = get().sources.find((s) => s.uid === src.uid) || src
          const detail = normalizeDetail(payload, source)
          if (detail?.playGroups?.length) {
            allDetails.push(detail)
            for (const group of detail.playGroups) {
              allLines.push({
                sourceUid: src.uid,
                sourceName: src.name,
                groupName: group.flag,
                displayName: `${src.name}-${group.flag}`,
                episodes: group.episodes || [],
              })
            }
          }
        } catch {}
        done++
        onProgress?.(done, total)
      }
    }

    onProgress?.(total, total)

    let bestDetail = allDetails.find((d) => d.desc && d.director && d.actor) || allDetails[0] || null

    const { settings } = get()
    if (settings.aiEnabled && settings.aiUrl && settings.aiKey && allDetails.length > 1) {
      onAiProcessing?.(true)
      const merged = await aiMergeDetails(allDetails, settings)
      if (merged) bestDetail = merged
      onAiProcessing?.(false)
    }

    const result = { lines: allLines, detail: bestDetail, time: Date.now() }
    groupLinesCache.set(cacheKey, result)
    return result
  },

  async playEpisode(sourceUid, vodId, flagName, episodeIndex) {
    const detail = get().currentDetail
    if (!detail) return null
    set((s) => ({ loading: { ...s.loading, player: true } }))
    try {
      const group = detail.playGroups.find((g) => g.flag === flagName)
      if (!group) return null
      const episode = group.episodes[episodeIndex]
      if (!episode) return null
      let playUrl = episode.id || episode.url
      try {
        const playPayload = await api.sourcePlay(sourceUid, flagName, episode.id || episode.url)
        playUrl = buildPlayableUrl(playPayload, episode.id || episode.url)
      } catch {}
      const playback = { sourceUid, vodId, title: detail.name, poster: detail.pic, flagName, episodeIndex, episodeName: episode.name, url: playUrl }
      set({ currentPlayback: playback })
      get().upsertHistory(playback)
      return playback
    } catch (err) {
      console.error('playEpisode error:', err)
      return null
    } finally {
      set((s) => ({ loading: { ...s.loading, player: false } }))
    }
  },

  async autoSelectAndPlay(sources, vodId, flagName, episodeIndex) {
    set((s) => ({ loading: { ...s.loading, player: true } }))
    for (const src of sources) {
      try {
        const uid = src.uid || src.key
        const payload = await api.sourceDetail(uid, vodId)
        const source = get().sources.find((s) => s.uid === uid) || src
        const detail = normalizeDetail(payload, source)
        if (!detail) continue
        const group = detail.playGroups.find((g) => g.flag === flagName) || detail.playGroups[0]
        if (!group?.episodes?.length) continue
        const epIdx = Math.min(episodeIndex || 0, group.episodes.length - 1)
        const episode = group.episodes[epIdx]
        let playUrl = episode.id || episode.url
        try {
          const playPayload = await api.sourcePlay(uid, group.flag, episode.id || episode.url)
          playUrl = buildPlayableUrl(playPayload, episode.id || episode.url)
        } catch {}
        const playback = { sourceUid: uid, vodId, title: detail.name, poster: detail.pic, flagName: group.flag, episodeIndex: epIdx, episodeName: episode.name, url: playUrl, detail }
        set({ currentPlayback: playback, currentDetail: detail })
        get().upsertHistory(playback)
        return playback
      } catch { continue }
    }
    set((s) => ({ loading: { ...s.loading, player: false } }))
    return null
  },

  upsertHistory(entry) {
    const key = groupKey(entry)
    const existing = get().history.find((h) => groupKey(h) === key)
    const historyEntry = {
      ...entry,
      timestamp: Date.now(),
      sources: entry.sources || undefined,
      isGroup: entry.isGroup || undefined,
      lineIndex: entry.lineIndex ?? 0,
      episodeIndex: entry.episodeIndex ?? 0,
      currentTime: entry.currentTime ?? 0,
      // 每一集各自的进度要留着。这条记录是「按剧一条」，切集会用新的 episodeIndex
      // 和 currentTime:0 整条覆盖 —— 不合并 epTimes 的话，第一集放到 15 分钟、
      // 切去第二集再切回来，第一集的进度已经没了，只能从第 0 帧开始。
      epTimes: { ...(existing?.epTimes || {}), ...(entry.epTimes || {}) },
    }

    const list = get().history.filter((h) => groupKey(h) !== key)
    list.unshift(historyEntry)
    const trimmed = list.slice(0, MAX_HISTORY)
    set({ history: trimmed })
    saveLS(configHistoryKey(get().configUrl), trimmed)
  },

  updateHistoryEntry(patch) {
    const key = groupKey(patch)
    const list = get().history.map((h) => {
      if (groupKey(h) === key) {
        return { ...h, ...patch, timestamp: Date.now() }
      }
      return h
    })
    set({ history: list })
    saveLS(configHistoryKey(get().configUrl), list)
  },

  updateHistoryTime(sourceUid, vodId, currentTime, isGroup, title, episodeIndex) {
    const list = get().history.map((h) => {
      let match = false
      if (isGroup && h.isGroup) {
        match = h.title === title
      } else if (!isGroup && !h.isGroup) {
        match = h.sourceUid === sourceUid && h.vodId === vodId
      }
      if (match) {
        // episodeIndex 必须跟着一起写。只存 currentTime 的话，播放页里切了集
        // （切集不走 upsertHistory）进度就会记到上一集头上 —— 回详情页点那一集，
        // 条件 episodeIndex 相等成立，直接跳到另一集的位置，进度条停在半路。
        const t = Math.floor(currentTime)
        const epTimes = { ...(h.epTimes || {}) }
        if (Number.isInteger(episodeIndex)) epTimes[episodeIndex] = t
        return {
          ...h,
          currentTime: t,
          epTimes,
          ...(Number.isInteger(episodeIndex) ? { episodeIndex } : {}),
          timestamp: Date.now(),
        }
      }
      return h
    })
    set({ history: list })
    saveLS(configHistoryKey(get().configUrl), list)
  },

  getHistoryEntry(sourceUid, vodId, isGroup, title) {
    return get().history.find((h) => {
      if (isGroup && h.isGroup) return h.title === title
      if (!isGroup && !h.isGroup) return h.sourceUid === sourceUid && h.vodId === vodId
      return false
    })
  },

  // 删单条记录。匹配键必须和 upsertHistory 用的 groupKey 一致，
  // 否则「按剧一条」的分组记录删不掉。
  removeHistory(entry) {
    const key = groupKey(entry)
    const list = get().history.filter((h) => groupKey(h) !== key)
    set({ history: list })
    saveLS(configHistoryKey(get().configUrl), list)
  },

  clearHistory() {
    set({ history: [] })
    saveLS(configHistoryKey(get().configUrl), [])
  },

  async loadLiveData(playlistUrl, epgUrl) {
    if (!playlistUrl) throw new Error('直播源地址为空')
    try {
      const res = await api.liveBootstrap(playlistUrl, epgUrl)
      const rawChannels = res.channels || []
      const channelMap = new Map()
      for (const ch of rawChannels) {
        const name = String(ch.name || '').trim()
        if (!name) continue
        if (!channelMap.has(name)) {
          channelMap.set(name, { id: ch.id || name, name, group: ch.group || '未分组', logo: ch.logo || '', sources: [], programmes: [] })
        }
        const entry = channelMap.get(name)
        if (ch.url) entry.sources.push({ url: ch.url, label: `源${entry.sources.length + 1}` })
        if (ch.programmes?.length) entry.programmes = ch.programmes
      }
      const channels = [...channelMap.values()]
      const groupMap = new Map()
      for (const ch of channels) { groupMap.set(ch.group, (groupMap.get(ch.group) || 0) + 1) }
      const groups = [...groupMap.entries()].map(([name, count]) => ({ name, count }))
      set({ liveGroups: groups, liveChannels: channels, liveSummary: res.summary, currentLiveChannelId: channels[0]?.id || '', currentLiveSourceIndex: 0 })
      // 调用方要知道到底加载进来几个频道，否则界面上说不清「生效了没」
      return channels.length
    } catch (err) {
      console.error('loadLiveData error:', err)
      // 原来这里吞掉异常，LiveView 的 catch 永远不触发，失败时界面毫无反应
      throw err
    }
  },

  selectLiveChannel(id) { set({ currentLiveChannelId: id, currentLiveSourceIndex: 0 }) },
  selectLiveSource(index) { set({ currentLiveSourceIndex: index }) },

  selectNextLiveSource() {
    const { currentLiveChannelId, currentLiveSourceIndex, liveChannels } = get()
    const ch = liveChannels.find((c) => c.id === currentLiveChannelId)
    if (!ch) return false
    const next = currentLiveSourceIndex + 1
    if (next >= ch.sources.length) return false
    set({ currentLiveSourceIndex: next })
    return true
  },

  updateSettings(patch) {
    const next = { ...get().settings, ...patch }
    set({ settings: next })
    saveSettings(next)
  },
}))
