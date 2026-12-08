import assert from 'node:assert/strict'
import test from 'node:test'
import {
  EMPTY_EXPORT_MAIL_FILTER,
  distinctCandidateValues,
  filterExportCandidates,
  formatHoursShort,
  groupPermissionOptions,
  keepExistingCandidateIds,
  summarizeSelection,
} from '../src/statisticsExportMail.ts'
import type { ExportMailCandidate } from '../src/statisticsExportMail.ts'

const sample = (overrides: Partial<ExportMailCandidate>): ExportMailCandidate => ({
  userId: '1',
  username: 'alice',
  displayName: '张一',
  email: 'alice@example.cn',
  campus: '东校区',
  permissionGroupId: '2',
  permissionGroupCode: 'MINISTER',
  groupName: '部长',
  permissions: ['STATISTICS_DOWNLOAD', 'WORKLOG_CONFIRM'],
  worklogCount: 2,
  confirmedShootingMinutes: 90,
  confirmedRetouchingMinutes: 30,
  confirmedMinutes: 120,
  pendingCount: 0,
  pendingMinutes: 0,
  rejectedCount: 0,
  adoptedPhotos: 3,
  adoptionCount: 4,
  sameNameCount: 0,
  uploadedPhotos: 10,
  projectCount: 2,
  ongoingPhotos: 0,
  ongoingProjectCount: 0,
  ...overrides,
})

const candidates: ExportMailCandidate[] = [
  sample({ userId: '1', username: 'zhangyi', displayName: '张一', groupName: '部长', campus: '东校区', permissions: ['STATISTICS_DOWNLOAD', 'WORKLOG_CONFIRM'] }),
  sample({
    userId: '2', username: 'lier', displayName: '李二', email: 'bob@example.cn', groupName: '校区负责人', campus: '西校区',
    permissions: ['PHOTO_UPLOAD', 'WORKLOG_SUBMIT'],
    worklogCount: 1, confirmedShootingMinutes: 0, confirmedRetouchingMinutes: 0, confirmedMinutes: 0,
    pendingCount: 1, pendingMinutes: 60, adoptedPhotos: 2, adoptionCount: 2, uploadedPhotos: 4, projectCount: 1,
  }),
  sample({
    userId: '3', username: 'wangsan', displayName: '王三', email: null, groupName: '普通成员', campus: '东校区',
    permissions: ['PROJECT_OPEN_UPLOAD'],
    worklogCount: 0, confirmedShootingMinutes: 0, confirmedRetouchingMinutes: 0, confirmedMinutes: 0,
    pendingCount: 0, rejectedCount: 0, adoptedPhotos: 0, adoptionCount: 0, uploadedPhotos: 0, projectCount: 0,
  }),
]

test('按名字、权限组、具体权限和记录状态筛选统计成员', () => {
  assert.deepEqual(
    filterExportCandidates(candidates, { ...EMPTY_EXPORT_MAIL_FILTER, keyword: '李二' }).map(c => c.userId),
    ['2'],
  )
  assert.deepEqual(
    filterExportCandidates(candidates, { ...EMPTY_EXPORT_MAIL_FILTER, groups: ['部长', '普通成员'] }).map(c => c.userId),
    ['1', '3'],
  )
  assert.deepEqual(
    filterExportCandidates(candidates, {
      ...EMPTY_EXPORT_MAIL_FILTER, permissions: ['PHOTO_UPLOAD', 'PROJECT_OPEN_UPLOAD'], permissionMatch: 'any',
    }).map(c => c.userId),
    ['2', '3'],
  )
  assert.deepEqual(
    filterExportCandidates(candidates, {
      ...EMPTY_EXPORT_MAIL_FILTER, permissions: ['PHOTO_UPLOAD', 'WORKLOG_SUBMIT'], permissionMatch: 'all',
    }).map(c => c.userId),
    ['2'],
  )
  assert.deepEqual(
    filterExportCandidates(candidates, { ...EMPTY_EXPORT_MAIL_FILTER, records: 'with' }).map(c => c.userId),
    ['1', '2'],
  )
  assert.deepEqual(
    filterExportCandidates(candidates, { ...EMPTY_EXPORT_MAIL_FILTER, records: 'without' }).map(c => c.userId),
    ['3'],
  )
  assert.deepEqual(
    filterExportCandidates(candidates, { ...EMPTY_EXPORT_MAIL_FILTER, records: 'noWorklog' }).map(c => c.userId),
    ['2', '3'],
  )
})

test('汇总已选成员统计、权限分组与工具函数', () => {
  const summary = summarizeSelection(candidates)
  assert.equal(summary.total, 3)
  assert.equal(summary.withRecords, 2)
  assert.equal(summary.withoutRecords, 1)
  assert.equal(summary.withoutWorklog, 2)
  assert.equal(summary.worklogRanked, 1)
  assert.equal(summary.adoptionRanked, 2)
  assert.equal(summary.totalConfirmedMinutes, 120)
  assert.equal(summary.totalAdoptedPhotos, 5)

  assert.deepEqual(distinctCandidateValues(candidates, 'campus'), ['东校区', '西校区'])
  assert.deepEqual(keepExistingCandidateIds(['1', '999', '3'], candidates), ['1', '3'])
  assert.equal(formatHoursShort(90), '1.5 小时')
  assert.equal(formatHoursShort(0), '0 小时')

  const grouped = groupPermissionOptions([
    { code: 'PHOTO_UPLOAD', label: '图库上传', category: '图库' },
    { code: 'PHOTO_VIEW', label: '图库访问', category: '图库' },
    { code: 'WORKLOG_SUBMIT', label: '工时申报', category: '工时' },
  ])
  assert.equal(grouped.length, 2)
  assert.equal(grouped[0].label, '图库')
  assert.equal(grouped[0].options.length, 2)
})
