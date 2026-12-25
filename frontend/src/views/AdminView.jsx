import React, { useState, useEffect, useCallback } from 'react'
import { List, Button, Popconfirm, Tag, Typography, message, Space, Divider, Empty, Alert, Tooltip, Checkbox } from 'antd'
import {
  ReloadOutlined,
  StopOutlined,
  DesktopOutlined,
  MobileOutlined,
  LockOutlined,
  UnlockOutlined,
  SafetyCertificateOutlined,
  InfoCircleOutlined,
} from '@ant-design/icons'
import * as api from '../api'

const { Title, Text } = Typography

const osOf = (ua) => (/Android/.test(ua) ? 'Android'
  : /iPhone|iPad|iPod/.test(ua) ? 'iOS'
  : /Windows/.test(ua) ? 'Windows'
  : /Mac OS/.test(ua) ? 'Mac'
  : /Linux/.test(ua) ? 'Linux' : '')

// 内嵌浏览器优先于「Chrome/Safari」报出来 —— 微信的 UA 里根本没有 Safari/ 那个 token，
// 照老逻辑只会剩一个光秃秃的 iOS；安卓微信又带着 Chrome/，会误报成 Chrome。
// 这正是「看不出谁登录的」的来源，所以壳子必须先认。
const appOf = (ua) => {
  if (!ua) return ''
  if (/MicroMessenger/i.test(ua)) return '微信'
  if (/wxwork/i.test(ua)) return '企业微信'
  if (/Weibo/i.test(ua)) return '微博'
  if (/Douyin|aweme/i.test(ua)) return '抖音'
  if (/MQQBrowser/i.test(ua)) return 'QQ浏览器'
  if (/\bQQ\//.test(ua)) return 'QQ'
  if (/Telegram/i.test(ua)) return 'Telegram'
  return ''
}

const brOf = (ua) => (/Edg\//.test(ua) || /EdgiOS\//.test(ua) ? 'Edge'
  : /OPR\//.test(ua) || /OPiOS\//.test(ua) || /Opera/.test(ua) ? 'Opera'
  : /Firefox\//.test(ua) || /FxiOS\//.test(ua) ? 'Firefox'
  : /Chrome\//.test(ua) || /CriOS\//.test(ua) ? 'Chrome'
  : /Safari\//.test(ua) ? 'Safari' : '')

const deviceName = (ua) => {
  if (!ua) return '未知设备'
  const os = osOf(ua)
  const app = appOf(ua)
  const label = app || brOf(ua)
  return [label, os].filter(Boolean).join(' · ') || '未知设备'
}

const isMobileUa = (ua) => !!ua && /Android|iPhone|iPad|iPod|Mobile/.test(ua)

const ago = (ms) => {
  if (ms == null) return ''
  const s = Math.round(ms / 1000)
  if (s < 60) return `${s} 秒前活跃`
  const m = Math.round(s / 60)
  if (m < 60) return `${m} 分钟前活跃`
  return `${Math.round(m / 60)} 小时前活跃`
}

const elapsed = (ts) => {
  if (!ts) return ''
  const s = Math.round((Date.now() - ts) / 1000)
  if (s < 60) return `${s} 秒`
  const m = Math.round(s / 60)
  if (m < 60) return `${m} 分钟`
  const h = Math.round(m / 60)
  if (h < 24) return `${h} 小时`
  return `${Math.round(h / 24)} 天`
}

// 照设备上报的原样显示，不做长宽排序：手机竖屏就是 390×844，桌面就是 1536×864，
// 排成大×小反而会把桌面写成 864×1536 这种看着像出错的数。转屏会让手机那两个数对调，
// 但同一行只是更新，不会分裂成两行；真正稳定的对人依据是上面那个标识。
const screenText = (s) => (s ? String(s).replace('x', '×') : '')

// Docker 端口转发下所有连接都来自网关，这个号分不出任何设备，摆出来只会误导人点错禁用
const ipText = (ip) => {
  if (!ip) return '未知'
  if (ip.startsWith('172.20.') || ip.startsWith('172.17.') || ip === '127.0.0.1' || ip === '::1') {
    return `${ip}（容器网关，分不出设备）`
  }
  return ip
}

const shortId = (id) => (id ? String(id).slice(0, 10) : '')

const sinceText = (ts) => {
  if (!ts) return ''
  const s = Math.round((Date.now() - ts) / 1000)
  if (s < 60) return `${s} 秒前禁用`
  const m = Math.round(s / 60)
  if (m < 60) return `${m} 分钟前禁用`
  return `${Math.round(m / 60)} 小时前禁用`
}

const detailOf = (c) => {
  const bits = []
  if (c.screen) bits.push(`屏幕 ${screenText(c.screen)}${c.dpr ? `@${c.dpr}x` : ''}`)
  if (c.lang) bits.push(`语言 ${c.lang}`)
  if (c.tz) bits.push(`时区 ${c.tz}`)
  if (c.cores) bits.push(`内核 ${c.cores}`)
  if (c.mem) bits.push(`内存 ${c.mem} GB`)
  if (c.touch) bits.push(`触屏 ${c.touch}`)
  return bits.join(' · ')
}

/**
 * 管理页：只在管理端口（默认 18098）上渲染，踢人 / 禁用也只在那个端口放行。
 * 普通入口 18090 的设置抽屉里已经没有这块了 —— 权限是后端闸的，不是界面藏的。
 *
 * 认人靠「应用 · 系统 + 持久设备号 + 屏幕尺寸」，不靠 IP：Docker 转发下 IP 全是网关地址。
 */
export default function AdminView() {
  const [clients, setClients] = useState([])
  const [blocked, setBlocked] = useState([])
  const [loading, setLoading] = useState(false)
  const [err, setErr] = useState('')
  // 勾选用会话 id 做键：10 秒一轮的自动刷新会把数组整个换掉，
  // 记 index 的话刷新一次勾选就全错位了。
  const [selected, setSelected] = useState(() => new Set())
  const [blockedSel, setBlockedSel] = useState(() => new Set())

  const load = useCallback(async () => {
    setLoading(true)
    try {
      const r = await api.listSessions()
      setClients(r?.clients || [])
      setBlocked(r?.blocked || [])
      setErr('')
    } catch (e) {
      setErr(e.message || '拉不到客户端列表')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    load()
    const timer = setInterval(load, 10000)
    return () => clearInterval(timer)
  }, [load])

  // 被踢掉 / 被解除的会从列表里消失，勾选要跟着收掉，否则「已选 3 个」里
  // 混着一个根本点不到的 id，批量接口会白跑一趟。
  useEffect(() => {
    setSelected((prev) => {
      if (!prev.size) return prev
      const alive = new Set(clients.map((c) => c.id))
      const next = new Set([...prev].filter((id) => alive.has(id)))
      return next.size === prev.size ? prev : next
    })
  }, [clients])

  useEffect(() => {
    setBlockedSel((prev) => {
      if (!prev.size) return prev
      const alive = new Set(blocked.map((b) => b.id))
      const next = new Set([...prev].filter((id) => alive.has(id)))
      return next.size === prev.size ? prev : next
    })
  }, [blocked])

  // 本机那行不能勾 —— 批量踢掉自己等于把管理页踢下线，后端也会跳过，
  // 但界面上先不让选中，省得看到「跳过 1 个」还要去想为什么。
  const selectable = clients.filter((c) => !c.self)
  const allChecked = selectable.length > 0 && selected.size === selectable.length
  const indeterminate = selected.size > 0 && !allChecked

  const toggleAll = () => {
    setSelected(allChecked ? new Set() : new Set(selectable.map((c) => c.id)))
  }

  const toggleOne = (id) => {
    setSelected((prev) => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const toggleBlocked = (id) => {
    setBlockedSel((prev) => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const identity = (c) => {
    const bits = [deviceName(c.ua)]
    if (c.deviceId) bits.push(`标识 ${c.deviceId}`)
    if (c.screen) bits.push(screenText(c.screen))
    return bits.join(' · ')
  }

  const kick = async (c) => {
    try {
      const r = await api.killSession(c.id)
      if (r && r.ok === false) {
        message.warning(r.error || '踢不掉')
      } else {
        message.success(`已踢掉 ${deviceName(c.ua)}，它下次请求会重新拉配置`)
      }
      load()
    } catch (e) {
      message.error(e.message || '踢不掉')
    }
  }

  const block = async (c) => {
    try {
      const r = await api.blockSession(c.id, identity(c))
      if (r && r.ok === false) {
        message.warning(r.error || '禁不掉')
      } else {
        message.success('已禁用：它带着这颗 cookie 再也进不来，直到这里点解除')
      }
      load()
    } catch (e) {
      message.error(e.message || '禁不掉')
    }
  }

  const unblock = async (id) => {
    try {
      await api.unblockSession(id)
      message.success('已解除，它刷新一下就能用了')
      load()
    } catch (e) {
      message.error(e.message || '解不掉')
    }
  }

  // —— 批量：一趟请求处理完，比分批发 DELETE 快得多（130 个会话就是 130 次往返）——
  const batchKick = async () => {
    const n = selected.size
    try {
      const r = await api.killSessions([...selected])
      const skipped = r?.skipped?.length || 0
      message.success(`已踢掉 ${r?.killed ?? n} 个会话${skipped ? `，跳过 ${skipped} 个（含本机）` : ''}`)
      setSelected(new Set())
      load()
    } catch (e) {
      message.error(e.message || '批量踢不掉')
    }
  }

  const batchBlock = async () => {
    const n = selected.size
    try {
      const r = await api.blockSessions([...selected], `批量禁用 · ${n} 个会话`)
      const skipped = r?.skipped?.length || 0
      message.success(`已禁用 ${r?.blocked ?? n} 个会话，它们不换 cookie 就一直进不来`)
      if (skipped) message.warning(`跳过 ${skipped} 个（不能禁用自己）`)
      setSelected(new Set())
      load()
    } catch (e) {
      message.error(e.message || '批量禁不掉')
    }
  }

  const batchUnblock = async () => {
    try {
      await api.unblockSessions([...blockedSel])
      message.success(`已解除 ${blockedSel.size} 个禁用`)
      setBlockedSel(new Set())
      load()
    } catch (e) {
      message.error(e.message || '批量解不掉')
    }
  }

  const renderActions = (c) => (c.self
    ? <Tag key="self" color="blue">本机</Tag>
    : (
      <Space key="ops" size={4}>
        <Popconfirm
          title="踢掉这个客户端？"
          description={`${identity(c)} —— 只断开会话，它刷新就回来了，不拦后续请求`}
          onConfirm={() => kick(c)}
        >
          <Button type="text" size="small" danger icon={<StopOutlined />} title="踢掉" />
        </Popconfirm>
        <Popconfirm
          title="禁用这个客户端？"
          description={`${identity(c)} —— 踢掉并拉黑，它带着这颗 cookie 的所有请求都会被挡，直到在下面解除`}
          onConfirm={() => block(c)}
        >
          <Button type="text" size="small" danger icon={<LockOutlined />} title="禁用" />
        </Popconfirm>
      </Space>
    ))

  const renderDescription = (c) => (
    <div style={{ fontSize: 12 }}>
      <div>
        <Text type="secondary">
          {c.deviceId ? (
            <Text type="secondary" copyable={{ text: c.deviceId, tooltips: ['复制标识', '已复制'] }}>
              标识 {c.deviceId}
            </Text>
          ) : '标识 未知（这台设备还没带档案请求过）'}
          {c.screen ? ` · ${screenText(c.screen)}${c.dpr ? `@${c.dpr}x` : ''}` : ''}
          {c.lang ? ` · ${c.lang}` : ''}
          {c.touch ? ' · 触屏' : ''}
        </Text>
      </div>
      <div>
        <Text type="secondary">
          首次 {elapsed(c.createdAt)}前 · 最后 {c.lastPath || '-'} · {ago(c.idleMs)}
        </Text>
      </div>
      <div>
        <Text type="secondary" style={{ fontSize: 11 }}>
          IP {ipText(c.ip)}{c.tz ? ` · ${c.tz}` : ''}
        </Text>
        <Tooltip title={<span style={{ whiteSpace: 'pre-wrap' }}>{`${c.ua || '未知 UA'}\n${detailOf(c)}`}</span>}>
          <InfoCircleOutlined style={{ marginLeft: 6, cursor: 'help' }} />
        </Tooltip>
      </div>
    </div>
  )

  return (
    <div style={{ minHeight: '100vh', background: '#f5f5f5', padding: '32px 16px' }}>
      <div style={{ maxWidth: 760, margin: '0 auto' }}>
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 4 }}>
          <Title level={3} style={{ margin: 0 }}>
            <SafetyCertificateOutlined style={{ marginRight: 8 }} />
            OnlineFreeVideoPlayHub 管理
          </Title>
          <Button icon={<ReloadOutlined />} loading={loading} onClick={load}>刷新</Button>
        </div>
        <Text type="secondary" style={{ display: 'block', marginBottom: 16 }}>
          这一页只在管理端口上打得开。认人看「应用 · 系统 + 标识 + 屏幕尺寸」——
          Docker 转发下所有 IP 都是网关地址，按 IP 点会点错。踢掉 = 断开会话；
          禁用 = 踢掉并拉黑，它不换 cookie 就一直进不来。
        </Text>

        {err && <Alert type="error" showIcon message={err} style={{ marginBottom: 16 }} />}

        <div style={{ background: '#fff', borderRadius: 8, padding: '16px 20px', marginBottom: 16 }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8 }}>
            <Title level={5} style={{ margin: 0 }}>
              <DesktopOutlined style={{ marginRight: 8 }} />
              在线客户端 ({clients.length})
            </Title>
            <Text type="secondary" style={{ fontSize: 12 }}>每 10 秒自动刷新</Text>
          </div>

          {/* 勾选条：全选在左，选中之后批量按钮才出现 */}
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 12,
              flexWrap: 'wrap',
              paddingBottom: 8,
              marginBottom: 4,
              borderBottom: '1px solid #f0f0f0',
            }}
          >
            <Checkbox
              checked={allChecked}
              indeterminate={indeterminate}
              disabled={!selectable.length}
              onChange={toggleAll}
            >
              <Text style={{ fontSize: 12 }}>全选</Text>
            </Checkbox>
            {selected.size > 0 && (
              <>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  已选 {selected.size} 个
                </Text>
                <div style={{ flex: 1 }} />
                <Space size={6}>
                  <Popconfirm
                    title={`踢掉这 ${selected.size} 个会话？`}
                    description="只断开会话，不拦后续请求；刷新页面就回来了。适合清掉一批挂了很久的空闲会话。"
                    onConfirm={batchKick}
                  >
                    <Button type="primary" size="small" danger icon={<StopOutlined />}>
                      批量踢掉
                    </Button>
                  </Popconfirm>
                  <Popconfirm
                    title={`禁用这 ${selected.size} 个会话？`}
                    description="踢掉并拉黑，它们带着原 cookie 的请求一律 403，直到在下面点解除。"
                    onConfirm={batchBlock}
                  >
                    <Button size="small" danger icon={<LockOutlined />}>
                      批量禁用
                    </Button>
                  </Popconfirm>
                  <Button size="small" type="text" onClick={() => setSelected(new Set())}>
                    清空
                  </Button>
                </Space>
              </>
            )}
          </div>

          <List
            size="small"
            dataSource={clients}
            locale={{ emptyText: <Empty description="还没有浏览器连上来" image={Empty.PRESENTED_IMAGE_SIMPLE} /> }}
            renderItem={(c) => (
              <List.Item
                style={{ paddingLeft: 0, paddingRight: 0 }}
                actions={[renderActions(c)]}
              >
                <List.Item.Meta
                  avatar={(
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                      <Checkbox
                        checked={selected.has(c.id)}
                        disabled={c.self}
                        onChange={() => toggleOne(c.id)}
                        title={c.self ? '不能勾选本机' : '选中'}
                      />
                      {isMobileUa(c.ua)
                        ? <MobileOutlined style={{ fontSize: 18, color: '#999' }} />
                        : <DesktopOutlined style={{ fontSize: 18, color: '#999' }} />}
                    </div>
                  )}
                  title={<Text style={{ fontSize: 13, fontWeight: 500 }}>{deviceName(c.ua)}</Text>}
                  description={renderDescription(c)}
                />
              </List.Item>
            )}
          />
        </div>

        <div style={{ background: '#fff', borderRadius: 8, padding: '16px 20px' }}>
          <Title level={5} style={{ margin: '0 0 8px' }}>
            <LockOutlined style={{ marginRight: 8 }} />
            已禁用 ({blocked.length})
          </Title>
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 12,
              flexWrap: 'wrap',
              paddingBottom: 8,
              marginBottom: 4,
              borderBottom: '1px solid #f0f0f0',
            }}
          >
            <Checkbox
              checked={blocked.length > 0 && blockedSel.size === blocked.length}
              indeterminate={blockedSel.size > 0 && blockedSel.size < blocked.length}
              disabled={!blocked.length}
              onChange={(e) => setBlockedSel(e.target.checked
                ? new Set(blocked.map((b) => b.id))
                : new Set())}
            >
              <Text style={{ fontSize: 12 }}>全选</Text>
            </Checkbox>
            {blockedSel.size > 0 && (
              <>
                <Text type="secondary" style={{ fontSize: 12 }}>已选 {blockedSel.size} 个</Text>
                <div style={{ flex: 1 }} />
                <Space size={6}>
                  <Popconfirm
                    title={`解除这 ${blockedSel.size} 个禁用？`}
                    description="它们刷新一下就能重新进来。"
                    onConfirm={batchUnblock}
                  >
                    <Button size="small" icon={<UnlockOutlined />}>批量解除</Button>
                  </Popconfirm>
                  <Button size="small" type="text" onClick={() => setBlockedSel(new Set())}>
                    清空
                  </Button>
                </Space>
              </>
            )}
          </div>
          <List
            size="small"
            dataSource={blocked}
            locale={{ emptyText: <Empty description="没有被禁用的客户端" image={Empty.PRESENTED_IMAGE_SIMPLE} /> }}
            renderItem={(b) => (
              <List.Item
                style={{ paddingLeft: 0, paddingRight: 0 }}
                actions={[
                  <Button
                    key="unblock"
                    type="text"
                    size="small"
                    icon={<UnlockOutlined />}
                    title="解除禁用"
                    onClick={() => unblock(b.id)}
                  >
                    解除
                  </Button>,
                ]}
              >
                <List.Item.Meta
                  avatar={(
                    <Checkbox
                      checked={blockedSel.has(b.id)}
                      onChange={() => toggleBlocked(b.id)}
                      title="选中"
                    />
                  )}
                  title={<Text style={{ fontSize: 13, fontWeight: 500 }}>{b.label || shortId(b.id)}</Text>}
                  description={
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      会话 {shortId(b.id)}… · {sinceText(b.since)}
                    </Text>
                  }
                />
              </List.Item>
            )}
          />
        </div>

        <Divider style={{ margin: '24px 0 8px' }}>
          <Text type="secondary" style={{ fontSize: 12 }}>
            被禁用的浏览器刷新会看到一句 403 提示，清缓存或换窗口就能重新进来
          </Text>
        </Divider>
      </div>
    </div>
  )
}
