// 身份相关的小工具：管理端口 + 一台设备的持久标识 + 随请求自报的档案。
//
// 为什么需要自报：Docker Desktop 的端口转发会把真实客户端 IP 吃掉 —— 实测不管从
// localhost 还是从局域网地址 192.168.31.198 打进来，容器里看到的都是网关 172.20.0.1。
// 服务端拿 IP 认人必然认错，只能让浏览器自己报「我是谁」。

// 必须和后端 src/main/resources/application.yml 的 playhub.admin-port 一致。
export const ADMIN_PORT = '18098'

const KEY = 'playhub:deviceId'
// cookie 名不能带冒号（RFC 6265 的 token 不含分隔符），所以是 phdid 不是 playhub:deviceId。
// 用 cookie 而不是 localStorage：localStorage 按「协议+主机+端口」隔离，同一台浏览器
// 在 18090 和 18098 会各存一个号，设置页和管理页就对不上了；cookie 不分端口，
// 两个端口读到的是同一个 —— 才谈得上「拿设置里的号去列表里认人」。
const COOKIE = 'phdid'

const readCookie = () => {
  try {
    const m = document.cookie.match(/(?:^|;\s*)phdid=([^;]*)/)
    return m ? decodeURIComponent(m[1]) : ''
  } catch {
    return ''
  }
}

const writeCookie = (v) => {
  try {
    document.cookie = `${COOKIE}=${encodeURIComponent(v)}; path=/; max-age=31536000; SameSite=Lax`
  } catch {
    // 读写被禁就只能靠 localStorage，那条路两端会各自为政，界面上的号对不上也认了
  }
}

/**
 * 一台设备的持久标识。优先 cookie（跨端口），其次 localStorage（隐私模式下
 * cookie 可能被拒），最后现造一个。刷新、重启后端、换端口都还在。
 */
export function deviceId() {
  try {
    const fromCookie = readCookie()
    if (fromCookie) return fromCookie

    // 还没有 cookie：先认 localStorage 里已有的（老版本留下的），再播种成 cookie。
    // 这样两个端口会收敛到同一个号，而不是各造一个。
    let v = ''
    try {
      v = localStorage.getItem(KEY) || ''
    } catch {
      v = ''
    }
    if (!v) {
      v = Math.random().toString(36).slice(2, 8) + Date.now().toString(36).slice(-4)
    }
    writeCookie(v)
    try {
      localStorage.setItem(KEY, v)
    } catch {
      // 存不了就算了，cookie 那条路已经通了
    }
    return v
  } catch {
    // 极端情况（存储全禁）：退回空串，界面上显示「拿不到」，不拦别的功能
    return ''
  }
}

const b64 = (s) => {
  const bytes = new TextEncoder().encode(s)
  let bin = ''
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i])
  return btoa(bin)
}

/** 每个 API 请求都带上，服务端记到当前会话那一行上。 */
export function clientProfileHeader() {
  try {
    const s = window.screen || {}
    const p = {
      id: deviceId(),
      w: s.width || 0,
      h: s.height || 0,
      dpr: window.devicePixelRatio || 0,
      lang: navigator.language || '',
      touch: navigator.maxTouchPoints || 0,
      cores: navigator.hardwareConcurrency || 0,
      mem: navigator.deviceMemory || 0,
      tz: Intl.DateTimeFormat().resolvedOptions().timeZone || '',
    }
    return b64(JSON.stringify(p))
  } catch {
    return ''
  }
}
