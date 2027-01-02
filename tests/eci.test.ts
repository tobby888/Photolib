import assert from 'node:assert/strict'
import test from 'node:test'
import { adminSectionOf } from '../src/adminNav.ts'
import { eciControls } from '../src/eci.ts'
import { searchCatalog } from '../src/searchCatalog.ts'
import type { User } from '../src/types.ts'

const running = { enabled: true, paused: false, state: 'RUNNING', instanceId: 'eci-a', error: null } as const

test('ECI 调度只出现在系统管理员的安全与运维菜单和搜索中', () => {
  assert.equal(adminSectionOf('/admin/eci')?.group, '安全与运维')
  const user: User = { id: '1', username: 'test', displayName: '测试', role: 'ADMIN' }
  const visible = (account: User) => searchCatalog(account, [], true).pages.some(page => page.key === '/admin/eci')
  assert.equal(visible(user), false)
  assert.equal(visible({ ...user, permissionGroupCode: 'ADMIN' }), true)
})

test('禁用时不可操作，申请结果未知或没有 ID 时不可强制释放', () => {
  assert.deepEqual(eciControls({ ...running, enabled: false }), { toggle: null, release: null })
  assert.equal(eciControls({ ...running, state: 'UNKNOWN' }).release, null)
  assert.equal(eciControls({ ...running, state: 'PREPARING', instanceId: null }).release, null)
})

test('强制释放固定确认时的 ID，暂停等待回传时仍能释放，释放失败后可以重试', () => {
  const view = { ...running, instanceId: 'eci-a' }
  const controls = eciControls(view)
  view.instanceId = 'eci-b'
  assert.deepEqual(controls, { toggle: 'pause', release: { instanceId: 'eci-a' } })
  assert.deepEqual(eciControls({ ...view, paused: true, state: 'DRAINING' }),
    { toggle: 'resume', release: { instanceId: 'eci-b' } })
  const releasing = { ...view, state: 'RELEASING' } as const
  assert.equal(eciControls(releasing).release, null)
  assert.deepEqual(eciControls({ ...releasing, error: '释放失败' }).release, { instanceId: 'eci-b' })
})
