import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { initialWorklogFilters, myWorklogParams, worklogProjectOptions } from '../src/worklogFilters.ts'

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
    dateField: 'WORK_DATE', page: 3, pageSize: 10, status: 'REJECTED',
    from: '2026-09-01', to: '2026-09-30', keyword: '同学_50%',
    projectId: undefined, customProjectTitle: undefined,
  })
})

test('侧栏和路由对两种申报权限开放，查询不依赖项目浏览或审核权限', async () => {
  const app = await readFile(new URL('../src/App.tsx', import.meta.url), 'utf8')
  const page = await readFile(new URL('../src/pages/MyWorklogsPage.tsx', import.meta.url), 'utf8')
  assert.match(app, /path="\/my-worklogs" element=\{hasAnyPermission\(user, 'WORKLOG_SUBMIT', 'PROJECT_OPEN_UPLOAD'\)/)
  assert.match(app, /hasAnyPermission\(user, 'WORKLOG_SUBMIT', 'PROJECT_OPEN_UPLOAD'\)\) common\.push\(\s*\{ key: '\/my-worklogs'/)
  assert.match(page, /url: '\/worklogs\/mine'/)
  assert.doesNotMatch(page, /url: '\/(projects|worklogs|worklogs\/members)'/)
})
