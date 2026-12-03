import assert from 'node:assert/strict'
import test from 'node:test'
import {
  DEFAULT_SALARY_FORMULA, clearProjectFormulas, countOwnFormulas, effectiveFormula, filterProjectOptions,
  filterProjects, formatYuan, insertSnippet, linesOfMember, minutesToHours, ownFormula, projectFormulaMap,
  projectFormulaPayload, salaryRule, setProjectFormulas, toggleKeys,
} from '../src/salary.ts'
import type {
  SalaryCalculationDetail, SalaryLine, SalaryProjectGroup, SalaryProjectOption,
} from '../src/types.ts'

const line = (projectId: string, memberKey: string, memberName: string, studentId: string | null,
  salaryAmount: number): SalaryLine => ({
  projectId, projectTitle: `选题${projectId}`, projectCompletedAt: '2026-10-10T18:00:00', memberKey, studentId,
  memberName, campus: '北校区', shootingMinutes: 60, retouchingMinutes: 0, confirmedWorklogCount: 1,
  pendingWorklogCount: 0, pendingMinutes: 0, adoptedPhotos: 0, uploadedPhotos: 0, salaryAmount,
  process: `max(1 × 20, 0 × 10) = ${salaryAmount}`,
})

const project = (projectId: string, title: string, lines: SalaryLine[]): SalaryProjectGroup => ({
  projectId, projectTitle: title, completedAt: '2026-10-10T18:00:00', confirmedMinutes: 60 * lines.length,
  adoptedPhotos: 0, uploadedPhotos: 0, salaryAmount: lines.reduce((sum, item) => sum + item.salaryAmount, 0),
  pendingWorklogCount: 0, lines,
})

const projects = [
  project('1', '运动会', [line('1', 'id:S1', '张三', 'S1', 40), line('1', 'id:S2', '李四', 'S2', 20)]),
  project('2', '校报', [line('2', 'id:S1', '张三', 'S1', 10), line('2', 'name:老成员', '老成员', null, 20)]),
]

test('formats money with two decimals and thousands separators', () => {
  assert.equal(formatYuan(1234.5), '1,234.50')
  assert.equal(formatYuan(0), '0.00')
  assert.equal(formatYuan(null), '0.00')
  assert.equal(formatYuan(6.666), '6.67')
})

test('converts minutes to hours without trailing zeros', () => {
  assert.equal(minutesToHours(90), '1.5')
  assert.equal(minutesToHours(20), '0.33')
  assert.equal(minutesToHours(120), '2')
  assert.equal(minutesToHours(undefined), '0')
})

test('describes the rule with the stored formula', () => {
  assert.equal(salaryRule(DEFAULT_SALARY_FORMULA),
    '每位成员在每个选题的工资 = max(工时 * 20, 被引张数 * 10)（单位元，小于 0 按 0 计，四舍五入到分）')
})

test('inserts fields and functions at the cursor', () => {
  // 空编辑框插入函数：光标落在括号里。
  assert.deepEqual(insertSnippet('', 0, 0, 'max()'), { text: 'max()', cursor: 4 })
  // 在括号里插入字段。
  assert.deepEqual(insertSnippet('max()', 4, 4, '工时'), { text: 'max(工时)', cursor: 6 })
  // 紧跟在字段后面插入时补一个空格；运算符后面不补。
  assert.deepEqual(insertSnippet('max(工时)', 6, 6, '*'), { text: 'max(工时 *)', cursor: 8 })
  assert.deepEqual(insertSnippet('工时 * ', 5, 5, '被引张数'), { text: '工时 * 被引张数', cursor: 9 })
  // 替换选中的文字。
  assert.deepEqual(insertSnippet('工时 * 20', 0, 2, '拍摄时长'), { text: '拍摄时长 * 20', cursor: 4 })
  // 选区越界时收回到文本范围内。
  assert.deepEqual(insertSnippet('1 + ', 99, 120, 'min()'), { text: '1 + min()', cursor: 8 })
})

test('keeps whole projects whose title matches and only matching members elsewhere', () => {
  assert.equal(filterProjects(projects, '  '), projects)
  assert.deepEqual(filterProjects(projects, '运动').map(item => item.lines.length), [2])
  const byMember = filterProjects(projects, '张三')
  assert.deepEqual(byMember.map(item => item.projectTitle), ['运动会', '校报'])
  assert.deepEqual(byMember.map(item => item.lines.map(entry => entry.memberName)), [['张三'], ['张三']])
  assert.deepEqual(filterProjects(projects, 's2').map(item => item.lines.map(entry => entry.memberName)), [['李四']])
  assert.deepEqual(filterProjects(projects, '没有这个人'), [])
})

const option = (key: string, projectTitle: string, completedAt: string | null): SalaryProjectOption => ({
  key, projectId: key.startsWith('p:') ? key.slice(2) : null, projectTitle, completedAt, memberCount: 1,
  confirmedMinutes: 60, adoptedPhotos: 0, pendingWorklogCount: 0,
})

const options = [
  option('p:1', '运动会开幕式', '2026-10-10T18:00:00'),
  option('p:2', '运动会闭幕式', '2026-10-12T18:00:00'),
  option('p:3', '校报十月刊', '2026-11-02T09:00:00'),
  option('c:迎新晚会', '迎新晚会', null),
]
const UNIFIED = '工时 * 20'

