import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { ADMIN_SECTIONS, adminSectionOf } from '../src/adminNav.ts'
import {
  describeDuration, expectedHeads, runPercent, splitDuration, toMinutes, validateSettings,
} from '../src/ossConsistency.ts'

const read = (path: string) => readFile(new URL(`../src/${path}`, import.meta.url), 'utf8')
const limits = { minCacheTtlMinutes: 60, maxCacheTtlMinutes: 90 * 1440 }

test('OSS 文件核对是管理员面板里的独立一页，挂了路由和图标', async () => {
  assert.equal(adminSectionOf('/admin/oss-consistency')?.label, 'OSS 文件核对')
  assert.equal(ADMIN_SECTIONS.find(section => section.key === 'oss-consistency')?.group, '安全与运维')
  const [shell, icons] = await Promise.all([read('AdminShell.tsx'), read('adminIcons.tsx')])
  assert.match(shell, /<Route path="oss-consistency"/)
  assert.match(icons, /'oss-consistency': </)
})

test('分钟按能整除的最大单位显示，换回来不丢精度', () => {
  assert.deepEqual(splitDuration(10080), { value: 7, unit: 'day' })
  assert.deepEqual(splitDuration(1440), { value: 1, unit: 'day' })
  assert.deepEqual(splitDuration(180), { value: 3, unit: 'hour' })
  assert.deepEqual(splitDuration(90), { value: 90, unit: 'minute' })
  assert.deepEqual(splitDuration(0), { value: 0, unit: 'hour' })
  for (const minutes of [0, 1, 59, 60, 90, 1440, 2160, 10080, 129600]) {
    const { value, unit } = splitDuration(minutes)
    assert.equal(toMinutes(value, unit), minutes)
  }
  assert.equal(toMinutes(null, 'day'), null)
  assert.equal(toMinutes(-1, 'hour'), null)
  assert.equal(toMinutes(Number.NaN, 'hour'), null)
})

test('时长描述', () => {
  assert.equal(describeDuration(10080), '7 天')
  assert.equal(describeDuration(2160), '1 天 12 小时')
  assert.equal(describeDuration(90), '1 小时 30 分钟')
  assert.equal(describeDuration(0), '0（每次都重新 HEAD）')
})

test('设置校验与后端同一套规则', () => {
  assert.equal(validateSettings(10080, 1440, limits), null)
  assert.equal(validateSettings(10080, 0, limits), null)
  assert.equal(validateSettings(60, 60, limits), null)
  assert.match(validateSettings(30, 0, limits)!, /缓存保留时长/)
  assert.match(validateSettings(91 * 1440, 0, limits)!, /缓存保留时长/)
  assert.match(validateSettings(120, 121, limits)!, /复查间隔/)
  assert.match(validateSettings(null, 0, limits)!, /填写/)
})

test('进度与预计 HEAD 次数', () => {
  assert.equal(runPercent({ total: 0, processed: 0, status: 'RUNNING' }), 0)
  assert.equal(runPercent({ total: 0, processed: 0, status: 'SUCCEEDED' }), 100)
  assert.equal(runPercent({ total: 3, processed: 1, status: 'RUNNING' }), 33)
  assert.equal(runPercent({ total: 3, processed: 3, status: 'SUCCEEDED' }), 100)
  assert.equal(expectedHeads({ unchecked: 4, dueForRecheck: 6 }), 10)
})
