/**
 * 数据统计面板「发送导出信息」与管理员面板「邮件模板 → 统计导出」的类型与纯函数。
 * 不依赖 React 和请求层，node 单测直接测（tests/statisticsExportMail.test.ts）。
 */

import type { EntityId } from './types'

export const userKey = (id: EntityId | number) => String(id)

export interface ExportMailPermissionOption {
  code: string
  label: string
  category: string
}

export interface ExportMailCandidate {
  userId: EntityId | number
  username: string
  displayName: string
  email?: string | null
  campus?: string | null
  permissionGroupId?: EntityId | number | null
  permissionGroupCode?: string | null
  groupName?: string | null
  permissions: string[]
  worklogCount: number
  confirmedShootingMinutes: number
  confirmedRetouchingMinutes: number
  confirmedMinutes: number
  pendingCount: number
  pendingMinutes: number
  rejectedCount: number
  adoptedPhotos: number
  adoptionCount: number
  sameNameCount: number
  uploadedPhotos: number
  projectCount: number
  ongoingPhotos: number
  ongoingProjectCount: number
}

export interface ExportMailCandidatesPayload {
  candidates: ExportMailCandidate[]
  permissions: ExportMailPermissionOption[]
}

export interface ExportMailStatus {
  configured: boolean
  fromAddress?: string | null
  recipientEmail?: string | null
  siteUrlConfigured: boolean
  downloadTtlMinutes: number
  cdnEnabled: boolean
  unconfiguredReason?: string | null
}

export interface ExportMailSettings {
  downloadTtlMinutes: number
  minTtlMinutes: number
  maxTtlMinutes: number
  cdnEnabled: boolean
  cdnDomain?: string | null
  updatedByName?: string | null
  updatedAt?: string | null
}

export interface ExportMailRecord {
  id: EntityId | number
  status: 'SENT' | 'FAILED'
  from: string
  to: string
  createdByName: string
  recipientEmail: string
  selectedCount: number
  withRecordsCount: number
  withoutRecordsCount: number
  withoutWorklogCount: number
  worklogRankedCount: number
  adoptionRankedCount: number
  totalConfirmedMinutes: number
  totalAdoptedPhotos: number
  subject: string
  errorMessage?: string | null
  downloadTtlMinutes?: number
  downloadExpiresAt?: string | null
  createdAt: string
  sentAt?: string | null
}

export interface ExportMailPreview {
  subject: string
  html: string
}

export type ExportMailFileKey =
  | 'all'
  | 'worklog-ranking'
  | 'adoption-ranking'
  | 'with-records'
  | 'without-records'
  | 'without-worklog'

export const EXPORT_MAIL_FILES: { key: ExportMailFileKey; label: string }[] = [
  { key: 'all', label: '完整统计报告（全部工作表）' },
  { key: 'worklog-ranking', label: '工时排名' },
  { key: 'adoption-ranking', label: '被引用排名' },
  { key: 'with-records', label: '有记录名单' },
  { key: 'without-records', label: '无记录名单' },
  { key: 'without-worklog', label: '无工时名单' },
]

export type CandidateRecordFilter = 'all' | 'with' | 'without' | 'noWorklog'
export type PermissionMatchMode = 'any' | 'all'

export interface ExportMailFilter {
  /** 姓名、账号或邮箱关键词，大小写不敏感。 */
  keyword: string
  /** 权限组多选（命中任一所选权限组）。 */
  groups: string[]
  /** 具体权限码多选，配合 permissionMatch 决定满足任一或全部。 */
  permissions: string[]
  permissionMatch: PermissionMatchMode
  /** 校区筛选。 */
  campus?: string
  /** 记录状态：全部 / 有记录 / 无记录 / 无工时。 */
  records: CandidateRecordFilter
}

export const EMPTY_EXPORT_MAIL_FILTER: ExportMailFilter = {
  keyword: '',
  groups: [],
  permissions: [],
  permissionMatch: 'any',
  records: 'all',
}

export const hasCandidateRecords = (candidate: Pick<
  ExportMailCandidate,
  'worklogCount' | 'adoptionCount' | 'uploadedPhotos' | 'ongoingPhotos'
>) =>
  candidate.worklogCount > 0 || candidate.adoptionCount > 0
  || candidate.uploadedPhotos > 0 || candidate.ongoingPhotos > 0

export const isFilteringExportCandidates = (filter: ExportMailFilter) =>
  filter.keyword.trim() !== '' || filter.groups.length > 0 || filter.permissions.length > 0
  || filter.campus != null || filter.records !== 'all'

