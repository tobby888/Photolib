import assert from 'node:assert/strict'
import test from 'node:test'
import { fileSessionHeaders, readFileSession, storeFileSession } from '../src/docFileShare.ts'

function installStorage() {
  const data = new Map<string, string>()
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => data.set(key, value),
    removeItem: (key: string) => data.delete(key),
  } })
  return data
}

test('分享凭证按链接隔离，访问不会续期，满两小时清除', t => {
  const data = installStorage()
  const start = Date.now()
  const expiresAtMs = start + 2 * 60 * 60 * 1000
  const now = t.mock.method(Date, 'now', () => start)
  storeFileSession('one', { token: 'proof', expiresAtMs })
  assert.equal(readFileSession('two'), null)
  assert.deepEqual(fileSessionHeaders(readFileSession('one')), { 'X-File-Session': 'proof' })
  now.mock.mockImplementation(() => expiresAtMs - 1)
  assert.deepEqual(readFileSession('one'), { token: 'proof', expiresAtMs })
  now.mock.mockImplementation(() => expiresAtMs)
  assert.equal(fileSessionHeaders(readFileSession('one')), undefined)
  assert.equal(data.size, 0)
})

test('缓存损坏、缺少到期时间或禁用存储时要求重新验证', () => {
  const data = installStorage()
  storeFileSession('one', { token: 'proof', expiresAtMs: Date.now() + 60_000 })
  const key = [...data.keys()][0]
  for (const invalid of ['{', '{}', '{"token":"old"}', '{"token":"","expiresAtMs":9999999999999}']) {
    data.set(key, invalid)
    assert.equal(readFileSession('one'), null)
    assert.equal(data.size, 0)
  }
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, get: () => { throw new Error('blocked') } })
  assert.doesNotThrow(() => storeFileSession('one', null))
  assert.equal(readFileSession('one'), null)
})
