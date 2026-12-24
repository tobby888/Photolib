import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import {
  DEFAULT_PHOTO_LIBRARY_FILTERS,
  isTagTooLong,
  MAX_PHOTOGRAPHER_FILTERS,
  normalizePhotographerFilter,
  photoLibraryRequestParams,
  readPhotoLibraryFilters,
  suggestedPhotoTags,
  withPhotoLibrarySearch,
  writePhotoLibraryFilters,
} from '../src/photoLibrarySearch.ts'

test('搜索提示从可见图片中每张取一个不同的标签，跳过空值', () => {
  assert.deepEqual(suggestedPhotoTags([
    { tags: ['建筑', '校园', '图书馆'] },
    { tags: [] },
    { tags: ['建筑', '校园'] },
    { tags: ['建筑', '校园'] },
    { tags: [' ', '运动'] },
  ]), ['建筑', '校园', '运动'])
  assert.deepEqual(suggestedPhotoTags([]), [])
})

test('photo library filters use safe defaults for empty or invalid query parameters', () => {
  assert.deepEqual(readPhotoLibraryFilters(new URLSearchParams()), DEFAULT_PHOTO_LIBRARY_FILTERS)
  assert.deepEqual(readPhotoLibraryFilters(new URLSearchParams({
    page: '-2',
    status: 'DELETED',
    keyword: '校庆',
  })), {
    page: 1,
    pageSize: 24,
    status: 'AVAILABLE',
    keyword: '校庆',
    tags: [],
    photographers: [],
  })
})

test('the page size travels in the URL and is clamped to the offered options', () => {
  const read = (pageSize: string) => readPhotoLibraryFilters(new URLSearchParams({ pageSize })).pageSize

  assert.equal(read('48'), 48)
  // 后端 GET /photos 的 pageSize 上限是 100，手改 URL 塞个更大的值会 400、整页变成加载出错。
  assert.equal(read('500'), 24)
  assert.equal(read('13'), 24)
  assert.equal(read('abc'), 24)

  const filters = { ...DEFAULT_PHOTO_LIBRARY_FILTERS, pageSize: 48 }
  assert.equal(writePhotoLibraryFilters(filters).toString(), 'pageSize=48')
  assert.deepEqual(readPhotoLibraryFilters(writePhotoLibraryFilters(filters)), filters)
  // 详情页的「上一张 / 下一张」按同一个每页张数重取列表定位，否则翻页会跳号。
  assert.equal(photoLibraryRequestParams(filters).get('pageSize'), '48')
  assert.equal(photoLibraryRequestParams(filters, { page: 3 }).get('pageSize'), '48')
})

test('photographer filters read from the URL drop blank, duplicate, over-long and excess names', () => {
  const searchParams = new URLSearchParams()
  for (const name of ['张三', '', '  ', '张三', '李四', '长'.repeat(101)]) searchParams.append('photographers', name)
  assert.deepEqual(readPhotoLibraryFilters(searchParams).photographers, ['张三', '李四'])

  // 不 trim：候选是库里的原值，原样传回去才对得上。
  assert.deepEqual(normalizePhotographerFilter([' 张三', '张三']), [' 张三', '张三'])
  const many = Array.from({ length: MAX_PHOTOGRAPHER_FILTERS + 5 }, (_, index) => `同学${index}`)
  assert.equal(normalizePhotographerFilter(many).length, MAX_PHOTOGRAPHER_FILTERS)

  // 以前这里筛的是上传账号。旧链接里的 uploadedBy 不再生效，也不能被当成拍摄者。
  const legacy = readPhotoLibraryFilters(new URLSearchParams({ uploadedBy: '7' }))
  assert.deepEqual(legacy, DEFAULT_PHOTO_LIBRARY_FILTERS)
  assert.equal(photoLibraryRequestParams(legacy).has('uploadedBy'), false)
})

test('photographer filter travels through the URL and the list request', () => {
  const filters = {
    ...DEFAULT_PHOTO_LIBRARY_FILTERS,
    photographers: ['张三', '李 四&王五'],
  }

  assert.equal(writePhotoLibraryFilters(filters).toString(),
    'photographers=%E5%BC%A0%E4%B8%89&photographers=%E6%9D%8E+%E5%9B%9B%26%E7%8E%8B%E4%BA%94')
  assert.deepEqual(readPhotoLibraryFilters(writePhotoLibraryFilters(filters)), filters)
  // Spring 的 List 参数只认重复的 photographers=，和标签一样。
  assert.deepEqual(photoLibraryRequestParams(filters).getAll('photographers'), filters.photographers)
  // 详情页的「上一张 / 下一张」必须带上同一组拍摄者，否则定位会错位。
  assert.deepEqual(photoLibraryRequestParams(filters, { page: 2 }).getAll('photographers'), filters.photographers)
  assert.equal(photoLibraryRequestParams(DEFAULT_PHOTO_LIBRARY_FILTERS).has('photographers'), false)
})

test('photo library filters round-trip Unicode and reserved characters', () => {
  const filters = {
    page: 3,
    pageSize: 96,
    status: 'ARCHIVED' as const,
    keyword: '毕业典礼 A&B / 夜景',
    tags: ['合影', '颁奖/闭幕'],
    photographers: ['张三', '李四'],
  }
  const searchParams = writePhotoLibraryFilters(filters)

  assert.deepEqual(readPhotoLibraryFilters(searchParams), filters)
  assert.equal(searchParams.get('keyword'), filters.keyword)
  assert.deepEqual(searchParams.getAll('tags'), filters.tags)
})

