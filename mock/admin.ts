import dayjs from 'dayjs'
import type { DashboardLayoutView, DashboardMetrics, PermissionGroup, TrafficPoint, TrafficWindow, User } from '../src/types'
import { members, user } from './data'

export const administrator: User = {
  ...user, role: 'ADMIN', permissionGroupId: '1', permissionGroupCode: 'ADMIN', permissionGroupName: '系统管理员',
  permissions: [...user.permissions!, 'PHOTO_DELETE'],
}
export const users = members.map((member, i) => ({
  ...(i === 0 ? administrator : user), id: member.id, displayName: member.name,
  username: ['demo', 'jiangnan', 'wuke', 'zhixia', 'luyao', 'xuning'][i],
  avatarUrl: i === 0 ? user.avatarUrl : null, campusIds: i === 0 ? [] : [member.campusId],
  email: 'photo' + (i + 1) + '@example.com', enabled: i !== 4, wecomUserid: i % 3 === 1 ? 'photo' + member.id : null,
}))
export const groups: PermissionGroup[] = [administrator, user].map(identity => ({
  id: identity.permissionGroupId!, code: identity.permissionGroupCode!, name: identity.permissionGroupName!,
  dataScope: 'GLOBAL', photoVisibility: 'GLOBAL', builtIn: true, lowest: false,
  permissions: identity.permissions!, memberCount: users.filter(item => item.role === identity.role).length, version: 0,
}))

const start = Date.now() - 137 * 3600000
const GiB = 1024 ** 3
function history(now: number, slots: number, seconds: number): TrafficPoint[] {
  return Array.from({ length: slots }, (_, i) => {
    const time = (Math.floor(now / (seconds * 1000)) - slots + i) * seconds * 1000
    const wave = (period: number) => Math.sin(i / period)
    const qps = 7 + 2 * wave(3.3) - 1.3 * wave(1.4) + wave(.51)
      + 6 * Math.exp(-(((i / slots - .58) * 13) ** 2)) + 3 * i / slots
    const requests = Math.round(qps * seconds)
    return { time, requests, qps, bytesIn: requests * 952, bytesOut: Math.round(requests * (11350 + 3700 * wave(2.4) + 3300 * wave(6))),
      clientErrors: Math.floor(requests * .009), serverErrors: i % 9 === 1 ? 1 : 0, avgLatencyMs: 31 + qps * 2 }
  })
}
function trafficWindow(points: TrafficPoint[]): TrafficWindow {
  const sum = (key: keyof TrafficPoint) => points.reduce((total, row) => total + row[key], 0)
  const requests = sum('requests'), redirects = Math.floor(requests * .025)
  const clientErrors = sum('clientErrors'), serverErrors = sum('serverErrors')
  return { requests, successes: requests - redirects - clientErrors - serverErrors, redirects, clientErrors, serverErrors,
    bytesIn: sum('bytesIn'), bytesOut: sum('bytesOut'), avgLatencyMs: sum('avgLatencyMs') / points.length, maxLatencyMs: 288 }
}
export function metrics(): DashboardMetrics {
  const now = Date.now()
  const series = { '5m': history(now, 60, 5), '1h': history(now, 60, 60), '24h': history(now, 96, 900) }
  const dailyUsers = Array.from({ length: 30 }, (_, i) => ({
    day: dayjs().subtract(29 - i, 'day').format('YYYY-MM-DD'), count: Math.max(0, Math.floor(3 + 2 * Math.sin(i * 4) + 2 * Math.sin(i / 2))),
  }))
  const dailyPhotos = dailyUsers.map(({ day, count }, i) => ({ day, count: 28 + count * 18 + i }))
  const newUsers = (days: number) => dailyUsers.slice(-days).reduce((n, day) => n + day.count, 0)
  return {
    generatedAt: now,
    business: { updatedAt: now, dailyUsers, dailyPhotos,
      users: { total: 1286, enabled: 1252, newLast7Days: newUsers(7), newLast30Days: newUsers(30),
        pendingRegistrations: 3, liveSessions: 262 },
      content: { photos: 38621, photoBytes: 185 * GiB, photosToday: dailyPhotos.at(-1)!.count,
        projects: 182, activeProjects: 21, openRequests: 12, unresolvedAlerts: 0 } },
    activeUsers: { last5Minutes: 76, lastHour: 214, last24Hours: 586 },
    traffic: { generatedAt: now, startedAt: start, qps: series['5m'].at(-1)!.qps, peakQpsLastHour: 32, series,
      lastMinute: trafficWindow(series['5m'].slice(-12)), lastHour: trafficWindow(series['1h']),
      last24Hours: trafficWindow(series['24h']), sinceStart: trafficWindow(history(now, 137, 3600)),
      topEndpoints: ['photos', 'projects', 'notifications', 'requests', 'worklogs'].map((key, i) => ({
        endpoint: 'GET /api/v1/' + key, requests: 19326 - i * 3802, clientErrors: i * 2, serverErrors: 0,
        avgLatencyMs: 16 + i * 7, maxLatencyMs: 172,
      })) },
    runtime: { startedAt: start, uptimeMs: now - start, heapUsed: 958 * 1024 ** 2, heapMax: 2 * GiB,
      processCpu: .123, systemCpu: .284, processors: 8, threads: 56, loadAverage: 1.8,
      memoryTotal: 16 * GiB, memoryFree: 9 * GiB, diskTotal: 512 * GiB, diskUsable: 176 * GiB, javaVersion: '21' },
  }
}

