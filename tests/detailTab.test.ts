import assert from 'node:assert/strict'
import test from 'node:test'
import { detailLinkProps, isDetailPath, openDetailTab } from '../src/detailTab.ts'
import {
  finishPhotoReturn, openPhotoTab, photoScope, readPhotoTab, rememberPhotoList, returningToList,
} from '../src/photoBrowse.ts'
import type { User } from '../src/types.ts'

const base = 'https://example.test/desk/?role=admin'

function createTab() {
  const store = new Map<string, string>()
  return {
    store,
    sessionStorage: {
      setItem: (key: string, value: string) => store.set(key, value),
      getItem: (key: string) => store.get(key) ?? null,
      removeItem: (key: string) => store.delete(key),
    },
    opener: {} as object | null,
    location: { href: base + '#/projects/4', replace(url: string) { this.href = url } },
  }
}

test('快捷入口和通知只对项目、图片和收藏详情开新页', () => {
  assert.equal(detailLinkProps.target, '_blank')
  assert.match(detailLinkProps.rel, /noopener/)
  for (const path of ['/photos/33?project=44', '/projects/42', '/favorites/3?tags=a&tags=b']) {
    assert.equal(isDetailPath(path), true, path)
  }
  for (const path of ['/photos', '/projects?status=ACTIVE', '/photos/batch-upload', '/projects/42/select',
    '/requests/42', '/photos/3/edit', '//other.test/photos/1']) {
    assert.equal(isDetailPath(path), false, path)
  }
})

test('相册和勾选只交给新标签页，同账号、同来源、同图片才能读取，提交后移除', () => {
  const source = createTab()
  const child = createTab()
  const user = { id: '9', role: 'MINISTER' } as User
  const scope = photoScope(user, '4')
  const selected = [{ id: '312', thumbnailUrl: 'signed-url', animationUrl: 'signed-animation' }]
  const view = { scope, listKey: 'list', selected, focusId: '306', index: 0, projectPhotoIds: ['306', '312', '318'] }
  Object.assign(globalThis, { window: { ...source, open: () => child } })
  assert.equal(openPhotoTab('/photos/306?project=4', view), true)
  assert.equal(source.location.href, base + '#/projects/4')
  assert.equal(source.store.size, 0)
  assert.equal(returningToList(scope, 'list', null), undefined)
  assert.equal(child.opener, null)
  assert.equal(child.location.href, base + '#/photos/306?project=4')
  assert.doesNotMatch([...child.store.values()].join(''), /signed-/)

  Object.assign(globalThis, { window: child })
  assert.equal(readPhotoTab(photoScope({ ...user, id: '8' }, '4'), '306'), undefined)
  assert.equal(readPhotoTab(photoScope(user, '/photos'), '306'), undefined)
  assert.equal(readPhotoTab(scope, '312'), undefined)
  const received = readPhotoTab(scope, '306')
  assert.ok(received)
  assert.deepEqual(received, { ...view, selected: [{ id: '312' }] })
  assert.deepEqual(readPhotoTab(scope, '306'), received)
  rememberPhotoList(received)
  assert.equal(child.store.size, 0)
  assert.equal(returningToList(scope, 'new', { photoListKey: 'list' })?.selected[0].id, '312')
  finishPhotoReturn()
})

test('损坏的交接数据或错位的图片顺序按直链处理', () => {
  const child = createTab()
  Object.assign(globalThis, { window: child })
  const view = { scope: 'album', listKey: 'list', selected: [], focusId: '306', index: 0 }
  for (const bad of ['{', JSON.stringify({ ...view, selected: [null] }),
    JSON.stringify({ ...view, projectPhotoIds: ['318', '306'] })]) {
    child.store.set('photolib_photo_detail', bad)
    assert.equal(readPhotoTab('album', '306'), undefined)
  }
})

test('弹窗被拦截时保留原页，存储不可用时仍按完整的收藏筛选地址打开', () => {
  const source = createTab()
  const child = createTab()
  const path = '/favorites/123?tags=a&tags=b&page=2'
  Object.assign(globalThis, { window: { ...source, open: () => null } })
  assert.equal(openDetailTab(path), false)
  assert.equal(source.location.href, base + '#/projects/4')
  Object.assign(globalThis, { window: { ...source, open: () => child } })
  child.sessionStorage.setItem = () => { throw new Error('quota') }
  assert.equal(openPhotoTab(path, {
    scope: 'favorites', listKey: 'a', selected: [], index: 1, focusId: '123',
  }), true)
  assert.equal(child.location.href, base + '#' + path)
  assert.equal(child.opener, null)
})
