import assert from 'node:assert/strict'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'
import { pollZipBatch } from '../src/zipUploadPolling.ts'

test('解包排队超过 20 分钟仍等到文件夹标签，轮询从 2 秒退避到 15 秒', async t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: 1000 })
  const started = Date.now()
  const polls: number[] = []
  const ready = { status: 'WAITING_METADATA', items: [{ folderPath: '活动/现场' }] }
  const result = pollZipBatch(async () => {
    polls.push(Date.now())
    return Date.now() - started >= 21 * 60_000 ? ready : { status: 'PROCESSING', items: [] }
  }, () => {}, new AbortController().signal, batch => batch.status === 'WAITING_METADATA')
  await setImmediate()
  for (const interval of [2000, 4000, 8000, 15000]) {
    for (let i = 0; i < 5; i++) {
      const before = polls.length
      t.mock.timers.tick(interval - 1)
      await setImmediate()
      assert.equal(polls.length, before)
      t.mock.timers.tick(1)
      await setImmediate()
      assert.equal(polls.length, before + 1)
    }
  }
  t.mock.timers.tick(21 * 60_000)
  assert.deepEqual(await result, ready)
})

test('已提交整理时仍每 2 秒更新，达到上限返回最新进度供页面提示', async t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'] })
  const updates: number[] = []
  const result = pollZipBatch(async () => Date.now(), time => updates.push(time),
    new AbortController().signal, () => false, 14000)
  await setImmediate()
  for (let i = 0; i < 7; i++) {
    t.mock.timers.tick(2000)
    await setImmediate()
  }
  assert.equal(await result, 14000)
  assert.deepEqual(updates, [0, 2000, 4000, 6000, 8000, 10000, 12000, 14000])
})

test('离开上传页时停止定时器，已发出的请求返回也不再更新或整理', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const waiting = new AbortController()
  let calls = 0
  const paused = pollZipBatch(async () => ++calls, () => {}, waiting.signal, () => false)
  await setImmediate()
  waiting.abort()
  await assert.rejects(paused, { name: 'AbortError' })
  t.mock.timers.tick(60_000)
  assert.equal(calls, 1)

  const loading = new AbortController()
  const pending = pollZipBatch(async () => 'WAITING_METADATA', () => assert.fail('不应更新已卸载的页面'),
    loading.signal, () => true)
  loading.abort()
  await assert.rejects(pending, { name: 'AbortError' })
})

test('解包失败或会话失效时立即结束轮询', async () => {
  const signal = new AbortController().signal
  assert.equal(await pollZipBatch(async () => 'FAILED', () => {}, signal, s => s === 'FAILED'), 'FAILED')
  const expired = new Error('会话失效')
  await assert.rejects(pollZipBatch(async () => { throw expired }, () => {}, signal, () => false), expired)
})