export function filterExportCandidates(
  candidates: readonly ExportMailCandidate[],
  filter: ExportMailFilter,
): ExportMailCandidate[] {
  const keyword = filter.keyword.trim().toLowerCase()
  const groupSet = filter.groups.length ? new Set(filter.groups) : null
  return candidates.filter(candidate => {
    if (keyword && ![candidate.displayName, candidate.username, candidate.email ?? '']
      .some(value => value.toLowerCase().includes(keyword))) return false
    if (groupSet && (!candidate.groupName || !groupSet.has(candidate.groupName))) return false
    if (filter.permissions.length > 0) {
      const owned = new Set(candidate.permissions)
      const matched = filter.permissionMatch === 'all'
        ? filter.permissions.every(code => owned.has(code))
        : filter.permissions.some(code => owned.has(code))
      if (!matched) return false
    }
    if (filter.campus && candidate.campus !== filter.campus) return false
    const withRec = hasCandidateRecords(candidate)
    if (filter.records === 'with' && !withRec) return false
    if (filter.records === 'without' && withRec) return false
    if (filter.records === 'noWorklog' && candidate.confirmedMinutes > 0) return false
    return true
  })
}

export function distinctCandidateValues(
  candidates: readonly ExportMailCandidate[],
  key: 'campus' | 'groupName',
): string[] {
  return [...new Set(candidates.map(item => item[key]).filter((value): value is string => !!value))]
    .sort((a, b) => a.localeCompare(b, 'zh-CN'))
}

export function groupPermissionOptions(options: readonly ExportMailPermissionOption[]) {
  const map = new Map<string, ExportMailPermissionOption[]>()
  for (const option of options) {
    const list = map.get(option.category) ?? []
    list.push(option)
    map.set(option.category, list)
  }
  return [...map.entries()].map(([category, items]) => ({
    label: category,
    options: items.map(item => ({
      value: item.code,
      label: `${item.label} (${item.code})`,
      shortLabel: item.label,
    })),
  }))
}

export function keepExistingCandidateIds(
  selected: readonly string[],
  candidates: readonly ExportMailCandidate[],
): string[] {
  const existing = new Set(candidates.map(candidate => userKey(candidate.userId)))
  return selected.filter(id => existing.has(id))
}

export interface SelectionSummary {
  total: number
  withRecords: number
  withoutRecords: number
  withoutWorklog: number
  worklogRanked: number
  adoptionRanked: number
  totalConfirmedMinutes: number
  totalAdoptedPhotos: number
}

export function summarizeSelection(candidates: readonly ExportMailCandidate[]): SelectionSummary {
  let withRecords = 0
  let withoutRecords = 0
  let withoutWorklog = 0
  let worklogRanked = 0
  let adoptionRanked = 0
  let totalConfirmedMinutes = 0
  let totalAdoptedPhotos = 0
  for (const candidate of candidates) {
    if (hasCandidateRecords(candidate)) withRecords += 1
    else withoutRecords += 1
    if (candidate.confirmedMinutes > 0) {
      worklogRanked += 1
      totalConfirmedMinutes += candidate.confirmedMinutes
    } else {
      withoutWorklog += 1
    }
    if (candidate.adoptedPhotos > 0) {
      adoptionRanked += 1
      totalAdoptedPhotos += candidate.adoptedPhotos
    }
  }
  return {
    total: candidates.length,
    withRecords,
    withoutRecords,
    withoutWorklog,
    worklogRanked,
    adoptionRanked,
    totalConfirmedMinutes,
    totalAdoptedPhotos,
  }
}

export const formatHoursShort = (minutes = 0) => {
  if (minutes <= 0) return '0 小时'
  return `${Number((minutes / 60).toFixed(2))} 小时`
}

export type TtlUnit = 'minute' | 'hour' | 'day'

export const TTL_PRESETS: { label: string; minutes: number }[] = [
  { label: '1 小时', minutes: 60 },
  { label: '6 小时', minutes: 360 },
  { label: '24 小时', minutes: 1440 },
  { label: '3 天', minutes: 4320 },
  { label: '7 天', minutes: 10080 },
  { label: '15 天', minutes: 21600 },
  { label: '30 天', minutes: 43200 },
]

export function formatTtlMinutes(minutes: number): string {
  if (!Number.isFinite(minutes) || minutes <= 0) return '0 分钟'
  const rounded = Math.round(minutes)
  if (rounded % 1440 === 0) return `${rounded / 1440} 天`
  if (rounded % 60 === 0) {
    const hours = rounded / 60
    if (hours > 24 && hours % 24 !== 0) return `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`
    return `${hours} 小时`
  }
  if (rounded > 60) return `${Math.floor(rounded / 60)} 小时 ${rounded % 60} 分钟`
  return `${rounded} 分钟`
}

export function splitTtlMinutes(minutes: number): { value: number; unit: TtlUnit } {
  if (minutes > 0 && minutes % 1440 === 0) return { value: minutes / 1440, unit: 'day' }
  if (minutes > 0 && minutes % 60 === 0) return { value: minutes / 60, unit: 'hour' }
  return { value: Math.max(1, Math.round(minutes)), unit: 'minute' }
}

export function toTtlMinutes(value: number, unit: TtlUnit): number {
  const factor = unit === 'day' ? 1440 : unit === 'hour' ? 60 : 1
  return Math.round(value * factor)
}
