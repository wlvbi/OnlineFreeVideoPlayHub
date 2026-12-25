import * as api from '../api'

// http 页面上 navigator.clipboard 是 undefined（非安全上下文），走 textarea 兜底
export function copyText(text) {
  try {
    if (navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text)
      return true
    }
  } catch { /* 落到下面的兜底 */ }
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}

/**
 * 局域网 IPv4 —— 「分享链接」要把 localhost 换成它，手机才打得开。
 *
 * 自己是算不出来的：后端跑在 docker 里只有 172.20.0.2，看不到宿主机网卡；
 * Chrome 又把 WebRTC 的 host 候选用 mDNS 掩成 {@code <uuid>.local}。
 * 所以地址由 docker-compose 从宿主机注入（HOST_LAN_IP），页面本身已经是
 * 局域网 IP 打开的话就直接用。
 */
export async function detectLanIp() {
  const host = window.location.hostname
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(host) && !host.startsWith('127.')) return host
  try {
    const res = await api.lan()
    if (res && res.ip) return res.ip
  } catch { /* 拿不到就走兜底 */ }
  return localStorage.getItem('playhub:lanIp') || ''
}

/**
 * 当前页面的可分享链接：localhost 换成本机局域网 IP。
 * `?cb=` 是本机防缓存用的，分享出去没意义，去掉。
 */
export async function buildShareLink() {
  const ip = await detectLanIp()
  const u = new URL(window.location.href)
  if (ip) {
    u.hostname = ip
    u.protocol = 'http:'
  }
  u.search = ''
  return { url: u.toString(), lan: !!ip, ip }
}
