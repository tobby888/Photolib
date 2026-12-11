import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import {
  canDeclareOpenWorklog, canDeclareWorklog, effectiveOpenPublicPhoto, identityState, normalizeStudentId,
  studentIdProblem,
} from '../src/openProjectUploadRules.ts'
import { declaredCountOn } from '../src/shareWorklog.ts'

const read = (path: string) => readFile(new URL(`../src/${path}`, import.meta.url), 'utf8')
const readBackend = (path: string) =>
  readFile(new URL(`../backend/src/main/java/cn/photolib/${path}`, import.meta.url), 'utf8')

test('学号按后端和统一认证中心的同一条规则规范化', () => {
  assert.equal(normalizeStudentId(' s2023 001 '), 'S2023001')
  // 全角数字和字母、全角空格、零宽字符和 BOM 都要处理掉。
  assert.equal(normalizeStudentId('ｓ２０２３　００１'), 'S2023001')
  assert.equal(normalizeStudentId('﻿2023​001'), '2023001')
})

test('学号格式提示', () => {
  assert.equal(studentIdProblem(''), '请填写学号')
  assert.equal(studentIdProblem('   '), '请填写学号')
  assert.equal(studentIdProblem(undefined), '请填写学号')
  assert.match(studentIdProblem('1') ?? '', /2 至 64 位/)
  assert.match(studentIdProblem('2023/001') ?? '', /字母、数字/)
  assert.match(studentIdProblem('9'.repeat(65)) ?? '', /2 至 64 位/)
  assert.equal(studentIdProblem('2023-001_a'), null)
  assert.equal(studentIdProblem('９'.repeat(64)), null)
})

test('身份状态决定页面先显示什么', () => {
  assert.equal(identityState(null), 'loading')
  assert.equal(identityState({ studentId: 'S1', needsStudentId: false }), 'ready')
  assert.equal(identityState({ studentId: null, needsStudentId: true }), 'needs-student-id')
  assert.equal(identityState({ studentId: null, needsStudentId: false, studentIdProblem: '连不上' }), 'unavailable')
})

test('申报工时前要先在这个选题交过图', () => {
  assert.equal(canDeclareWorklog(0, 0), false)
  assert.equal(canDeclareWorklog(1, 0), true)
  assert.equal(canDeclareWorklog(0, 3), true)
})

test('开放项目作为公共照片上传与工时申报规则', () => {
  // 仅收公共照片的选题强制公共照片、不允许报工时
  assert.equal(effectiveOpenPublicPhoto(true, false), true)
  assert.equal(effectiveOpenPublicPhoto(false, false), false)
  assert.equal(effectiveOpenPublicPhoto(false, true), true)

  assert.equal(canDeclareOpenWorklog(true, 5, true), false)
  assert.equal(canDeclareOpenWorklog(false, 0, false), false)
  assert.equal(canDeclareOpenWorklog(false, 1, false), true)
  assert.equal(canDeclareOpenWorklog(false, 0, true), true)
})

test('同一天的提醒对开放项目的申报记录同样适用', () => {
  const worklogs = [
    { workDate: '2026-12-01', status: 'SUBMITTED' as const },
    { workDate: '2026-12-01', status: 'REJECTED' as const },
    { workDate: '2026-12-02', status: 'CONFIRMED' as const },
  ]
  assert.equal(declaredCountOn(worklogs, '2026-12-01'), 1)
})

test('前端的权限代码与后端枚举一致', async () => {
  const [types, permission] = await Promise.all([read('types.ts'), readBackend('permission/PermissionCode.java')])
  assert.match(types, /'PROJECT_OPEN_UPLOAD'/)
  assert.match(permission, /PROJECT_OPEN_UPLOAD\(PermissionCategory\.PROJECT, "向开放的项目上传图片和申报工时"\)/)
})

test('页面入口和路由都按 PROJECT_OPEN_UPLOAD 收起', async () => {
  const app = await read('App.tsx')
  assert.match(app, /hasPermission\(user, 'PROJECT_OPEN_UPLOAD'\)\) common\.push\(\s*\{ key: '\/open-project-upload'/)
  assert.match(app, /path="\/open-project-upload" element=\{hasPermission\(user, 'PROJECT_OPEN_UPLOAD'\) \? <OpenProjectUploadPage \/>/)
})

test('只能传自己的：前端接口不带任何拍摄者或申报人字段', async () => {
  const [client, page, controller] = await Promise.all([
    read('openProjectUpload.ts'), read('pages/OpenProjectUploadPage.tsx'),
    readBackend('openupload/OpenProjectUploadController.java'),
  ])
  for (const source of [client, page]) {
    assert.doesNotMatch(source, /photographer(Name|StudentId)|uploaderName|uploaderStudentId|memberName:|memberStudentId:/)
  }
  // 请求体同样没有这些字段：后端按登录账号解析，不收。
  assert.doesNotMatch(controller, /record \w+Request\([^)]*(photographer|uploader|member|userId)/i)
  assert.match(controller, /@PreAuthorize\("hasAuthority\('PROJECT_OPEN_UPLOAD'\)"\)/)
})

test('工时页认得开放项目申报这个来源', async () => {
  const [worklogs, analysis] = await Promise.all([read('pages/WorklogsPage.tsx'), read('worklogAnalysis.ts')])
  assert.match(worklogs, /\{ value: 'OPEN_PROJECT', label: '开放项目' \}/)
  assert.match(worklogs, /!item\.shareLinkId && !item\.openProjectId && item\.userId === user\?\.id/)
  assert.match(analysis, /\{ value: 'OPEN_PROJECT', label: '开放项目申报' \}/)
})

test('开放项目上传页提供作为公共照片上传选项并向后端传递 publicPhoto', async () => {
  const [client, page] = await Promise.all([
    read('openProjectUpload.ts'), read('pages/OpenProjectUploadPage.tsx'),
  ])
  assert.match(page, /作为公共照片上传/)
  assert.match(page, /publicPhoto:\s*targetPublic/)
  assert.match(page, /publicPhoto:\s*archivePublic/)
  assert.match(client, /publicPhoto\?:\s*boolean/)
  assert.match(client, /itemTags:\s*itemTags\s*\?\?\s*null,\s*publicPhoto/)
})
