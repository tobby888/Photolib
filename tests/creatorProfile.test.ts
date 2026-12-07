import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { creatorDetailItems, creatorHeading, formatCreatedAt } from '../src/creatorProfile.ts'
import type { CreatorProfile } from '../src/types.ts'

const read = (path: string) => readFile(new URL(`../src/${path}`, import.meta.url), 'utf8')
const readBackend = (path: string) =>
  readFile(new URL(`../backend/src/main/java/cn/photolib/${path}`, import.meta.url), 'utf8')

const creator: CreatorProfile = {
  id: '9901', displayName: '周创建', username: 'complete-creator', avatarUrl: null,
  permissionGroupName: '摄影部部长', campusNames: ['北校区', '南校区'],
  phone: '13800009901', email: 'creator@example.test', deleted: false,
}

test('创建人卡片展示全部资料，联系方式可以直接点', () => {
  const items = creatorDetailItems(creator, '2026-12-07T09:48:13.766641')
  assert.deepEqual(items.map(item => [item.label, item.value]), [
    ['账号', 'complete-creator'],
    ['权限组', '摄影部部长'],
    ['授权校区', '北校区、南校区'],
    ['手机', '13800009901'],
    ['邮箱', 'creator@example.test'],
    ['创建时间', '2026-12-07 09:48'],
  ])
  assert.equal(items.find(item => item.key === 'phone')?.href, 'tel:13800009901')
  assert.equal(items.find(item => item.key === 'email')?.href, 'mailto:creator@example.test')
})

test('没登记的字段显示「未填写」，不留链接，并标记为空值以便弱化展示', () => {
  const items = creatorDetailItems({ ...creator, phone: '  ', email: null, campusNames: [] })
  assert.equal(items.find(item => item.key === 'phone')?.value, '未填写')
  assert.equal(items.find(item => item.key === 'phone')?.href, undefined)
  assert.equal(items.find(item => item.key === 'phone')?.empty, true)
  assert.equal(items.find(item => item.key === 'email')?.value, '未填写')
  assert.equal(items.find(item => item.key === 'email')?.empty, true)
  assert.equal(items.find(item => item.key === 'username')?.empty, false)
  assert.equal(items.find(item => item.key === 'campuses')?.value, '不限校区')
  assert.equal(items.some(item => item.key === 'createdAt'), false)
})

test('创建人卡片使用自适应网格与自然换行，不退回 Space + Descriptions + break-all 挤压排版', async () => {
  const stripComments = (source: string) => source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*/g, '')
  const card = stripComments(await read('CreatorCard.tsx'))
  const styles = stripComments(await read('styles.css'))
  assert.doesNotMatch(card, /<Descriptions\b/)
  assert.doesNotMatch(card, /<Space\b[^>]*\bwrap\b/)
  assert.match(card, /className=\{`creator-card-grid/)
  assert.doesNotMatch(styles, /\.creator-card\b[^}]*word-break:\s*break-all/)
  assert.match(styles, /\.creator-card-grid\s*\{[^}]*repeat\(3,\s*minmax\(0,\s*1fr\)\)/)
  assert.match(styles, /\.creator-card-value\s*\{[^}]*overflow-wrap:\s*anywhere/)
})

test('标题：姓名优先，没有姓名用账号，账号删了给出 id', () => {
  assert.equal(creatorHeading(creator), '周创建')
  assert.equal(creatorHeading({ ...creator, displayName: ' ' }), 'complete-creator')
  assert.equal(creatorHeading({ id: '7', deleted: true }), '账号已删除（#7）')
  assert.deepEqual(creatorDetailItems({ id: '7', deleted: true }, '2026-01-02T03:04:05').map(item => item.key),
    ['createdAt'])
  assert.equal(formatCreatedAt('not-a-date'), 'not-a-date')
})

test('选题详情和需求详情都挂着创建人卡片', async () => {
  const project = await read('pages/ProjectDetailPage.tsx')
  const request = await read('pages/RequestDeliveryPage.tsx')
  assert.match(project, /<CreatorCard title="选题创建人" creator=\{project\.creator\} createdAt=\{project\.createdAt\} \/>/)
  assert.match(request, /<CreatorCard title="需求创建人" creator=\{request\.creator\} createdAt=\{request\.createdAt\} \/>/)
})

test('结束选题的按钮只看 PROJECT_COMPLETE，与开放项目上传无关', async () => {
  const project = await read('pages/ProjectDetailPage.tsx')
  assert.match(project, /const canComplete = hasPermission\(user, 'PROJECT_COMPLETE'\)\r?\n/)
  assert.doesNotMatch(project, /PROJECT_OPEN_UPLOAD/)
  const service = await readBackend('project/ProjectService.java')
  const changeStatus = service.slice(service.indexOf('public ProjectEntity changeStatus('),
    service.indexOf('private void endOpenRequests('))
  assert.doesNotMatch(changeStatus, /PROJECT_OPEN_UPLOAD/)
})

test('创建人的联系方式不按通讯录权限裁剪', async () => {
  const service = await readBackend('user/CreatorProfileService.java')
  assert.doesNotMatch(service, /DIRECTORY_VIEW|DIRECTORY_MANAGE/)
  assert.match(service, /creator\.getPhone\(\),\s+creator\.getEmail\(\),/)
})
