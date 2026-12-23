import assert from 'node:assert/strict'
import test from 'node:test'
import { createLoadRunner } from '../src/loadRunner.ts'

function setup() {
  const requests: { resolve: (value: number) => void; reject: (error: Error) => void }[] = []
  const state = { data: 0, error: '', loading: false }
  const runner = createLoadRunner(() => new Promise<number>((resolve, reject) => {
    requests.push({ resolve, reject })
  }), {
    data: value => { state.data = value },
    loading: value => { state.loading = value },
    error: value => { state.error = value },
  })
  return { runner, requests, state }
}

test('前台刷新遇上定时轮询只发一次请求，骨架会正常退出', async () => {
  const { runner, requests, state } = setup()
  const first = runner.reload()
  assert.equal(runner.refresh(), first)
  assert.equal(requests.length, 1)
  assert.equal(state.loading, true)
  requests[0].resolve(7)
  await first
  assert.deepEqual(state, { data: 7, loading: false, error: '' })
})

test('静默请求不抢走后发前台请求的结果或完成状态，两种返回顺序均成立', async () => {
  for (const quietFinishesFirst of [false, true]) {
    const { runner, requests, state } = setup()
    const quiet = runner.refresh()
    const current = runner.reload()
    if (quietFinishesFirst) {
      requests[0].resolve(1)
      await quiet
      assert.deepEqual(state, { data: 0, loading: true, error: '' })
    }
    requests[1].resolve(2)
    await current
    if (!quietFinishesFirst) {
      requests[0].resolve(1)
      await quiet
    }
    assert.deepEqual(state, { data: 2, loading: false, error: '' })
  }
})

test('连续切换查询，过时的结果和错误不会覆盖当前视图，静默失败保留内容', async () => {
  const { runner, requests, state } = setup()
  const a = runner.reload()
  runner.invalidate()
  const b = runner.reload()
  const c = runner.reload()
  requests[2].resolve(3)
  requests[0].resolve(1)
  requests[1].reject(new Error('查询失败'))
  await Promise.all([a, b, c])
  const background = runner.refresh()
  requests[3].reject(new Error('离线'))
  await background
  assert.deepEqual(state, { data: 3, loading: false, error: '' })
  const failed = runner.reload()
  requests[4].reject(new Error('连接失败'))
  await failed
  assert.deepEqual(state, { data: 3, loading: false, error: '连接失败' })
  const retry = runner.refresh()
  requests[5].resolve(4)
  await retry
  assert.deepEqual(state, { data: 4, loading: false, error: '' })
})
