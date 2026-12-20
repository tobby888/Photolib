import assert from 'node:assert/strict'
import test from 'node:test'
import {
  fileSessionHeaders, filterShareUsers, onShareExpiry, readFileSession, selectedShareUsers, setShareGroups, setShareUsers,
  shareExpiryError, shareExpiryMs, sharePassword, shareSelection, storeFileSession,
} from '../src/docFileShare.ts'

const users = [
  { id: '1', displayName: '张三', username: 'Zhang', permissionGroupId: '10' },
  { id: '2', displayName: '李四', username: 'Li', permissionGroupId: '10' },
  { id: '3', displayName: '张五', username: 'Wu', permissionGroupId: '20' },
  { id: '4', displayName: '张六', username: 'Liu', permissionGroupId: null },
]
const empty = { groupIds: [], userIds: [], excludedUserIds: [] }

test('永久有效和未填写的自定义时间分别处理，北京时间到点即过期', () => {
  const end = '2026-12-21T00:00:01'
  const deadline = Date.UTC(2026, 11, 20, 16, 0, 1)
  assert.equal(shareExpiryError(null, deadline), null)
  assert.ok(shareExpiryError('', deadline))
  assert.equal(shareExpiryMs(end), deadline)
  assert.equal(shareExpiryError(end, deadline - 1), null)
  assert.ok(shareExpiryError(end, deadline))
  assert.ok(shareExpiryError(end, deadline + 1))
})

test('超过单次定时器上限的有效期分段等待，修改后旧定时器取消，挂起后恢复会立即检查', t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: 1_000 })
  const page = new EventTarget()
  Object.assign(globalThis, { window: globalThis, document: page })
  t.after(() => {
    Reflect.deleteProperty(globalThis, 'window')
    Reflect.deleteProperty(globalThis, 'document')
  })
  let expired = 0
  const old = onShareExpiry(Date.now() + 1, () => expired++)
  old()
  const max = 2_147_483_647
  const cancel = onShareExpiry(Date.now() + max + 10, () => expired++)
  t.mock.timers.tick(max)
  t.mock.timers.tick(9)
  assert.equal(expired, 0)
  t.mock.timers.tick(1)
  assert.equal(expired, 1)
  cancel()
  onShareExpiry(Date.now() + 1000, () => expired++)
  t.mock.timers.setTime(Date.now() + 1100)
  page.dispatchEvent(new Event('visibilitychange'))
  t.mock.timers.tick(1000)
  assert.equal(expired, 2)
})

test('编辑时按原链接回填整组、单人和排除名单，筛选后勾选不会丢掉其他账号', () => {
  const link = {
    id: '8', version: 2, token: 'existing', memberVisibility: 'RESTRICTED' as const,
    readerGroupIds: ['10'], readerUserIds: ['4'], excludedUserIds: ['2'],
    hasPassword: true, allowDownload: false, createdAt: '2026-01-01', expiresAt: null, expired: false,
  }
  const selection = shareSelection(link)
  assert.deepEqual([...selectedShareUsers(selection, users)], ['1', '4'])
  const updated = setShareUsers(selection, filterShareUsers(users, 'Li', []), true)
  assert.deepEqual(updated, { groupIds: ['10'], userIds: ['4'], excludedUserIds: [] })
  assert.deepEqual(selection.excludedUserIds, ['2'])
  assert.deepEqual(shareSelection({ ...link, readerGroupIds: [] }), { ...empty, userIds: ['4'] })
})

test('编辑时空输入保留已有密码，取消勾选才移除，新密码仍需通过长度校验', () => {
  assert.deepEqual(sharePassword(true, '', true), { password: null, removePassword: false })
  assert.deepEqual(sharePassword(false, 'ignored', true), { password: null, removePassword: true })
  assert.deepEqual(sharePassword(false, '', false), { password: null, removePassword: false })
  assert.deepEqual(sharePassword(true, ' new-secret ', true), { password: 'new-secret', removePassword: false })
  assert.equal(sharePassword(true, '', false), null)
  for (const input of ['     ', '12345', 'a'.repeat(65), '密'.repeat(25)]) {
    assert.equal(sharePassword(true, input, true), null)
  }
})

test('姓名、账号和多权限组组合筛选，勾选与取消只作用于命中的账号', () => {
  const matches = filterShareUsers(users, ' 张 ', ['10', '20'])
  assert.deepEqual(matches.map(user => user.id), ['1', '3'])
  assert.deepEqual(filterShareUsers(users, 'ZHANG', []), [users[0]])
  assert.deepEqual(filterShareUsers(users, 'Li', ['none']), [users[3]])
  assert.deepEqual(filterShareUsers(users, 'none', []), [])
  const initial = setShareUsers(empty, [users[1]], true)
  const selected = setShareUsers(initial, matches, true)
  assert.deepEqual(selected.userIds, ['2', '1', '3'])
  assert.deepEqual(setShareUsers(selected, matches, true), selected)
  assert.deepEqual(setShareUsers(selected, matches, false), initial)
  assert.deepEqual(setShareUsers(empty, users, true).userIds, ['1', '2', '3', '4'])
})

test('整组授权后仍可逐人排除，再勾选恢复组内权限，清除组时保留单独勾选的账号', () => {
  const group = setShareGroups({ ...empty, userIds: ['2', '3'] }, users, ['10'])
  assert.deepEqual([...selectedShareUsers(group, users)], ['1', '2', '3'])
  const excluded = setShareUsers(group, [users[1]], false)
  assert.deepEqual(excluded, { groupIds: ['10'], userIds: ['3'], excludedUserIds: ['2'] })
  assert.deepEqual([...selectedShareUsers(excluded, users)], ['1', '3'])
  const rechecked = setShareUsers(excluded, [users[1]], true)
  assert.deepEqual(rechecked.excludedUserIds, [])
  assert.deepEqual(rechecked.userIds, ['3'])
  assert.deepEqual(setShareGroups(excluded, users, []), { ...empty, userIds: ['3'] })
  assert.deepEqual(setShareUsers(excluded, users, true), { groupIds: ['10'], userIds: ['3', '4'], excludedUserIds: [] })
})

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
