import React, { useEffect, useState } from 'react'
import { Layout, Menu, Button, Drawer, Space, Typography, Badge, message } from 'antd'
import {
  HomeOutlined,
  HistoryOutlined,
  VideoCameraOutlined,
  SettingOutlined,
  PlayCircleOutlined,
  MenuFoldOutlined,
  MenuUnfoldOutlined,
  ShareAltOutlined,
} from '@ant-design/icons'
import { useNavigate, useLocation } from 'react-router-dom'
import { useStore } from '../stores/useStore'
import { copyText, buildShareLink } from '../utils/share'
import SettingsDrawer from './SettingsDrawer'

const { Sider, Content, Header } = Layout
const { Text } = Typography

// 项目名（浏览器标题、侧边栏、顶栏、管理端都用它）
const BRAND = 'OnlineFreeVideoPlayHub'
// 侧边栏宽度按品牌名算：280 - 左右 padding 40 - 图标 36 - 间距 12 = 192px，
// 够 16px 单行放下 BRAND；再窄名字就会从中间断成两行
const SIDER_W = 280
// 单行 + 省略号兜底，宁可显示成 OnlineFreeVideoPlayH… 也不要中途折行
const BRAND_ELLIPSIS = {
  whiteSpace: 'nowrap',
  overflow: 'hidden',
  textOverflow: 'ellipsis',
}

// 菜单里只留「观看记录」一个入口（侧边栏底部），它和 /history 是同一个页面，
// 上面再放一个「历史」就成了两个入口指向同一处
const navItems = [
  { key: '/', icon: <HomeOutlined />, label: '首页' },
  { key: '/live', icon: <VideoCameraOutlined />, label: '直播' },
]

// 手机上没有侧边栏，底部栏是唯一导航 —— 观看记录必须挂在上面，
// 否则去掉「历史」之后手机就再也进不去历史页了
const mobileTabs = [
  navItems[0],
  { key: '/history', icon: <HistoryOutlined />, label: '观看记录' },
  navItems[1],
]

