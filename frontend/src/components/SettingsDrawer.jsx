import React, { useState, useRef, useEffect } from 'react'
import { Form, Input, Button, Select, Space, Divider, Typography, message, List, Popconfirm, AutoComplete, Switch, Modal } from 'antd'
import { DeleteOutlined, LinkOutlined, HistoryOutlined, ClockCircleOutlined, RobotOutlined, CheckCircleOutlined, CloseCircleOutlined, LoadingOutlined, ExportOutlined, ImportOutlined, LockOutlined, ReloadOutlined, PlayCircleOutlined, VideoCameraOutlined, AppstoreOutlined, WifiOutlined, ThunderboltOutlined, IdcardOutlined } from '@ant-design/icons'
import { useStore, BUILTIN_CONFIGS } from '../stores/useStore'
import * as api from '../api'
import { deviceId, ADMIN_PORT } from '../utils/identity'

const { Text, Title } = Typography

const mbpsOf = (v) => (v == null ? null : Number(v).toFixed(1))

// 两段都拿到才判得出瓶颈。哪段缺了就不下结论 —— 缺的原因行里已经写清楚了，
// 这里再抄一遍只会让同一句话在界面上出现两次。
const verdictOf = (r) => {
  if (r.upstreamError || r.localError) return ''
  const L = r.local?.mbps
  const U = r.upstream?.mbps
  if (U == null) return ''
  if (L != null && L < 4) return `本机这一段只有 ${mbpsOf(L)} Mbps，瓶颈在手机 WiFi 或端口转发`
  if (U < 2) return `源站这一段只有 ${mbpsOf(U)} Mbps，瓶颈在片源或宽带`
  if (L != null) return `两段都够快（本机 ${mbpsOf(L)} / 源站 ${mbpsOf(U)} Mbps），卡的不是网速`
  return `源站 ${mbpsOf(U)} Mbps`
}

