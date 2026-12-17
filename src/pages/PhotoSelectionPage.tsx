import {
  App, Alert, Breadcrumb, Button, Empty, Input, Progress, Segmented, Space, Spin, Tag, Tooltip, Typography,
} from 'antd'
import {
  AppstoreOutlined, ArrowLeftOutlined, BlockOutlined, CheckCircleOutlined, CloseOutlined, CompressOutlined,
  ExpandOutlined, FullscreenOutlined, LeftOutlined, PictureOutlined, RightOutlined, ScissorOutlined, StopOutlined,
} from '@ant-design/icons'
import { lazy, memo, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { useNavigate, useParams } from 'react-router-dom'
import dayjs from 'dayjs'
import { api } from '../api'
import type { PageData, PhotoEditTicket, Photo, Project, SelectionPhoto, TaggedPhoto } from '../types'
import { DataState } from '../components'
import { useLoad, useRefreshOnResume } from '../hooks'
import { PreviewPhotoImg } from '../PreviewPhoto'
import { DEPRECATED_TAG, DEPRECATED_TAG_LABEL, isDeprecated } from '../photoTags'
import { uploadToObjectStorage } from '../storageUpload'
import { sha256Hex, type EditState } from '../photoEdit'
import { useSelectionFocus } from '../selectionFocus'

const PhotoCropEditor = lazy(() => import('../PhotoCropEditor'))
const ZoomableImage = lazy(() => import('../ZoomableImage'))

/** 一次取回的张数。活动选题动辄几千张，整批拉回来会让首屏等到天荒地老。 */
const PAGE_SIZE = 120
/** 浏览到离末尾这么近就自动续上一页，翻图的人不该感觉到分页存在。 */
const PREFETCH_MARGIN = 20

type QualityMode = 'preview' | 'original'
/**
 * 两种看片视角，选片人随时切换（issue #94 追加）：
 * `single` 是逐张过（左边缩略图列 + 右边大图），`grid` 是整墙小图一次扫过去。
 * 两边共用同一个「当前这张」和同一套标签操作，切换视角不会丢掉进度。
 */
type ViewMode = 'single' | 'grid'
type SelectionFilter = 'ALL' | 'PENDING' | 'PICKED' | 'DROPPED'

const filterOptions: { value: SelectionFilter; label: string }[] = [
  { value: 'ALL', label: '全部' },
  { value: 'PENDING', label: '待处理' },
  { value: 'PICKED', label: '已选中' },
  { value: 'DROPPED', label: DEPRECATED_TAG_LABEL },
]

function matchesFilter(photo: SelectionPhoto, filter: SelectionFilter) {
  const dropped = isDeprecated(photo.tags)
  const picked = photo.tags.some(tag => tag.toLowerCase() !== DEPRECATED_TAG)
  if (filter === 'DROPPED') return dropped
  if (filter === 'PICKED') return picked && !dropped
  if (filter === 'PENDING') return !dropped && !picked
  return true
}

const SelectionThumb = memo(function SelectionThumb({
  photo, index, current, quality, onSelect, onOpenSingle, onRefreshImageUrl,
}: {
  photo: SelectionPhoto
  index: number
  current: boolean
  quality: QualityMode
  onSelect: (id: string) => void
  onOpenSingle: (id: string) => void
  onRefreshImageUrl: (id: string) => Promise<string | undefined>
}) {
  const dropped = isDeprecated(photo.tags)
  const src = quality === 'original' ? photo.imageUrl : photo.thumbnailUrl
  const photoId = String(photo.id)
  return <button type="button" data-photo-id={photo.id}
    className={`selection-thumb${current ? ' is-current' : ''}${dropped ? ' is-dropped' : ''}`}
    onClick={() => onSelect(photoId)}
    onDoubleClick={() => onOpenSingle(photoId)}
    aria-current={current ? 'true' : undefined}
    aria-label={`第 ${index + 1} 张：${photo.title || '未命名图片'}`}>
    {src
      ? <PreviewPhotoImg src={src} alt={photo.title || '选片图片'} loading="lazy" decoding="async"
          refresh={() => onRefreshImageUrl(photoId)} />
      : <span className="selection-thumb-empty">无预览</span>}
    <span className="selection-thumb-index">{index + 1}</span>
    {!!photo.tags.length && <span className="selection-thumb-mark">
      {dropped ? <StopOutlined /> : <CheckCircleOutlined />}
    </span>}
  </button>
})

/**
 * 选题的选片工作台（issue #94；创作选题也用这一页，只是结束时不清理图片）。
 *
 * 布局照着需求给的草图：外壳的侧边栏和顶栏照旧，内容区左边一列缩略图、
 * 右边是真正干活的地方——大图加打标签。当前这张在左列里用深色标出来。
 *
 * ## 大图和小图
 * 「画质」开关同时管左列和大图区：`preview` 使用压缩预览（省流量，
 * 翻图快），`original` 直接渲染成品图，也就是选片要看的那张原图。默认是预览，
 * 因为 issue 自己就提了原图会吃流量；真要判虚焦、看细节时再切过去。
 * 左列的图一律 `loading="lazy"`，切到原图也只有屏幕上那几张会真的下载。
 *
 * ## 为什么不用图库那套接口
 * 选片人常常连 `PHOTO_VIEW` 都没有——他不上传也不管需求，只判「这张能不能用」。
 * 这一页的每条请求都走 `/projects/{id}/selection/**`，凭据是 `project_selector`
 * 里的那一行。详见后端 `ProjectSelectionController`。
 */
export default function PhotoSelectionPage() {
  const { projectId = '' } = useParams()
  const navigate = useNavigate()
  const { message } = App.useApp()
  const [photos, setPhotos] = useState<SelectionPhoto[]>([])
  const [total, setTotal] = useState(0)
  const [loadedPages, setLoadedPages] = useState(0)
  const [loadingMore, setLoadingMore] = useState(false)
  const [activeId, setActiveId] = useState<string | null>(null)
  const [filter, setFilter] = useState<SelectionFilter>('ALL')
  const [quality, setQuality] = useState<QualityMode>('preview')
  const [view, setView] = useState<ViewMode>('single')
  const [editing, setEditing] = useState(false)
  const [savingEdit, setSavingEdit] = useState(false)
  const [taggingId, setTaggingId] = useState<string | null>(null)
  // 弹窗选图：把大图铺满整个浏览器窗口，外壳的侧边栏、顶栏和页头都让开。
  const [focusRequested, setFocusOpen] = useState(false)
  const focusRef = useRef<HTMLDivElement>(null)
  const focusStripRef = useRef<HTMLDivElement>(null)
  // 两种视角各有一个滚动容器，但「把当前这张滚进可视范围」是同一件事，
  // 所以 ref 挂在当下渲染的那一个上。
  const browserRef = useRef<HTMLDivElement>(null)
  // loader 要读「已经加载到第几页」，但它不能把 loadedPages 列进依赖——那会让
  // 每加载一页都整页重取一次。用 ref 取当前值。
  const loadedPagesRef = useRef(0)
  loadedPagesRef.current = loadedPages

  const { data: project, loading, error, reload, refresh } = useLoad(
    async () => {
      // 重取已经加载过的那几页，而不是退回第一页：`useRefreshOnResume` 会在页面切回
      // 前台时静默跑这个 loader（为的是换一批新的签名地址），而选片的人可能已经翻到
      // 第 400 张——把他扔回第 1 张，比过期的图片地址更让人火大。
      // 首屏将选题详情与第 1 页并行发起，恢复多页时并发重取，避免串行瀑布流。
      const pages = Math.max(1, loadedPagesRef.current)
      const [detail, ...pageResults] = await Promise.all([
        api<Project>({ url: `/projects/${projectId}` }),
        ...Array.from({ length: pages }, (_, idx) => api<PageData<SelectionPhoto>>({
          url: `/projects/${projectId}/selection/photos`,
          params: { page: idx + 1, pageSize: PAGE_SIZE },
        })),
      ])
      const seen = new Set<string>()
      const loaded: SelectionPhoto[] = []
      let latestTotal = 0
      for (const result of pageResults) {
        latestTotal = result.total
        for (const item of result.items) {
          const key = String(item.id)
          if (seen.has(key)) continue
          seen.add(key)
          loaded.push(item)
        }
        if (loaded.length >= result.total) break
      }
      setPhotos(loaded)
      setTotal(latestTotal)
      setLoadedPages(pages)
      setActiveId(current => (current && loaded.some(item => String(item.id) === String(current)))
        ? current : (loaded[0]?.id as string ?? null))
      return detail
    },
    null as Project | null,
    [projectId],
  )
  useRefreshOnResume(refresh)

  const loadMore = useCallback(async () => {
    if (loadingMore || photos.length >= total) return
    setLoadingMore(true)
    try {
      const next = await api<PageData<SelectionPhoto>>({
        url: `/projects/${projectId}/selection/photos`,
        params: { page: loadedPages + 1, pageSize: PAGE_SIZE },
      })
      // 期间可能有人删了图，服务端分页会错位，按 id 去重比「相信页码」可靠。
      setPhotos(current => {
        const seen = new Set(current.map(item => String(item.id)))
        return [...current, ...next.items.filter(item => !seen.has(String(item.id)))]
      })
      setTotal(next.total)
      setLoadedPages(page => page + 1)
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setLoadingMore(false)
    }
  }, [loadedPages, loadingMore, message, photos.length, projectId, total])

  const visible = useMemo(() => photos.filter(photo => matchesFilter(photo, filter)), [photos, filter])
  const activeIndex = visible.findIndex(photo => String(photo.id) === String(activeId))
  const active = activeIndex >= 0 ? visible[activeIndex] : visible[0]
  // 「待处理」筛选下把最后一张也打完标签，列表就空了——弹窗没有图可看，直接让位回页面。
  const focusOpen = focusRequested && !!active
  // 每次渲染都新建一个数组会让键盘监听的 effect 反复重挂（每次按键都重绑一遍）。
  const isEvent = project?.type === 'EVENT'
  // 创作选题没有预设时不限标签：可选的那一排就是相册里已经用过的标签（按首次出现的顺序），
  // 数字键照样能套用。活动选题仍然只能从预设里挑。
  const usedTags = useMemo(() => {
    const seen = new Set<string>()
    for (const photo of photos) {
      for (const tag of photo.tags) if (!isDeprecated([tag])) seen.add(tag)
    }
    return [...seen]
  }, [photos])
  const freeTagging = !!project && !isEvent && !project.tags?.length
  const presetTags = useMemo(
    () => freeTagging ? usedTags : project?.tags || [],
    [freeTagging, project?.tags, usedTags])
  const [newTag, setNewTag] = useState('')
  const selectionStats = useMemo(() => {
    let decidedCount = 0
    let pendingCount = 0
    let pickedCount = 0
    let droppedCount = 0
    for (const photo of photos) {
      if (photo.tags.length > 0) decidedCount += 1
      const dropped = isDeprecated(photo.tags)
      const picked = photo.tags.some(tag => tag.toLowerCase() !== DEPRECATED_TAG)
      if (dropped) droppedCount += 1
      else if (picked) pickedCount += 1
      else pendingCount += 1
    }
    return {
      decided: decidedCount,
      counts: { ALL: photos.length, PENDING: pendingCount, PICKED: pickedCount, DROPPED: droppedCount },
    }
  }, [photos])
  const decided = selectionStats.decided

  // 翻到接近末尾就把下一页续上，不用用户自己去点「加载更多」。
  useEffect(() => {
    if (activeIndex >= 0 && activeIndex >= visible.length - PREFETCH_MARGIN) void loadMore()
  }, [activeIndex, visible.length, loadMore])

  // 当前这张要始终留在左列可视范围内，否则用键盘翻几张之后就看不见自己在哪了。
  // 弹窗底部那条缩略图同理；两处都用 nearest，不会把外层页面也带着滚。
  useEffect(() => {
    if (!active) return
    for (const container of [browserRef.current, focusStripRef.current]) {
      container
        ?.querySelector(`[data-photo-id="${active.id}"]`)
        ?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
    }
  }, [active, view, focusOpen])

  const { browserFullscreen, toggleBrowserFullscreen, exitBrowserFullscreen } =
    useSelectionFocus(focusOpen, focusRef)

  const closeFocus = useCallback(() => {
    setFocusOpen(false)
    exitBrowserFullscreen()
  }, [exitBrowserFullscreen])

  const step = useCallback((delta: number) => {
    if (!visible.length) return
    const current = visible.findIndex(photo => String(photo.id) === String(activeId))
    const next = Math.min(visible.length - 1, Math.max(0, (current < 0 ? 0 : current) + delta))
    setActiveId(visible[next].id as string)
  }, [activeId, visible])

  const applyTagged = (result: TaggedPhoto[]) => {
    const byId = new Map(result.map(item => [String(item.id), item]))
    setPhotos(current => current.map(photo => {
      const tagged = byId.get(String(photo.id))
      return tagged ? { ...photo, tags: tagged.tags, version: tagged.version } : photo
    }))
  }

  const toggleTag = useCallback(async (photo: SelectionPhoto, tag: string) => {
    const present = photo.tags.some(value => value === tag)
    setTaggingId(photo.id as string)
    try {
      applyTagged(await api<TaggedPhoto[]>({
        method: 'POST',
        url: `/projects/${projectId}/selection/tags`,
        data: {
          photoIds: [photo.id],
          addTags: present ? [] : [tag],
          removeTags: present ? [tag] : [],
        },
      }))
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setTaggingId(null)
    }
  }, [message, projectId])

  // 键盘优先：选片是几千张的重复动作，每张都去点按钮会把手点废。
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (editing) return
      const target = event.target as HTMLElement | null
      if (target && /^(INPUT|TEXTAREA|SELECT)$/.test(target.tagName)) return
      if (event.metaKey || event.ctrlKey || event.altKey) return
      if (event.key === 'Escape' && focusOpen) { event.preventDefault(); closeFocus(); return }
      if ((event.key === 'f' || event.key === 'F') && visible.length) {
        event.preventDefault()
        if (focusOpen) closeFocus()
        else setFocusOpen(true)
        return
      }
      if (event.key === 'ArrowLeft') { event.preventDefault(); step(-1); return }
      if (event.key === 'ArrowRight') { event.preventDefault(); step(1); return }
      if (!active) return
      if (event.key === ' ') {
        event.preventDefault()
        void toggleTag(active, DEPRECATED_TAG)
        return
      }
      const digit = Number.parseInt(event.key, 10)
      if (digit >= 1 && digit <= 9 && presetTags[digit - 1]) {
        event.preventDefault()
        void toggleTag(active, presetTags[digit - 1])
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [active, closeFocus, editing, focusOpen, presetTags, step, toggleTag, visible.length])

  const saveEdit = async (blob: Blob, edits: EditState) => {
    if (!active) return
    setSavingEdit(true)
    try {
      const contentType = active.contentType === 'image/png' ? 'image/png' : 'image/jpeg'
      const file = new File([blob], active.contentType === 'image/png' ? 'edited.png' : 'edited.jpg',
        { type: contentType })
      const ticket = await api<PhotoEditTicket>({
        method: 'POST',
        url: `/projects/${projectId}/selection/photos/${active.id}/edit-tickets`,
        data: { contentType, size: file.size },
      })
      await uploadToObjectStorage(ticket, file)
      const saved = await api<Photo>({
        method: 'POST',
        url: `/projects/${projectId}/selection/photos/${active.id}/apply-edit`,
        data: {
          sourceObjectKey: ticket.sourceObjectKey,
          contentType,
          size: file.size,
          sha256: await sha256Hex(file),
          transform: { rotation: edits.rotation, ...edits.crop },
        },
      })
      // 成品图换了对象 key，旧的那条签名地址已经指向被删掉的对象，必须换一条新的。
      const fresh = await api<{ downloadUrl: string }>({
        url: `/projects/${projectId}/selection/photos/${active.id}/image-url`,
      })
      setPhotos(current => current.map(photo => photo.id === active.id ? {
        ...photo,
        tags: saved.tags,
        width: saved.width,
        height: saved.height,
        size: saved.size,
        contentType: saved.contentType,
        thumbnailUrl: saved.thumbnailUrl,
        imageUrl: fresh.downloadUrl,
        version: saved.version,
      } : photo))
      setEditing(false)
      message.success('已用编辑后的图片替换原图')
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setSavingEdit(false)
    }
  }

  const refreshImageUrl = useCallback(async (photoId: string) => {
    const fresh = await api<{ downloadUrl: string }>({
      url: `/projects/${projectId}/selection/photos/${photoId}/image-url`,
    })
    setPhotos(current => current.map(photo => photo.id === photoId
      ? { ...photo, imageUrl: fresh.downloadUrl } : photo))
    return fresh.downloadUrl
  }, [projectId])

  const selectThumb = useCallback((id: string) => setActiveId(id), [])
  const openThumbSingle = useCallback((id: string) => {
    setActiveId(id)
    setView('single')
  }, [])

  const stageSrc = active ? (quality === 'original' ? active.imageUrl : active.thumbnailUrl) : undefined
  const editable = project?.status === 'ACTIVE'

  /*
    缩略图在「逐张」的左列和「网格」里长得不一样（尺寸、排布由 CSS 决定），
    但行为完全一致：点一下选中、双击进逐张细看、当前这张描深色边、
    打过标签的角上挂个记号。独立 memo 组件确保翻图只重渲染新旧两张。
  */
  const renderThumb = (photo: SelectionPhoto, index: number) => (
    <SelectionThumb
      key={photo.id}
      photo={photo}
      index={index}
      current={!!active && String(photo.id) === String(active.id)}
      quality={quality}
      onSelect={selectThumb}
      onOpenSingle={openThumbSingle}
      onRefreshImageUrl={refreshImageUrl}
    />
  )

  const renderTagRow = (photo: SelectionPhoto) => <>
    <div className="selection-tag-row">
      <Typography.Text type="secondary">标签</Typography.Text>
      {presetTags.map((tag, index) => <Tag.CheckableTag key={tag}
        checked={photo.tags.includes(tag)}
        onChange={() => { if (editable) void toggleTag(photo, tag) }}>
        {tag}<span className="selection-tag-key">{index < 9 ? index + 1 : ''}</span>
      </Tag.CheckableTag>)}
      {!presetTags.length && !freeTagging && <Typography.Text type="secondary">
        这个选题还没有预设标签，请让选题负责人在选题里先定义一组</Typography.Text>}
      {/* 创作选题没有预设时不限标签（与相册里批量打标签同一条规则），用过的标签之外还能直接输入新的。 */}
      {freeTagging && <Input size="small" className="selection-tag-input" placeholder="输入新标签，回车添加"
        maxLength={50} disabled={!editable} value={newTag}
        onChange={event => setNewTag(event.target.value)}
        onKeyDown={event => event.stopPropagation()}
        onPressEnter={() => {
          const tag = newTag.trim()
          if (!tag || !editable) return
          setNewTag('')
          if (!photo.tags.includes(tag)) void toggleTag(photo, tag)
        }} />}
      <Tag.CheckableTag checked={isDeprecated(photo.tags)}
        className="selection-tag-deprecated"
        onChange={() => { if (editable) void toggleTag(photo, DEPRECATED_TAG) }}>
        <StopOutlined /> {DEPRECATED_TAG_LABEL}<span className="selection-tag-key">空格</span>
      </Tag.CheckableTag>
      {taggingId === photo.id && <Spin size="small" />}
    </div>
    {isDeprecated(photo.tags) && (isEvent
      ? <Alert type="warning" showIcon
          message={`标记为${DEPRECATED_TAG_LABEL}的图片会在选题完成、负责人确认后从图库和对象存储中删除`} />
      : <Alert type="info" showIcon
          message={`创作选题结束时不会删除任何图片，${DEPRECATED_TAG_LABEL}只是一个标记`} />)}
  </>

  const qualitySwitch = <Tooltip title="原图按成品图渲染，适合检查细节；压缩预览更省流量">
    <Segmented<QualityMode> value={quality} onChange={setQuality} options={[
      { value: 'preview', label: '小图（预览）', icon: <CheckCircleOutlined /> },
      { value: 'original', label: '大图（原图）', icon: <ExpandOutlined /> },
    ]} />
  </Tooltip>

  const stageImage = (photo: SelectionPhoto) => stageSrc
    ? <Suspense fallback={<div className="empty-state">正在加载图片…</div>}>
      <ZoomableImage src={stageSrc} alt={photo.title || '选片图片'}
        refresh={() => refreshImageUrl(photo.id as string)}
        resetKey={`${photo.id}-${quality}`}
        previewHint={quality === 'preview'
          ? '当前是压缩预览，检查像素级细节请切到「大图（原图）」'
          : undefined} />
    </Suspense>
    : <Empty description="这张图片暂时没有可展示的画面" />

  /*
    弹窗选图（「大图区太小」的反馈）：用 portal 挂到 body 上、fixed 铺满整个视口，
    外壳的侧边栏、顶栏、页头统统盖住，大图拿到几乎整块屏幕，底下留一条标签和一条缩略图。
    它和页面共用同一个「当前这张」、同一套标签操作和键盘快捷键，所以关掉弹窗回到页面时
    进度原样还在。弹窗开着的时候页面那边不渲染大图——ZoomableImage 在 window 上挂了
    0 / + / - 的快捷键，两份同时在场会各缩放各的。
  */
  const focusWindow = focusOpen && active && createPortal(
    <div className="selection-focus" ref={focusRef} tabIndex={-1} role="dialog" aria-modal="true"
      aria-label={`弹窗选图：${project?.title ?? ''}`}>
      <header className="selection-focus-bar">
        <div className="selection-focus-title">
          <span className="selection-focus-count">
            {activeIndex + 1} / {visible.length}{photos.length < total ? '+' : ''}
          </span>
          <strong>{active.title || '未命名图片'}</strong>
          <Typography.Text type="secondary">
            {active.photographerName} · {dayjs(active.takenAt).format('YYYY-MM-DD HH:mm')}
            {active.width && active.height ? ` · ${active.width}×${active.height}` : ''}
          </Typography.Text>
        </div>
        <Space wrap>
          {qualitySwitch}
          <Tooltip title={browserFullscreen ? '退出浏览器全屏' : '浏览器全屏，连地址栏也收起来'}>
            <Button icon={browserFullscreen ? <CompressOutlined /> : <FullscreenOutlined />}
              aria-label={browserFullscreen ? '退出浏览器全屏' : '浏览器全屏'}
              onClick={toggleBrowserFullscreen} />
          </Tooltip>
          <Tooltip title={active.animated ? '动图不支持裁切 / 旋转' : '关掉弹窗，在页面里裁切 / 旋转这张'}>
            <Button icon={<ScissorOutlined />} disabled={!editable || !active.imageUrl || !!active.animated}
              onClick={() => { closeFocus(); setView('single'); setEditing(true) }}>裁切 / 旋转</Button>
          </Tooltip>
          <Tooltip title="关闭（Esc 或 F）">
            <Button icon={<CloseOutlined />} aria-label="关闭弹窗" onClick={closeFocus} />
          </Tooltip>
        </Space>
      </header>
      <div className="selection-focus-stage">
        {stageImage(active)}
        <Button className="selection-focus-nav is-prev" shape="circle" size="large" icon={<LeftOutlined />}
          aria-label="上一张" disabled={activeIndex <= 0} onClick={() => step(-1)} />
        <Button className="selection-focus-nav is-next" shape="circle" size="large" icon={<RightOutlined />}
          aria-label="下一张" disabled={activeIndex >= visible.length - 1} onClick={() => step(1)} />
      </div>
      <div className="selection-focus-panel">
        {renderTagRow(active)}
        <div className="selection-focus-strip" ref={focusStripRef}>
          {visible.map((photo, index) => renderThumb(photo, index))}
          {photos.length < total && <Button type="link" loading={loadingMore} onClick={() => void loadMore()}>
            继续加载（还有 {total - photos.length} 张）</Button>}
        </div>
      </div>
    </div>,
    document.body,
  )

  return <DataState loading={loading} error={error} empty={!project} onRetry={reload}
    emptyText="找不到这个选题" emptyHint="它可能已经被删除，或者你不是这个选题的选片人。">
    {project && <div className="selection-page">
      <Breadcrumb className="detail-breadcrumb" items={[
        { title: <a onClick={() => navigate('/projects')}>选题项目</a> },
        { title: <a onClick={() => navigate(`/projects/${projectId}`)}>{project.title}</a> },
        { title: '选片' },
      ]} />
      <header className="selection-header">
        <div>
          <Button type="text" icon={<ArrowLeftOutlined />}
            onClick={() => navigate(`/projects/${projectId}`)}>返回选题</Button>
          <Typography.Title level={4}>{project.title} · 选片</Typography.Title>
          <Typography.Text type="secondary">
            已处理 {decided} / 已加载 {photos.length}（共 {total} 张）
            ．方向键翻图，空格标记{DEPRECATED_TAG_LABEL}，数字键 1–9 套用预设标签
            {view === 'single' && '．滚轮缩放，放大后可拖动，双击切换 1:1，按 0 回到适应窗口'}
            ．按 F 弹窗选图
          </Typography.Text>
          <Progress percent={photos.length ? Math.round(decided / photos.length * 100) : 0}
            size="small" showInfo={false} />
        </div>
        <Space wrap>
          <Segmented<SelectionFilter> value={filter} onChange={setFilter}
            options={filterOptions.map(option => ({
              value: option.value,
              label: `${option.label}（${selectionStats.counts[option.value]}）`,
            }))} />
          <Tooltip title="逐张：左边缩略图列 + 右边大图，适合细看；网格：整墙小图，适合快速扫一遍">
            <Segmented<ViewMode> value={view} onChange={setView} options={[
              { value: 'single', label: '逐张', icon: <PictureOutlined /> },
              { value: 'grid', label: '网格', icon: <AppstoreOutlined /> },
            ]} />
          </Tooltip>
          {qualitySwitch}
          <Tooltip title="把大图铺满整个浏览器窗口来选（快捷键 F）">
            <Button type="primary" icon={<BlockOutlined />} disabled={!visible.length || editing}
              onClick={() => setFocusOpen(true)}>弹窗选图</Button>
          </Tooltip>
        </Space>
      </header>

      {project.status !== 'ACTIVE' && <Alert type="info" showIcon className="selection-alert"
        message="这个选题不在进行中，选片和编辑都已锁定" />}

      {/*
        两种视角共用同一个「当前这张」和同一套标签面板，切换只换浏览方式，
        不会打断手上的活；网格里点一下是选中（不是跳走），双击才进逐张细看。
      */}
      <div className={`selection-workspace view-${view}`}>
        {view === 'single' && !focusOpen && <aside className="selection-filmstrip" ref={browserRef}>
          {visible.map((photo, index) => renderThumb(photo, index))}
          {photos.length < total && <div className="selection-filmstrip-more">
            <Button type="link" loading={loadingMore} onClick={() => void loadMore()}>
              继续加载（还有 {total - photos.length} 张）</Button>
          </div>}
          {!visible.length && <div className="selection-filmstrip-more">
            <Typography.Text type="secondary">没有符合筛选条件的图片</Typography.Text>
          </div>}
        </aside>}

        <section className="selection-stage">
          {view === 'grid' && !focusOpen && <>
            <div className="selection-grid" ref={browserRef}>
              {visible.map((photo, index) => renderThumb(photo, index))}
              {!visible.length && <div className="empty-state">
                {total ? '没有符合筛选条件的图片' : '这个选题相册里还没有可选的图片'}
              </div>}
            </div>
            {photos.length < total && <div className="selection-grid-more">
              <Button type="link" loading={loadingMore} onClick={() => void loadMore()}>
                继续加载（还有 {total - photos.length} 张）</Button>
            </div>}
          </>}

          {view === 'single' && <>
            {!active && <Empty description={total ? '换个筛选条件看看' : '这个选题相册里还没有可选的图片'} />}
            {active && editing && active.imageUrl && !active.animated && <Suspense
              fallback={<div className="empty-state">正在打开编辑器…</div>}>
              <PhotoCropEditor imageUrl={active.imageUrl} contentType={active.contentType}
                refresh={() => refreshImageUrl(active.id as string)} saving={savingEdit}
                onCancel={() => setEditing(false)} onSave={saveEdit} />
            </Suspense>}
            {active && !editing && <div className="selection-stage-image">
              {focusOpen
                ? <Empty description="正在弹窗中选图" />
                : stageImage(active)}
            </div>}
          </>}

          {active && !editing && <div className="selection-stage-panel">
            <div className="selection-stage-meta">
              <Space wrap>
                <Button icon={<LeftOutlined />} disabled={activeIndex <= 0}
                  onClick={() => step(-1)}>上一张</Button>
                <Button icon={<RightOutlined />} disabled={activeIndex >= visible.length - 1}
                  onClick={() => step(1)}>下一张</Button>
              </Space>
              <div>
                <strong>{active.title || '未命名图片'}</strong>
                <Typography.Text type="secondary">
                  {active.photographerName} · {dayjs(active.takenAt).format('YYYY-MM-DD HH:mm')}
                  {active.width && active.height ? ` · ${active.width}×${active.height}` : ''}
                </Typography.Text>
              </div>
              <Tooltip title={active.animated ? '动图不支持裁切 / 旋转' : undefined}>
                <Button icon={<ScissorOutlined />} disabled={!editable || !active.imageUrl || !!active.animated}
                  onClick={() => { setView('single'); setEditing(true) }}>裁切 / 旋转</Button>
              </Tooltip>
            </div>
            {renderTagRow(active)}
          </div>}
        </section>
      </div>
      {focusWindow}
    </div>}
  </DataState>
}
