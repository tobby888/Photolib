import assert from 'node:assert/strict'
import test from 'node:test'
import { applyShortcuts, defaultColor, isColor, makeShortcut, palette, resolveShortcut, shortcutPage } from '../src/quickAccess.ts'
import { searchCatalog, matchDestinations } from '../src/searchCatalog.ts'
import type { User } from '../src/types.ts'

const user: User = { id: '1', role: 'MINISTER', username: 'test', displayName: '示例', permissions: ['PHOTO_UPLOAD', 'PHOTO_VIEW'] }
const menu = ['/', '/photos', '/favorites', '/projects', '/requests', '/documents', '/surveys'].map(key => ({ key, label: key, group: '工作台' }))
const catalog = searchCatalog(user, menu, false)

test('固定图库查询与详情保留筛选和页面，丢弃临时参数', () => {
  for (const address of ['/projects/42', '/projects/42/select', '/favorites/4', '/documents/doc_A-8', '/requests/342']) {
    assert.equal(shortcutPage(address, catalog, user)?.key, address)
  }
  const path = '/photos/34?keyword=2026&tags=lake&tags=blue&adopted=yes'
  assert.equal(shortcutPage(path + '&token=abc&next=xyz', catalog, user)?.key, path)
  const common = shortcutPage('/photos?keyword=lake&status=ARCHIVED', catalog, user)!
  const pin = makeShortcut('pages', { ...common, label: '归档湖景' })
  const twice = applyShortcuts([pin, pin], catalog, user)
  assert.equal(twice.pages.filter(item => item.key === common.key).length, 1)
  assert.equal(matchDestinations(twice.pages, '湖景')[0].key, common.key)
})

test('不保存站外、授权、注册管理页，授权变化后快捷指令不可用', () => {
  const admin = { ...user, permissionGroupCode: 'ADMIN' }
  const adminCatalog = searchCatalog(admin, menu, true)
  for (const url of ['/share/secret', '/mcp/authorize', '/admin/registration-review', '/admin/registration-codes',
    '/initial-password', '/login', '/surveys/4/fill', '/documents/..', 'https://example.com', '//example.com']) {
    assert.equal(shortcutPage(url, adminCatalog, admin), undefined)
  }
  const command = makeShortcut('commands', adminCatalog.commands.find(item => item.dialog === 'editDashboard')!)
  assert.equal(resolveShortcut(command, catalog, user), undefined)
  assert.equal(resolveShortcut({ ...command, key: '/photos' }, catalog, user), undefined)
  const page = makeShortcut('pages', { key: '/projects/31', label: '摄影课', group: '' })
  const button = { ...page, kind: 'commands' as const, button: '分享链接', openButton: true }
  assert.equal(resolveShortcut(button, catalog, user)?.button, '分享链接')
  assert.equal(resolveShortcut(button, searchCatalog(user, [], false), user), undefined)
  assert.equal(resolveShortcut({ ...page, key: '/photos?token=bad' }, catalog, user), undefined)
  assert.equal(resolveShortcut({ ...page, dialog: 'createGroup' }, catalog, user)?.dialog, undefined)
})

test('主题色仅接受十六进制，浅色主题的主按钮保留白字对比度', () => {
  assert.equal(isColor('red;display:none'), false)
  assert.equal(isColor('#abcdef'), true)
  assert.equal(palette(defaultColor).accent, defaultColor)
  for (const color of ['#ffff00', '#ffffff', '#51eef0', '#000000', defaultColor]) {
    const { accent } = palette(color)
    const channels = [1, 3, 5].map(i => parseInt(accent.slice(i, i + 2), 16) / 255)
      .map(v => v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)
    assert.ok(1.05 / (channels[0] * .2126 + channels[1] * .7152 + channels[2] * .0722 + .05) >= 4.5)
  }
})