// 本机这段在局域网里几毫秒就跑完了，按秒四舍五入只会显示 0.0 s，看着像没测
const fmtElapsed = (ms) => (ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(1)} s`)

export default function SettingsDrawer({ onClose }) {
  const store = useStore()
  const [configInput, setConfigInput] = useState(store.configUrl || '')
  const [loading, setLoading] = useState(false)
  const [liveInput, setLiveInput] = useState(store.settings.liveSourceUrl || '')
  const [liveLoading, setLiveLoading] = useState(false)
  const [aiTesting, setAiTesting] = useState(false)
  const [aiTestResult, setAiTestResult] = useState(null)
  const [exportModalOpen, setExportModalOpen] = useState(false)
  const [importModalOpen, setImportModalOpen] = useState(false)
  const [exportPassword, setExportPassword] = useState('')
  const [importPassword, setImportPassword] = useState('')
  const [importData, setImportData] = useState('')
  const fileInputRef = useRef(null)

  const healthEntries = Object.values(store.sourceHealth || {})
  // 后端已经把 searchable=0 的源跳过了（TvboxFacadeService.probeSources），
  // 推回来的就是界面上这些，markedCount 只是探完一个标一个的进度。
  const markedCount = store.sources.filter((s) => store.sourceHealth?.[s.uid]).length
  const healthSummary = healthEntries.length
    ? {
        alive: healthEntries.filter((h) => h.alive).length,
        dead: healthEntries.filter((h) => !h.alive).length,
      }
    : null

  const [speedLoading, setSpeedLoading] = useState(false)
  const [speed, setSpeed] = useState(null)

// 播放器实际存的是 /proxy?do=…&url=<base64> 这种改写过的地址：没有 scheme，
// 直接拿去连源站会报 "URI with undefined scheme"。得先把里面的原文挖出来。
const unwrapProxyUrl = (raw) => {
  const absolute = raw.startsWith('/') ? window.location.origin + raw : raw
  try {
    const u = new URL(absolute)
    if (!u.pathname.endsWith('/proxy')) return absolute
    const inner = u.searchParams.get('url')
    if (!inner) return absolute
    if (/^https?:\/\//i.test(inner)) return inner
    // FongMi 约定里 do= 的 url 参数是 base64，解出来就是源站原地址
    const decoded = atob(inner.replace(/-/g, '+').replace(/_/g, '/'))
    return /^https?:\/\//i.test(decoded) ? decoded : absolute
  } catch {
    return absolute
  }
}

// 上次真播起来的那条地址 —— 检测就测它，测的才是会卡的那条链路。
// 超过一天的多半已经过期，测出来是 404，不如直说没得测。
const lastPlayUrl = () => {
  try {
    const raw = localStorage.getItem('playhub:lastPlay')
    if (!raw) return ''
    const v = JSON.parse(raw)
    if (!v?.url) return ''
    if (Date.now() - (v.t || 0) > 24 * 3600 * 1000) return ''
    return unwrapProxyUrl(v.url)
  } catch {
    return ''
  }
}

  const runSpeedTest = async () => {
    setSpeedLoading(true)
    setSpeed(null)
    const out = {}
    try {
      const t0 = performance.now()
      const res = await api.speedtestLocal(8 * 1024 * 1024)
      const ms = Math.max(1, performance.now() - t0)
      const bytes = res?.data ? res.data.byteLength : 0
      out.local = { bytes, ms: Math.round(ms), mbps: +(bytes * 8 / 1000 / ms).toFixed(2) }
      if (!bytes) out.localError = '本机这段一个字节都没收到'
    } catch (e) {
      out.localError = e.message || '本机这段测不了'
    }

    const url = lastPlayUrl()
    if (!url) {
      out.upstreamError = '还没播起过视频，先播一次再测源站这段'
    } else {
      try {
        const r = await api.speedtestUpstream(url, 4 * 1024 * 1024)
        if (!r || r.error) out.upstreamError = r?.error || '源站这段测不了'
        else out.upstream = r
      } catch (e) {
        out.upstreamError = e.message || '源站这段测不了'
      }
    }
    out.verdict = verdictOf(out)
    setSpeed(out)
    setSpeedLoading(false)
  }

  const handleLoadConfig = async (url) => {
    const target = (url || configInput).trim()
    if (!target) { message.warning('请输入配置地址'); return }
    setLoading(true)
    try {
      await store.loadConfig(target)
      setConfigInput(target)
      message.success('配置加载成功')
    } catch (err) {
      message.error('加载失败: ' + err.message)
    } finally {
      setLoading(false)
    }
  }

  // 直播源照数据源配置那套来：地址 + 加载按钮 + 历史列表 + 「当前使用」标记。
  // 原来只有一个受控输入框，边打字边存设置，既没有加载按钮也看不到加载结果，
  // 地址填错了还直接把能用的那条冲掉。
  const handleLoadLive = async (url) => {
    const target = String(url ?? liveInput).trim()
    if (!target) { message.warning('请输入直播源地址'); return }
    setLiveLoading(true)
    try {
      const count = await store.loadLiveSource(target)
      setLiveInput(target)
      message.success(`直播源已加载：${count} 个频道`)
    } catch (err) {
      message.error('加载失败: ' + (err?.message || err))
    } finally {
      setLiveLoading(false)
    }
  }

  const liveHistoryOptions = store.liveHistory.map((url) => ({
    value: url,
    label: (
      <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <ClockCircleOutlined style={{ color: '#999', fontSize: 12 }} />
        <Text ellipsis style={{ flex: 1, fontSize: 13 }}>{url}</Text>
      </div>
    ),
  }))

  // 配置里 lives 声明的平台直播源排在下拉最前面，标成「平台源」——它们是平台自带的，
  // 不是用户粘进来的，所以不进历史、也删不掉。选中任意一项都直接走 handleLoadLive 加载。
  const platformLiveOptions = store.configLives.map((l) => ({
    value: String(l.api).trim(),
    label: (
      <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <VideoCameraOutlined style={{ color: '#1677ff', fontSize: 12 }} />
        <Text ellipsis style={{ flex: 1, fontSize: 13 }}>{l.name || l.api}</Text>
        <Text type="secondary" style={{ fontSize: 11 }}>平台源</Text>
      </div>
    ),
  }))
  const platformLiveSet = new Set(platformLiveOptions.map((o) => o.value))
  const liveOptions = [
    ...platformLiveOptions,
    ...liveHistoryOptions.filter((o) => !platformLiveSet.has(o.value)),
  ]

  const historyOptions = store.configHistory.map((url) => ({
    value: url,
    label: (
      <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <ClockCircleOutlined style={{ color: '#999', fontSize: 12 }} />
        <Text ellipsis style={{ flex: 1, fontSize: 13 }}>{url}</Text>
      </div>
    ),
  }))

  // 系统自带的配置排在下拉最前面，标成「内置」—— 跟平台直播源一个道理：
  // 不是用户粘进来的，所以不进历史、删不掉。
  const builtinConfigSet = new Set(BUILTIN_CONFIGS.map((c) => c.url))
  const builtinConfigOptions = BUILTIN_CONFIGS.map((c) => ({
    value: c.url,
    label: (
      <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <AppstoreOutlined style={{ color: '#1677ff', fontSize: 12 }} />
        <Text ellipsis style={{ flex: 1, fontSize: 13 }}>{c.name}</Text>
        <Text type="secondary" style={{ fontSize: 11 }}>内置</Text>
      </div>
    ),
  }))
  const configOptions = [
    ...builtinConfigOptions,
    ...historyOptions.filter((o) => !builtinConfigSet.has(o.value)),
  ]

  const handleTestAi = async () => {
    const { aiUrl, aiKey, aiModel } = store.settings
    if (!aiUrl || !aiKey) { message.warning('请先填写 AI 接口地址和 API Key'); return }
    setAiTesting(true)
    setAiTestResult(null)
    try {
      const res = await fetch(`${aiUrl}/v1/chat/completions`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${aiKey}` },
        body: JSON.stringify({ model: aiModel || 'gpt-4o-mini', messages: [{ role: 'user', content: '回复"OK"' }], max_tokens: 10 }),
      })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (data.choices?.[0]?.message?.content) {
        setAiTestResult({ ok: true, model: data.model || aiModel })
      } else {
        setAiTestResult({ ok: false, error: '返回格式异常' })
      }
    } catch (err) {
      setAiTestResult({ ok: false, error: err.message })
    } finally {
      setAiTesting(false)
    }
  }

  const encryptData = (data, password) => {
    const jsonStr = JSON.stringify(data)
    const encoded = btoa(unescape(encodeURIComponent(jsonStr)))
    if (!password) return encoded
    // Simple XOR encryption with password
    let result = ''
    for (let i = 0; i < encoded.length; i++) {
      result += String.fromCharCode(encoded.charCodeAt(i) ^ password.charCodeAt(i % password.length))
    }
    return btoa(result)
  }

  const decryptData = (encrypted, password) => {
    try {
      if (!password) {
        return JSON.parse(decodeURIComponent(escape(atob(encrypted))))
      }
      const decoded = atob(encrypted)
      let result = ''
      for (let i = 0; i < decoded.length; i++) {
        result += String.fromCharCode(decoded.charCodeAt(i) ^ password.charCodeAt(i % password.length))
      }
      return JSON.parse(decodeURIComponent(escape(atob(result))))
    } catch {
      throw new Error('解密失败，密码可能不正确')
    }
  }

  const handleExport = () => {
    if (!exportPassword) { message.warning('请设置配置密码'); return }
    const configData = {
      configUrl: store.configUrl,
      settings: store.settings,
      configHistory: store.configHistory,
      searchHistory: store.searchHistory,
    }
    const encrypted = encryptData(configData, exportPassword)
    const blob = new Blob([encrypted], { type: 'text/plain' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `playhub-config-${Date.now()}.txt`
    a.click()
    URL.revokeObjectURL(url)
    message.success('配置已导出')
    setExportModalOpen(false)
    setExportPassword('')
  }

  const handleImport = () => {
    if (!importData.trim()) { message.warning('请粘贴配置数据'); return }
    if (!importPassword) { message.warning('请输入配置密码'); return }
    try {
      const configData = decryptData(importData.trim(), importPassword)
      if (configData.configUrl) {
        store.loadConfig(configData.configUrl)
      }
      if (configData.settings) {
        store.updateSettings(configData.settings)
      }
      if (configData.configHistory) {
        // Merge config history
        const merged = [...new Set([...configData.configHistory, ...store.configHistory])].slice(0, 10)
        store.configHistory = merged
        localStorage.setItem('playhub:config-history', JSON.stringify(merged))
      }
      message.success('配置导入成功')
      setImportModalOpen(false)
      setImportPassword('')
      setImportData('')
    } catch (err) {
      message.error(err.message || '导入失败')
    }
  }

  const handleFileImport = (e) => {
    const file = e.target.files[0]
    if (!file) return
    const reader = new FileReader()
    reader.onload = (ev) => {
      setImportData(ev.target.result)
    }
    reader.readAsText(file)
    e.target.value = '' // Reset file input
  }

  return (
    <div>
      <Title level={5} style={{ marginBottom: 16 }}>数据源配置</Title>
      <Form layout="vertical">
        <Form.Item label="配置地址" style={{ marginBottom: 12 }}>
          <Space.Compact style={{ width: '100%' }}>
            <AutoComplete
              value={configInput}
              options={configOptions}
              onChange={setConfigInput}
              onSelect={(val) => { setConfigInput(val); handleLoadConfig(val) }}
              style={{ flex: 1 }}
            >
              <Input prefix={<LinkOutlined />} placeholder="输入 TVBox 配置 JSON 地址" onPressEnter={() => handleLoadConfig()} />
            </AutoComplete>
            <Button type="primary" loading={loading} onClick={() => handleLoadConfig()}>加载</Button>
          </Space.Compact>
        </Form.Item>
      </Form>

      <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
        <AppstoreOutlined style={{ color: '#1677ff', fontSize: 13 }} />
        <Text type="secondary" style={{ fontSize: 13 }}>内置配置</Text>
      </div>
      <List
        size="small"
        dataSource={BUILTIN_CONFIGS}
        renderItem={(c) => (
          <List.Item
            style={{ padding: '8px 12px', borderRadius: 8, marginBottom: 4, background: store.configUrl === c.url ? '#e6f4ff' : '#fafafa', border: store.configUrl === c.url ? '1px solid #91caff' : '1px solid #f0f0f0', cursor: 'pointer', transition: 'all 0.2s ease' }}
            onClick={() => { setConfigInput(c.url); handleLoadConfig(c.url) }}
          >
            <List.Item.Meta
              title={<Text ellipsis style={{ maxWidth: 300, fontSize: 13, fontWeight: store.configUrl === c.url ? 600 : 400 }}>{c.name}</Text>}
              description={
                <>
                  <Text ellipsis style={{ maxWidth: 300, fontSize: 11, color: '#999', display: 'block' }}>{c.url}</Text>
                  {store.configUrl === c.url
                    ? <Text style={{ fontSize: 11, color: '#52c41a' }}>当前使用</Text>
                    : <Text type="secondary" style={{ fontSize: 11 }}>点击加载</Text>}
                </>
              }
            />
          </List.Item>
        )}
      />

      {store.configHistory.length > 0 && (
        <>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
            <HistoryOutlined style={{ color: '#999', fontSize: 13 }} />
            <Text type="secondary" style={{ fontSize: 13 }}>历史配置</Text>
          </div>
          <List
            size="small"
            dataSource={store.configHistory}
            renderItem={(url) => (
              <List.Item
                style={{ padding: '8px 12px', borderRadius: 8, marginBottom: 4, background: store.configUrl === url ? '#e6f4ff' : '#fafafa', border: store.configUrl === url ? '1px solid #91caff' : '1px solid #f0f0f0', cursor: 'pointer', transition: 'all 0.2s ease' }}
                onClick={() => { setConfigInput(url); handleLoadConfig(url) }}
                actions={[
                  <Popconfirm title="确定删除？" onConfirm={(e) => { e?.stopPropagation(); store.removeConfigHistory(url) }} onCancel={(e) => e?.stopPropagation()}>
                    <Button type="text" size="small" danger icon={<DeleteOutlined />} onClick={(e) => e.stopPropagation()} />
                  </Popconfirm>,
                ]}
              >
                <List.Item.Meta
                  title={<Text ellipsis style={{ maxWidth: 260, fontSize: 13, fontWeight: store.configUrl === url ? 600 : 400 }}>{url}</Text>}
                  description={store.configUrl === url ? <Text style={{ fontSize: 11, color: '#52c41a' }}>当前使用</Text> : null}
                />
              </List.Item>
            )}
          />
        </>
      )}

      <Divider />

      <Title level={5} style={{ marginBottom: 16 }}>搜索设置</Title>
      <Form layout="vertical">
        <Form.Item label="搜索范围">
          <Select
            value={store.settings.searchScope}
            onChange={(v) => store.updateSettings({ searchScope: v })}
            options={[
              { label: '全部源', value: 'all' },
              { label: '当前源', value: 'current' },
            ]}
          />
        </Form.Item>
      </Form>

      <Divider />

      <Title level={5} style={{ marginBottom: 16 }}>
        <RobotOutlined style={{ marginRight: 8 }} />
        AI 增强
      </Title>
      <Form layout="vertical">
        <Form.Item label="启用 AI 增强">
          <Switch
            checked={store.settings.aiEnabled}
            onChange={(v) => store.updateSettings({ aiEnabled: v })}
          />
          <Text type="secondary" style={{ marginLeft: 12, fontSize: 13 }}>
            使用 AI 增强您的视频播放体验
          </Text>
        </Form.Item>
        {store.settings.aiEnabled && (
          <>
            <Form.Item label="AI 接口地址">
              <Input
                placeholder="如: https://api.openai.com"
                value={store.settings.aiUrl}
                onChange={(e) => store.updateSettings({ aiUrl: e.target.value })}
              />
              <Text type="secondary" style={{ fontSize: 12 }}>
                仅支持 OpenAI completions 模式，填写 baseURL，域名后不加 /
              </Text>
            </Form.Item>
            <Form.Item label="模型 ID">
              <Input
                placeholder="如: gpt-4o-mini, deepseek-chat"
                value={store.settings.aiModel}
                onChange={(e) => store.updateSettings({ aiModel: e.target.value })}
              />
            </Form.Item>
            <Form.Item label="API Key">
              <Input.Password
                placeholder="sk-..."
                value={store.settings.aiKey}
                onChange={(e) => store.updateSettings({ aiKey: e.target.value })}
              />
            </Form.Item>
            <Form.Item>
              <Space>
                <Button
                  icon={aiTesting ? <LoadingOutlined /> : undefined}
                  loading={aiTesting}
                  onClick={handleTestAi}
                >
                  测试连接
                </Button>
                {aiTestResult && (
                  aiTestResult.ok ? (
                    <Text style={{ color: '#52c41a', fontSize: 13 }}>
                      <CheckCircleOutlined style={{ marginRight: 4 }} />
                      连接成功 {aiTestResult.model && `(${aiTestResult.model})`}
                    </Text>
                  ) : (
                    <Text style={{ color: '#ff4d4f', fontSize: 13 }}>
                      <CloseCircleOutlined style={{ marginRight: 4 }} />
                      {aiTestResult.error}
                    </Text>
                  )
                )}
              </Space>
            </Form.Item>
          </>
        )}
      </Form>

      <Divider />

      <Title level={5} style={{ marginBottom: 16 }}>直播设置</Title>
      <Form layout="vertical">
        <Form.Item label="直播源地址" style={{ marginBottom: 12 }}>
          <Space.Compact style={{ width: '100%' }}>
            <AutoComplete
              value={liveInput}
              options={liveOptions}
              onChange={setLiveInput}
              onSelect={(val) => { setLiveInput(val); handleLoadLive(val) }}
              style={{ flex: 1 }}
            >
              <Input prefix={<LinkOutlined />} placeholder="输入 M3U 直播源地址" onPressEnter={() => handleLoadLive()} />
            </AutoComplete>
            <Button type="primary" loading={liveLoading} onClick={() => handleLoadLive()}>加载</Button>
          </Space.Compact>
        </Form.Item>
        <Form.Item label="EPG 地址 (可选)">
          <Input
            placeholder="输入 EPG XML 地址"
            value={store.settings.liveEpgUrl}
            onChange={(e) => store.updateSettings({ liveEpgUrl: e.target.value })}
          />
        </Form.Item>
      </Form>

      {store.liveHistory.length > 0 && (
        <>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
            <HistoryOutlined style={{ color: '#999', fontSize: 13 }} />
            <Text type="secondary" style={{ fontSize: 13 }}>历史直播源</Text>
            <Text type="secondary" style={{ fontSize: 11, marginLeft: 'auto' }}>
              当前 {store.liveChannels.length} 个频道
            </Text>
          </div>
          <List
            size="small"
            dataSource={store.liveHistory}
            renderItem={(url) => (
              <List.Item
                style={{ padding: '8px 12px', borderRadius: 8, marginBottom: 4, background: store.settings.liveSourceUrl === url ? '#e6f4ff' : '#fafafa', border: store.settings.liveSourceUrl === url ? '1px solid #91caff' : '1px solid #f0f0f0', cursor: 'pointer', transition: 'all 0.2s ease' }}
                onClick={() => { setLiveInput(url); handleLoadLive(url) }}
                actions={[
                  <Popconfirm title="确定删除？" onConfirm={(e) => { e?.stopPropagation(); store.removeLiveHistory(url) }} onCancel={(e) => e?.stopPropagation()}>
                    <Button type="text" size="small" danger icon={<DeleteOutlined />} onClick={(e) => e.stopPropagation()} />
                  </Popconfirm>,
                ]}
              >
                <List.Item.Meta
                  title={<Text ellipsis style={{ maxWidth: 260, fontSize: 13, fontWeight: store.settings.liveSourceUrl === url ? 600 : 400 }}>{url}</Text>}
                  description={store.settings.liveSourceUrl === url
                    ? <Text style={{ fontSize: 11, color: '#52c41a' }}>当前使用 · {store.liveChannels.length} 个频道</Text>
                    : <Text style={{ fontSize: 11, color: '#999' }}>点击加载</Text>}
                />
              </List.Item>
            )}
          />
        </>
      )}

      {store.sources.length > 0 && (
        <>
          <Divider />
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 16 }}>
            <Title level={5} style={{ margin: 0 }}>
              已加载源 ({store.sources.length})
              {store.sourceHealthLoading && markedCount < store.sources.length ? (
                <Text type="secondary" style={{ marginLeft: 10, fontWeight: 400, fontSize: 12 }}>
                  体检中 {markedCount}/{store.sources.length}
                </Text>
              ) : healthSummary ? (
                <Text type="secondary" style={{ marginLeft: 10, fontWeight: 400, fontSize: 12 }}>
                  {healthSummary.alive} 可用 / {healthSummary.dead} 不可用
                </Text>
              ) : null}
            </Title>
            <Button size="small" icon={<ReloadOutlined />} loading={store.sourceHealthLoading} onClick={store.checkSourceHealth}>
              体检
            </Button>
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
            {store.sources.map((s) => {
              const h = store.sourceHealth?.[s.uid]
              const dead = h && h.alive === false
              return (
                <div
                  key={s.uid}
                  title={h ? (h.alive ? `可用，${h.ms}ms` : `不可用：${h.error || '无响应'}`) : '尚未体检'}
                  style={{
                    padding: '6px 12px',
                    borderRadius: 8,
                    background: store.selectedSourceUid === s.uid ? '#e6f4ff' : '#f5f5f5',
                    border: `1px solid ${store.selectedSourceUid === s.uid ? '#91caff' : '#e8e8e8'}`,
                    fontSize: 13,
                    color: store.selectedSourceUid === s.uid ? '#1677ff' : '#666',
                    cursor: 'pointer',
                    transition: 'all 0.2s ease',
                    opacity: dead ? 0.45 : 1,
                    textDecoration: dead ? 'line-through' : 'none',
                  }}
                  onClick={() => store.selectSource(s.uid)}
                >
                  {h && (
                    h.alive
                      ? <CheckCircleOutlined style={{ color: '#52c41a', marginRight: 6, fontSize: 12 }} />
                      : <CloseCircleOutlined style={{ color: '#ff4d4f', marginRight: 6, fontSize: 12 }} />
                  )}
                  {s.name}
                </div>
              )
            })}
          </div>
        </>
      )}

      <Divider />

      {/* 网速检测：挨着线路检测。两段分开量，才说得清卡在哪一环 ——
          本机这段走的是浏览器到播放服务器，源站那段走的是 /proxy 同一条路。 */}
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 12 }}>
        <Title level={5} style={{ margin: 0 }}>
          <WifiOutlined style={{ marginRight: 8 }} />
          网速检测
        </Title>
        <Button size="small" icon={<ThunderboltOutlined />} loading={speedLoading} onClick={runSpeedTest}>
          开始检测
        </Button>
      </div>
      {speed && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 8, marginBottom: 8 }}>
          {[
            {
              label: '本机 → 播放服务器',
              main: speed.local ? `${mbpsOf(speed.local.mbps)} Mbps` : '—',
              sub: speed.local
                ? `${(speed.local.bytes / 1048576).toFixed(1)} MB / ${fmtElapsed(speed.local.ms)}`
                : (speed.localError || ''),
              bad: !!speed.localError || (speed.local && speed.local.mbps < 4),
            },
            {
              label: '播放服务器 → 源站',
              main: speed.upstream ? `${mbpsOf(speed.upstream.mbps)} Mbps` : '—',
              sub: speed.upstream
                ? `${(speed.upstream.bytes / 1048576).toFixed(1)} MB · 首字节 ${speed.upstream.ttfbMs} ms · ${speed.upstream.ms} ms`
                : (speed.upstreamError || ''),
              bad: !!speed.upstreamError || (speed.upstream && speed.upstream.mbps < 2),
            },
          ].map((row) => (
            <div
              key={row.label}
              style={{
                display: 'flex',
                alignItems: 'baseline',
                gap: 12,
                // 手机上一行塞不下「标签 + 速度 + 明细」，让它换行而不是把 Mbps 拦腰折断
                flexWrap: 'wrap',
                padding: '8px 12px',
                borderRadius: 8,
                background: row.bad ? '#fff2f0' : '#f5f5f5',
                border: `1px solid ${row.bad ? '#ffccc7' : '#e8e8e8'}`,
              }}
            >
              <Text style={{ fontSize: 13, fontWeight: 600, color: row.bad ? '#cf1322' : '#333', minWidth: 148 }}>
                {row.label}
              </Text>
              <Text style={{ fontSize: 14, fontWeight: 600, color: row.bad ? '#cf1322' : '#1677ff', whiteSpace: 'nowrap' }}>
                {row.main}
              </Text>
              <Text type="secondary" style={{ fontSize: 12, whiteSpace: 'nowrap' }}>{row.sub}</Text>
            </div>
          ))}
          {speed.verdict && (
            <Text type="secondary" style={{ fontSize: 12 }}>{speed.verdict}</Text>
          )}
        </div>
      )}
      <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>
        源站那段测的是你刚才播的那条地址（清单会自动取第一条分片）。两段都快还卡，
        就不是网速的事，看码率和解码。
      </Text>

      {/* 在线客户端的踢掉/禁用挪去了管理页（管理端口 18098），这里只留「我是谁」 */}
      <Divider />

      <Title level={5} style={{ marginBottom: 8 }}>
        <IdcardOutlined style={{ marginRight: 8 }} />
        本机标识
      </Title>
      <div style={{ marginBottom: 6 }}>
        {deviceId() ? (
          <Text code copyable={{ text: deviceId(), tooltips: ['复制标识', '已复制'] }} style={{ fontSize: 14 }}>
            {deviceId()}
          </Text>
        ) : (
          <Text type="secondary">拿不到（浏览器禁了本地存储）</Text>
        )}
      </div>
      <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 16 }}>
        管理页 {ADMIN_PORT} 的列表里认这个号：手机上打开这一页看一眼，跟列表对上了再踢或禁用。
        Docker 转发下所有 IP 都是网关地址，按 IP 点会点错人。
      </Text>

      <Divider />

      <Title level={5} style={{ marginBottom: 16 }}>
        <PlayCircleOutlined style={{ marginRight: 8 }} />
        播放设置
      </Title>
      <Form layout="vertical">
        <Form.Item label="源异常自动切换" style={{ marginBottom: 12 }}>
          <Space align="start">
            <Switch
              checked={store.settings.autoSwitchSource !== false}
              onChange={(v) => store.updateSettings({ autoSwitchSource: v })}
            />
            <Text type="secondary" style={{ fontSize: 13 }}>
              直播源清单打不开、最新分片 502/404 或起播超时时自动换到能用的源。
              排查问题时关掉，只标红提示不切走，方便看清是哪条源坏了
            </Text>
          </Space>
        </Form.Item>
        <Form.Item label="自动续播" style={{ marginBottom: 12 }}>
          <Space align="start">
            <Switch
              checked={store.settings.resumeHistory !== false}
              onChange={(v) => store.updateSettings({ resumeHistory: v })}
            />
            <Text type="secondary" style={{ fontSize: 13 }}>
              打开就从上次看到的位置接着放，关掉每集都从第一帧开始
            </Text>
          </Space>
        </Form.Item>
        <Form.Item label="自动连播" style={{ marginBottom: 12 }}>
          <Space align="start">
            <Switch
              checked={store.settings.autoNext !== false}
              onChange={(v) => store.updateSettings({ autoNext: v })}
            />
            <Text type="secondary" style={{ fontSize: 13 }}>
              一集放完自动接下一集
            </Text>
          </Space>
        </Form.Item>
      </Form>

      <Divider />

      <Title level={5} style={{ marginBottom: 16 }}>
        <LockOutlined style={{ marginRight: 8 }} />
        配置导入导出
      </Title>
      <Space>
        <Button icon={<ExportOutlined />} onClick={() => setExportModalOpen(true)}>
          导出配置
        </Button>
        <Button icon={<ImportOutlined />} onClick={() => setImportModalOpen(true)}>
          导入配置
        </Button>
      </Space>

      <Modal
        title="导出配置"
        open={exportModalOpen}
        onOk={handleExport}
        onCancel={() => { setExportModalOpen(false); setExportPassword('') }}
        okText="导出"
        cancelText="取消"
      >
        <Form layout="vertical">
          <Form.Item label="设置配置密码" required>
            <Input.Password
              placeholder="设置密码用于加密配置"
              value={exportPassword}
              onChange={(e) => setExportPassword(e.target.value)}
              prefix={<LockOutlined />}
            />
          </Form.Item>
          <Text type="secondary" style={{ fontSize: 12 }}>
            导出的配置包含：配置地址、搜索设置、AI 设置、播放设置、直播设置、历史配置
          </Text>
        </Form>
      </Modal>

      <Modal
        title="导入配置"
        open={importModalOpen}
        onOk={handleImport}
        onCancel={() => { setImportModalOpen(false); setImportPassword(''); setImportData('') }}
        okText="导入"
        cancelText="取消"
      >
        <Form layout="vertical">
          <Form.Item label="配置密码">
            <Input.Password
              placeholder="输入导出时设置的密码"
              value={importPassword}
              onChange={(e) => setImportPassword(e.target.value)}
              prefix={<LockOutlined />}
            />
          </Form.Item>
          <Form.Item label="配置数据">
            <Input.TextArea
              placeholder="粘贴配置数据，或点击下方按钮导入文件"
              value={importData}
              onChange={(e) => setImportData(e.target.value)}
              rows={4}
            />
          </Form.Item>
          <Button onClick={() => fileInputRef.current?.click()}>
            从文件导入
          </Button>
          <input
            ref={fileInputRef}
            type="file"
            accept=".txt"
            style={{ display: 'none' }}
            onChange={handleFileImport}
          />
        </Form>
      </Modal>
    </div>
  )
}
