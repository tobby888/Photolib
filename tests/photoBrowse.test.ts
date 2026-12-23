import assert from 'node:assert/strict'
import test from 'node:test'
import {
  collectAlbumPages, finishPhotoReturn, forgetSelectedPhoto, photoScope, rememberPhotoList,
  rememberViewedPhoto, restoreLibrarySelection, returningToList, splitPhotoTitle,
} from '../src/photoBrowse.ts'
import type { Photo, User } from '../src/types.ts'

const chunk = (page: number) => ({ page, items: [page], pageSize: 1, total: 10, totalPages: 10 })

test('项目相册按顺序合并乱序返回的页，同时至多请求三页', async () => {
  let pending = 0
  let max = 0
  const all = await collectAlbumPages(chunk(1), async page => {
    max = Math.max(max, ++pending)
    await new Promise(resolve => setTimeout(resolve, page === 2 ? 10 : 1))
    pending--
    return chunk(page)
  })
  assert.equal(max, 3)
  assert.deepEqual(all, [1, 2, 3, 4, 5, 6, 7, 8, 9, 10])
})

test('相册被切走或中途失败时不再启动余下页，不交付部分筛选结果', async () => {
  const controller = new AbortController()
  const requested: number[] = []
  await assert.rejects(collectAlbumPages(chunk(1), async page => {
    requested.push(page)
    controller.abort()
    return chunk(page)
  }, controller.signal), { name: 'AbortError' })
  assert.deepEqual(requested, [2])
  await assert.rejects(collectAlbumPages(chunk(1), async () => { throw new Error('断网') }), /断网/)
})

test('仅同账号同来处的显式返回和浏览器后退可恢复一次，不缓存签名地址', () => {
  const user = { id: '6', role: 'MINISTER', campusIds: ['1'] } as User
  const scope = photoScope(user, '/photos')
  const selected = [{ id: '1', thumbnailUrl: 'signed' }, { id: '2', animationUrl: 'signed' }]
  rememberPhotoList({ scope, listKey: 'prev', selected, focusId: '3', index: 2 })
  assert.equal(returningToList(scope, 'other', null), undefined)
  for (const other of [photoScope({ ...user, id: '7' }, '/photos'), photoScope(user, '/favorites'),
    photoScope(user, '42'), photoScope({ ...user, campusIds: ['2'] }, '/photos')]) {
    assert.equal(returningToList(other, 'prev', null), undefined)
  }
  rememberViewedPhoto('prev', '4', 3)
  forgetSelectedPhoto('prev', '2')
  const view = returningToList(scope, 'prev', null)
  assert.equal(view, returningToList(scope, 'next', { photoListKey: 'prev' }))
  assert.equal(view?.focusId, '4')
  assert.equal(view?.index, 3)
  assert.deepEqual(view?.selected.map(item => item.id), ['1'])
  assert.ok(!JSON.stringify(view).includes('signed'))
  finishPhotoReturn()
  assert.equal(returningToList(scope, 'prev', null), undefined)
})

test('返回图库按来源页合并复核，移除不可见或状态变化的选择，沿用原先选择顺序', async () => {
  const photo = (id: string, status = 'AVAILABLE') => ({ id, status }) as Photo
  const selected = [
    { id: '1', query: 'page=2' }, { id: '2', query: 'page=1' }, { id: '3', query: 'page=2' },
    { id: '4', query: 'page=1' }, { id: '5', query: 'page=2' },
  ]
  const calls: string[] = []
  const result = await restoreLibrarySelection(selected, 'page=1', [photo('2')], async query => {
    calls.push(query)
    return [photo('1'), photo('3', 'PROCESSING'), photo('5', 'ARCHIVED')]
  })
  assert.deepEqual(calls, ['page=2'])
  assert.deepEqual(result.map(item => item.id), ['1', '2', '5'])
})

test('保留重复前缀之后的序号和扩展名，普通标题沿用末尾省略', () => {
  assert.deepEqual(splitPhotoTitle('2026_摄影部_DSC_5000.JPG'), ['2026_摄影部_', 'DSC_5000.JPG'])
  assert.deepEqual(splitPhotoTitle('校园纪实_1234'), ['校园纪实', '_1234'])
  assert.deepEqual(splitPhotoTitle('海报.webp'), ['海报', '.webp'])
  assert.deepEqual(splitPhotoTitle('湖畔晨雾'), ['湖畔晨雾', ''])
})