export default function AppLayout({ children }) {
  const navigate = useNavigate()
  const location = useLocation()
  const bootstrap = useStore((s) => s.bootstrap)
  const history = useStore((s) => s.history)
  const [collapsed, setCollapsed] = useState(false)
  const [settingsOpen, setSettingsOpen] = useState(false)
  const [mobile, setMobile] = useState(window.innerWidth < 768)
  const [error, setError] = useState(null)
  const [sharing, setSharing] = useState(false)

  // 复制一条手机能打开的链接：localhost 换成本机局域网 IP。服务端在 docker 里，
  // 它自己看到的是 172.17 网桥，所以 IP 由浏览器自己认（见 utils/share.js）。
  const shareLink = async () => {
    if (sharing) return
    setSharing(true)
    try {
      const { url, lan } = await buildShareLink()
      const ok = copyText(url)
      if (!ok) {
        message.error('复制失败，请手动选中地址栏')
        return
      }
      message.success(
        <span style={{ display: 'block', wordBreak: 'break-all' }}>
          {lan ? '已复制局域网链接，手机上打开试试' : '没认出本机 IP，链接还是 localhost'}
          <Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 2 }}>{url}</Text>
        </span>,
        5,
      )
    } finally {
      setSharing(false)
    }
  }

  useEffect(() => {
    bootstrap().catch((err) => {
      console.error('Bootstrap error:', err)
      setError(err.message)
    })
  }, [bootstrap])

  useEffect(() => {
    const onResize = () => setMobile(window.innerWidth < 768)
    window.addEventListener('resize', onResize)
    return () => window.removeEventListener('resize', onResize)
  }, [])

  const isPlayerPage = location.pathname === '/player'

  if (isPlayerPage) {
    return (
      <Layout style={{ minHeight: '100vh', background: '#000' }}>
        <Content>{children}</Content>
      </Layout>
    )
  }

  if (error) {
    return (
      <Layout style={{ minHeight: '100vh', background: '#f5f8ff' }}>
        <Content style={{ display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
          <div style={{ textAlign: 'center', padding: 40 }}>
            <Title level={3} style={{ color: '#ff4d4f' }}>加载出错</Title>
            <Text type="secondary">{error}</Text>
            <br /><br />
            <Button type="primary" onClick={() => window.location.reload()}>刷新页面</Button>
          </div>
        </Content>
      </Layout>
    )
  }

  return (
    <Layout style={{ minHeight: '100vh' }}>
      {!mobile && (
        <Sider
          width={SIDER_W}
          collapsedWidth={72}
          collapsed={collapsed}
          style={{
            background: '#fff',
            borderRight: '1px solid #f0f0f0',
            position: 'fixed',
            left: 0,
            top: 0,
            bottom: 0,
            zIndex: 100,
            display: 'flex',
            flexDirection: 'column',
          }}
        >
          <div
            style={{
              padding: collapsed ? '20px 12px' : '20px 20px',
              borderBottom: '1px solid #f0f0f0',
              display: 'flex',
              alignItems: 'center',
              gap: 12,
              cursor: 'pointer',
              transition: 'all 0.25s ease',
            }}
            onClick={() => navigate('/')}
          >
            <div
              style={{
                width: 36,
                height: 36,
                borderRadius: 10,
                background: 'linear-gradient(135deg, #1677ff, #4096ff)',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                flexShrink: 0,
              }}
            >
              <PlayCircleOutlined style={{ color: '#fff', fontSize: 20 }} />
            </div>
            {!collapsed && (
              <Text
                strong
                title={BRAND}
                style={{ fontSize: 16, color: '#1a1a2e', letterSpacing: -0.4, flex: 1, minWidth: 0, ...BRAND_ELLIPSIS }}
              >
                {BRAND}
              </Text>
            )}
          </div>

          <div style={{ flex: 1, padding: '12px 8px', display: 'flex', flexDirection: 'column' }}>
            <Menu
              mode="inline"
              selectedKeys={[location.pathname]}
              items={navItems}
              onClick={({ key }) => navigate(key)}
              style={{ border: 'none', background: 'transparent' }}
            />
            <div style={{ marginTop: 'auto', paddingTop: 8 }}>
              <Button
                type="text"
                icon={<ShareAltOutlined />}
                block
                loading={sharing}
                onClick={shareLink}
                style={{ textAlign: collapsed ? 'center' : 'left' }}
              >
                {!collapsed && '分享链接'}
              </Button>
            </div>
          </div>

          <div style={{ padding: '12px 8px', borderTop: '1px solid #f0f0f0' }}>
            <Space direction="vertical" style={{ width: '100%' }} size={4}>
              <Button
                type="text"
                icon={<HistoryOutlined />}
                block
                onClick={() => navigate('/history')}
                style={{ textAlign: collapsed ? 'center' : 'left', position: 'relative' }}
              >
                {!collapsed && '观看记录'}
                {history.length > 0 && (
                  <span style={{
                    marginLeft: 8,
                    background: '#1677ff',
                    color: '#fff',
                    borderRadius: 10,
                    padding: '0 6px',
                    fontSize: 11,
                    lineHeight: '18px',
                    display: 'inline-block',
                  }}>
                    {history.length}
                  </span>
                )}
              </Button>
              <Button
                type="text"
                icon={<SettingOutlined />}
                block
                onClick={() => setSettingsOpen(true)}
                style={{ textAlign: collapsed ? 'center' : 'left' }}
              >
                {!collapsed && '设置'}
              </Button>
            </Space>
          </div>
        </Sider>
      )}

      <Layout style={{ marginLeft: mobile ? 0 : collapsed ? 72 : SIDER_W, transition: 'margin-left 0.25s ease' }}>
        {mobile && (
          <Header
            style={{
              background: '#fff',
              borderBottom: '1px solid #f0f0f0',
              padding: '0 16px',
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              position: 'sticky',
              top: 0,
              zIndex: 99,
              height: 56,
            }}
          >
            <Space>
              <div
                style={{
                  width: 32,
                  height: 32,
                  borderRadius: 8,
                  background: 'linear-gradient(135deg, #1677ff, #4096ff)',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                }}
              >
                <PlayCircleOutlined style={{ color: '#fff', fontSize: 18 }} />
              </div>
              <Text strong title={BRAND} style={{ fontSize: 15, maxWidth: '46vw', ...BRAND_ELLIPSIS }}>
                {BRAND}
              </Text>
            </Space>
            <Space>
              {/* 窄屏没有侧边栏，分享链接只能挂在顶栏 —— 手机上也得能复制一条局域网地址 */}
              <Button type="text" icon={<ShareAltOutlined />} loading={sharing} onClick={shareLink} title="分享链接" />
              <Button type="text" icon={<SettingOutlined />} onClick={() => setSettingsOpen(true)} title="设置" />
            </Space>
          </Header>
        )}

        {!mobile && (
          <div
            style={{
              position: 'fixed',
              left: collapsed ? 72 : SIDER_W,
              top: 12,
              zIndex: 101,
              transition: 'left 0.25s ease',
            }}
          >
            <Button
              type="text"
              icon={collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
              onClick={() => setCollapsed(!collapsed)}
              style={{
                width: 28,
                height: 28,
                borderRadius: 8,
                background: '#fff',
                border: '1px solid #f0f0f0',
                boxShadow: '0 1px 3px rgba(0,0,0,0.06)',
              }}
            />
          </div>
        )}

        <Content style={{ minHeight: '100vh' }}>
          {children}
        </Content>

        {mobile && (
          <div
            style={{
              position: 'fixed',
              bottom: 0,
              left: 0,
              right: 0,
              background: '#fff',
              borderTop: '1px solid #f0f0f0',
              display: 'flex',
              justifyContent: 'space-around',
              padding: '6px 0',
              zIndex: 100,
            }}
          >
            {mobileTabs.map((item) => (
              <div
                key={item.key}
                onClick={() => navigate(item.key)}
                style={{
                  display: 'flex',
                  flexDirection: 'column',
                  alignItems: 'center',
                  gap: 2,
                  padding: '4px 12px',
                  borderRadius: 8,
                  cursor: 'pointer',
                  color: location.pathname === item.key ? '#1677ff' : '#6b7280',
                  background: location.pathname === item.key ? '#e6f4ff' : 'transparent',
                  transition: 'all 0.2s ease',
                }}
              >
                <span style={{ fontSize: 20 }}>{item.icon}</span>
                <span style={{ fontSize: 11, fontWeight: 500 }}>{item.label}</span>
              </div>
            ))}
          </div>
        )}
      </Layout>

      <Drawer
        title="设置"
        placement="right"
        width={mobile ? '100%' : 480}
        open={settingsOpen}
        onClose={() => setSettingsOpen(false)}
      >
        <SettingsDrawer onClose={() => setSettingsOpen(false)} />
      </Drawer>
    </Layout>
  )
}