test('default filter values stay out of the URL', () => {
  assert.equal(writePhotoLibraryFilters(DEFAULT_PHOTO_LIBRARY_FILTERS).toString(), '')
  assert.equal(writePhotoLibraryFilters({
    ...DEFAULT_PHOTO_LIBRARY_FILTERS,
    keyword: '运动会',
  }).toString(), 'keyword=%E8%BF%90%E5%8A%A8%E4%BC%9A')
  assert.equal(writePhotoLibraryFilters({
    ...DEFAULT_PHOTO_LIBRARY_FILTERS,
    tags: ['合影', '开幕式'],
  }).toString(), 'tags=%E5%90%88%E5%BD%B1&tags=%E5%BC%80%E5%B9%95%E5%BC%8F')
})

test('photo detail and list paths preserve the complete library query', () => {
  const search = `?${writePhotoLibraryFilters({
    page: 2,
    pageSize: 24,
    status: 'PROCESSING',
    keyword: '新闻 图',
    tags: [],
    photographers: [],
  })}`

  assert.equal(
    withPhotoLibrarySearch('/photos/photo-1', search),
    '/photos/photo-1?keyword=%E6%96%B0%E9%97%BB+%E5%9B%BE&status=PROCESSING&page=2',
  )
  assert.equal(
    withPhotoLibrarySearch('/photos', search),
    '/photos?keyword=%E6%96%B0%E9%97%BB+%E5%9B%BE&status=PROCESSING&page=2',
  )
  assert.equal(withPhotoLibrarySearch('/photos', ''), '/photos')
  assert.equal(
    withPhotoLibrarySearch('/favorites/photo-1', search),
    '/favorites/photo-1?keyword=%E6%96%B0%E9%97%BB+%E5%9B%BE&status=PROCESSING&page=2',
  )
  assert.equal(
    withPhotoLibrarySearch('/favorites', search),
    '/favorites?keyword=%E6%96%B0%E9%97%BB+%E5%9B%BE&status=PROCESSING&page=2',
  )
})

test('photo and favorites pages wire the controlled search field and preserved return query', async () => {
  const [librarySource, detailSource, appSource] = await Promise.all([
    readFile(new URL('../src/pages/PhotosPage.tsx', import.meta.url), 'utf8'),
    readFile(new URL('../src/pages/PhotoDetailPage.tsx', import.meta.url), 'utf8'),
    readFile(new URL('../src/App.tsx', import.meta.url), 'utf8'),
  ])

  assert.match(librarySource, /value=\{searchText\} onChange=\{event => setSearchText\(event\.target\.value\)\}/)
  // 候选只能来自按可见范围算过的专用接口，不能拿通讯录或用户列表凑；筛的是拍摄者而不是上传账号。
  assert.match(librarySource, /url: '\/photos\/photographers'/)
  assert.doesNotMatch(librarySource, /\/photos\/uploaders|uploadedBy|按上传者筛选/)
  assert.match(librarySource, /placeholder="按拍摄者筛选"/)
  assert.match(librarySource, /filters\.page, filters\.pageSize, filters\.keyword, filters\.status, photographerSearchKey/)
  assert.match(librarySource, /const libraryRoot = favoritesOnly \? '\/favorites' : '\/photos'/)
  assert.match(librarySource, /`\$\{libraryRoot\}\/\$\{photo\.id\}`/)
  assert.match(librarySource, /const operationViewKey = currentViewKeyRef\.current/)
  assert.match(librarySource, /currentViewKeyRef\.current === operationViewKey/)
  assert.match(detailSource, /withPhotoLibrarySearch\(libraryRoot, location\.search\)/)
  assert.match(detailSource, /const backLabel = .*favoritesOnly \? '返回收藏图片' : '返回图片库'/)
  assert.match(detailSource, /aria-label=\{backLabel\}/)
  assert.match(appSource, /key: '\/favorites'.*label: '收藏图片'/)
  assert.match(appSource, /path="\/favorites".*<PhotosPage favoritesOnly \/>/)
  assert.match(appSource, /path="\/favorites\/:photoId".*<PhotoDetailPage favoritesOnly \/>/)
})

test('library request params repeat tags and match between the list and detail pages', () => {
  const filters = {
    page: 3,
    pageSize: 24,
    status: 'AVAILABLE' as const,
    keyword: '',
    tags: ['合影', '颁奖/闭幕'],
    photographers: [],
  }

  assert.equal(
    photoLibraryRequestParams(filters).toString(),
    'page=3&pageSize=24&status=AVAILABLE&tags=%E5%90%88%E5%BD%B1&tags=%E9%A2%81%E5%A5%96%2F%E9%97%AD%E5%B9%95',
  )
  const neighbor = photoLibraryRequestParams(filters, { page: 4, favoritesOnly: true })
  assert.equal(neighbor.get('page'), '4')
  assert.deepEqual(neighbor.getAll('tags'), filters.tags)
  assert.equal(neighbor.get('favoritesOnly'), 'true')
  assert.equal(photoLibraryRequestParams(filters, { favoritesOnly: false }).has('favoritesOnly'), false)
})

test('library filters read from the URL drop blank, duplicate and over-long tags', () => {
  const tooLong = '长'.repeat(51)
  const searchParams = new URLSearchParams()
  for (const tag of [' 合影 ', '合影', '', tooLong, '😀'.repeat(50)]) searchParams.append('tags', tag)

  assert.deepEqual(readPhotoLibraryFilters(searchParams).tags, ['合影', '😀'.repeat(50)])
  assert.equal(isTagTooLong('😀'.repeat(50)), false)
  assert.equal(isTagTooLong(tooLong), true)
})
