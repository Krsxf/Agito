import axios from 'axios'
import { ElMessage } from 'element-plus'

/**
 * 统一 request 模块（5.5.3~5.5.5 节）：
 * 请求拦截器统一注入 token；响应拦截器统一处理出参与错误码。
 */
const request = axios.create({ baseURL: '/api', timeout: 15000 })
let handlingUnauthorized = false

async function handleUnauthorized(message) {
  if (handlingUnauthorized) return
  handlingUnauthorized = true
  localStorage.removeItem('token')
  localStorage.removeItem('userInfo')
  ElMessage.warning(message || '登录已过期，请重新登录')
  try {
    // 动态导入避免 request → api → store 的循环依赖；同步清空 Pinia 与本地存储
    const [{ useUserStore }, { default: router }] = await Promise.all([
      import('../stores/user'),
      import('../router')
    ])
    try { useUserStore().clear() } catch { /* Pinia 尚未就绪时 local storage 已清理 */ }
    const current = router.currentRoute.value
    if (current.path !== '/login') {
      await router.replace({ path: '/login', query: { redirect: current.fullPath } })
    }
  } finally {
    setTimeout(() => { handlingUnauthorized = false }, 500)
  }
}

request.interceptors.request.use(config => {
  const token = localStorage.getItem('token')
  if (token) config.headers.Authorization = token
  return config
})

request.interceptors.response.use(
  resp => {
    const body = resp.data
    if (body && typeof body.code === 'number' && body.code !== 0) {
      // 401/登录失效：清除本地态并引导登录（5.5.3 节）
      if (body.code === 2001 || body.code === 2002) {
        void handleUnauthorized(body.message)
      } else {
        ElMessage.error(body.message || '操作失败')
      }
      return Promise.reject(body)
    }
    return body
  },
  error => {
    if (error.response?.status === 401) {
      void handleUnauthorized('登录已过期，请重新登录')
    } else {
      ElMessage.error(error.message?.includes('timeout') ? '请求超时，请稍后重试' : '网络异常，请稍后重试')
    }
    return Promise.reject(error)
  }
)

export default request
