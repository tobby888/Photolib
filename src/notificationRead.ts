import { api } from './api'
import type { Notification } from './types'

// 详情页、工单和铃铛共用同一条回执。只有服务端确认后才更新未读状态。
export const notificationRead = 'photolib:notification-read'
export function applyNotificationRead(items: Notification[], id: string | null) {
  const readAt = new Date().toISOString()
  return items.map(item => !item.readAt && (id === null || item.id === id) ? { ...item, readAt } : item)
}

export async function markNotificationRead(id: string) {
  try {
    await api<void>({ method: 'POST', url: `/notifications/${id}/read` })
    window.dispatchEvent(new CustomEvent(notificationRead, { detail: id }))
  } catch {
    // 保留未读状态，下一次查看时再试。回执失败不阻止用户查看内容。
  }
}
