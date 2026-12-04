/**
 * 管理员面板 · OSS 文件核对的纯函数：时长换算、状态文案、进度与设置校验。
 *
 * 不依赖 React 和请求层，`tests/ossConsistency.test.ts` 直接核对。时长在后端一律按分钟存，
 * 这里负责在「分钟」和管理员看得懂的「天 / 小时 / 分钟」之间来回换。
 */
import type {
  OssCheckResult, OssConsistencyCounts, OssConsistencyLimits, OssConsistencyRun,
  OssConsistencyRunMode, OssConsistencyRunStatus,
} from './types'

export type DurationUnit = 'day' | 'hour' | 'minute'

export const DURATION_UNITS: readonly { unit: DurationUnit; label: string; minutes: number }[] = [
  { unit: 'day', label: '天', minutes: 24 * 60 },
  { unit: 'hour', label: '小时', minutes: 60 },
  { unit: 'minute', label: '分钟', minutes: 1 },
]

const unitMinutes = (unit: DurationUnit) => DURATION_UNITS.find(item => item.unit === unit)!.minutes

/** 选能整除的最大单位来显示：10080 → 7 天，90 → 90 分钟。0 显示成 0 小时。 */
export function splitDuration(minutes: number): { value: number; unit: DurationUnit } {
  if (minutes <= 0) return { value: 0, unit: 'hour' }
  const fit = DURATION_UNITS.find(item => minutes % item.minutes === 0)!
  return { value: minutes / fit.minutes, unit: fit.unit }
}

/** 输入框的值换回分钟；不是非负有限数时返回 null。 */
export function toMinutes(value: number | null | undefined, unit: DurationUnit): number | null {
  if (value === null || value === undefined || !Number.isFinite(value) || value < 0) return null
  return Math.round(value * unitMinutes(unit))
}

/** 「7 天」「1 天 12 小时」「1 小时 30 分钟」；0 是「不冷却」。 */
export function describeDuration(minutes: number): string {
  if (minutes <= 0) return '0（每次都重新 HEAD）'
  const days = Math.floor(minutes / 1440)
  const hours = Math.floor((minutes % 1440) / 60)
  const rest = minutes % 60
  return [days && `${days} 天`, hours && `${hours} 小时`, rest && `${rest} 分钟`].filter(Boolean).join(' ')
}

export const RESULT_LABELS: Record<OssCheckResult, { text: string; color: string }> = {
  EXISTS: { text: '存在', color: 'green' },
  MISSING: { text: '缺失', color: 'red' },
  ERROR: { text: 'HEAD 失败', color: 'orange' },
}

export const RUN_STATUS_LABELS: Record<OssConsistencyRunStatus, { text: string; color: string }> = {
  RUNNING: { text: '进行中', color: 'processing' },
  SUCCEEDED: { text: '已完成', color: 'green' },
  FAILED: { text: '失败', color: 'red' },
  INTERRUPTED: { text: '已中断', color: 'default' },
}

export const RUN_MODE_LABELS: Record<OssConsistencyRunMode, string> = {
  INCREMENTAL: '增量核对',
  FORCE: '强制重新核对',
}

export type RecordFilter = 'PROBLEM' | 'MISSING' | 'ERROR' | 'EXISTS' | 'ALL'

export const RECORD_FILTERS: readonly { value: RecordFilter; label: string }[] = [
  { value: 'PROBLEM', label: '需处理' },
  { value: 'MISSING', label: '缺失' },
  { value: 'ERROR', label: 'HEAD 失败' },
  { value: 'EXISTS', label: '存在' },
  { value: 'ALL', label: '全部' },
]

/** 进度百分比。总数还没数出来（刚开始）时是 0；已结束的空图库算 100。 */
export function runPercent(run: Pick<OssConsistencyRun, 'total' | 'processed' | 'status'>): number {
  if (run.total <= 0) return run.status === 'RUNNING' ? 0 : 100
  return Math.min(100, Math.floor((run.processed / run.total) * 100))
}

/** 下一次增量核对大约要发多少次 HEAD：没查过的 + 过了冷却期或上次失败的。 */
export const expectedHeads = (counts: Pick<OssConsistencyCounts, 'unchecked' | 'dueForRecheck'>) =>
  counts.unchecked + counts.dueForRecheck

/** 和后端同一套规则；返回给人看的错误，合法时返回 null。真正的校验仍在服务端。 */
export function validateSettings(
  cacheTtlMinutes: number | null, recheckIntervalMinutes: number | null, limits: OssConsistencyLimits,
): string | null {
  if (cacheTtlMinutes === null || recheckIntervalMinutes === null) return '两项都要填写非负数'
  if (cacheTtlMinutes < limits.minCacheTtlMinutes || cacheTtlMinutes > limits.maxCacheTtlMinutes) {
    return `缓存保留时长必须在 ${describeDuration(limits.minCacheTtlMinutes)} 到 ${describeDuration(limits.maxCacheTtlMinutes)} 之间`
  }
  if (recheckIntervalMinutes > cacheTtlMinutes) {
    return '复查间隔不能长于缓存保留时长，否则记录在可以复查之前就被删除了'
  }
  return null
}
