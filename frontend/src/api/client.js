import axios from 'axios'
import { message } from 'antd'
import { clientProfileHeader } from '../utils/identity'

const client = axios.create({
  baseURL: '/',
  timeout: 90000,
  withCredentials: true,
})

// 每个请求都带上本机档案（持久设备号 / 屏幕 / 语言 / 时区）。
// 服务端拿不到真实 IP（Docker 端口转发后一律是网关地址），管理页就靠这份自报
// 才分得清「管理页那台 Windows」和「微信里那台 iPhone」。放拦截器里而不是
// 启动时设一次，是为了 localStorage 被禁时也能在恢复后自动带上。
client.interceptors.request.use((config) => {
  const profile = clientProfileHeader()
  if (profile) config.headers['X-Playhub-Client'] = profile
  return config
})

// Track if message handler is initialized
let messageInitialized = false

export function initMessageHandler() {
  if (messageInitialized) return
  messageInitialized = true

  client.interceptors.response.use(
    (res) => res,
    (err) => {
      if (isAbortError(err)) return Promise.reject(err)

      // 后端 GlobalExceptionHandler 返回的是 {ok:false, error:"…"}，读 data.message
      // 永远拿不到，最后只会剩一句 "Request failed with status code 400"。
      const body = err.response?.data
      const msg =
        (typeof body === 'string' ? body : body?.error || body?.message) ||
        err.message ||
        '请求失败'

      // silent 的调用（比如聚合搜索逐源探测）失败是预期内的，不打扰用户
      if (err.config?.silent) return Promise.reject(new Error(msg))

      // Don't show toast for "未加载配置" etc managed by components
      const status = err.response?.status || 0
      if (status === 400 && msg.includes('配置')) {
        // Config-related errors handled by components
      } else {
        message.error(msg, 3)
      }

      return Promise.reject(new Error(msg))
    }
  )
}

export async function getJson(url, config) {
  const res = await client.get(url, config)
  return res.data
}

export async function postJson(url, body, config) {
  const res = await client.post(url, body, config)
  return res.data
}

export function isAbortError(err) {
  return axios.isCancel(err) || err?.code === 'ERR_CANCELED'
}

export default client
