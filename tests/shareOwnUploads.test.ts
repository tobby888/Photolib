import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import {
  MAX_OWN_DELETE, OWN_UPLOAD_REFRESH_MS, PREVIEW_WAIT_MS, createOwnPreviewWait, createOwnUploadRefresh,
  describeOwnDeleteOutcome, emptyOwnUploadFilters, hasOwnUploadFilters, pageAfterDelete, pageFullySelected,
  createOwnUploadPage, sharePageRequest, toggleOwnSelection, togglePageSelection,
} from '../src/shareOwnUploads.ts'
import type { ShareOwnUpload } from '../src/types.ts'

const read = (path: string) => readFile(new URL(`../src/${path}`, import.meta.url), 'utf8')
const readBackend = (path: string) =>
  readFile(new URL(`../backend/src/main/java/cn/photolib/${path}`, import.meta.url), 'utf8')

const photo = (id: number, deletable = true): ShareOwnUpload =>
  ({ id, tags: [], deletable, lockedReason: deletable ? null : '已被采用，不能删除' })

test('连续上传同时满足定期刷新和队尾补刷，过期会话会取消尚未发出的刷新', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let calls = 0
  const refresh = createOwnUploadRefresh(() => { calls++ })
  refresh.schedule()
  t.mock.timers.tick(OWN_UPLOAD_REFRESH_MS - 1)
  for (let i = 0; i < 20; i++) refresh.schedule()
  assert.equal(calls, 0)
  t.mock.timers.tick(1)
  assert.equal(calls, 1, '上传一直有进度也不会一直推迟刷新')
  refresh.flush()
  assert.equal(calls, 1, '没有新增进度就不补刷')
  refresh.schedule()
  refresh.flush()
  assert.equal(calls, 2)
  refresh.schedule()
  refresh.now()
  assert.equal(calls, 3, '改标签或 ZIP 完成时立即刷新')
  refresh.schedule()
  refresh.cancel()
  t.mock.timers.tick(2 * OWN_UPLOAD_REFRESH_MS)
  assert.equal(calls, 3, '手动刷新、队尾和取消都要清掉计时器')
})

test('多个缩略图失效时合并整页请求，换页不共用，请求失败后仍可重试', async () => {
  let calls = 0
  const fetch = sharePageRequest(async () => {
    if (++calls === 1) throw new Error('断网')
    return [photo(1)]
  })
  const pending = fetch()
  assert.equal(fetch(), pending)
  assert.equal(calls, 1)
  const nextPage = sharePageRequest(async () => [photo(2)])
  assert.deepEqual(await nextPage(), [photo(2)])
  await assert.rejects(pending, /断网/)
  await Promise.all(Array.from({ length: 24 }, fetch))
  assert.equal(calls, 2)
  await fetch()
  assert.equal(calls, 3, '完成后不缓存整页')
})

test('单张重签即使每次都拿到新地址，也不改写整页和重置图片的重试次数', async () => {
  let queries = 0
  const displayed: string[] = []
  const page = createOwnUploadPage(async () => ({
    items: [{ ...photo(1), thumbnailUrl: 'signed-' + ++queries },
      { ...photo(2), thumbnailUrl: 'full', previewPending: true }],
    total: 2,
  }), result => displayed.push(result?.items[0].thumbnailUrl ?? ''))
  await page.reload()
  assert.deepEqual(await Promise.all([page.thumbnail(1), page.thumbnail(2)]), ['signed-2', null])
  assert.deepEqual(displayed, ['signed-1'])
  assert.equal(queries, 2)
  await page.reload()
  assert.deepEqual(displayed, ['signed-1', 'signed-3'])
})

test('等待新图预览时不立刻取成品，挂好就使用缩略图，长期缺失只补查一次', () => {
  const wait = createOwnPreviewWait()
  const first = { ...photo(1), thumbnailUrl: 'full', previewPending: true }
  const second = { ...photo(2), thumbnailUrl: 'full2', previewPending: true }
  const ready = { ...photo(1), thumbnailUrl: 'preview', previewPending: false }
  assert.deepEqual(wait([first, second, photo(3)], 0), [first, second, photo(3)])
  assert.deepEqual(wait([ready, second], PREVIEW_WAIT_MS - 1), [ready, second])
  const fallback = { ...second, previewPending: false }
  assert.deepEqual(wait([ready, second], PREVIEW_WAIT_MS), [ready, fallback])
  assert.deepEqual(wait([second], 10 * PREVIEW_WAIT_MS), [fallback])
  assert.deepEqual(createOwnPreviewWait()([second], 10 * PREVIEW_WAIT_MS), [second], '切换拍摄者后重新判断')
})

test('列表按拍摄者隔离，标签候选仅展开时请求，待就绪的成品地址不会交给图片组件', async () => {
  const [page, list] = await Promise.all([read('pages/SharedUploadPage.tsx'), read('SharedOwnUploads.tsx')])
  assert.match(page, /<SharedOwnUploads key=\{[^\n]+currentStudentId/)
  assert.match(list, /!tagsOpen \|\| tagOptions\?\.version === tagVersion\) return/)
  assert.match(list, /onOpenChange=\{setTagsOpen\}/)
  assert.match(list, /photo\.thumbnailUrl && !photo\.previewPending\s*\? <PreviewPhoto[^>]*loading="lazy"/)
  assert.match(list, /setTagsFailed\(true\)/)
  assert.doesNotMatch(list, /setTagOptions\(\{ version: tagVersion, tags: \[\] \}\)/)
})

