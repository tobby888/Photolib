export type DownloadKind = 'photos' | 'worklogs' | 'statistics'
export interface DownloadTask {
  id: string
  kind: DownloadKind
  count: number
  started: number
}

const limit = 12
const day = 24 * 60 * 60 * 1000
export const memberScope = (id: string) => `member-${id}`

// 存储只保留查任务所需的信息。状态与下载地址始终以服务端重新鉴权后的响应为准。
export function readDownloadTasks(value: string | null, now = Date.now()): DownloadTask[] {
  try {
    const tasks = value && JSON.parse(value)
    if (!Array.isArray(tasks)) return []
    return tasks.filter(item => item && typeof item.id === 'string' && /^[\w-]{1,512}$/.test(item.id)
      && ['photos', 'worklogs', 'statistics'].includes(item.kind)
      && Number.isSafeInteger(item.count) && item.count >= 0
      && Number.isFinite(item.started) && now - item.started < day && item.started <= now)
      .slice(0, limit).map(({ id, kind, count, started }) => ({ id, kind, count, started }))
  } catch {
    return []
  }
}

export function createDownloadHistory(scope: string) {
  const key = `photolib_downloads_${scope}`
  let tasks: DownloadTask[] = []
  let timer: number | undefined
  const listeners = new Set<() => void>()
  try {
    tasks = readDownloadTasks(sessionStorage.getItem(key))
  } catch { /* 禁用站点存储时只在内存中保留。 */ }

  function save(next: DownloadTask[]) {
    tasks = readDownloadTasks(JSON.stringify(next))
    scheduleExpiry()
    try {
      if (tasks.length) sessionStorage.setItem(key, JSON.stringify(tasks))
      else sessionStorage.removeItem(key)
    } catch { /* 仍可在当前页面找回任务。 */ }
    listeners.forEach(listener => listener())
  }

  // 工作站可能连续打开几天。只为正在显示的账号安排下一次过期清理。
  function scheduleExpiry() {
    if (typeof window === 'undefined') return
    window.clearTimeout(timer)
    if (!listeners.size || !tasks.length) return
    const next = Math.min(...tasks.map(task => task.started)) + day
    timer = window.setTimeout(() => save(tasks), Math.max(0, next - Date.now()))
  }

  return {
    list: () => tasks,
    subscribe(listener: () => void) {
      listeners.add(listener)
      scheduleExpiry()
      return () => { listeners.delete(listener); scheduleExpiry() }
    },
    remember(task: DownloadTask) {
      save([task, ...tasks.filter(item => item.id !== task.id)])
    },
    forget(id: string) {
      save(tasks.filter(item => item.id !== id))
    },
  }
}

const histories = new Map<string, ReturnType<typeof createDownloadHistory>>()
export function historyFor(scope: string) {
  let history = histories.get(scope)
  if (!history) {
    history = createDownloadHistory(scope)
    histories.set(scope, history)
  }
  return history
}