test('a project uses its own formula only when it differs from the unified one', () => {
  const overrides = { 'p:1': '被引张数 * 10', 'p:2': ' 工时 * 20 ', 'p:3': '  ' }
  assert.equal(ownFormula('p:1', overrides, UNIFIED), '被引张数 * 10')
  assert.equal(ownFormula('p:2', overrides, UNIFIED), null)
  assert.equal(ownFormula('p:3', overrides, UNIFIED), null)
  assert.equal(ownFormula('c:迎新晚会', overrides, UNIFIED), null)
  assert.equal(effectiveFormula('p:1', overrides, UNIFIED), '被引张数 * 10')
  assert.equal(effectiveFormula('p:2', overrides, UNIFIED), UNIFIED)
  assert.equal(countOwnFormulas(options, overrides, UNIFIED), 1)
  // 只提交和统一公式不同的，去掉首尾空白。
  assert.deepEqual(projectFormulaPayload(overrides, UNIFIED), [{ key: 'p:1', formula: '被引张数 * 10' }])
  // 统一公式改成和某个单独公式一样时，那个选题不再算「单独设置」。
  assert.equal(ownFormula('p:1', overrides, '被引张数 * 10'), null)
})

test('batch and single edits change only the given projects', () => {
  const before = { 'p:3': 'max(工时 * 30, 50)' }
  const batch = setProjectFormulas(before, ['p:1', 'p:2'], ' 被引张数 * 15 ', UNIFIED)
  assert.deepEqual(batch, { 'p:3': 'max(工时 * 30, 50)', 'p:1': '被引张数 * 15', 'p:2': '被引张数 * 15' })
  // 原对象不被改动。
  assert.deepEqual(before, { 'p:3': 'max(工时 * 30, 50)' })
  // 设成和统一公式一样、或留空，等于恢复统一公式。
  assert.deepEqual(setProjectFormulas(batch, ['p:1'], UNIFIED, UNIFIED), { 'p:3': 'max(工时 * 30, 50)', 'p:2': '被引张数 * 15' })
  assert.deepEqual(setProjectFormulas(batch, ['p:2', 'p:3'], '', UNIFIED), { 'p:1': '被引张数 * 15' })
  assert.deepEqual(clearProjectFormulas(batch, ['p:3']), { 'p:1': '被引张数 * 15', 'p:2': '被引张数 * 15' })
})

test('searching projects by title, date and tags', () => {
  const overrides = { 'p:3': '被引张数 * 10' }
  const titles = (keyword: string) => filterProjectOptions(options, keyword, overrides, UNIFIED).map(item => item.projectTitle)
  assert.equal(filterProjectOptions(options, '  '), options)
  assert.deepEqual(titles('运动会'), ['运动会开幕式', '运动会闭幕式'])
  assert.deepEqual(titles('2026-11'), ['校报十月刊'])
  assert.deepEqual(titles('自定义'), ['迎新晚会'])
  assert.deepEqual(titles('单独'), ['校报十月刊'])
  // 一个字不按标签匹配，只按名称。
  assert.deepEqual(titles('自'), [])
  assert.deepEqual(titles('没有这个选题'), [])
})

test('search, select the filtered projects, then batch edit leaves the rest untouched', () => {
  // 先搜「运动会」全选筛选结果，再搜「校报」勾上，前面的勾选还在。
  let selected = toggleKeys([], filterProjectOptions(options, '运动会').map(item => item.key), true)
  selected = toggleKeys(selected, filterProjectOptions(options, '校报').map(item => item.key), true)
  assert.deepEqual(selected, ['p:1', 'p:2', 'p:3'])
  // 重复勾选不重复计入；取消勾选只去掉这一批。
  assert.deepEqual(toggleKeys(selected, ['p:1'], true), ['p:1', 'p:2', 'p:3'])
  selected = toggleKeys(selected, filterProjectOptions(options, '闭幕').map(item => item.key), false)
  assert.deepEqual(selected, ['p:1', 'p:3'])

  const overrides = setProjectFormulas({ 'c:迎新晚会': '工时 * 5' }, selected, '被引张数 * 12', UNIFIED)
  assert.equal(effectiveFormula('p:1', overrides, UNIFIED), '被引张数 * 12')
  assert.equal(effectiveFormula('p:3', overrides, UNIFIED), '被引张数 * 12')
  // 没勾的（被筛掉的、取消勾选的）不受影响。
  assert.equal(effectiveFormula('p:2', overrides, UNIFIED), UNIFIED)
  assert.equal(effectiveFormula('c:迎新晚会', overrides, UNIFIED), '工时 * 5')
})

test('reads saved project formulas, ignoring blanks', () => {
  assert.deepEqual(projectFormulaMap([{ key: 'p:1', formula: ' 工时 * 9 ' }, { key: 'p:2', formula: ' ' }]),
    { 'p:1': '工时 * 9' })
  assert.deepEqual(projectFormulaMap(undefined), {})
})

test('collects one member across projects in project order', () => {
  const detail = { calculation: {} as SalaryCalculationDetail['calculation'], projects, members: [] }
  assert.deepEqual(linesOfMember(detail, 'id:S1').map(item => [item.projectId, item.salaryAmount]), [['1', 40], ['2', 10]])
  assert.deepEqual(linesOfMember(detail, 'name:老成员').map(item => item.projectId), ['2'])
})