test('上传页恢复时先核对共享会话再刷新，更新拍摄者时清理旧工时，轮询超时仍补刷', async () => {
  const page = await read('pages/SharedUploadPage.tsx')
  const check = page.slice(page.indexOf('const recheckAccess'), page.indexOf('const currentStudentId'))
  assert.match(check, /useRefreshOnResume\(recheckAccess, 0\)/)
  assert.match(check, /await shareApi\.access\(token, session\)\s+if \(check !== accessCheck\.current\) return\s+updateUploader\(current\)\s+ownRefresh\.now\(\)/)
  assert.match(page, /uploaderKey\(previous\) !== uploaderKey\(next\)\) \{\s+setWorklogs\(\[\]\)/)
  assert.match(page, /patch\(item\.key, \{ stage: 'done', percent: 100, error: undefined \}\)\s+ownRefresh\.schedule\(\)/)
})

test('不能删的图片勾不上，取消勾选照常', () => {
  assert.deepEqual(toggleOwnSelection([], photo(1), true), [1])
  assert.deepEqual(toggleOwnSelection([], photo(2, false), true), [])
  assert.deepEqual(toggleOwnSelection([1, 2], photo(1), false), [2])
  const same = [1]
  assert.equal(toggleOwnSelection(same, photo(1), true), same)
})

test('选满上限后勾不上新的', () => {
  const full = Array.from({ length: MAX_OWN_DELETE }, (_, index) => index + 1)
  assert.equal(toggleOwnSelection(full, photo(9_999), true).length, MAX_OWN_DELETE)
})

test('全选本页只勾能删的，跨页勾选保留，再点一次只取消本页', () => {
  const page = [photo(1), photo(2, false), photo(3)]
  const selected = togglePageSelection([99], page)
  assert.deepEqual(selected, [99, 1, 3])
  assert.equal(pageFullySelected(selected, page), true)
  assert.deepEqual(togglePageSelection(selected, page), [99])
  // 本页一张能删的都没有时不算「已全选」。
  assert.equal(pageFullySelected([], [photo(5, false)]), false)
})

test('全选本页按上限截断', () => {
  const nearlyFull = Array.from({ length: MAX_OWN_DELETE - 1 }, (_, index) => index + 1_000)
  const next = togglePageSelection(nearlyFull, [photo(1), photo(2)])
  assert.equal(next.length, MAX_OWN_DELETE)
  assert.ok(next.includes(1))
  assert.ok(!next.includes(2))
})

test('删除结果的文案说清跳过的原因', () => {
  assert.deepEqual(describeOwnDeleteOutcome({ deleted: 3, skipped: 0, alreadyDeleted: 0 }),
    { tone: 'success', message: '已删除 3 张' })
  const partial = describeOwnDeleteOutcome({ deleted: 1, skipped: 2, alreadyDeleted: 1 })
  assert.equal(partial.tone, 'warning')
  assert.match(partial.message, /已删除 1 张/)
  assert.match(partial.message, /1 张之前已经删掉了/)
  assert.match(partial.message, /2 张没有删：已被采用/)
  assert.equal(describeOwnDeleteOutcome({ deleted: 0, skipped: 0, alreadyDeleted: 0 }).tone, 'warning')
})

test('最后一页删空时退回上一页', () => {
  assert.equal(pageAfterDelete(2, 25, 1, 24), 1)
  assert.equal(pageAfterDelete(2, 30, 1, 24), 2)
  assert.equal(pageAfterDelete(1, 3, 3, 24), 1)
})

test('有筛选条件才算在筛选', () => {
  assert.equal(hasOwnUploadFilters(emptyOwnUploadFilters), false)
  assert.equal(hasOwnUploadFilters({ ...emptyOwnUploadFilters, keyword: '  ' }), false)
  assert.equal(hasOwnUploadFilters({ ...emptyOwnUploadFilters, tags: ['舞台'] }), true)
  assert.equal(hasOwnUploadFilters({ ...emptyOwnUploadFilters, takenTo: '2026-10-01' }), true)
})

test('前后端的删除上限一致', async () => {
  const service = await readBackend('share/ProjectShareUploadService.java')
  assert.match(service, new RegExp(`MAX_DELETE_PER_REQUEST = ${MAX_OWN_DELETE};`))
})

test('「我传的图片」要等确认是上传链接才挂上：浏览链接调它会 403，而上传页对 403 的处理是清会话', async () => {
  const page = await read('pages/SharedUploadPage.tsx')
  assert.match(page, /access\?\.purpose === 'UPLOAD' && session &&\s*<SharedOwnUploads/)
})

test('多选标签按 tags=a&tags=b 发，Spring 的 List 参数才绑得上', async () => {
  const api = await read('projectShare.ts')
  const block = api.slice(api.indexOf('ownUploads:'), api.indexOf('ownUploadFilterOptions:'))
  assert.match(block, /paramsSerializer: \{ indexes: null \}/)
})
