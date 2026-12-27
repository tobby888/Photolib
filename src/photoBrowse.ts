import type { PageData, Photo, User } from './types'
import { openDetailTab } from './detailTab.ts'

async function loadInOrder<T>(
  count: number, load: (index: number) => Promise<T>, signal?: AbortSignal,
): Promise<T[]> {
  const results: T[] = []
  let next = 0
  const worker = async () => {
    while (next < count) {
      signal?.throwIfAborted()
      const index = next++
      try {
        results[index] = await load(index)
      } catch (reason) {
        next = count
        throw reason
      }
    }
  }
  await Promise.all(Array.from({ length: Math.min(3, count) }, worker))
  return results
}

/** 相册的筛选、排序和选片需要完整的元数据。按页序合并，限制同时在途的页数。 */
export async function collectAlbumPages<T>(
  first: PageData<T>, load: (page: number) => Promise<PageData<T>>, signal?: AbortSignal,
): Promise<T[]> {
  const rest = await loadInOrder(first.totalPages - 1, async index => (await load(index + 2)).items, signal)
  return [first.items, ...rest].flat()
}

export function photoScope(user: User | null | undefined, album: string) {
  return JSON.stringify([album, user?.id, user?.role, user?.dataScope, user?.campusId, user?.campusIds,
    user?.permissionGroupId, user?.permissions])
}

interface PhotoReturn {
  scope: string
  listKey: string
  selected: { id: string; query?: string }[]
  focusId: string
  index: number
}

// 返回时只恢复本标签页、同一账号和可见范围下的勾选。图片和签名地址不进入存储或历史。
let pending: PhotoReturn | undefined

const tabKey = 'photolib_photo_detail'
type PhotoTab = PhotoReturn & { projectPhotoIds?: string[] }

function listSnapshot({ scope, listKey, focusId, index, selected }: PhotoReturn): PhotoReturn {
  return { scope, listKey, focusId, index, selected: selected.map(({ id, query }) => ({ id, query })) }
}

/** 新页无法读取来源页的路由 state。只把还原列表所需的 ID 和查询条件交给新页。 */
export function openPhotoTab(path: string, view: PhotoTab) {
  return openDetailTab(path, storage => {
    storage.setItem(tabKey, JSON.stringify({ ...listSnapshot(view), projectPhotoIds: view.projectPhotoIds }))
  })
}

export function readPhotoTab(scope: string, photoId?: string): PhotoTab | undefined {
  try {
    const raw = window.sessionStorage.getItem(tabKey)
    if (!raw) return
    const view: PhotoTab = JSON.parse(raw)
    if (!photoId || view.scope !== scope || view.focusId !== photoId || typeof view.listKey !== 'string'
      || !Number.isSafeInteger(view.index) || !Array.isArray(view.selected)
      || !view.selected.every(item => typeof item?.id === 'string' &&
        (item.query === undefined || typeof item.query === 'string'))) return
    if (view.projectPhotoIds !== undefined && (!Array.isArray(view.projectPhotoIds)
      || view.projectPhotoIds[view.index] !== photoId || !view.projectPhotoIds.every(id => typeof id === 'string'))) return
    return view
  } catch {
    return undefined
  }
}

export function rememberPhotoList(view: PhotoReturn) {
  pending = listSnapshot(view)
  // 等 React 提交后再移除，StrictMode 的第二次初始化也能读到。
  try { window.sessionStorage.removeItem(tabKey) } catch { /* 存储不可用 */ }
}

/** 先复用返回时已加载的这一页，跨页选择按原查询合并复核。只恢复仍在可见范围的可选项。
 * 接口没有按 ID 批量查询，不能给 1000 张已选图片逐张请求详情。
 */
export async function restoreLibrarySelection(
  selected: PhotoReturn['selected'], currentQuery: string, visible: Photo[],
  load: (query: string) => Promise<Photo[]>, signal?: AbortSignal,
) {
  const fresh = new Map(visible.map(photo => [photo.id, photo]))
  const queries = new Set<string>()
  for (const { id, query } of selected) {
    if (query && query !== currentQuery && !fresh.has(id)) queries.add(query)
  }
  const missing = [...queries]
  const pages = await loadInOrder(missing.length, index => load(missing[index]), signal)
  for (const page of pages) {
    for (const photo of page) if (!fresh.has(photo.id)) fresh.set(photo.id, photo)
  }
  return selected.flatMap(({ id }) => {
    const photo = fresh.get(id)
    return photo && (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED') ? [photo] : []
  })
}

export function photoListKey(state: unknown): string | undefined {
  const key = (state as { photoListKey?: unknown } | null)?.photoListKey
  return typeof key === 'string' ? key : undefined
}

export function returningToList(scope: string, key: string, state: unknown) {
  return pending?.scope === scope && (pending.listKey === key || pending.listKey === photoListKey(state))
    ? pending : undefined
}

export function finishPhotoReturn() {
  pending = undefined
}

export function rememberViewedPhoto(key: string | undefined, focusId: string, index: number) {
  if (!pending || pending.listKey !== key) return
  pending.focusId = focusId
  if (index >= 0) pending.index = index
}

export function forgetSelectedPhoto(key: string | undefined, id: string) {
  if (!pending || pending.listKey !== key) return
  pending.selected = pending.selected.filter(photo => photo.id !== id)
}

export function focusPhotoCard(id: string) {
  const cover = document.querySelector<HTMLElement>(`[data-photo-id="${CSS.escape(id)}"] .photo-cover`)
  if (!cover) return
  cover.scrollIntoView({ block: 'center' })
  const target = cover.tabIndex >= 0 ? cover : cover.querySelector<HTMLElement>('[tabindex="0"]')
  target?.focus({ preventScroll: true })
}

/** 图片标题常是同前缀的文件名。保留最后的序号和扩展名，普通文字仍按末尾省略。 */
export function splitPhotoTitle(title: string) {
  const suffix = title.match(/(?:(?:[a-z]{2,5})?[-_ (]?\d{1,12}\)?(?:\.[a-z0-9]{2,5})?|\.[a-z0-9]{2,5})$/i)?.[0]
  return suffix && suffix.length < title.length ? [title.slice(0, -suffix.length), suffix] : [title, '']
}
