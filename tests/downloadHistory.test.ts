import assert from 'node:assert/strict'
import test from 'node:test'
import { createDownloadHistory, historyFor, memberScope, readDownloadTasks } from '../src/downloadHistory.ts'
import { waitForExportJob } from '../src/batchDownloadProgress.ts'

const now = Date.now()
const task = { id: '42', started: now, kind: 'photos' as const, count: 20 }

test('恢复任务仅接收有效记录，不读回签名、会话、过期及异常值', () => {
  assert.deepEqual(readDownloadTasks(JSON.stringify([
    { ...task, session: 'session', downloadUrl: '/private', secret: 'secret' },
    { ...task, started: now - 86_400_000 }, { ...task, id: '../other' },
    { ...task, kind: 'unknown' }, { ...task, count: -1 }, { ...task, started: now + 100 },
  ]), now), [task])
  assert.deepEqual(readDownloadTasks('broken'), [])
  assert.deepEqual(readDownloadTasks(null), [])
})

test('标签页任务按账号和访客隔离，重新登记不重复，移除只影响当前列表', () => {
  const member = historyFor(memberScope('1'))
  const guest = historyFor('guest-1')
  let changes = 0
  const stop = member.subscribe(() => { changes++ })
  member.remember(task)
  member.remember({ ...task, count: 10 })
  assert.equal(changes, 2)
  stop()
  assert.deepEqual(historyFor(memberScope('1')).list(), [{ ...task, count: 10 }])
  assert.deepEqual(guest.list(), [])
  assert.deepEqual(historyFor(memberScope('2')).list(), [])
  member.forget(task.id)
  assert.equal(changes, 2)
  assert.deepEqual(member.list(), [])
})

test('任务只保留最近十二项', () => {
  const history = createDownloadHistory('limit')
  for (let n = 0; n < 13; n++) history.remember({ ...task, id: String(n) })
  assert.equal(history.list().length, 12)
  assert.equal(history.list()[0].id, '12')
  assert.ok(history.list().every(item => item.id !== '0'))
})

test('表格生成耗时超过三十轮也能正常完成，结果过期时提示重新导出', async () => {
  let calls = 0
  const url = await waitForExportJob(async () => ++calls > 31
    ? { job: { status: 'SUCCEEDED' }, downloadUrl: 'report' }
    : { job: { status: 'PROCESSING' } }, { sleep: async () => {} })
  assert.equal(url, 'report')
  await assert.rejects(waitForExportJob(async () => ({ job: { status: 'SUCCEEDED' } }),
    { expiredMessage: '表格已过期，请重新导出' }), /表格已过期，请重新导出/)
})
