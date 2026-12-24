import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { findPhotoNeighbors, pickEdgePhotoId } from '../src/photoNeighbors.ts'
import type { PageData } from '../src/types.ts'

const page = (ids: string[], current: number, totalPages: number, pageSize = 3): PageData<{ id: string }> => ({
  items: ids.map(id => ({ id })),
  page: current,
  pageSize,
  total: (totalPages - 1) * pageSize + ids.length,
  totalPages,
})

test('neighbours inside one page follow the gallery order', () => {
  assert.deepEqual(findPhotoNeighbors(page(['a', 'b', 'c'], 1, 1), 'b'), {
    positioned: true,
    previous: { page: 1, id: 'a' },
    next: { page: 1, id: 'c' },
  })
})

test('the first and last photo of the whole library have no neighbour on that side', () => {
  const only = page(['a', 'b', 'c'], 1, 1)

  assert.deepEqual(findPhotoNeighbors(only, 'a').previous, null)
  assert.deepEqual(findPhotoNeighbors(only, 'a').next, { page: 1, id: 'b' })
  assert.deepEqual(findPhotoNeighbors(only, 'c').next, null)
  assert.deepEqual(findPhotoNeighbors(only, 'c').previous, { page: 1, id: 'b' })

  const single = page(['solo'], 1, 1)
  assert.deepEqual(findPhotoNeighbors(single, 'solo'), { positioned: true, previous: null, next: null })
})

test('page edges point at the adjacent page and leave the photo ID to be fetched', () => {
  const middlePage = page(['d', 'e', 'f'], 2, 3)

  assert.deepEqual(findPhotoNeighbors(middlePage, 'd').previous, { page: 1, id: null })
  assert.deepEqual(findPhotoNeighbors(middlePage, 'd').next, { page: 2, id: 'e' })
  assert.deepEqual(findPhotoNeighbors(middlePage, 'f').next, { page: 3, id: null })
  assert.deepEqual(findPhotoNeighbors(middlePage, 'f').previous, { page: 2, id: 'e' })

  // 最后一页的最后一张仍然是整个图库的最后一张。
  assert.deepEqual(findPhotoNeighbors(page(['g'], 3, 3), 'g'), {
    positioned: true,
    previous: { page: 2, id: null },
    next: null,
  })
})

test('only the whole library has a first and a last photo — pages in between never dead-end', () => {
  // 每页 2 张、共 3 页。p2 和 p4 各自是所在页的最后一张，但整个图库里它们后面还有图片：
  // 这条走查就是用来盯住「最后一张」指的是图库的最后一张，而不是当前这一页的最后一张。
  const library = ['p1', 'p2', 'p3', 'p4', 'p5']
  const pageSize = 2
  const pageOf = (photoId: string) => {
    const index = library.indexOf(photoId)
    const current = Math.floor(index / pageSize) + 1
    return page(
      library.slice((current - 1) * pageSize, current * pageSize),
      current,
      Math.ceil(library.length / pageSize),
      pageSize,
    )
  }
  // 翻页时相邻图片的 ID 要等取到隔壁页才知道，这里按同一份数据把它补出来。
  const step = (photoId: string, direction: 'previous' | 'next') => {
    const neighbor = findPhotoNeighbors(pageOf(photoId), photoId)[direction]
    if (!neighbor) return null
    if (neighbor.id !== null) return neighbor.id
    const adjacent = page(
      library.slice((neighbor.page - 1) * pageSize, neighbor.page * pageSize),
      neighbor.page,
      Math.ceil(library.length / pageSize),
      pageSize,
    )
    return pickEdgePhotoId(adjacent, direction === 'previous' ? 'last' : 'first')
  }

  const forward = ['p1']
  while (step(forward[forward.length - 1], 'next')) forward.push(step(forward[forward.length - 1], 'next')!)
  assert.deepEqual(forward, library, '一路点「下一张」必须走遍整个图库，不能停在某一页的末尾')

  const backward = ['p5']
  while (step(backward[backward.length - 1], 'previous')) {
    backward.push(step(backward[backward.length - 1], 'previous')!)
  }
  assert.deepEqual(backward, [...library].reverse(), '一路点「上一张」必须走回图库开头')

  // 整个图库只有两个尽头，页边界（p2 / p3 / p4）一个都不算。
  const deadEnds = library.filter(id => !step(id, 'next') || !step(id, 'previous'))
  assert.deepEqual(deadEnds, ['p1', 'p5'])
})