export const layout: DashboardLayoutView = { version: null, layout: null, updatedAt: null }
export const logs = ['创建选题', '上传图片', '创建需求', '保存面板布局', '填报工时'].map((actionName, i) => ({
  id: String(i + 1), operatorId: users[i].id, operatorDisplayName: users[i].displayName,
  operatorUsername: users[i].username, operatorGroupName: users[i].permissionGroupName,
  actionName, action: i === 3 ? 'PUT' : 'POST', resourceType: ['projects', 'photos', 'requests', 'admin-dashboard', 'worklogs'][i],
  resourceLabel: ['选题', '图片', '需求', '数据面板', '工时'][i], resourceName: ['春季影展', '校园晨光', '图书馆新馆外景', '个人布局', '采风'][i],
  success: true, httpStatus: 200, requestId: 'preview-' + i, ipAddress: '127.0.0.1', durationMs: 27 + i * 8,
  createdAt: dayjs().subtract(3 + i * 28, 'minute').format('YYYY-MM-DDTHH:mm:ss'),
}))

const stats = { count: 524, errors: 0, avgMs: 24, p50Ms: 19, p90Ms: 47, p95Ms: 56, p99Ms: 125, maxMs: 234 }
const perf = { requests: stats, thumbnails: stats, compressions: stats, features: [], images: [] }
export function adminReadModels() {
  return new Map<string, unknown>([
    ['/auth/mfa/step-up', { required: false, verified: true }],
    ['/admin-alerts/oss', []], ['/branding/scheduled-icons', []], ['/branding/placeholder-images', []],
    ['/permission-groups', groups],
    ['/permission-groups/definitions', [{ code: 'PHOTO', label: '图片库', permissions: [
      { code: 'PHOTO_VIEW', label: '浏览图片' }, { code: 'PHOTO_UPLOAD', label: '上传图片' }, { code: 'PHOTO_DOWNLOAD', label: '下载图片' },
    ] }]],
    ['/mfa-settings', { enabled: false, totpAvailable: true }],
    ['/smtp-accounts', { accounts: [], encrypting: true }],
    ['/audit-logs/catalog', {
      actions: logs.map(row => ({ value: row.actionName, resourceType: row.resourceType, resourceLabel: row.resourceLabel })),
      resourceTypes: logs.map(row => ({ value: row.resourceType, label: row.resourceLabel })),
    }],
    ['/upload-limits/settings', [{ key: 'PHOTO_IMAGE_MAX_BYTES', label: '单张图片', group: 'PHOTO', groupLabel: '图片库',
      description: '单张图片大小上限', value: 20 * 1024 ** 2, defaultValue: 20 * 1024 ** 2, unit: 'BYTES', min: 1048576, max: GiB, customized: false }]],
    ['/performance/live', { ...perf, generatedAt: Date.now(), windowSeconds: 60, capacity: 10000, callsPerSecond: 8.7, recent: [] }],
    ['/performance/weekly', { ...perf, from: dayjs().subtract(6, 'day').format('YYYY-MM-DD'), to: dayjs().format('YYYY-MM-DD'), daily: [] }],
    ['/performance/snapshots/current', { current: null, maxDurationMinutes: 30, sampleIntervalSeconds: 5, maxEvents: 5000 }],
    ['/oss-consistency', {
      settings: { cacheTtlMinutes: 1440, recheckIntervalMinutes: 10080 }, limits: { minCacheTtlMinutes: 60, maxCacheTtlMinutes: 129600 },
      counts: { total: 20, exists: 20, missing: 0, error: 0, unchecked: 0, dueForRecheck: 0, lastCheckedAt: new Date().toISOString() },
      activeRun: null, recentRuns: [],
    }],
    ['/oss-consistency/legacy-student-ids/summary', { photoCount: 0, photographerCount: 0, adoptionCount: 0, photographers: [] }],
  ])
}
