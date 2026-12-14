import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { EMPTY_IDP_SYNC, idpSyncSummary, studentIdOf, type IdpSyncStatus } from '../src/idpAccountSync.ts'

const read = (path: string) => readFile(new URL(`../src/${path}`, import.meta.url), 'utf8')
const readBackend = (path: string) =>
  readFile(new URL(`../backend/src/main/java/cn/photolib/${path}`, import.meta.url), 'utf8')

const synced = (patch: Partial<IdpSyncStatus> = {}): IdpSyncStatus => ({
  ...EMPTY_IDP_SYNC,
  enabled: true,
  lastAttemptAt: '2026-12-06T09:05:00Z',
  lastSyncedAt: '2026-12-06T09:05:00Z',
  synced: 12,
  ...patch,
})

test('没接入统一认证中心时不显示同步状态和学号列', () => {
  assert.equal(idpSyncSummary(EMPTY_IDP_SYNC), null)
  assert.equal(studentIdOf(EMPTY_IDP_SYNC, '1'), null)
})

test('同步状态一句话说清：成功、部分跳过、失败时列表停在哪次', () => {
  assert.deepEqual(idpSyncSummary({ ...EMPTY_IDP_SYNC, enabled: true }),
    { tone: 'secondary', text: '正在等待第一次自动同步' })

  const ok = idpSyncSummary(synced())
  assert.equal(ok?.tone, 'secondary')
  assert.match(ok!.text, /已从统一认证中心同步 12 个账号$/)

  const partial = idpSyncSummary(synced({ skipped: 1, problems: ['zhang：企业微信 UserID 重复'] }))
  assert.equal(partial?.tone, 'warning')
  assert.match(partial!.text, /1 个未能同步：zhang：企业微信 UserID 重复$/)

  const failed = idpSyncSummary(synced({ lastError: '无法连接统一认证中心同步账号' }))
  assert.equal(failed?.tone, 'danger')
  assert.match(failed!.text, /^最近一次同步失败：无法连接统一认证中心同步账号，列表停留在 .+ 同步的结果$/)

  const neverOk = idpSyncSummary(synced({ lastSyncedAt: null, lastError: '无法连接统一认证中心同步账号' }))
  assert.match(neverOk!.text, /还没有成功同步过$/)
})

test('学号列：认证中心没开放学号时不显示，开放了按账号 id 取，没登记给空串', () => {
  assert.equal(studentIdOf(synced({ studentIdReleased: false }), '1'), null)
  const released = synced({ studentIdReleased: true, studentIds: { '1': 'S2023001' } })
  assert.equal(studentIdOf(released, '1'), 'S2023001')
  assert.equal(studentIdOf(released, 1), 'S2023001')
  assert.equal(studentIdOf(released, '2'), '')
})

test('账号管理页自动拉取认证中心资料，认证中心管的字段在这里只读', async () => {
  const page = await read('pages/admin/UsersPage.tsx')
  assert.match(page, /url: '\/auth\/idp\/sync\/refresh'/)
  assert.match(page, /window\.setInterval\(/)
  assert.doesNotMatch(page, /<Modal|<Switch|<Form|initialPassword|createUser|toggleUser|deleteUser|updateUserAccount/)
  assert.doesNotMatch(page, /method: '(POST|PUT|DELETE)', url: ['`]\/users/)
  assert.match(page, /href=\{idpConfig.usersUrl\}/)

  const controller = await readBackend('auth/IdpAuthController.java')
  assert.match(controller, /@PostMapping\("\/sync\/refresh"\)/)
  const sync = await readBackend('auth/IdpUserSync.java')
  assert.match(sync, /@Scheduled\(fixedDelayString = "\$\{photolib\.idp\.user-sync-delay-ms:300000\}"/)
  // 前后端字段名一致：前端读的每个字段都在后端的 Status 里。
  for (const field of ['lastAttemptAt', 'lastSyncedAt', 'lastError', 'synced', 'skipped', 'problems',
    'studentIdReleased', 'studentIds']) {
    assert.match(sync, new RegExp(`record Status\\([^)]*\\b${field}\\b`), field)
  }
})
