import { useDialogCommand, usePageCommand } from '../useDialogCommand'
import {
  App, Button, Card, Checkbox, Col, DatePicker, Form, Input, Modal,
  Progress, Row, Select, Space, Tag, Typography, Upload,
} from 'antd'
import { useBatchDownloadProgress } from '../BatchDownloadModal'
import PhotoSelectionActions from '../PhotoSelectionActions'
import PhotoSearch from '../PhotoSearch'
import {
  CloudUploadOutlined, DeleteOutlined, DownloadOutlined, EditOutlined, FolderAddOutlined, InboxOutlined,
  MinusCircleOutlined, FilterOutlined,
  EyeOutlined, StarFilled, StarOutlined, TagsOutlined,
} from '@ant-design/icons'
import { lazy, Suspense, useEffect, useMemo, useReducer, useRef, useState } from 'react'
import { useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import dayjs from 'dayjs'
import { api, emptyPage, qs } from '../api'
import { AnimatedHoverLayer, useHoverPlayback } from '../AnimatedPhoto'
import { readTakenAt } from '../exif'
import { GALLERY_ACCEPT } from '../cameraRaw'
import { prepareImageForUpload } from '../prepareUploadImage'
import { uploadToObjectStorage } from '../storageUpload'
import { describeBytes } from '../uploadLimits'
import { useUploadLimits } from '../useUploadLimits'
import type {
  CampusMember, DedupedMember, EntityId, PageData, Photo, Project, TaggedPhoto,
} from '../types'
import { DataState, PageTitle, PhotoStatusTag } from '../components'
import { useLoad, useRefreshOnResume } from '../hooks'
import ResponsiveDateRange from '../ResponsiveDateRange'
import PhotoCardTitle from '../PhotoCardTitle'
import PhotoGridPlaceholder from '../PhotoGridPlaceholder'
import { useAlbumLoader } from '../useAlbumLoader'
import {
  finishPhotoReturn, focusPhotoCard, openPhotoTab, photoScope, restoreLibrarySelection, returningToList,
} from '../photoBrowse'
import { detailTabBlocked } from '../detailTab'
import { useAuth } from '../auth'
import { preparePhotoBatchDownload } from '../photoBatchDownload'
import { photoTitleFromFileName } from '../photoTitle'
import { hasPermission, isAdministrator } from '../permissions'
import { PreviewPhotoImg } from '../PreviewPhoto'
import { refreshPhotoPreviewUrl } from '../previewRefresh'
import { PhotoPlaceholder, pickPlaceholderImage, usePlaceholderImages } from '../photoPlaceholder'
import {
  DEFAULT_PHOTO_LIBRARY_FILTERS, PHOTO_LIBRARY_PAGE_SIZES, hasExtraLibraryFilters, isTagTooLong,
  normalizePhotographerFilter, photoLibraryRequestParams, readPhotoLibraryFilters, writePhotoLibraryFilters,
  withPhotoLibrarySearch,
} from '../photoLibrarySearch'
import type { PhotoLibraryFilters, PhotoLibraryFlag, PhotoLibraryStatus } from '../photoLibrarySearch'
import {
  BATCH_REQUEST_LIMIT, MAX_LIBRARY_SELECTION, collectAllPages, invertPage, mergeById, runInChunks,
} from '../librarySelection'
import ListPagination from '../ListPagination'
import { turnPage } from '../pagination'
import { updateFavoritePage } from '../photoFavorites'
import BatchMetadataModal from '../BatchMetadataModal'
import BatchTagModal from '../BatchTagModal'
import type { BatchTagMode } from '../BatchTagModal'
import TagSelect from '../TagSelect'
import { MAX_TAG_LENGTH, normalizeTags, tagRules } from '../photoTags'
import {
  PUBLIC_PHOTO_HINT, isPublicPhoto, publicPhotographerFirst, resolveUploadPhotographerPayload, withPublicPhotographer,
} from '../publicPhoto'
import { readRecentTags, recordTagSearch } from '../photoTagHistory'
import RecentTagChips from '../RecentTagChips'
import LiquidGlassSurface from '../LiquidGlassSurface'
import { selectPhotoRange } from '../photoSelection'
import { usePhotoCardClick } from '../usePhotoCardClick'
import { matchPhotoCardShortcut, photoCardHint, usePhotoCardShortcuts } from '../photoCardShortcuts'

const ProjectPickerTable = lazy(() => import('../ProjectPickerTable'))

export default function PhotosPage({ favoritesOnly = false }: { favoritesOnly?: boolean }) {
  const { user } = useAuth()
  const scope = photoScope(user, favoritesOnly ? '/favorites' : '/photos')
  return <PhotoList key={scope} scope={scope} favoritesOnly={favoritesOnly} />
}

function PhotoList({ scope, favoritesOnly }: { scope: string; favoritesOnly: boolean }) {
  const navigate = useNavigate()
  const location = useLocation()
  const libraryRoot = favoritesOnly ? '/favorites' : '/photos'
  const [searchParams, setSearchParams] = useSearchParams()
  const { message, modal } = App.useApp()
  // 动图格子：鼠标停住 3 秒播放（src/AnimatedPhoto.tsx）。
  const hoverPlayback = useHoverPlayback()
  const uploadLimits = useUploadLimits()
  const placeholderImages = usePlaceholderImages()
  const { user } = useAuth()
  const currentViewKey = `${scope}:${location.key}:${location.search}`
  const currentViewKeyRef = useRef(currentViewKey)
  currentViewKeyRef.current = currentViewKey
  const canAddToProject = hasPermission(user, 'PROJECT_ADOPT')
  const canDelete = hasPermission(user, 'PHOTO_DELETE')
  const canUpload = hasPermission(user, 'PHOTO_UPLOAD')
  const canDownload = hasPermission(user, 'PHOTO_DOWNLOAD')
  // 与 POST /photos/batch-tags 的方法级授权一致；逐张的上传者/需求参与限制由后端判断。
  const canTag = hasPermission(user, 'PHOTO_UPLOAD') || hasPermission(user, 'REQUEST_PHOTO_MANAGE')
  const [tagMode, setTagMode] = useState<BatchTagMode | null>(null)
  // 管理员可以按筛选勾选后批量改拍摄者、校区等（POST /photos/batch-metadata），授权在后端。
  const canEditMetadata = isAdministrator(user)
  const [metadataOpen, setMetadataOpen] = useState(false)
  const [uploadForm] = Form.useForm()
  const uploadPublicPhoto = Boolean(Form.useWatch('publicPhoto', uploadForm))
  const [uploadOpen, setUploadOpen] = useDialogCommand('upload', canUpload && !favoritesOnly)
  const [uploading, setUploading] = useState(false)
  const [uploadPhase, setUploadPhase] = useState<'uploading' | 'processing' | null>(null)
  const [uploadPercent, setUploadPercent] = useState(0)
  const [returnView] = useState(() => returningToList(scope, location.key, location.state))
  const pendingFocus = useRef(returnView)
  const [selectedPhotos, setSelectedPhotos] = useState<Photo[]>([])
  const selectionQueries = useRef(new Map<string, string>())
  const [selectionAnchor, setSelectionAnchor] = useState<string | null>(null)
  const shortcuts = usePhotoCardShortcuts()
  const batchProgress = useBatchDownloadProgress()
  const batchDownloading = batchProgress.running
  const [selectingAll, setSelectingAll] = useState(false)
  const [projectPickerOpen, setProjectPickerOpen] = useState(false)
  const [projectSaving, setProjectSaving] = useState(false)
  const [selectedProjectId, setSelectedProjectId] = useState<EntityId | null>(null)
  const [projectFilters, setProjectFilters] = useState({ page: 1, keyword: '' })
  const [projectPickerPhotos, setProjectPickerPhotos] = useState<Photo[]>([])
  const [favoriteUpdatingIds, setFavoriteUpdatingIds] = useState<Set<EntityId>>(() => new Set())
  const filters = readPhotoLibraryFilters(searchParams)
  const [moreFilters, setMoreFilters] = useState(() => !!filters.tags.length || !!filters.photographers.length || hasExtraLibraryFilters(filters))
  const tagHistoryScope = 'library-tags'
  // 清空历史后让下拉框的候选（同一份历史）也跟着刷新。
  const [, rerenderTagHistory] = useReducer((count: number) => count + 1, 0)
  usePageCommand('photoFilters', !favoritesOnly, () => setMoreFilters(true))
  const tagSearchKey = JSON.stringify(filters.tags)
  const photographerSearchKey = JSON.stringify(filters.photographers)
  const recentTags = readRecentTags(tagHistoryScope)
  const [searchText, setSearchText] = useState(filters.keyword)
  const setFilters = (nextFilters: PhotoLibraryFilters) => {
    setSearchParams(writePhotoLibraryFilters(nextFilters), { replace: true })
  }
  const setTagFilters = (tags: string[]) => setFilters({ ...filters, page: 1, tags })
  // 下拉框是 tags 模式，可以随便敲；超长的标签后端会 400，整页变成加载出错，所以先在这里拦下。
  // 只有下拉框里新加的标签才记进历史，点「最近标签」不记，免得刚点的标签被挪到最前面。
  const selectTags = (input: string[]) => {
    const normalized = normalizeTags(input)
    const tooLong = normalized.filter(isTagTooLong)
    if (tooLong.length) message.warning(`标签不能超过 ${MAX_TAG_LENGTH} 个字：${tooLong.join('、')}`)
    const tags = normalized.filter(tag => !isTagTooLong(tag))
    const added = tags.filter(tag => !filters.tags.includes(tag))
    if (added.length) recordTagSearch(tagHistoryScope, added)
    setTagFilters(tags)
  }
  const selectedIds = useMemo(() => selectedPhotos.map(photo => photo.id), [selectedPhotos])
  const selectedIdSet = useMemo(() => new Set(selectedIds), [selectedIds])
  const pageQuery = photoLibraryRequestParams(filters, { favoritesOnly }).toString()
  const { data, setData, loading: fetching, error, reload, refresh } = useAlbumLoader(
    async signal => {
      const load = (query: string) => api<PageData<Photo>>({ url: '/photos', params: new URLSearchParams(query), signal })
      const page = await load(pageQuery)
      const selection = pendingFocus.current?.selected
      const restored = selection?.length && (canAddToProject || canDownload || canDelete || canTag)
        ? await restoreLibrarySelection(selection, pageQuery, page.items, async query => (await load(query)).items, signal)
        : []
      return { ...page, viewKey: currentViewKey, restored }
    },
    { ...emptyPage<Photo>(), viewKey: '', restored: [] as Photo[] },
    [filters.page, filters.pageSize, filters.keyword, filters.status, photographerSearchKey, tagSearchKey, favoritesOnly,
      filters.takenFrom, filters.takenTo, filters.adopted, filters.inProject, filters.tagMatch, currentViewKey],
  )
  // 路由已变而新请求的 effect 尚未执行时，旧照片、计数和选择按钮也要同时失效。
  const loading = fetching || (!error && data.viewKey !== currentViewKey)
  const pageReady = !loading && !error && data.viewKey === currentViewKey
  const lastValidQuery = pageReady && !data.items.length && data.total > 0 && filters.page > data.totalPages
    ? writePhotoLibraryFilters({ ...filters, page: Math.max(data.totalPages, 1) }).toString() : null
  const selectedHere = pageReady ? data.items.filter(photo => selectedIdSet.has(photo.id)).length : 0
  useRefreshOnResume(refresh)
  useEffect(() => {
    setSearchText(filters.keyword)
  }, [filters.keyword])
  useEffect(() => {
    const onPreviewRegenerated = () => void reload()
    window.addEventListener('preview-generation-succeeded', onPreviewRegenerated)
    return () => window.removeEventListener('preview-generation-succeeded', onPreviewRegenerated)
  }, [reload])
  // 按拍摄者筛，不按上传账号：上传的人不一定是拍的人（负责人替同学传、上传链接进来的图片
  // 都记在别人名下）。候选由后端按可见范围算（GET /photos/photographers），不能拿通讯录凑：
  // 通讯录里有没拍过图的人，也没有上传链接进来的站外拍摄者，还会泄露本账号看不到的成员。
  const { data: photographerNames, loading: photographerNamesLoading, reload: reloadPhotographerNames } = useLoad(
    () => api<string[]>({ url: '/photos/photographers', params: qs({ favoritesOnly: favoritesOnly || undefined }) }),
    [] as string[], [favoritesOnly],
  )
  // 已经选中的拍摄者可能不在候选里（他的图全被删了，或者 URL 是别人分享的）。
  // 这时仍然要把它摆在框里，否则列表明明被筛过了，筛选条件却看不见、也清不掉。
  // 「公共照片」是一个固定的作者，排在最前面，方便在总库里一筛就找到。
  const photographerOptions = publicPhotographerFirst([...new Set([...photographerNames, ...filters.photographers])])
    .map(name => ({ value: name, label: name }))
  // 只有一位拍摄者时摆个下拉框只是噪音；但已经筛上了就得留着，否则条件清不掉。
  const showPhotographerFilter = photographerOptions.length > 1 || filters.photographers.length > 0
  const searchLabel = [
    filters.keyword ? `关键词“${filters.keyword}”` : '',
    filters.tags.length ? `标签 ${filters.tags.map(tag => `“${tag}”`).join(filters.tagMatch === 'any' ? '或' : '、')}` : '',
    filters.photographers.length ? `拍摄者 ${filters.photographers.map(name => `“${name}”`).join('、')}` : '',
    filters.takenFrom || filters.takenTo
      ? `拍摄于 ${filters.takenFrom || '…'} ~ ${filters.takenTo || '…'}` : '',
    filters.adopted ? (filters.adopted === 'yes' ? '已被引用' : '未被引用') : '',
    filters.inProject ? (filters.inProject === 'yes' ? '已进选题' : '未进任何选题') : '',
  ].filter(Boolean).join(' 与 ')
  const filtersActive = Boolean(filters.keyword || filters.tags.length || filters.photographers.length
    || hasExtraLibraryFilters(filters))
  const setFlag = (key: 'adopted' | 'inProject', value: PhotoLibraryFlag | '') => {
    const next = { ...filters, page: 1 }
    if (value) next[key] = value
    else delete next[key]
    setFilters(next)
  }
  const setTakenRange = (from?: string, to?: string) => {
    const next = { ...filters, page: 1 }
    delete next.takenFrom
    delete next.takenTo
    setFilters({ ...next, ...(from ? { takenFrom: from } : {}), ...(to ? { takenTo: to } : {}) })
  }
  // 清空筛选只清条件，状态和每页张数是浏览方式，保持不动。
  const clearFilters = () => setFilters({
    ...DEFAULT_PHOTO_LIBRARY_FILTERS, status: filters.status, pageSize: filters.pageSize,
  })
  const { data: photographers, loading: photographersLoading } = useLoad(
    async () => !canUpload || !uploadOpen ? [] : user?.dataScope === 'CAMPUS'
      ? (await api<CampusMember[]>({ url: '/campus-members', params: { enabled: true } }))
          .map(m => ({ value: m.id, label: `${m.name} · ${m.studentId}` }))
      : (await api<DedupedMember[]>({ url: '/campus-members/deduped' }))
          .map(m => ({ value: m.id, label: `${m.name} · ${m.studentId}` })),
    [] as { value: EntityId; label: string }[], [user?.dataScope, canUpload, uploadOpen],
  )
  const {
    data: activeProjects,
    loading: projectsLoading,
    error: projectsError,
  } = useLoad(
    () => projectPickerOpen
      ? api<PageData<Project>>({
          url: '/projects',
          params: qs({ ...projectFilters, pageSize: 8, status: 'ACTIVE' }),
        })
      : Promise.resolve(emptyPage<Project>()),
    emptyPage<Project>(),
    [projectPickerOpen, projectFilters.page, projectFilters.keyword],
  )
  const waitForProcessing = async (photoId: string): Promise<Photo> => {
    // complete-upload leaves the photo PROCESSING; the async pipeline flips it to
    // AVAILABLE on success or back to UPLOADING (with failureReason) on failure.
    // Poll until it settles so we can surface the real outcome instead of a silent
    // "processing" that never appears in the (AVAILABLE-filtered) gallery.
    const deadline = Date.now() + 90_000
    let last: Photo | null = null
    while (Date.now() < deadline) {
      last = await api<Photo>({ url: `/photos/${photoId}` })
      if (last.status !== 'PROCESSING') return last
      await new Promise(resolve => setTimeout(resolve, 1500))
    }
    return last ?? await api<Photo>({ url: `/photos/${photoId}` })
  }
  const submitUpload = async () => {
    const values = await uploadForm.validateFields()
    const rawFile = values.file?.[0]?.originFileObj as File | undefined
    if (!rawFile) return
    setUploading(true); setUploadPercent(0); setUploadPhase('uploading')
    try {
      const file = await prepareImageForUpload(rawFile)
      const hash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', await file.arrayBuffer())))
        .map(b => b.toString(16).padStart(2, '0')).join('')
      const ticket = await api<{ photoId: string; uploadUrl: string; method: string; contentType: string }>({
        method: 'POST', url: '/photos/upload-tickets', data: {
          requestId: values.requestId || null, projectId: values.projectId || null,
          fileName: file.name, contentType: file.type, size: file.size, sha256: hash,
          ...resolveUploadPhotographerPayload(values.publicPhoto, values.photographerContactId),
          takenAt: values.takenAt.format('YYYY-MM-DDTHH:mm:ss'),
        },
      })
      await uploadToObjectStorage(ticket, file, setUploadPercent)
      setUploadPhase('processing')
      await api({ method: 'POST', url: `/photos/${ticket.photoId}/complete-upload`,
        data: { title: values.title, description: values.description, tags: normalizeTags(values.tags) } })
      const photo = await waitForProcessing(ticket.photoId)
      if (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED') {
        message.success('图片已上传并处理完成')
      } else if (photo.status === 'PROCESSING') {
        message.warning('图片仍在后台处理，请稍后在图片库刷新查看')
      } else {
        message.error(photo.failureReason
          ? `这张图片没能处理完成：${photo.failureReason}`
          : '这张图片没能处理完成，可能是文件损坏。换一张 JPG / PNG / GIF / RAW 再传一次。')
      }
      setUploadOpen(false); uploadForm.resetFields(); await reload(); void reloadPhotographerNames()
    } catch (e) { message.error((e as Error).message) }
    finally { setUploading(false); setUploadPhase(null); setUploadPercent(0) }
  }
  const download = async (photo: Photo) => {
    try {
      const result = await api<{ downloadUrl: string }>({ method: 'POST', url: `/photos/${photo.id}/download-url` })
      window.open(result.downloadUrl, '_blank', 'noopener')
    } catch (e) { message.error((e as Error).message) }
  }
  const toggleFavorite = async (photo: Photo) => {
    if (favoriteUpdatingIds.has(photo.id)) return
    const operationViewKey = currentViewKeyRef.current
    const nextFavorited = !photo.favorited
    setFavoriteUpdatingIds(current => new Set(current).add(photo.id))
    if (favoritesOnly && !nextFavorited) {
      setSelectedPhotos(current => current.filter(item => item.id !== photo.id))
    }
    setData(current => ({ ...current, ...updateFavoritePage(current, photo.id, nextFavorited, favoritesOnly) }))
    try {
      await api<void>({
        method: nextFavorited ? 'PUT' : 'DELETE',
        url: `/photos/${photo.id}/favorite`,
      })
      message.success(nextFavorited ? '已收藏图片' : '已取消收藏')
      if (favoritesOnly && !nextFavorited && currentViewKeyRef.current === operationViewKey) {
        if (data.items.length === 1 && filters.page > 1) {
          setFilters({ ...filters, page: filters.page - 1 })
        } else {
          // Refill the current page from the next server page and reconcile the
          // optimistic total. Without this, removing a full first page could
          // show an empty gallery while later favorites still exist.
          await reload()
        }
      }
    } catch (reason) {
      message.error(`${nextFavorited ? '收藏' : '取消收藏'}失败：${(reason as Error).message}`)
      await reload()
    } finally {
      setFavoriteUpdatingIds(current => {
        const next = new Set(current)
        next.delete(photo.id)
        return next
      })
    }
  }
  const toggleSelected = (photo: Photo, checked: boolean) => {
    if (!pageReady || selectingAll) return
    if (checked && selectedIds.length >= MAX_LIBRARY_SELECTION && !selectedIds.includes(photo.id)) {
      message.info(`单次最多选择 ${MAX_LIBRARY_SELECTION} 张，已选到上限`)
      return
    }
    setSelectedPhotos(current => checked
      ? current.some(item => item.id === photo.id) ? current : [...current, photo].slice(0, MAX_LIBRARY_SELECTION)
      : current.filter(item => item.id !== photo.id))
    if (checked) setSelectionAnchor(photo.id)
  }
  const reportMerge = (added: number, truncated: boolean, verb: string) => {
    if (truncated) message.warning(`单次最多选择 ${MAX_LIBRARY_SELECTION} 张，${verb}到上限为止`)
    else if (added) message.success(`已${verb} ${added} 张`)
    else message.info('这些图片都已经选上了')
  }
  const selectCurrentPage = () => {
    if (!pageReady || selectingAll) return
    const result = mergeById(selectedPhotos, data.items.filter(canSelectPhoto))
    setSelectedPhotos(result.selected)
    reportMerge(result.added, result.truncated, '选中本页')
  }
  const invertCurrentPage = () => {
    if (!pageReady || selectingAll) return
    const result = invertPage(selectedPhotos, data.items.filter(canSelectPhoto))
    setSelectedPhotos(result.selected)
    if (result.truncated) message.warning(`单次最多选择 ${MAX_LIBRARY_SELECTION} 张，已选到上限`)
  }
  /**
   * 筛选结果全选：按当前这套筛选条件把每一页都取回来并入勾选（已经勾着的别的图保留）。
   * 走的是列表同一个接口、同一套参数，所以选中的恰好是翻页能看到的那些图，可见范围由后端裁。
   * 取数期间用户改了筛选的话，旧条件取回来的结果直接丢掉，免得选中一批已经看不见的图。
   */
  const selectAllFiltered = async () => {
    if (!pageReady || selectingAll) return
    const operationViewKey = currentViewKeyRef.current
    setSelectingAll(true)
    try {
      const sources = new Map<string, string>()
      const { items, total } = await collectAllPages(async (page, pageSize) => {
        const params = photoLibraryRequestParams({ ...filters, pageSize }, { page, favoritesOnly })
        const result = await api<PageData<Photo>>({ url: '/photos', params })
        const query = params.toString()
        for (const photo of result.items) sources.set(photo.id, query)
        return result
      })
      if (currentViewKeyRef.current !== operationViewKey) return
      for (const [id, query] of sources) selectionQueries.current.set(id, query)
      const result = mergeById(selectedPhotos, items.filter(canSelectPhoto))
      setSelectedPhotos(result.selected)
      if (total > MAX_LIBRARY_SELECTION || result.truncated) {
        message.warning(`筛选结果共 ${total} 张，单次最多选择 ${MAX_LIBRARY_SELECTION} 张，已选到上限为止`)
      } else {
        reportMerge(result.added, false, '选中筛选结果')
      }
    } catch (e) {
      if (currentViewKeyRef.current === operationViewKey) message.error(`全选失败：${(e as Error).message}`)
    } finally {
      if (currentViewKeyRef.current === operationViewKey) setSelectingAll(false)
    }
  }
  const selectRangeTo = (photoId: string) => {
    if (!pageReady || selectingAll) return
    // 只在可勾选的图片里连选：处理中 / 失败的图片没有勾选框，被连选进去就取消不掉。
    const orderedIds = data.items.filter(canSelectPhoto).map(item => item.id)
    if (!selectionAnchor || !orderedIds.includes(selectionAnchor)) {
      const target = data.items.find(item => item.id === photoId)
      if (target) toggleSelected(target, !selectedIds.includes(photoId))
      return
    }
    const result = selectPhotoRange(selectedIds, orderedIds, selectionAnchor, photoId, MAX_LIBRARY_SELECTION)
    const candidates = new Map([...selectedPhotos, ...data.items].map(item => [item.id, item]))
    setSelectedPhotos(result.selected
      .map(id => candidates.get(id))
      .filter((item): item is Photo => Boolean(item)))
    setSelectionAnchor(result.anchorId)
    if (result.truncated) message.info(`单次最多选择 ${MAX_LIBRARY_SELECTION} 张，已选到上限`)
  }
  const showDetail = (photo: Photo) => {
    if (!pageReady) return
    const opened = openPhotoTab(withPhotoLibrarySearch(`${libraryRoot}/${photo.id}`, location.search), {
      scope, listKey: location.key, focusId: photo.id,
      selected: selectedIds.map(id => ({ id, query: selectionQueries.current.get(id) ?? pageQuery })),
      index: data.items.findIndex(item => item.id === photo.id),
    })
    if (!opened) message.warning(detailTabBlocked)
  }
  const { click: queuePhotoSelect, doubleClick: openPhotoDetail, cancel } = usePhotoCardClick<Photo>(
    photo => { if (data.items.includes(photo)) toggleSelected(photo, !selectedIdSet.has(photo.id)) },
    showDetail,
  )
  useEffect(() => {
    cancel()
    setSelectingAll(false)
    setSelectionAnchor(null)
  }, [cancel, currentViewKey])
  useEffect(finishPhotoReturn, [])
  useEffect(() => {
    const queries = selectionQueries.current
    if (pendingFocus.current) return
    for (const id of queries.keys()) if (!selectedIdSet.has(id)) queries.delete(id)
    if (pageReady) {
      for (const photo of data.items) if (selectedIdSet.has(photo.id)) queries.set(photo.id, pageQuery)
    }
  }, [data.items, pageQuery, pageReady, selectedIdSet])
  useEffect(() => {
    if (!pageReady) return
    const byId = new Map(data.items.map(photo => [photo.id, photo]))
    const target = pendingFocus.current
    if (target && lastValidQuery !== null) {
      // 从详情删掉末页最后一张后，回到仍有图片的相邻页。
      setSearchParams(lastValidQuery, { replace: true })
      return
    }
    setSelectedPhotos(previous => {
      if (target) return data.restored
      if (!previous.length) return previous
      return previous.map(photo => byId.get(photo.id) ?? photo)
        .filter(photo => (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED')
          && (!favoritesOnly || photo.favorited))
    })
    if (!target || target.scope !== scope) return
    for (const { id, query } of target.selected) if (query) selectionQueries.current.set(id, query)
    pendingFocus.current = undefined
    const photo = byId.get(target.focusId) ?? data.items[Math.min(target.index, data.items.length - 1)]
    if (photo) focusPhotoCard(photo.id)
  }, [data.items, data.restored, favoritesOnly, lastValidQuery, pageReady, scope, setSearchParams])
  useEffect(() => {
    if (!selectedPhotos.length) setSelectionAnchor(null)
  }, [selectedPhotos.length])
  const canSelectPhoto = (photo: Photo) =>
    (canAddToProject || canDownload || canDelete || canTag)
    && (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED')
  const batchDownload = async () => {
    if (!selectedIds.length) return
    // 一个 ZIP 是一个任务，后端一次最多打包 200 张。拆成几个 ZIP 会让浏览器连弹好几次下载，
    // 悄悄只打前 200 张又会让人以为全下了——所以请用户先收窄。
    if (selectedIds.length > BATCH_REQUEST_LIMIT) {
      message.warning(`打包下载一次最多 ${BATCH_REQUEST_LIMIT} 张，当前选了 ${selectedIds.length} 张。`
        + '可以加一个拍摄日期或标签筛选，分几次下载。')
      return
    }
    const ids = selectedIds
    const started = await batchProgress.run(ids.length, options => preparePhotoBatchDownload(ids, options))
    if (started) setSelectedPhotos([])
  }
  const batchRemove = () => {
    if (!selectedIds.length) return
    modal.confirm({
      title: `批量删除 ${selectedIds.length} 张图片`,
      content: '删除后图片记录和存储对象将被清理；已采纳图片不能直接删除。',
      okText: '确认删除', okButtonProps: { danger: true }, cancelText: '取消',
      onOk: async () => {
        // 后端一次最多删 200 张，多了按批顺序发；中途失败时前面几批已经删掉了，如实告诉用户。
        const ids = selectedIds
        const { done, error } = await runInChunks(ids, batch =>
          api({ method: 'POST', url: '/photos/batch-delete', data: { photoIds: batch } }))
        const deleted = new Set(ids.slice(0, done))
        setSelectedPhotos(current => current.filter(photo => !deleted.has(photo.id)))
        if (error) {
          message.error(done
            ? `已删除 ${done} 张，其余 ${ids.length - done} 张没有删除：${error.message}`
            : error.message)
        } else {
          message.success('所选图片已删除')
        }
        await reload()
      },
    })
  }
  const applyTaggedPhotos = (result: TaggedPhoto[]) => {
    const byId = new Map(result.map(item => [String(item.id), item]))
    const retag = (photo: Photo) => {
      const tagged = byId.get(String(photo.id))
      return tagged ? { ...photo, tags: tagged.tags, version: tagged.version } : photo
    }
    setData(current => ({ ...current, items: current.items.map(retag) }))
    setSelectedPhotos(current => current.map(retag))
    setTagMode(null)
  }
  const isLinkedToProject = (photo: Photo, projectId: EntityId) =>
    photo.relatedProjects?.some(project => String(project.id) === String(projectId))
    || photo.relatedProjectIds?.some(id => String(id) === String(projectId))
    || false
  const closeProjectPicker = () => {
    setProjectPickerOpen(false)
    setSelectedProjectId(null)
    setProjectPickerPhotos([])
  }
  const openProjectPicker = (photos: Photo[]) => {
    if (!photos.length) return
    if (photos.some(photo => photo.status !== 'AVAILABLE')) {
      message.warning('项目相册仅接收可用图片，请取消选择已归档图片后重试')
      return
    }
    setProjectPickerPhotos(photos)
    setProjectFilters({ page: 1, keyword: '' })
    setSelectedProjectId(null)
    setProjectPickerOpen(true)
  }
  const addPhotosToProject = async () => {
    if (!projectPickerPhotos.length || !selectedProjectId) {
      message.warning('请选择一个选题项目')
      return
    }
    const project = activeProjects.items.find(item => String(item.id) === String(selectedProjectId))
    if (!project) {
      message.error('所选项目已不在当前列表中，请重新选择')
      setSelectedProjectId(null)
      return
    }
    const photos = projectPickerPhotos
    // 选题只收公共照片时先在这里说清楚，免得发出去才被整批拒绝。后端同样会拦。
    const nonPublic = project.publicPhotosOnly
      ? photos.filter(photo => !isPublicPhoto(photo.photographerName)).length : 0
    if (nonPublic) {
      message.warning(`“${project.title}”仅接收公共照片，所选图片中有 ${nonPublic} 张不是公共照片`)
      return
    }
    // 已经在这个选题里的不必再发；后端一次最多收 200 张，多了按批顺序发。
    const photoIds = photos.filter(photo => !isLinkedToProject(photo, project.id)).map(photo => photo.id)
    setProjectSaving(true)
    try {
      const { done, error } = await runInChunks(photoIds, batch => api({
        method: 'POST',
        url: `/projects/${project.id}/photos`,
        data: { photoIds: batch },
      }))
      if (error) {
        message.error(done
          ? `已添加 ${done} 张，其余 ${photoIds.length - done} 张没有添加：${error.message}`
          : error.message)
        if (done) await reload()
        return
      }
      setSelectedPhotos([])
      closeProjectPicker()
      message.success(`已将 ${photoIds.length} 张图片添加到选题项目“${project.title}”`)
      await reload()
    } catch (e) {
      message.error((e as Error).message)
    } finally {
      setProjectSaving(false)
    }
  }
  const clearSelection = () => setSelectedPhotos([])
  const selectionActions = [
    ...(canAddToProject ? [{ key: 'project', label: '添加到项目', icon: <FolderAddOutlined />,
      onClick: () => openProjectPicker(selectedPhotos) }] : []),
    ...(canTag ? [
      { key: 'add', label: '添加标签', icon: <TagsOutlined />, onClick: () => setTagMode('add') },
      { key: 'remove', label: '移除标签', icon: <MinusCircleOutlined />, onClick: () => setTagMode('remove') },
    ] : []),
    ...(canEditMetadata ? [{ key: 'edit', label: '编辑信息', icon: <EditOutlined />,
      onClick: () => setMetadataOpen(true) }] : []),
    ...(canDelete ? [{ key: 'delete', label: '删除', icon: <DeleteOutlined />, danger: true, onClick: batchRemove }] : []),
  ]
  return <>
    <PageTitle title={favoritesOnly ? '收藏图片' : '图片库'}
      extra={!favoritesOnly && canUpload && <>
        <Button icon={<InboxOutlined />} onClick={() => navigate('/photos/batch-upload')}>批量上传</Button>
        <Button type="primary" icon={<CloudUploadOutlined />} onClick={() => setUploadOpen(true)}>上传图片</Button>
      </>} />
    <Card className="filter-card library-filters">
      <div className="library-toolbar">
        <PhotoSearch setValue={setSearchText} filters={filters} favoritesOnly={favoritesOnly}
          onUpload={canUpload && !favoritesOnly ? () => setUploadOpen(true) : undefined}
          value={searchText} onChange={event => setSearchText(event.target.value)}
          onClear={() => {
            setSearchText('')
            if (filters.keyword) setFilters({ ...filters, page: 1, keyword: '' })
          }}
          onSearch={keyword => {
            setSearchText(keyword)
            setFilters({ ...filters, page: 1, keyword })
          }} />
        <Select aria-label="图片状态" value={filters.status} style={{ width: 128 }} options={[
          { value: 'AVAILABLE', label: '可用图片' }, { value: 'PROCESSING', label: '处理中' }, { value: 'ARCHIVED', label: '已归档' },
        ]} onChange={(status: PhotoLibraryStatus) => setFilters({ ...filters, page: 1, status })} />
        <Button icon={<FilterOutlined />} aria-expanded={moreFilters} onClick={() => setMoreFilters(!moreFilters)}>
          {moreFilters ? '收起筛选' : '更多筛选'}
          {!moreFilters && (filters.tags.length > 0 || filters.photographers.length > 0 || hasExtraLibraryFilters(filters)) && ' · 已筛选'}
        </Button>
        {filtersActive && <Button type="link" onClick={clearFilters}>清空筛选</Button>}
      </div>
      {moreFilters && <Space wrap className="library-extra">
        <TagSelect presets={recentTags} value={filters.tags}
          onChange={selectTags}
          placeholder="标签（回车添加）" style={{ width: 280 }} />
        {filters.tags.length > 1 && <Select value={filters.tagMatch ?? 'all'} style={{ width: 132 }}
          aria-label="多个标签的匹配方式" options={[
            { value: 'all', label: '同时包含' }, { value: 'any', label: '任意其一' },
          ]} onChange={(match: 'all' | 'any') => {
            const next = { ...filters, page: 1 }
            if (match === 'any') next.tagMatch = 'any'
            else delete next.tagMatch
            setFilters(next)
          }} />}
        {showPhotographerFilter && <Select mode="multiple" allowClear maxTagCount="responsive" optionFilterProp="label"
          style={{ width: 240 }} placeholder="按拍摄者筛选" loading={photographerNamesLoading}
          options={photographerOptions} value={filters.photographers}
          onChange={(photographers: string[]) => setFilters({
            ...filters, page: 1, photographers: normalizePhotographerFilter(photographers),
          })} />}
        <ResponsiveDateRange allowEmpty={[true, true]} placeholder={['拍摄日期起', '拍摄日期止']}
          value={[filters.takenFrom ? dayjs(filters.takenFrom) : null, filters.takenTo ? dayjs(filters.takenTo) : null]}
          onChange={values => setTakenRange(values?.[0]?.format('YYYY-MM-DD'), values?.[1]?.format('YYYY-MM-DD'))} />
        <Select value={filters.adopted ?? ''} style={{ width: 132 }} aria-label="被引状态" options={[
          { value: '', label: '被引不限' }, { value: 'yes', label: '已被引用' }, { value: 'no', label: '未被引用' },
        ]} onChange={(value: PhotoLibraryFlag | '') => setFlag('adopted', value)} />
        <Select value={filters.inProject ?? ''} style={{ width: 140 }} aria-label="是否进过选题" options={[
          { value: '', label: '选题不限' }, { value: 'yes', label: '已进选题' }, { value: 'no', label: '未进任何选题' },
        ]} onChange={(value: PhotoLibraryFlag | '') => setFlag('inProject', value)} />
      </Space>}
      {moreFilters && <RecentTagChips scope={tagHistoryScope} selected={filters.tags} onChange={setTagFilters}
        onClear={rerenderTagHistory} />}
      <div className="library-selection-bar">
        <Typography.Text type="secondary" role="status">
          {loading ? '正在更新图片…' : error ? '图片未更新' : filtersActive ? `筛选结果 · ${data.total} 张` : `共 ${data.total} 张`}
        </Typography.Text>
        {(canAddToProject || canDownload || canDelete || canTag)
          && (filters.status === 'AVAILABLE' || filters.status === 'ARCHIVED') && <Space size={4} wrap>
          {pageReady && data.total > filters.pageSize && <Button type="link" size="small" loading={selectingAll}
            onClick={() => void selectAllFiltered()}>
            {filtersActive ? '全选筛选结果' : '全选'}（{Math.min(data.total, MAX_LIBRARY_SELECTION)}）
          </Button>}
          <Button type="link" size="small" disabled={!pageReady || !data.items.length || selectingAll}
            onClick={selectCurrentPage}>全选本页</Button>
          <Button type="link" size="small" disabled={!pageReady || !data.items.length || selectingAll}
            onClick={invertCurrentPage}>反选本页</Button>
        </Space>}
      </div>
    </Card>
    <DataState loading={loading} fallback={<PhotoGridPlaceholder library />} error={error} empty={!data.items.length} onRetry={reload}
      emptyText={searchLabel
        ? `没有匹配 ${searchLabel} 的图片`
        : favoritesOnly ? '还没有收藏任何图片'
          : filters.status === 'AVAILABLE' ? '图库里还没有可用图片' : '这个状态下没有图片'}
      emptyHint={searchLabel ? '调整或清空筛选条件。' : favoritesOnly ? '点图片上的星标即可收藏。'
        : filters.status === 'AVAILABLE' ? '图片处理完成后会显示在这里。' : '请选择其他状态。'}>
      <Row gutter={[16, 20]} className="photo-grid library-grid">
        {data.items.map(photo => {
          const isSelected = selectedIdSet.has(photo.id)
          return <Col xs={24} sm={12} lg={8} xxl={6} key={photo.id} data-photo-id={photo.id}>
          <Card className={`photo-card${isSelected ? ' photo-card-selected' : ''}`} hoverable cover={<div
            className="photo-cover" role="button" tabIndex={0}
            {...hoverPlayback.bind(String(photo.id), !!photo.animated && !!photo.animationUrl)}
            aria-pressed={isSelected}
            aria-label={`${canSelectPhoto(photo) ? '选择' : '查看'}图片：${photo.title || photo.id}`}
            title={canSelectPhoto(photo) ? photoCardHint(shortcuts, '在新标签页查看详情') : '在新标签页查看图片详情'}
            onClick={event => {
              if (!canSelectPhoto(photo)) {
                if (event.detail <= 1) showDetail(photo)
                return
              }
              if (event.shiftKey) {
                event.preventDefault()
                selectRangeTo(photo.id)
                return
              }
              queuePhotoSelect(photo)
            }}
            onDoubleClick={event => {
              event.preventDefault()
              if (canSelectPhoto(photo)) openPhotoDetail(photo)
            }}
            onKeyDown={event => {
              if (event.target !== event.currentTarget) return
              // 键盘没有双击：「打开」键进详情，「选择」键勾选（Shift 连选），键位由用户设置。
              const action = matchPhotoCardShortcut(event, shortcuts)
              if (!action) return
              event.preventDefault()
              if (action === 'open' || !canSelectPhoto(photo)) {
                if (!event.repeat) showDetail(photo)
              } else if (event.shiftKey) {
                selectRangeTo(photo.id)
              } else {
                toggleSelected(photo, !isSelected)
              }
            }}>
            {/* 取不回来时先向后端重取一次签名地址（见 src/previewRetry.ts），
                仍然取不回来才让占位图顶上；裸 <img> 让 loading="lazy" 真正生效。 */}
            {photo.thumbnailUrl ? <PreviewPhotoImg
              src={photo.thumbnailUrl} alt={photo.title}
              refresh={() => refreshPhotoPreviewUrl(photo.id)}
              fallback={pickPlaceholderImage(placeholderImages, photo.id)} />
              : <PhotoPlaceholder seed={photo.id}>
                <span>{photo.title?.slice(0, 1) || '图'}</span>
              </PhotoPlaceholder>}
            {photo.animated && <AnimatedHoverLayer src={photo.animationUrl} alt={photo.title}
              playing={hoverPlayback.playingKey === String(photo.id)} />}
            <div className="photo-overlay" onClick={event => event.stopPropagation()}
              onDoubleClick={event => event.stopPropagation()}
              onKeyDown={event => event.stopPropagation()}>
              {(canAddToProject || canDownload || canDelete || canTag) && (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED') && <Checkbox
                className="photo-select-checkbox"
                checked={isSelected}
                disabled={selectingAll || (selectedIds.length >= MAX_LIBRARY_SELECTION && !isSelected)}
                onClick={event => event.stopPropagation()}
                onChange={event => toggleSelected(photo, event.target.checked)}
                aria-label={`选择图片 ${photo.title || photo.id}`} />}
              <Space size={8} className="photo-card-actions">
                {/* 触屏上没有可靠的双击，单击又用来选图，详情得有个看得见的入口。 */}
                {canSelectPhoto(photo) && <Button className="photo-view-button" shape="circle" icon={<EyeOutlined />}
                  aria-label={`查看图片详情 ${photo.title || photo.id}`} title="在新标签页查看详情"
                  onClick={event => {
                    event.stopPropagation()
                    if (event.detail <= 1) showDetail(photo)
                  }}
                  onKeyDown={event => event.stopPropagation()} />}
                <Button className={`photo-favorite-button${photo.favorited ? ' is-favorited' : ''}`}
                  shape="circle" icon={photo.favorited ? <StarFilled /> : <StarOutlined />}
                  loading={favoriteUpdatingIds.has(photo.id)} aria-pressed={photo.favorited}
                  aria-label={`${photo.favorited ? '取消收藏' : '收藏'}图片 ${photo.title || photo.id}`}
                  title={photo.favorited ? '取消收藏' : '收藏图片'}
                  onClick={event => { event.stopPropagation(); void toggleFavorite(photo) }}
                  onKeyDown={event => event.stopPropagation()} />
                {canDownload && <Button className="photo-download-button" shape="circle" icon={<DownloadOutlined />}
                  aria-label={`下载图片 ${photo.title || photo.id}`} title="下载图片"
                  onClick={event => { event.stopPropagation(); void download(photo) }}
                  onKeyDown={event => event.stopPropagation()} />}
              </Space>
            </div>
            <div className="photo-badges"><Space size={4}>{photo.status !== 'AVAILABLE' && <PhotoStatusTag photo={photo} />}
              {!!photo.adoptionCount && <Tag color="gold">已采纳 × {photo.adoptionCount}</Tag>}
            </Space></div>
          </div>}>
            <PhotoCardTitle title={photo.title} />
            {!!photo.tags?.length && <div className="library-tags">{photo.tags.slice(0, 3).map(tag =>
              <button key={tag} title={tag} onClick={() => { selectTags([tag]); setMoreFilters(true) }}>{tag}</button>)}</div>}
            <div className="photo-meta">
              <span>{photo.photographerName}</span>
              <time dateTime={photo.takenAt}>{dayjs(photo.takenAt).format('YYYY.MM.DD')}</time>
            </div>
          </Card>
        </Col>
        })}
      </Row>
      {/* 勾选是跨页累加的（selectedPhotos 按图片本身存着），翻页和改每页张数都不清空。 */}
      <ListPagination page={filters.page} pageSize={filters.pageSize} total={data.total}
        sizes={PHOTO_LIBRARY_PAGE_SIZES} showTotal={total => `共 ${total} 张`}
        onChange={(page, pageSize) => setFilters(turnPage(filters, page, pageSize))} />
    </DataState>
    <Modal title="上传单张图片" width={680} open={uploadOpen} onCancel={() => { if (!uploading) setUploadOpen(false) }} onOk={submitUpload}
      okText="开始上传" confirmLoading={uploading} destroyOnHidden
      mask={{ closable: !uploading }} closable={!uploading} cancelButtonProps={{ disabled: uploading }}>
      <Form form={uploadForm} layout="vertical" requiredMark={false}>
        <Form.Item name="file" valuePropName="fileList" getValueFromEvent={e => e.fileList} rules={[{ required: true, message: '请选择图片' }]}>
          <Upload.Dragger accept={GALLERY_ACCEPT} maxCount={1} beforeUpload={async file => {
            if (file.size > uploadLimits.PHOTO_IMAGE_MAX_BYTES) {
              message.error(`单张图片不得超过 ${describeBytes(uploadLimits.PHOTO_IMAGE_MAX_BYTES)}`)
              return Upload.LIST_IGNORE
            }
            uploadForm.setFieldValue('title', photoTitleFromFileName(file.name))
            const takenAt = await readTakenAt(file)
            if (takenAt) {
              uploadForm.setFieldsValue({ takenAt })
              message.info('已根据照片 EXIF 自动填入拍摄时间')
            } else {
              message.warning('未能识别照片拍摄时间，请手动选择')
            }
            return false
          }}>
            <p className="ant-upload-drag-icon"><InboxOutlined /></p>
            <p className="ant-upload-text">拖入图片或点击选择</p>
            <p className="ant-upload-hint">JPG、PNG、GIF、RAW · RAW 由服务器转为 JPEG · 最大 {describeBytes(uploadLimits.PHOTO_IMAGE_MAX_BYTES)} · 动图原样保存</p>
          </Upload.Dragger>
        </Form.Item>
        <Row gutter={16}><Col span={12}><Form.Item label="图片标题" name="title" rules={[{ required: true }]}><Input /></Form.Item></Col>
          <Col span={12}><Form.Item label="拍摄时间" name="takenAt" rules={[{ required: true }]}><DatePicker showTime style={{ width: '100%' }} /></Form.Item></Col></Row>
        <Form.Item name="publicPhoto" valuePropName="checked"
          extra={uploadPublicPhoto ? PUBLIC_PHOTO_HINT : undefined}>
          <Checkbox>作为公共照片上传</Checkbox>
        </Form.Item>
        {!uploadPublicPhoto && (
          <Form.Item label="拍摄者" name="photographerContactId" extra={PUBLIC_PHOTO_HINT}
            rules={[{ required: true, message: '请从通讯录选择拍摄者，或勾选「作为公共照片上传」' }]}>
            <Select showSearch optionFilterProp="label" loading={photographersLoading}
              placeholder={photographers.length ? '按姓名或学号选择' : '通讯录为空，可勾选「作为公共照片上传」或到「通讯录」页添加成员'}
              notFoundContent={photographersLoading ? '正在加载通讯录…' : '通讯录中没有可用成员'}
              options={withPublicPhotographer(photographers)} />
          </Form.Item>
        )}
        <Form.Item label="标签" name="tags" rules={tagRules}><TagSelect /></Form.Item>
        <Form.Item label="图片说明" name="description"><Input.TextArea rows={3} /></Form.Item>
      </Form>
      {uploadPhase && <div style={{ marginTop: 4 }}>
        <Progress percent={uploadPhase === 'uploading' ? uploadPercent : 100} status="active" />
        <Typography.Text type="secondary">
          {uploadPhase === 'uploading'
            ? `正在上传到对象存储… ${uploadPercent}%`
            : '正在生成成品图与缩略图…'}
        </Typography.Text>
      </div>}
    </Modal>
    {canEditMetadata && <BatchMetadataModal open={metadataOpen} photos={selectedPhotos}
      onClose={() => setMetadataOpen(false)}
      onDone={() => {
        // 勾选保留：改完信息常常接着打标签或加入选题。拍摄者候选也要重取，新名字才筛得到。
        setMetadataOpen(false)
        void reload()
        void reloadPhotographerNames()
      }} />}
    <BatchTagModal mode={tagMode} photos={selectedPhotos}
      onClose={() => setTagMode(null)} onDone={applyTaggedPhotos} />
    <Modal title={projectPickerPhotos.length > 1 ? '批量添加图片到选题项目' : '添加图片到选题项目'}
      width={760} open={projectPickerOpen}
      onCancel={() => { if (!projectSaving) closeProjectPicker() }}
      onOk={() => void addPhotosToProject()}
      okText="添加到所选项目" okButtonProps={{ disabled: !selectedProjectId }}
      confirmLoading={projectSaving} mask={{ closable: !projectSaving }} closable={!projectSaving}
      cancelButtonProps={{ disabled: projectSaving }} destroyOnHidden>
      <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
          将所选 {projectPickerPhotos.length} 张图片加入一个进行中的选题项目。添加后图片只会进入项目相册，
          不会自动标记为采纳。
        </Typography.Paragraph>
        <Input.Search allowClear placeholder="搜索项目名称或说明" style={{ maxWidth: 420 }}
          onSearch={keyword => {
            setSelectedProjectId(null)
            setProjectFilters({ page: 1, keyword })
          }} />
        {projectsError && <Typography.Text type="danger">项目加载失败：{projectsError}</Typography.Text>}
        <Suspense fallback={<div style={{ padding: '24px 0', textAlign: 'center' }}>正在加载项目列表…</div>}>
          {projectPickerOpen && (
            <ProjectPickerTable
              loading={projectsLoading}
              error={projectsError}
              data={activeProjects}
              photos={projectPickerPhotos}
              selectedProjectId={selectedProjectId}
              showPublicOnlyTag
              onSelectProject={setSelectedProjectId}
              onPageChange={page => {
                setSelectedProjectId(null)
                setProjectFilters(current => ({ ...current, page }))
              }}
            />
          )}
        </Suspense>
      </Space>
    </Modal>
    {batchProgress.modal}
    {!!selectedIds.length && (
      <div className="photo-selection-dock liquid-glass-host" role="region" aria-label="已选图片快捷操作">
        <LiquidGlassSurface
          preset="floatingDock"
          snapshot=".app-shell-main"
          refreshKey={location.search}
        />
        <div className="photo-selection-dock-inner" data-liquid-ignore="">
          <span className="photo-selection-dock-count" role="status">
            {pageReady && selectedHere === selectedIds.length ? '本页已选' : '已选'} <strong>{selectedIds.length}</strong> 张
            {pageReady && selectedHere < selectedIds.length && <small>
              本页 {selectedHere} 张 · 其他页或筛选外 {selectedIds.length - selectedHere} 张
            </small>}
          </span>
          <Space size={8} wrap>
            <PhotoSelectionActions actions={selectionActions} />
            {canDownload && <Button size="small" type="primary" icon={<DownloadOutlined />}
              loading={batchDownloading} onClick={() => void batchDownload()}>打包下载</Button>}
            <Button size="small" type="text" onClick={clearSelection}>清空</Button>
          </Space>
        </div>
      </div>
    )}
  </>
}