test('a photo missing from the page disables both directions instead of guessing', () => {
  // 直链进来、图片刚被删掉、或筛选条件已经变了都会走到这里。
  assert.deepEqual(findPhotoNeighbors(page(['a', 'b', 'c'], 2, 3), 'zzz'), {
    positioned: false,
    previous: null,
    next: null,
  })
  assert.deepEqual(findPhotoNeighbors(page([], 1, 0), 'a'), { positioned: false, previous: null, next: null })
  assert.deepEqual(findPhotoNeighbors(page(['a'], 1, 1), undefined), {
    positioned: false,
    previous: null,
    next: null,
  })
})

test('page count falls back to total/pageSize when the response omits totalPages', () => {
  const withoutTotalPages: PageData<{ id: string }> = {
    items: [{ id: 'a' }, { id: 'b' }],
    page: 1,
    pageSize: 2,
    total: 5,
    totalPages: 0,
  }

  assert.deepEqual(findPhotoNeighbors(withoutTotalPages, 'b').next, { page: 2, id: null })
  assert.deepEqual(findPhotoNeighbors({ ...withoutTotalPages, total: 2 }, 'b').next, null)
})

test('the edge photo of a fetched page is picked from the right end', () => {
  const fetched = page(['a', 'b', 'c'], 1, 2)

  assert.equal(pickEdgePhotoId(fetched, 'first'), 'a')
  assert.equal(pickEdgePhotoId(fetched, 'last'), 'c')
  // 隔壁页在这次请求之间被删空了，就不要跳过去。
  assert.equal(pickEdgePhotoId(page([], 2, 2), 'first'), null)
  assert.equal(pickEdgePhotoId(page([], 2, 2), 'last'), null)
})

test('the photo detail page wires the previous/next buttons to the resolved neighbours', async () => {
  const [detailSource, librarySource, searchSource] = await Promise.all([
    readFile(new URL('../src/pages/PhotoDetailPage.tsx', import.meta.url), 'utf8'),
    readFile(new URL('../src/pages/PhotosPage.tsx', import.meta.url), 'utf8'),
    readFile(new URL('../src/photoLibrarySearch.ts', import.meta.url), 'utf8'),
  ])

  // 从选题点进来时改按选题相册翻（src/projectPhotoContext.ts），图库这一路仍按同一套筛选定位。
  assert.match(detailSource, /const libraryNeighbors = findPhotoNeighbors\(libraryPage, photoId\)/)
  // 跨页定位等待期间双向互斥，返回列表后不允许迟到的响应重新打开详情。
  assert.match(detailSource, /disabled=\{!neighbors\.previous \|\| !!movingTo\}[^>]*aria-label="上一张"[^>]*=> void goToNeighbor\('previous'\)/)
  assert.match(detailSource, /disabled=\{!neighbors\.next \|\| !!movingTo\}[^>]*aria-label="下一张"[^>]*=> void goToNeighbor\('next'\)/)
  assert.match(detailSource, /neighborRequest\.current\?\.abort\(\)/)
  assert.match(detailSource, /if \(controller\.signal\.aborted\) return[\s\S]*?navigate\(withPhotoLibrarySearch/)
  // 跨页跳转必须把新页码写回 URL，否则回到图库会落在旧的一页上。
  assert.match(detailSource, /writePhotoLibraryFilters\(\{ \.\.\.libraryFilters, page: neighbor\.page \}\)/)

  // 详情页定位用的分页必须和图库列表严格一致，否则翻页会跳号。每页张数因此是筛选条件的
  // 一部分（进 URL），两边的列表请求都走 photoLibraryRequestParams，只在那里设一次。
  assert.match(searchSource, /export const PHOTO_LIBRARY_PAGE_SIZE = 24/)
  assert.match(searchSource, /params\.set\('pageSize', String\(filters\.pageSize\)\)/)
  for (const source of [detailSource, librarySource]) {
    assert.match(source, /photoLibraryRequestParams\((filters|libraryFilters), \{/)
    assert.doesNotMatch(source, /pageSize: 24/)
  }
  // 图库页的分页条改了每页张数之后，详情页也要跟着按新的张数重取那一页。
  assert.match(librarySource, /pageSize=\{filters\.pageSize\}/)
  assert.match(detailSource, /libraryFilters\.page, libraryFilters\.pageSize,/)
})
