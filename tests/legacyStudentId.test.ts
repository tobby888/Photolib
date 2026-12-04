import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import {
  LEGACY_TAB, chunk, contactByStudentId, contactOptions, isLegacyStudentId, suggestContact, validateName,
  validateStudentId,
} from '../src/legacyStudentId.ts'
import type { DedupedMember } from '../src/types.ts'

const read = (path: string) => readFile(new URL(`../src/${path}`, import.meta.url), 'utf8')

const contacts: DedupedMember[] = [
  { id: '1', studentId: '20260001', name: '张三', campusNames: ['南校区'] },
  { id: '2', studentId: '20260002', name: '李四', campusNames: [] },
  { id: '3', studentId: '20260003', name: '王五', campusNames: ['南校区', '北校区'] },
  { id: '4', studentId: '20260004', name: '王五', campusNames: ['北校区'] },
]

test('迁移学号修正是 OSS 文件核对页里的一个页签，地址栏记得住', async () => {
  const page = await read('pages/admin/OssConsistencyPage.tsx')
  assert.match(page, /<Tabs /)
  assert.match(page, /LegacyStudentIdPanel/)
  assert.match(page, /searchParams\.get\('tab'\) === LEGACY_TAB/)
  assert.equal(LEGACY_TAB, 'legacy-student-ids')
})

test('只有 legacy-photo 开头的学号算占位学号，不分大小写', () => {
  assert.equal(isLegacyStudentId('legacy-photo-123'), true)
  assert.equal(isLegacyStudentId('  Legacy-Photo-9'), true)
  assert.equal(isLegacyStudentId('20260001'), false)
  assert.equal(isLegacyStudentId('my-legacy-photo'), false)
  assert.equal(isLegacyStudentId(null), false)
})

test('手填学号：必填、限长、不能还是占位学号', () => {
  assert.equal(validateStudentId(' 20260001 '), null)
  assert.equal(validateStudentId(''), '请填写学号')
  assert.equal(validateStudentId('   '), '请填写学号')
  assert.match(validateStudentId('9'.repeat(65)) ?? '', /64/)
  assert.equal(validateStudentId('9'.repeat(64)), null)
  assert.match(validateStudentId('legacy-photo-1') ?? '', /legacy-photo/)
  assert.equal(validateName(''), null)
  assert.match(validateName('名'.repeat(101)) ?? '', /100/)
})

test('手填的学号在通讯录里能找到时给出对应的人', () => {
  assert.equal(contactByStudentId(' 20260002 ', contacts)?.name, '李四')
  assert.equal(contactByStudentId('20269999', contacts), undefined)
  assert.equal(contactByStudentId('', contacts), undefined)
})

test('按姓名推荐通讯录成员：姓名唯一才推荐，同名或姓名不一致不猜', () => {
  assert.equal(suggestContact(['张三', ' 张三 '], contacts)?.id, '1')
  assert.equal(suggestContact(['王五'], contacts), undefined, '通讯录里有两个王五')
  assert.equal(suggestContact(['张三', '李四'], contacts), undefined)
  assert.equal(suggestContact(['旧系统用户'], contacts), undefined)
  assert.equal(suggestContact([null], contacts), undefined)
  assert.equal(suggestContact([], contacts), undefined)
})

test('通讯录选项带学号和校区，便于区分同名的人', () => {
  assert.deepEqual(contactOptions(contacts).map(option => option.label), [
    '张三 · 20260001（南校区）',
    '李四 · 20260002',
    '王五 · 20260003（南校区、北校区）',
    '王五 · 20260004（北校区）',
  ])
})

test('超过 200 张时分批提交', () => {
  const ids = Array.from({ length: 450 }, (_, index) => index + 1)
  assert.deepEqual(chunk(ids).map(batch => batch.length), [200, 200, 50])
  assert.deepEqual(chunk([]), [])
})
