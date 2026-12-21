import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { initialWorklogFilters, myReviews, myWorklogParams, worklogProjectOptions, worklogViewFilters } from '../src/worklogFilters.ts'

test('我的工时保留长选题 ID，区分同名真实选题和自定义选题', () => {
  const projects = worklogProjectOptions([
    { id: '9134567890123456789', title: '迎新' },
    { id: '9134567890123456790', title: '迎新' },
    { id: null, title: '迎新' },
    { id: null, title: 'p:123' },
  ])
  assert.equal(new Set(projects.map(option => option.label)).size, 4)
  const real = myWorklogParams({ ...initialWorklogFilters, project: projects[0].value })
  assert.equal(real.projectId, '9134567890123456789')
  assert.equal(real.customProjectTitle, undefined)
  const custom = myWorklogParams({ ...initialWorklogFilters, project: projects[3].value })
  assert.equal(custom.projectId, undefined)
  assert.equal(custom.customProjectTitle, 'p:123')
})

test('默认按申报时间，切换工作日期后完整传递组合筛选和分页', () => {
  assert.equal(myWorklogParams(initialWorklogFilters).dateField, 'SUBMITTED_AT')
  const params = myWorklogParams({
    ...initialWorklogFilters, dateField: 'WORK_DATE', page: 3, pageSize: 10, status: 'REJECTED',
    from: '2026-09-01', to: '2026-09-30', keyword: '  同学_50%  ',
  })
  assert.deepEqual(params, {
    scope: 'STUDENT', reviewAction: '',
    dateField: 'WORK_DATE', page: 3, pageSize: 10, status: 'REJECTED',
    from: '2026-09-01', to: '2026-09-30', keyword: '同学_50%',
    projectId: undefined, customProjectTitle: undefined,
  })
})

test('切到我审核的按审核时间查询，切回个人视图时清空审核条件和分页', () => {
  const reviewed = worklogViewFilters('REVIEWED', 50)
  assert.equal(reviewed.dateField, 'REVIEWED_AT')
  const params = myWorklogParams({ ...reviewed, reviewAction: 'REJECTED', status: 'CONFIRMED' })
  assert.equal(params.scope, 'REVIEWED')
  assert.equal(params.reviewAction, 'REJECTED')
  assert.equal(params.status, 'CONFIRMED')
  assert.deepEqual(worklogViewFilters('STUDENT', params.pageSize), { ...initialWorklogFilters, pageSize: 50 })
})

test('只标出我做的审核，动作和审核日期需同时命中，按工作日期筛选不裁掉审核历程', () => {
  const history = [
    { action: 'SUBMITTED', at: '2026-09-01T10:00:00', reviewedByMe: false, backfilled: false },
    { action: 'REJECTED', at: '2026-09-02T23:59:59', reviewedByMe: true, backfilled: true },
    { action: 'REJECTED', at: '2026-09-03T12:00:00', reviewedByMe: false, backfilled: false },
    { action: 'CONFIRMED', at: '2026-09-03T14:00:00', reviewedByMe: true, backfilled: false },
  ] as const
  const filters = worklogViewFilters('REVIEWED', 20)
  const day = { ...filters, from: '2026-09-03', to: '2026-09-03' }
  assert.deepEqual(myReviews([...history], filters), [history[1], history[3]])
  assert.deepEqual(myReviews([...history], day), [history[3]])
  assert.deepEqual(myReviews([...history], { ...day, reviewAction: 'REJECTED' }), [])
  assert.deepEqual(myReviews([...history], { ...day, dateField: 'WORK_DATE', reviewAction: 'REJECTED' }), [history[1]])
})

test('按学号查本人记录无需上传权限，未分配权限组的成员也有入口，审核视图单独鉴权', async () => {
  const app = await readFile(new URL('../src/App.tsx', import.meta.url), 'utf8')
  const page = await readFile(new URL('../src/pages/MyWorklogsPage.tsx', import.meta.url), 'utf8')
  assert.match(app, /path="\/my-worklogs" element=\{<MyWorklogsPage \/>\}/)
  assert.match(app, /if \(showMyWorklogs\) common\.push\(\s*\{ key: '\/my-worklogs'/)
  assert.match(app, /url: '\/worklogs\/mine\/availability'/)
  assert.match(app.slice(app.indexOf('access-pending-page')), /showMyWorklogs && <Button[^>]*[\s\S]*?navigate\('\/my-worklogs'\)/)
  assert.match(page, /hasPermission\(user, 'WORKLOG_CONFIRM'\)/)
  assert.match(page, /canReview && <Tabs/)
  assert.match(page, /本页面暂不可用/)
  assert.match(page, /SHARE_LINK: '外部上传链接'/)
  assert.match(page, /url: '\/worklogs\/mine'/)
  assert.doesNotMatch(page, /url: '\/(projects|worklogs|worklogs\/members)'/)
})
