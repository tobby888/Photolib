import assert from 'node:assert/strict'
import test from 'node:test'
import { matchDestinations, parseSearch, searchCatalog } from '../src/searchCatalog.ts'
import { createWidget, defaultLayout, metricOf } from '../src/adminDashboard.ts'
import type { User } from '../src/types.ts'

const member: User = {
  id: '1', role: 'MINISTER', username: 'demo', displayName: '示例',
  permissions: ['PHOTO_VIEW', 'PHOTO_UPLOAD', 'PROJECT_CREATE', 'REQUEST_CREATE', 'WORKLOG_SUBMIT'],
}
const menu = [
  { key: '/photos', label: '图片库', group: '影像' },
  { key: '/projects', label: '选题项目', group: '工作空间' },
]
test('命令和页面前缀接受全角输入，普通搜索保留原文', () => {
  assert.deepEqual(parseSearch('  ＠  成员'), { mode: 'pages', term: '成员' })
  assert.deepEqual(parseSearch('> '), { mode: 'commands', term: '' })
  assert.deepEqual(parseSearch('＞ 上传'), { mode: 'commands', term: '上传' })
  assert.deepEqual(parseSearch(' A@B '), { mode: 'all', term: 'A@B' })
})

test('命令需要页面访问和相应操作权限，管理员入口按权限组区分', () => {
  const catalog = searchCatalog(member, menu, false)
  assert.deepEqual(catalog.commands.slice(0, 4).map(item => item.label), ['上传图片', '批量上传', '新建项目', '更多筛选'])
  assert.ok(!catalog.commands.some(item => item.dialog === 'createRequest' || item.dialog === 'submitWorklog'))
  assert.deepEqual(catalog.pages.slice(0, 2), menu)
  assert.ok(catalog.pages.some(item => item.key === '/photos?status=ARCHIVED'))
  const limited = searchCatalog({ ...member, permissions: [] }, menu, false)
  assert.deepEqual(limited.commands.map(item => item.dialog), ['theme', 'quickAccess', 'avatarSettings', 'photoKeys'])
  assert.ok(!searchCatalog({ ...member, role: 'ADMIN' }, menu, true).pages.some(page => page.key.startsWith('/admin')))
  assert.equal(matchDestinations(catalog.commands, '选题')[0].dialog, 'createProject')
  assert.equal(matchDestinations(catalog.pages, '相册')[0].key, '/photos')
  assert.equal(matchDestinations(catalog.pages, 'Gallery')[0].key, '/photos')
})

test('页签、条件视图和指令遵守对应的业务权限', () => {
  const routes = ['/surveys', '/notifications', '/statistics', '/documents', '/teaching', '/worklogs']
    .map(key => ({ key, label: key, group: '' }))
  const { commands, pages } = searchCatalog({ ...member, permissions: ['SURVEY_ACCESS', 'WORKLOG_SUBMIT'] }, routes, false)
  assert.ok(pages.some(page => page.key === '/surveys?tab=mine'))
  assert.ok(!pages.some(page => page.key.endsWith('tab=salary') || page.key.endsWith('tab=manage')))
  assert.ok(!commands.some(item => ['createSurvey', 'exportWorklog', 'sendMessage', 'editDocs', 'uploadTeaching', 'settlementMail'].includes(item.dialog ?? '')))
  assert.equal(matchDestinations(commands, '工单')[0].key, '/notifications?tab=feedback')
  const admin = searchCatalog({ ...member, permissionGroupCode: 'ADMIN' }, routes, true)
  assert.equal(matchDestinations(admin.pages, 'SMTP')[0].key, '/admin/mail-template?tab=smtp')
  assert.equal(matchDestinations(admin.commands, '编辑面板')[0].dialog, 'editDashboard')
})

test('管理搜索提供业务授权和校区，认证中心的操作不出现在提示与面板快捷入口', () => {
  const { pages, commands } = searchCatalog({ ...member, permissionGroupCode: 'ADMIN' }, menu, true)
  assert.equal(commands[0].dialog, 'createCampus')
  assert.equal(matchDestinations(pages, '账号')[0].label, '成员列表')
  assert.equal(matchDestinations(pages, '权限组')[0].key, '/admin/permissions')
  for (const word of ['注册审核', '注册码', '创建账号', '新建账号', '修改密码', '重置密码', '删除账号']) {
    assert.deepEqual(matchDestinations([...commands, ...pages], word), [])
  }
  for (const widget of [createWidget('shortcuts'), ...defaultLayout().widgets]) {
    assert.ok(!widget.links?.some(key => key.startsWith('registration-')))
  }
  assert.equal(metricOf('users.pendingRegistrations'), undefined)
})
