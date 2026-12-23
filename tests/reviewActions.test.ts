import assert from 'node:assert/strict'
import test from 'node:test'
import { createRowRunner } from '../src/useRowActions.ts'
import { afterWorklogBatch, settleWorklogs } from '../src/worklogBatch.ts'
import type { Worklog } from '../src/types.ts'

const worklog = (id: string): Worklog => ({
  id, version: 1, createdAt: '', updatedAt: '', userId: '1', workDate: '2026-12-01',
  memberName: '李四', memberStudentId: '1234', shootingMinutes: 30, retouchingMinutes: 15,
  status: 'SUBMITTED', remark: '',
})

test('同一记录同步互斥，重叠的整批操作不执行，其他记录独立可用', async () => {
  const snapshots: ReadonlyMap<string, string>[] = []
  const run = createRowRunner(pending => snapshots.push(pending))
  const deferred = Promise.withResolvers<void>()
  const first = run(['1'], 'confirm', () => deferred.promise)
  await run(['1'], 'confirm', async () => assert.fail('不应重复批准'))
  await run(['1'], 'reject', async () => assert.fail('批准时不能退回'))
  await run(['2', '1'], 'delete', async () => assert.fail('重叠的批量删除不能部分执行'))
  await run(['2'], 'submit', async () => {
    assert.deepEqual([...snapshots.at(-1)!], [['1', 'confirm'], ['2', 'submit']])
  })
  assert.deepEqual([...snapshots.at(-1)!], [['1', 'confirm']])
  deferred.resolve()
  await first
  assert.equal(snapshots.at(-1)?.size, 0)
  assert.deepEqual([...snapshots[0]], [['1', 'confirm']])
})

test('失败后释放每一条记录，可重新提交', async () => {
  const run = createRowRunner(() => {})
  await assert.rejects(run(['1', '2'], 'delete', async () => { throw Error('失败') }), /失败/)
  let attempts = 0
  await run(['2', '1'], 'delete', async () => { attempts++ })
  assert.equal(attempts, 1)
})

test('批量审核区分临时错误与已失效记录，只留下可重试项和后来勾选的其他记录', async () => {
  const items = ['1', '2', '3', '4', '5'].map(worklog)
  const results = await settleWorklogs(items, 'confirm', async item => {
    if (item.id === '2') throw Object.assign(Error('版本冲突'), { status: 409 })
    if (item.id === '3') throw Error('网络断开')
    if (item.id === '4') throw Object.assign(Error('服务繁忙'), { status: 503 })
    if (item.id === '5') throw Object.assign(Error('记录已删除'), { status: 404 })
  })
  assert.equal(results.succeeded, 1)
  assert.deepEqual(results.failures.map(failure => failure.retryable), [false, true, true, false])
  const next = afterWorklogBatch([...items, worklog('6')], items.map(item => item.id), results)
  assert.deepEqual(next.map(item => item.id), ['3', '4', '6'])
})

test('批量删除等待慢请求，遇到早期失败仍处理后续记录', async () => {
  const items = Array.from({ length: 20 }, (_, i) => worklog(String(i)))
  const deferred = Promise.withResolvers<void>()
  const seen: string[] = []
  const deleting = settleWorklogs(items, 'delete', async item => {
    seen.push(item.id)
    if (item.id === '0') throw Object.assign(Error('请求过多'), { status: 429 })
    if (item.id === '1') await deferred.promise
  })
  assert.ok(seen.length < items.length)
  deferred.resolve()
  const result = await deleting
  assert.equal(result.succeeded, items.length - 1)
  assert.deepEqual(seen, items.map(item => item.id))
  assert.equal(result.failures[0].retryable, true)
})
