import { ElMessage } from 'element-plus'
import { api } from '../api'

/**
 * 列表卡片的“去观看”：取权重最高的有效平台 → 校验白名单/链接状态 → 新窗口打开外链。
 * 系统只返回元数据与外部正版平台地址，不承载视频内容。
 */
export async function jumpToWatch(animeId) {
  const detail = await api.animeDetail(animeId).catch(() => null)
  const platforms = detail?.data?.platforms || []
  const target = platforms.find(p => p.linkStatus !== 0)
  if (!target) {
    ElMessage.warning('暂无可用观看平台')
    return false
  }
  const res = await api.jump(animeId, target.platformName).catch(() => null)
  if (!res?.data?.url) return false
  window.open(res.data.url, '_blank', 'noopener')
  ElMessage.success(`正在跳转 ${target.platformName}`)
  return true
}
