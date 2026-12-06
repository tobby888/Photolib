/**
 * 账号管理页上「统一认证中心自动同步」的状态说明。与后端 `IdpUserSync.Status` 一致：
 * 账号资料由后端定时（默认每 5 分钟）从认证中心拉取，管理员打开账号管理页时也会刷新一次。
 */
export interface IdpSyncStatus {
  enabled: boolean
  /** 上次拉取的时间（成功或失败）。 */
  lastAttemptAt?: string | null
  /** 上次成功拉下来的时间。 */
  lastSyncedAt?: string | null
  /** 上次拉取失败的原因；成功后为空。 */
  lastError?: string | null
  synced: number
  skipped: number
  /** 被跳过的账号及原因（「登录账号：原因」），最多 20 条。 */
  problems: string[]
  /** 认证中心有没有把学号开放给 PhotoLib。 */
  studentIdReleased: boolean
  /** PhotoLib 账号 id → 认证中心登记的学号；没登记的不在里面。 */
  studentIds: Record<string, string>
}

export const EMPTY_IDP_SYNC: IdpSyncStatus = {
  enabled: false, synced: 0, skipped: 0, problems: [], studentIdReleased: false, studentIds: {},
}

export interface IdpSyncSummary {
  tone: 'secondary' | 'warning' | 'danger'
  text: string
}

function clock(value: string): string {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${date.getMonth() + 1}-${date.getDate()} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}

/** 一句话说清上次同步的结果；认证中心没接入时返回 null（不显示）。 */
export function idpSyncSummary(status: IdpSyncStatus): IdpSyncSummary | null {
  if (!status.enabled) return null
  if (status.lastError) {
    const last = status.lastSyncedAt ? `，列表停留在 ${clock(status.lastSyncedAt)} 同步的结果` : '，还没有成功同步过'
    return { tone: 'danger', text: `最近一次同步失败：${status.lastError}${last}` }
  }
  if (!status.lastSyncedAt) return { tone: 'secondary', text: '正在等待第一次自动同步' }
  const base = `${clock(status.lastSyncedAt)} 已从统一认证中心同步 ${status.synced} 个账号`
  if (status.skipped > 0) {
    return { tone: 'warning', text: `${base}，${status.skipped} 个未能同步：${status.problems.join('；')}` }
  }
  return { tone: 'secondary', text: base }
}

/** 学号列：认证中心没开放学号时整列不显示（返回 null）；开放了但没登记显示「未登记」。 */
export function studentIdOf(status: IdpSyncStatus, userId: string | number): string | null {
  if (!status.enabled || !status.studentIdReleased) return null
  return status.studentIds[String(userId)] ?? ''
}
