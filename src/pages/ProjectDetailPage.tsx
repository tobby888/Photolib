import { quickButton } from '../quickButton'
import {
  App, Button, Card, Checkbox, Col, DatePicker, Form, Grid, Input,
  Modal, Radio, Row, Select, Space, Statistic, Tag, Tooltip, Typography,
} from 'antd'
import { useBatchDownloadProgress } from '../BatchDownloadModal'
import PhotoSelectionActions from '../PhotoSelectionActions'
import {
  ArrowLeftOutlined, CameraOutlined, CheckCircleOutlined, ClockCircleOutlined, DeleteOutlined, DisconnectOutlined,
  DownOutlined, DownloadOutlined, EditOutlined, EyeOutlined,
  FileImageOutlined, LinkOutlined, MinusCircleOutlined, PlusOutlined, PushpinFilled, PushpinOutlined, SwapOutlined,
  RocketOutlined, ScissorOutlined, ShareAltOutlined, StopOutlined, TagsOutlined, TeamOutlined, UnorderedListOutlined,
} from '@ant-design/icons'
import { lazy, memo, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router-dom'
import dayjs from 'dayjs'
import { useAuth } from '../auth'
import { api, emptyPage } from '../api'
import { AnimatedHoverLayer, useHoverPlayback } from '../AnimatedPhoto'
import type {
  Adoption, BatchPublishResult, Campus, EntityId, PageData, Photo, PhotoRequest, Project, ProjectSelector,
  TaggedPhoto,
} from '../types'
import { DataState, StatusTag, PhotoStatusTag } from '../components'
import { ContentFitTable } from '../ContentFitTable'
import { useLoad, useRefreshOnResume, useStableCallback } from '../hooks'
import { useAlbumLoader } from '../useAlbumLoader'
import PhotoCardTitle from '../PhotoCardTitle'
import PhotoGridPlaceholder from '../PhotoGridPlaceholder'
import {
  collectAlbumPages, finishPhotoReturn, focusPhotoCard, photoScope, rememberPhotoList, returningToList,
} from '../photoBrowse'
import MarkdownEditor from '../MarkdownEditor'
import MarkdownRenderer, { markdownExcerpt } from '../MarkdownRenderer'
import CreatorCard from '../CreatorCard'
import { creatorHeading } from '../creatorProfile'
import RequestAssigneeSelect from '../RequestAssigneeSelect'
import { preparePhotoBatchDownload } from '../photoBatchDownload'
import { hasAnyPermission, hasPermission } from '../permissions'
import { selectPhotoRange } from '../photoSelection'
import { groupPhotoRequests, selectedRequestFor } from '../requestBatch'
import type { RequestBatchRow } from '../requestBatch'
import { RequestBatchCampusCell, RequestBatchStatusCell } from '../RequestBatchCells'
import RequestSummary from '../RequestSummary'
import ProjectIdentity from '../ProjectIdentity'
import PageActionMenu, { type Action as ProjectAction } from '../PageActionMenu'
import PreviewPhoto from '../PreviewPhoto'
import { refreshPhotoPreviewUrl } from '../previewRefresh'
import { PhotoPlaceholder, pickPlaceholderImage, usePlaceholderImages } from '../photoPlaceholder'
import { isPortalEvent, selectablePreview, usePhotoCardClick } from '../usePhotoCardClick'
import { matchPhotoCardShortcut, photoCardHint, usePhotoCardShortcuts, type PhotoCardShortcuts } from '../photoCardShortcuts'
import BatchTagModal from '../BatchTagModal'
import type { BatchTagMode } from '../BatchTagModal'
import type { SelectionCleanupMode } from '../SelectionCleanupModal'
import TagSelect from '../TagSelect'
import {
  DEPRECATED_TAG_LABEL, collectPhotographers, collectTagOptions, emptyProjectPhotoFilters, filterPhotos,
  hasActiveFilters, normalizeTags, tagRules,
} from '../photoTags'
import type { ProjectPhotoFilters } from '../photoTags'
import { isPublicPhoto } from '../publicPhoto'
import ProjectPhotoFilterBar from '../ProjectPhotoFilterBar'
import ReasonDialog, { type ReasonPrompt } from '../ReasonDialog'
import { describeRemovalResult, planPhotoRemoval } from '../projectPhotoRemoval'
import type { RemovePhotosResult } from '../projectPhotoRemoval'
import type { TransferMode } from '../projectPhotoTransfer'
import ListPagination from '../ListPagination'
import LiquidGlassSurface from '../LiquidGlassSurface'
import {
  PROJECT_ALBUM_PAGE_SIZE, PROJECT_ALBUM_PAGE_SIZES, loadProjectAlbumView, pageContaining,
  projectPhotoDetailPath, saveProjectAlbumView,
} from '../projectPhotoContext'
import type { ProjectPhotoNavState } from '../projectPhotoContext'
import './projectDetail.css'

const ProjectShareLinksModal = lazy(() => import('../ProjectShareLinksModal'))
const SelectionCleanupModal = lazy(() => import('../SelectionCleanupModal'))
const AdoptedPhotographersModal = lazy(() => import('../AdoptedPhotographersModal'))
const LibraryPickerModal = lazy(() => import('../LibraryPickerModal'))
const ProjectPhotoTransferModal = lazy(() => import('../ProjectPhotoTransferModal'))
const ProjectWorklogsDrawer = lazy(() => import('../ProjectWorklogsDrawer'))

const projectStateCopy = {
  DRAFT: {
    title: '准备启动',
    description: '启动项目后即可发布需求。',
  },
  ACTIVE: {
    title: '项目管理',
    description: '可发布需求、收图和记录采纳。',
  },
  COMPLETED: {
    title: '已完成',
    description: '需求与采纳记录已锁定。如需补充素材，管理员可以重新开放项目。',
  },
  CANCELLED: {
    title: '已取消',
    description: '停止接收新需求，保留已有记录。',
  },
}

/**
 * 相册分页。以前一次把选题里的全部图片都挂成卡片，400 张时首屏要卡 3 秒多、
 * 每勾一张图卡 1.5 秒。默认张数与图片库（PHOTO_LIBRARY_PAGE_SIZE）一致。
 */
const PHOTO_PAGE_SIZES = PROJECT_ALBUM_PAGE_SIZES
const DEFAULT_PHOTO_PAGE_SIZE = PROJECT_ALBUM_PAGE_SIZE

const isDownloadableStatus = (status: Photo['status']) => status === 'AVAILABLE' || status === 'ARCHIVED'

function projectActions(...actions: (ProjectAction | false | undefined)[]) {
  return actions.filter((action): action is ProjectAction => !!action)
}

function jumpToSection(section: HTMLDivElement | null) {
  section?.focus({ preventScroll: true })
  section?.scrollIntoView({ block: 'start' })
}

interface ProjectPhotoCardProps {
  photo: Photo
  requestLabel: string
  adopted: boolean
  selected: boolean
  selectable: boolean
  selectDisabled: boolean
  downloadable: boolean
  canAdopt: boolean
  adoptDisabled: boolean
  marking: boolean
  activeTags: string[]
  placeholderImages: string[]
  shortcuts: PhotoCardShortcuts
  onToggleSelect: (photoId: string, checked: boolean) => void
  onSelectRange: (photoId: string) => void
  onOpenDetail?: (photo: Photo) => void
  onDownload: (photo: Photo) => void
  onToggleAdoption: (photo: Photo) => void
  onTagClick: (tag: string) => void
}

/**
 * 相册里的一张卡片。用 memo 包起来、且只接收基本类型和引用稳定的回调，
 * 这样勾选一张图只会重渲染这一张，而不是整页几百张。
 *
 * 标题和需求名刻意不用 `Typography` 的 `ellipsis`：它会在每个实例上量一次布局，
 * 几十上百个实例叠在一起就是一连串强制重排；单行省略交给 CSS（`.photo-card-line`）。
 */
const ProjectPhotoCard = memo(function ProjectPhotoCard({
  photo, requestLabel, adopted, selected, selectable, selectDisabled, downloadable, canAdopt, adoptDisabled,
  marking, activeTags, placeholderImages, shortcuts, onToggleSelect, onSelectRange, onOpenDetail,
  onDownload, onToggleAdoption, onTagClick,
}: ProjectPhotoCardProps) {
  const [previewOpen, setPreviewOpen] = useState(false)
  // 动图：鼠标停住 3 秒播放（src/AnimatedPhoto.tsx）。
  const hoverPlayback = useHoverPlayback()
  const selecting = selectable && !selectDisabled
  // 有详情权限去详情页，没有就打开大图预览（原先单击缩略图的行为）。
  const openPhoto = (item: Photo) => {
    if (onOpenDetail) onOpenDetail(item)
    else if (photo.thumbnailUrl) setPreviewOpen(true)
  }
  const { click, doubleClick } = usePhotoCardClick<Photo>(
    item => {
      if (selectable && !selectDisabled) onToggleSelect(item.id, !selected)
    },
    openPhoto,
  )
  const openLabel = onOpenDetail ? '查看详情' : '查看大图'
  return <Card
    className={`photo-card${selected ? ' photo-card-selected' : ''}`}
    cover={<div className="photo-cover"
      {...hoverPlayback.bind(String(photo.id), !!photo.animated && !!photo.animationUrl)}
      role={selecting ? 'button' : undefined}
      tabIndex={selecting ? 0 : undefined}
      aria-pressed={selecting ? selected : undefined}
      aria-label={selecting
        ? `选择项目图片 ${photo.title || photo.id}`
        : undefined}
      title={selecting ? photoCardHint(shortcuts, openLabel) : undefined}
      onClick={event => {
        if (!selecting || isPortalEvent(event)) return
        if (event.shiftKey) {
          event.preventDefault()
          onSelectRange(photo.id)
          return
        }
        click(photo)
      }}
      onDoubleClick={event => {
        if (!selecting || isPortalEvent(event)) return
        event.preventDefault()
        doubleClick(photo)
      }}
      onKeyDown={event => {
        if (event.target !== event.currentTarget || !selecting) return
        // 键盘没有双击：「打开」键打开，「选择」键勾选（Shift 连选），键位由用户设置。
        const action = matchPhotoCardShortcut(event, shortcuts)
        if (!action) return
        event.preventDefault()
        if (action === 'open') openPhoto(photo)
        else if (event.shiftKey) onSelectRange(photo.id)
        else onToggleSelect(photo.id, !selected)
      }}>
      {photo.thumbnailUrl
        ? <PreviewPhoto src={photo.thumbnailUrl} alt={photo.title || '需求图片'} loading="lazy" decoding="async"
            tabIndex={selecting ? -1 : undefined}
            preview={selecting ? selectablePreview(previewOpen, () => setPreviewOpen(false)) : undefined}
            refresh={() => refreshPhotoPreviewUrl(photo.id)}
            fallback={pickPlaceholderImage(placeholderImages, photo.id)} />
        : <PhotoPlaceholder seed={photo.id}>
          <span>{photo.title?.slice(0, 1) || '图'}</span>
        </PhotoPlaceholder>}
      {photo.animated && <AnimatedHoverLayer src={photo.animationUrl} alt={photo.title || '需求图片'}
        playing={hoverPlayback.playingKey === String(photo.id)} />}
      <div className="photo-overlay" onClick={event => event.stopPropagation()}
        onDoubleClick={event => event.stopPropagation()}
        onKeyDown={event => event.stopPropagation()}>
        {selectable &&
          <Checkbox
            className="photo-select-checkbox"
            checked={selected}
            disabled={selectDisabled}
            onChange={event => onToggleSelect(photo.id, event.target.checked)}
            aria-label={`选择项目图片 ${photo.title || photo.id}`} />}
        {/* 触屏上没有可靠的双击，单击又用来选图，打开大图 / 详情得有个看得见的入口。 */}
        {(selecting && (onOpenDetail || photo.thumbnailUrl) || downloadable) && <Space size={8} className="photo-card-actions">
          {selecting && (onOpenDetail || photo.thumbnailUrl) &&
            <Button className="photo-view-button" shape="circle" icon={<EyeOutlined />}
              aria-label={`${openLabel} ${photo.title || photo.id}`} title={openLabel}
              onClick={() => openPhoto(photo)} />}
          {downloadable &&
            <Button className="photo-download-button" shape="circle" icon={<DownloadOutlined />}
              aria-label={`下载项目图片 ${photo.title || photo.id}`}
              onClick={() => onDownload(photo)} />}
        </Space>}
      </div>
      <div className="photo-badges"><Space size={4}>
        <PhotoStatusTag photo={photo} />
        {adopted && <Tag color="gold">已采纳</Tag>}
      </Space></div>
    </div>}
  >
    <PhotoCardTitle title={photo.title} />
    <Typography.Text type="secondary" className="photo-card-line" title={requestLabel}>
      {requestLabel}</Typography.Text>
    <div className="photo-card-tags">
      {photo.tags?.length
        ? photo.tags.map(tag => <Tag key={tag} variant="filled" className="clickable-tag"
            color={activeTags.includes(tag) ? 'blue' : undefined}
            onClick={() => onTagClick(tag)}>
            {tag}</Tag>)
        : <Typography.Text type="secondary">无标签</Typography.Text>}
    </div>
    <div className="photo-meta">
      <span>{photo.photographerName}</span>
      <span>{dayjs(photo.takenAt).format('YYYY.MM.DD')}</span>
    </div>
    {canAdopt && (isPublicPhoto(photo.photographerName) && !adopted
      // 公共照片不计被引，后端也会拒绝；按钮留着占位，说清楚为什么点不了。
      ? <Button block icon={<LinkOutlined />} disabled>公共照片不计被引</Button>
      : <Button
          block
          type={adopted ? 'default' : 'primary'}
          danger={adopted}
          icon={<LinkOutlined />}
          loading={marking}
          disabled={adoptDisabled}
          onClick={() => onToggleAdoption(photo)}
        >
          {adopted ? '取消采纳' : '标注为采纳'}
        </Button>)}
  </Card>
})

/** 需求表格。单独 memo：它和相册勾选毫无关系，却会跟着每次勾选重算每行的摘要。 */
const ProjectRequestTable = memo(function ProjectRequestTable({ requests, campuses, emptyText, onOpen, mobile }: {
  requests: PhotoRequest[]
  campuses: Campus[]
  emptyText: string
  onOpen: (request: PhotoRequest) => void
  mobile: boolean
}) {
  const [selectedRequestByBatch, setSelectedRequestByBatch] = useState<Record<string, string>>({})
  const batches = useMemo(() => groupPhotoRequests(requests), [requests])
  const campusNames = useMemo(() => new Map(campuses.map(campus => [String(campus.id), campus.name])), [campuses])
  const campusName = (campusId: EntityId) => campusNames.get(String(campusId)) || `校区 #${campusId}`
  const selectedRequest = (batch: RequestBatchRow) => selectedRequestFor(batch, selectedRequestByBatch)
  const selectRequest = (batch: RequestBatchRow, requestId: string) =>
    setSelectedRequestByBatch(current => ({ ...current, [batch.key]: requestId }))
  if (mobile) {
    if (!batches.length) return <div className="project-empty-requests">{emptyText}</div>
    return batches.map(batch => {
      const item = selectedRequest(batch)
      return <RequestSummary key={batch.key} batch={batch} selected={item} campusName={campusName}
        onSelect={id => selectRequest(batch, id)} description={markdownExcerpt(item.description)}>
        <Button type="link" onClick={() => onOpen(item)}>查看需求</Button>
      </RequestSummary>
    })
  }
  return <ContentFitTable<RequestBatchRow> rowKey="key" dataSource={batches} pagination={false}
    locale={{ emptyText }} columns={[
      { title: '需求', render: (_: unknown, batch: RequestBatchRow) => {
        const item = batch.representative
        const title = item.title || '未命名需求'
        const description = markdownExcerpt(item.description) || '暂无拍摄说明'
        return <div className="table-title">
          <strong className="table-ellipsis-text" style={{ maxWidth: 360 }} title={title}>{title}</strong>
          <span className="table-ellipsis-text" style={{ maxWidth: 360 }} title={description}>{description}</span>
        </div>
      } },
      { title: '校区', render: (_: unknown, batch: RequestBatchRow) =>
        <RequestBatchCampusCell batch={batch} selected={selectedRequest(batch)} campusName={campusName}
          onSelect={requestId => selectRequest(batch, requestId)} /> },
      { title: '截止时间', render: (_: unknown, batch: RequestBatchRow) =>
        dayjs(selectedRequest(batch).deadline).format('YYYY-MM-DD HH:mm') },
      { title: '状态', render: (_: unknown, batch: RequestBatchRow) =>
        <RequestBatchStatusCell batch={batch} selected={selectedRequest(batch)} /> },
      { title: '操作', render: (_: unknown, batch: RequestBatchRow) =>
        <Button type="link" onClick={() => onOpen(selectedRequest(batch))}>查看需求</Button> },
    ]} />
})

export default function ProjectDetailPage() {
  const { projectId = '' } = useParams()
  const { user } = useAuth()
  const scope = photoScope(user, projectId)
  return <ProjectDetail key={scope} projectId={projectId} scope={scope} />
}

function ProjectDetail({ projectId, scope }: { projectId: string; scope: string }) {
  const mobile = Grid.useBreakpoint().md === false
  const location = useLocation()
  const navigate = useNavigate()
  const { user } = useAuth()
  const albumKey = `${user?.id}:${projectId}`
  // 「能看选题」和「能看需求」是两条权限，选题详情页要能在只有前者时正常打开，
  // 所以这一条必须在取数之前就算出来（其余 can* 常量只服务渲染，声明在下面）。
  const canViewRequests = hasPermission(user, 'REQUEST_VIEW')
  const { message, modal } = App.useApp()
  const placeholderImages = usePlaceholderImages()
  const shortcuts = usePhotoCardShortcuts()
  const [requestForm] = Form.useForm()
  const publishMode = Form.useWatch('publishMode', requestForm) || 'publish'
  const requestCampusIds = Form.useWatch('campusIds', requestForm)
  const [editForm] = Form.useForm()
  const [requestOpen, setRequestOpen] = useState(false)
  const [editOpen, setEditOpen] = useState(false)
  const [reopenPrompt, setReopenPrompt] = useState<ReasonPrompt | null>(null)
  const [galleryOpen, setGalleryOpen] = useState(false)
  const [shareOpen, setShareOpen] = useState(false)
  // 「分享所选」直接打开生成分享链接的表单，并默认只开放勾选的这几张。
  const [shareSelectedOnOpen, setShareSelectedOnOpen] = useState(false)
  const [transferOpen, setTransferOpen] = useState(false)
  // 被引图片的作者名单。名单由后端现算，这里只记弹窗开没开——选题详情页自己那份 adoptions
  // 对校区范围账号是空的（见下面的 useLoad），拿它凑名单会漏人。
  const [photographersOpen, setPhotographersOpen] = useState(false)
  // 本选题工时：与 GET /worklogs 的方法级授权一致；只有填报权限的人看到的是自己填的那些。
  const [worklogsOpen, setWorklogsOpen] = useState(false)
  const canViewWorklogs = hasAnyPermission(user, 'WORKLOG_SUBMIT', 'WORKLOG_CONFIRM', 'WORKLOG_EXPORT')
  // 项目相册里的勾选：打包下载和批量改标签共用一份选择。
  const [selectedAlbumPhotoIds, setSelectedAlbumPhotoIds] = useState<string[]>([])
  const [albumSelectionAnchor, setAlbumSelectionAnchor] = useState<string | null>(null)
  // 从图片详情页回来时恢复相册的筛选和页码（见 src/projectPhotoContext.ts）。只在挂载时读一次：
  // 详情页记下的是「最后看的那张」，回来之后由下面的 effect 把它所在的那一页翻出来。
  const [returnView] = useState(() => returningToList(scope, location.key, location.state))
  const [restoredAlbumView] = useState(() => loadProjectAlbumView(albumKey))
  const [photoFilters, setPhotoFilters] = useState<ProjectPhotoFilters>(
    () => restoredAlbumView?.filters ?? emptyProjectPhotoFilters)
  const [photoPage, setPhotoPage] = useState(() => ({
    current: restoredAlbumView?.page ?? 1,
    pageSize: restoredAlbumView?.pageSize ?? DEFAULT_PHOTO_PAGE_SIZE,
  }))
  const pendingFocusRef = useRef(returnView?.focusId ?? restoredAlbumView?.focusPhotoId ?? null)
  const [pinning, setPinning] = useState(false)
  const galleryRef = useRef<HTMLDivElement>(null)
  const requestsRef = useRef<HTMLDivElement>(null)
  const [tagMode, setTagMode] = useState<BatchTagMode | null>(null)
  // 活动选题的选片人维护。候选账号只在弹窗打开时才去取——它是一条全量用户列表，
  // 对只是来看看选题的人没有必要。
  const [selectorsOpen, setSelectorsOpen] = useState(false)
  const [selectorIds, setSelectorIds] = useState<string[]>([])
  // 活动选题结束时的图片清理弹窗：`complete` 是点「标记为已完成」打开的，`cleanup` 是完成之后再清理。
  const [cleanupMode, setCleanupMode] = useState<SelectionCleanupMode | null>(null)
  const batchProgress = useBatchDownloadProgress()
  const batchDownloading = batchProgress.running
  const [removingPhotos, setRemovingPhotos] = useState(false)
  // 部分校区发布失败时记下已成功的那一批；重试时带回这个批次号，重试成功的校区才会并进同一行。
  const [retryBatch, setRetryBatch] = useState<{ projectId: string; batchId: string } | null>(null)
  const [saving, setSaving] = useState(false)
  const [markingPhotoId, setMarkingPhotoId] = useState<string | null>(null)
  const {
    data: summary, setData: setSummary, loading, error, reload: reloadSummary, refresh: refreshSummary,
  } = useAlbumLoader(async signal => {
    const [project, firstRequests, campuses] = await Promise.all([
      api<Project>({ url: `/projects/${projectId}`, signal }),
      // GET /requests 硬性要求 REQUEST_VIEW。只有选题权限的账号打这条会 403，而它和
      // 其余请求同在一个 Promise.all 里——一条被拒，整页详情就进不去。
      canViewRequests
        ? api<PageData<PhotoRequest>>({ url: '/requests', params: { page: 1, pageSize: 100, projectId }, signal })
        : Promise.resolve(emptyPage<PhotoRequest>()),
      // 需求表要显示已停用校区的名字，这里不按 enabled 过滤；发布表单的可选校区再单独筛。
      api<Campus[]>({ url: '/campuses', signal }),
    ])
    const requests = await collectAlbumPages(firstRequests, page => api<PageData<PhotoRequest>>({
      url: '/requests', params: { page, pageSize: 100, projectId }, signal,
    }), signal)
    return { project, requests, campuses }
  }, {
    project: null as Project | null,
    requests: [] as PhotoRequest[],
    campuses: [] as Campus[],
  }, [projectId, user?.dataScope, canViewRequests])

  // 项目摘要先显示。相册仍按完整的照片、采纳记录做筛选，余页未到齐前不开放全选。
  const {
    data: album, setData: setAlbum, loading: albumLoading, error: albumError,
    reload: reloadAlbum, refresh: refreshAlbum,
  } = useAlbumLoader(async signal => {
    const photosAt = (page: number) => api<PageData<Photo>>({
      url: '/photos', params: { page, pageSize: 100, projectId, includeAllStatuses: true }, signal,
    })
    const adoptionsAt = (page: number) => api<PageData<Adoption>>({
      url: `/projects/${projectId}/adoptions`, params: { page, pageSize: 100 }, signal,
    })
    const [photos, adoptions] = await Promise.all([
      photosAt(1).then(first => collectAlbumPages(first, photosAt, signal)),
      user?.dataScope === 'CAMPUS'
        ? Promise.resolve([] as Adoption[])
        : adoptionsAt(1).then(first => collectAlbumPages(first, adoptionsAt, signal)),
    ])
    return { photos, adoptions }
  }, {
    photos: [] as Photo[],
    adoptions: [] as Adoption[],
  }, [projectId, user?.dataScope])
  const data = { ...summary, ...album }
  const albumReady = !albumLoading && !albumError
  const reload = useCallback(async () => {
    await Promise.all([reloadSummary(), reloadAlbum()])
  }, [reloadSummary, reloadAlbum])
  const refresh = useCallback(() => {
    void refreshSummary()
    void refreshAlbum()
  }, [refreshSummary, refreshAlbum])
  useRefreshOnResume(refresh)
  const { data: selectorCandidates, loading: candidatesLoading } = useLoad(
    () => selectorsOpen
      ? api<ProjectSelector[]>({ url: `/projects/${projectId}/selector-candidates` })
      : Promise.resolve([] as ProjectSelector[]),
    [] as ProjectSelector[], [selectorsOpen, projectId],
  )

  const toggleAdoption = async (photo: Photo) => {
    const adoption = data.adoptions.find(item => item.photoId === photo.id)
    setMarkingPhotoId(photo.id)
    try {
      if (adoption) {
        await api({ method: 'DELETE', url: `/projects/${projectId}/adoptions/${adoption.id}` })
        setSummary(current => ({
          ...current,
          project: current.project && {
            ...current.project,
            adoptionCount: Math.max(0, (current.project.adoptionCount || 0) - 1),
          },
        }))
        setAlbum(current => ({
          ...current,
          photos: current.photos.map(item => item.id === photo.id
            ? { ...item, adoptionCount: Math.max(0, (item.adoptionCount || 0) - 1) }
            : item),
          adoptions: current.adoptions.filter(item => item.id !== adoption.id),
        }))
        message.success('已取消采纳标注')
      } else {
        const created = await api<Adoption[]>({
          method: 'POST',
          url: `/projects/${projectId}/adoptions`,
          data: { photoIds: [photo.id], remark: null },
        })
        setSummary(current => ({
          ...current,
          project: current.project && {
            ...current.project,
            adoptionCount: (current.project.adoptionCount || 0) + created.length,
          },
        }))
        setAlbum(current => ({
          ...current,
          photos: current.photos.map(item => item.id === photo.id
            ? { ...item, adoptionCount: (item.adoptionCount || 0) + created.length }
            : item),
          adoptions: [
            ...current.adoptions.filter(item => !created.some(value => value.id === item.id)),
            ...created,
          ],
        }))
        message.success('已标注为采纳图片')
      }
      // 按被引状态筛选时，改完的这张已经移出结果，不能留在看不见的勾选里。
      if (photoFilters.adoption) setSelectedAlbumPhotoIds(current => current.filter(id => id !== photo.id))
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setMarkingPhotoId(null)
    }
  }

  const changeStatus = async (status: Project['status']) => {
    if (!data.project) return
    try {
      await api({ method: 'POST', url: `/projects/${projectId}/status`,
        data: { status, version: data.project.version } })
      message.success(status === 'ACTIVE' ? '项目已启动' : status === 'COMPLETED' ? '项目已完成' : '项目已取消')
      await reload()
    } catch (reason) { message.error((reason as Error).message) }
  }

  const reopen = () => {
    if (!data.project) return
    const { version } = data.project
    setReopenPrompt({
      title: '重新开放项目',
      label: '重新开放原因',
      placeholder: '请填写重新开放的原因',
      okText: '确认重新开放',
      onSubmit: async reason => {
        await api({ method: 'POST', url: `/projects/${projectId}/reopen`,
          data: { reason, version } })
        message.success('项目已重新开放')
        await reload()
      },
    })
  }

  /**
   * 删除选题。后端另有一道「选题下还有需求、图片或采用记录就只能取消」的保护
   * （ProjectService.delete），这里按详情页的计数先把按钮禁掉，省得点下去才吃一个报错；
   * 真正的判定仍在后端，前端这一层只是提示。
   */
  const confirmDelete = () => {
    if (!data.project) return
    const title = data.project.title
    modal.confirm({
      title: '确认删除这个选题？',
      content: <div>
        <p>选题「{title}」会从列表中消失，已建立的分享链接随之失效。<strong>此操作不可撤销。</strong></p>
        <p>如果只是想停掉它、保留已有记录，请改用「取消项目」。</p>
      </div>,
      okText: '确认删除',
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          await api({ method: 'DELETE', url: `/projects/${projectId}` })
        } catch (reason) {
          message.error((reason as Error).message)
          return
        }
        message.success('选题已删除')
        navigate('/projects')
      },
    })
  }

  const createRequest = async () => {
    const values = await requestForm.validateFields()
    if (values.publishMode === 'draft' && values.campusIds.length !== 1) {
      message.warning('保存草稿时只能选择一个校区')
      return
    }
    setSaving(true)
    try {
      const { deadline, title, description, campusIds, assigneeId } = values
      if (values.publishMode === 'draft') {
        await api({
          method: 'POST', url: `/projects/${projectId}/requests`,
          data: { title, description, campusId: campusIds[0], assigneeId, deadline: deadline.format('YYYY-MM-DDTHH:mm:ss') },
        })
        message.success('图片需求草稿已创建')
        setRetryBatch(null)
        setRequestOpen(false)
        requestForm.resetFields()
        await reload()
        return
      }
      const batchId = retryBatch?.projectId === projectId ? retryBatch.batchId : undefined
      const results = await api<BatchPublishResult[]>({
        method: 'POST', url: `/projects/${projectId}/requests/batch-publish`,
        data: { title, description, campusIds, assigneeId, batchId, deadline: deadline.format('YYYY-MM-DDTHH:mm:ss') },
      })
      const succeeded = results.filter(item => item.success)
      const failed = results.filter(item => !item.success)
      if (failed.length) {
        const nextBatchId = succeeded.find(item => item.request?.batchId)?.request?.batchId || batchId
        setRetryBatch(nextBatchId ? { projectId, batchId: nextBatchId } : null)
        requestForm.setFieldValue('campusIds', failed.map(item => item.campusId))
        const details = failed.map(item => {
          const campus = data.campuses.find(value => value.id === item.campusId)
          return `${campus?.name || `校区 #${item.campusId}`}：${item.message || '发布失败'}`
        }).join('；')
        message.warning({ content: `已成功发布 ${succeeded.length} 个，失败 ${failed.length} 个。${details}`, duration: 8 })
      } else {
        message.success(`已向 ${succeeded.length} 个校区分别发布需求`)
        setRetryBatch(null)
        setRequestOpen(false)
        requestForm.resetFields()
      }
      await reload()
    } catch (reason) { message.error((reason as Error).message) } finally { setSaving(false) }
  }

  const updateProject = async () => {
    if (!data.project) return
    const values = await editForm.validateFields()
    setSaving(true)
    try {
      await api({ method: 'PUT', url: `/projects/${projectId}`,
        data: { ...values, tags: normalizeTags(values.tags), version: data.project.version } })
      message.success('项目信息已更新')
      setEditOpen(false)
      await reload()
    } catch (reason) { message.error((reason as Error).message) } finally { setSaving(false) }
  }

  const toggleAlbumPhoto = (photoId: string, checked: boolean) => {
    if (checked && selectedAlbumPhotoIds.length >= 200 && !selectedAlbumPhotoIds.includes(photoId)) {
      message.info('单次最多选择 200 张，已选到上限')
      return
    }
    setSelectedAlbumPhotoIds(current => checked
      ? current.includes(photoId) ? current : [...current, photoId].slice(0, 200)
      : current.filter(id => id !== photoId))
    if (checked) setAlbumSelectionAnchor(photoId)
  }

  const downloadPhoto = async (photo: Photo) => {
    try {
      const result = await api<{ downloadUrl: string }>({
        method: 'POST',
        url: `/photos/${photo.id}/download-url`,
      })
      window.open(result.downloadUrl, '_blank', 'noopener')
    } catch (reason) {
      message.error((reason as Error).message)
    }
  }

  // 每张卡片都要问「采纳了吗 / 属于哪个需求 / 勾上了吗」，逐张在数组里线性查找
  // 就是 图片数 × 采纳数 的开销，这里一次建好索引。
  const adoptedPhotoIds = useMemo(() => new Set(data.adoptions.map(item => String(item.photoId))), [data.adoptions])
  const isAdoptedHere = useCallback((photo: Photo) => adoptedPhotoIds.has(String(photo.id)), [adoptedPhotoIds])
  // 被引状态也参与筛选：在「未被引」下标注一张，它就从当前结果里移走。
  const filteredPhotos = useMemo(
    () => filterPhotos(data.photos, photoFilters, isAdoptedHere), [data.photos, photoFilters, isAdoptedHere])
  const tagFilterOptions = useMemo(
    () => collectTagOptions(data.project?.tags, data.photos), [data.project?.tags, data.photos])
  const photographerOptions = useMemo(() => collectPhotographers(data.photos), [data.photos])
  const filtersActive = hasActiveFilters(photoFilters)
  const requestTitles = useMemo(
    () => new Map(data.requests.map(item => [String(item.id), item.title])), [data.requests])
  const selectedAlbumIdSet = useMemo(() => new Set(selectedAlbumPhotoIds), [selectedAlbumPhotoIds])

  // 分页只作用于展示；筛选、全选、批量操作仍然针对全部筛选结果。
  const photoPageCount = Math.max(1, Math.ceil(filteredPhotos.length / photoPage.pageSize))
  const currentPhotoPage = Math.min(photoPage.current, photoPageCount)
  const pagedPhotos = useMemo(
    () => filteredPhotos.slice((currentPhotoPage - 1) * photoPage.pageSize, currentPhotoPage * photoPage.pageSize),
    [filteredPhotos, currentPhotoPage, photoPage.pageSize])
  const changePhotoPage = (current: number, pageSize: number) => {
    setPhotoPage({ current: pageSize === photoPage.pageSize ? current : 1, pageSize })
    galleryRef.current?.scrollIntoView({ block: 'start' })
  }

  // 筛选变了就把看不见的图片从勾选里去掉，免得批量操作落到用户看不到的图片上。
  const updatePhotoFilters = (next: ProjectPhotoFilters) => {
    setPhotoFilters(next)
    setPhotoPage(current => ({ ...current, current: 1 }))
    const visibleIds = new Set(filterPhotos(data.photos, next, isAdoptedHere).map(photo => photo.id))
    setSelectedAlbumPhotoIds(current => current.filter(id => visibleIds.has(id)))
  }

  const selectAlbumRange = (photoId: string) => {
    // 只在可勾选的图片里连选，和「全选」一样按 isDownloadableStatus 过滤：不可下载的图片没有勾选框，连选进去就取消不掉。
    const orderedIds = pagedPhotos.filter(photo => isDownloadableStatus(photo.status)).map(photo => photo.id)
    if (!albumSelectionAnchor || !orderedIds.includes(albumSelectionAnchor)) {
      toggleAlbumPhoto(photoId, !selectedAlbumIdSet.has(photoId))
      return
    }
    const result = selectPhotoRange(selectedAlbumPhotoIds, orderedIds, albumSelectionAnchor, photoId, 200)
    setSelectedAlbumPhotoIds(result.selected)
    setAlbumSelectionAnchor(result.anchorId)
    if (result.truncated) message.info('单次最多选择 200 张，已选到上限')
  }

  // 传给 memo 卡片的回调必须引用稳定，否则每次渲染都是新函数，memo 等于没加。
  const onToggleAlbumPhoto = useStableCallback(toggleAlbumPhoto)
  const onSelectAlbumRange = useStableCallback(selectAlbumRange)
  // 带着来处进详情页：返回按钮回到这个选题，上一张 / 下一张按相册此刻（套过筛选）的顺序翻。
  const onOpenPhotoDetail = useStableCallback((photo: Photo) => {
    saveProjectAlbumView(albumKey, {
      filters: photoFilters, page: currentPhotoPage, pageSize: photoPage.pageSize, focusPhotoId: String(photo.id),
    })
    const projectPhotoIds = filteredPhotos.map(item => String(item.id))
    const state: ProjectPhotoNavState = { projectPhotoIds, photoListKey: location.key }
    rememberPhotoList({
      scope, listKey: location.key, selected: selectedAlbumPhotos, focusId: photo.id, index: projectPhotoIds.indexOf(photo.id),
    })
    navigate(projectPhotoDetailPath(photo.id, projectId), { state })
  })
  const onDownloadPhoto = useStableCallback((photo: Photo) => void downloadPhoto(photo))
  const onToggleAdoption = useStableCallback((photo: Photo) => void toggleAdoption(photo))
  const onPhotoTagClick = useStableCallback((tag: string) => updatePhotoFilters({ ...photoFilters,
    tags: photoFilters.tags.includes(tag) ? photoFilters.tags : [...photoFilters.tags, tag] }))
  const onOpenRequest = useStableCallback((request: PhotoRequest) =>
    navigate(`/requests?projectId=${projectId}&requestId=${request.id}`))
  useEffect(() => {
    setAlbumSelectionAnchor(null)
  }, [currentPhotoPage, photoPage.pageSize, photoFilters])
  // 相册的筛选和页码随时记下来，从详情页回来、或者在别处转一圈再回来都还在原处。
  useEffect(() => {
    if (pendingFocusRef.current) return
    saveProjectAlbumView(albumKey, {
      filters: photoFilters, page: photoPage.current, pageSize: photoPage.pageSize, focusPhotoId: null,
    })
  }, [albumKey, photoFilters, photoPage])
  // 回到选题时，把详情页最后看的那张所在的那一页翻出来并滚过去。图片要等整页数据回来才排得出顺序。
  useEffect(() => {
    const previous = pendingFocusRef.current
    if (!previous || loading || error || !data.project || !albumReady) return
    const ids = filteredPhotos.map(photo => String(photo.id))
    const focusId = ids.includes(previous) ? previous : ids[Math.min(returnView?.index ?? 0, ids.length - 1)]
    const page = pageContaining(ids, focusId, photoPage.pageSize, photoPage.current)
    if (page !== photoPage.current) {
      setPhotoPage(current => ({ ...current, current: page }))
      return
    }
    pendingFocusRef.current = null
    saveProjectAlbumView(albumKey, {
      filters: photoFilters, page, pageSize: photoPage.pageSize, focusPhotoId: null,
    })
    // effect 运行时这一页的卡片已经提交到 DOM，直接滚；不套 requestAnimationFrame——
    // 标签页在后台时它不触发，切回来就错过了。
    if (focusId) focusPhotoCard(focusId)
  }, [loading, error, data.project, albumReady, filteredPhotos, photoPage, photoFilters, albumKey, returnView])
  useEffect(() => {
    if (!selectedAlbumPhotoIds.length) setAlbumSelectionAnchor(null)
  }, [selectedAlbumPhotoIds.length])

  const selectAllVisiblePhotos = () => {
    if (!albumReady) return
    const selectableIds = filteredPhotos
      .filter(photo => isDownloadableStatus(photo.status))
      .map(photo => photo.id)
    setSelectedAlbumPhotoIds(selectableIds.slice(0, 200))
    if (selectableIds.length > 200) {
      message.info('单次最多选择 200 张，已选择前 200 张')
    }
  }

  const applyTaggedPhotos = (result: TaggedPhoto[]) => {
    const byId = new Map(result.map(item => [String(item.id), item]))
    setAlbum(current => ({
      ...current,
      photos: current.photos.map(photo => {
        const tagged = byId.get(String(photo.id))
        return tagged ? { ...photo, tags: tagged.tags, version: tagged.version } : photo
      }),
    }))
    setTagMode(null)
  }

  const batchDownload = async () => {
    if (!selectedAlbumPhotoIds.length) return
    const ids = selectedAlbumPhotoIds
    const started = await batchProgress.run(ids.length, options => preparePhotoBatchDownload(ids, options))
    if (started) setSelectedAlbumPhotoIds([])
  }

  /**
   * 把勾选的图片移出本选题：只解除相册归属，图片本身和它在别的选题里的归属都在。
   * 已采纳的、在本选题上传的不提交（后端同样会跳过，见 projectPhotoRemoval.ts）。
   */
  const confirmRemovePhotos = () => {
    const selected = data.photos.filter(photo => selectedAlbumIdSet.has(photo.id))
    const plan = planPhotoRemoval(selected, projectId, adoptedPhotoIds)
    const notes = [
      plan.adopted.length ? `${plan.adopted.length} 张已采纳，需先取消采纳` : '',
      plan.uploadedHere.length ? `${plan.uploadedHere.length} 张是在本选题上传的，不能移出` : '',
    ].filter(Boolean)
    if (!plan.removable.length) {
      message.info(`所选图片都不能移出：${notes.join('；')}`)
      return
    }
    modal.confirm({
      title: `将 ${plan.removable.length} 张图片移出选题？`,
      content: <div>
        <p>图片不会被删除，仍保留在图片库和其他选题中，之后可以从图库重新添加。</p>
        {!!notes.length && <p>另有 {notes.join('；')}，这些会保留在选题中。</p>}
      </div>,
      okText: '确认移出',
      okButtonProps: { danger: true },
      onOk: async () => {
        setRemovingPhotos(true)
        try {
          const result = await api<RemovePhotosResult>({
            method: 'POST',
            url: `/projects/${projectId}/photos/remove`,
            data: { photoIds: plan.removable },
          })
          setSelectedAlbumPhotoIds([])
          message.success(describeRemovalResult(result))
          refresh()
        } catch (reason) {
          message.error((reason as Error).message)
        } finally {
          setRemovingPhotos(false)
        }
      },
    })
  }

  /** 复制/移动做完之后。移动会让本选题少几张，要重取；复制不改本选题的相册，不必重取。 */
  const finishTransfer = (mode: TransferMode) => {
    setTransferOpen(false)
    setSelectedAlbumPhotoIds([])
    if (mode === 'MOVE') refresh()
  }

  const saveSelectors = async () => {
    setSaving(true)
    try {
      await api<ProjectSelector[]>({
        method: 'PUT',
        url: `/projects/${projectId}/selectors`,
        data: { userIds: selectorIds },
      })
      message.success('选片人已更新')
      setSelectorsOpen(false)
      await reload()
    } catch (reason) { message.error((reason as Error).message) } finally { setSaving(false) }
  }

  // 置顶只影响自己的选题列表，改完就地更新，不必整页重取。
  const togglePin = async () => {
    if (!data.project) return
    const pinned = !data.project.pinned
    setPinning(true)
    try {
      await api({ method: pinned ? 'PUT' : 'DELETE', url: `/projects/${projectId}/pin` })
      setSummary(current => ({ ...current, project: current.project && { ...current.project, pinned } }))
      message.success(pinned ? '已置顶，会排在选题列表最前面' : '已取消置顶')
    } catch (reason) { message.error((reason as Error).message) } finally { setPinning(false) }
  }

  // 只改状态、不提示也不刷新：由清理弹窗决定之后是否继续删图、何时刷新。
  const markCompleted = async () => {
    if (!data.project) return
    await api({ method: 'POST', url: `/projects/${projectId}/status`,
      data: { status: 'COMPLETED', version: data.project.version } })
  }

  const clearAlbumSelection = () => setSelectedAlbumPhotoIds([])
  const project = data.project
  const isEvent = project?.type === 'EVENT'
  const canEdit = hasPermission(user, 'PROJECT_CREATE')
  const canCreateRequest = hasPermission(user, 'REQUEST_CREATE')
  const canComplete = hasPermission(user, 'PROJECT_COMPLETE')
  const canAdopt = hasPermission(user, 'PROJECT_ADOPT')
  const canBatchDownload = hasPermission(user, 'PROJECT_DOWNLOAD')
  const canShare = hasPermission(user, 'PROJECT_SHARE')
  // 后端的删除是 PROJECT_DELETE（V62 从 PROJECT_CREATE 拆出）+ 本人创建或管理员，入口刻意只给管理员。
  const canDelete = user?.permissionGroupCode === 'ADMIN' && hasPermission(user, 'PROJECT_DELETE')
  // 详情页的计数对校区范围账号是裁剪过的，而删除入口只给全局范围的管理员，这里读到的是全量。
  const hasBusinessData = (project?.requestCount || 0) + (project?.photoCount || 0)
    + (project?.adoptionCount || 0) > 0
  // 与 PUT /photos/{id}、POST /photos/batch-tags 的方法级授权一致；逐张的归属/上传者限制由后端判断。
  const canTag = hasPermission(user, 'PHOTO_UPLOAD') || hasPermission(user, 'REQUEST_PHOTO_MANAGE')
  // 与 POST /projects/{id}/photos/remove 一致：和「从图库添加图片」同一条权限，且只在进行中的选题里。
  const canRemovePhotos = canAdopt && project?.status === 'ACTIVE'
  // 与 POST /projects/{id}/photos/transfer 一致：同一条权限；本选题结束后仍可复制出去，只是不能移动。
  const canTransferPhotos = canAdopt
  const canSelectPhotos = canBatchDownload || canTag || canRemovePhotos || canTransferPhotos || canShare
  const restoreSelection = useRef(returnView?.selected.map(photo => photo.id))
  useEffect(finishPhotoReturn, [])
  useEffect(() => {
    if (!albumReady || !project || !canSelectPhotos) return
    const restore = restoreSelection.current
    restoreSelection.current = undefined
    const valid = new Set(filteredPhotos.filter(photo => isDownloadableStatus(photo.status)).map(photo => photo.id))
    setSelectedAlbumPhotoIds(current => (restore ?? current).filter(id => valid.has(id)))
  }, [albumReady, canSelectPhotos, filteredPhotos, project])
  const presetTags = project?.tags || []
  const selectedAlbumPhotos = useMemo(
    () => data.photos.filter(photo => selectedAlbumIdSet.has(photo.id)), [data.photos, selectedAlbumIdSet])
  const hasSelectablePhotos = filteredPhotos.some(photo => isDownloadableStatus(photo.status))
  const selectionFull = selectedAlbumPhotoIds.length >= 200
  const albumActions = [
    ...(canTag ? [
      { key: 'add', label: '添加标签', icon: <TagsOutlined />, onClick: () => setTagMode('add') },
      { key: 'remove', label: '移除标签', icon: <MinusCircleOutlined />, onClick: () => setTagMode('remove') },
    ] : []),
    ...(canTransferPhotos ? [{ key: 'transfer', label: '复制/移动', icon: <SwapOutlined />,
      disabled: batchDownloading, onClick: () => setTransferOpen(true) }] : []),
    ...(canShare ? [{ key: 'share', label: '分享所选', icon: <ShareAltOutlined />,
      onClick: () => { setShareSelectedOnOpen(true); setShareOpen(true) } }] : []),
    ...(canRemovePhotos ? [{ key: 'detach', label: '移出选题', icon: <DisconnectOutlined />, danger: true,
      loading: removingPhotos, disabled: batchDownloading, onClick: confirmRemovePhotos }] : []),
  ]
  // 桌面按钮与手机菜单共用权限、确认流程和禁用原因。只有打开面板的操作注册快捷执行。
  const addPhotos = canAdopt && project?.status === 'ACTIVE'
  const showAddButton = addPhotos && (!mobile || !project?.canSelect)
  const openGallery = () => setGalleryOpen(true)
  const tools = project ? projectActions(
    addPhotos && !showAddButton && { label: '从图库添加图片', icon: <FileImageOutlined />, quick: true, onClick: openGallery },
    project.canManageSelection && {
      label: '指定选片人', icon: <TeamOutlined />, quick: true,
      onClick: () => {
        setSelectorIds((project.selectors || []).map(selector => String(selector.userId)))
        setSelectorsOpen(true)
      },
    },
    { label: '被引图片作者', icon: <TeamOutlined />, quick: true, onClick: () => setPhotographersOpen(true) },
    canViewWorklogs && { label: '本选题工时', icon: <ClockCircleOutlined />, quick: true, onClick: () => setWorklogsOpen(true) },
    canEdit && !['COMPLETED', 'CANCELLED'].includes(project.status) && {
      label: '编辑项目', icon: <EditOutlined />, quick: true,
      onClick: () => {
        editForm.setFieldsValue({
          title: project.title, description: project.description, tags: project.tags || [],
          publicPhotosOnly: !!project.publicPhotosOnly,
        })
        setEditOpen(true)
      },
    },
  ) : []
  const albumReason = albumError ? '相册加载失败，请重试' : '请等待相册加载完成'
  const management = project ? projectActions(
    canEdit && project.status === 'DRAFT' && {
      label: '启动项目', icon: <RocketOutlined />, onClick: () => void changeStatus('ACTIVE'),
    },
    canComplete && project.status === 'ACTIVE' && {
      label: '标记为已完成', icon: <CheckCircleOutlined />,
      disabled: isEvent && project.canManageSelection && !albumReady, reason: albumReason,
      onClick: () => isEvent && project.canManageSelection ? setCleanupMode('complete') : void changeStatus('COMPLETED'),
    },
    project.status === 'COMPLETED' && user?.permissionGroupCode === 'ADMIN' && { label: '重新开放', onClick: reopen },
    canEdit && ['DRAFT', 'ACTIVE'].includes(project.status) && {
      label: '取消项目', icon: <StopOutlined />, danger: true,
      onClick: () => modal.confirm({
        title: '确认取消这个项目？', content: '取消后不能再创建需求，已有记录会继续保留。',
        okText: '确认取消', okButtonProps: { danger: true }, onOk: () => changeStatus('CANCELLED'),
      }),
    },
    // 只有活动选题在结束时清理图片；创作选题的图是按需求交上来的成品，一张也不删。
    isEvent && project.canManageSelection && project.status === 'COMPLETED' && {
      label: `清理图片${project.deprecatedCount ? `（${DEPRECATED_TAG_LABEL} ${project.deprecatedCount}）` : ''}`,
      icon: <DeleteOutlined />, danger: true, disabled: !albumReady, reason: albumReason,
      onClick: () => setCleanupMode('cleanup'),
    },
    canDelete && {
      label: '删除选题', icon: <DeleteOutlined />, danger: true, disabled: hasBusinessData,
      reason: '选题下已有需求、图片或采用记录，只能取消，不能删除', onClick: confirmDelete,
    },
  ) : []
  const projectInfo = project && <>
    {project.description && <MarkdownRenderer value={project.description} />}
    <div className="project-preset-tags">
      <Typography.Text type="secondary"><TagsOutlined /> 预设标签</Typography.Text>
      {presetTags.length
        ? presetTags.map(tag => <Tag key={tag} color="blue" variant="filled" className="clickable-tag"
            onClick={() => onPhotoTagClick(tag)}>
            {tag}</Tag>)
        : <Typography.Text type="secondary">
            {isEvent ? '请先设置选片标签' : '允许自定义'}
          </Typography.Text>}
    </div>
    {project.publicPhotosOnly && <div className="project-preset-tags">
      <Typography.Text type="secondary"><CameraOutlined /> 拍摄者</Typography.Text>
      <Tag color="cyan" variant="filled">仅接收公共照片</Tag>
      <Typography.Text type="secondary">不计被引</Typography.Text>
    </div>}
    {(isEvent || !!project.selectors?.length) && <div className="project-preset-tags">
      <Typography.Text type="secondary"><TeamOutlined /> 选片人</Typography.Text>
      {project.selectors?.length
        ? project.selectors.map(selector => <Tag key={String(selector.userId)} variant="filled">
            {selector.displayName}</Tag>)
        : <Typography.Text type="secondary">尚未指定</Typography.Text>}
    </div>}
  </>
  const creator = project && <CreatorCard title="选题创建人" creator={project.creator} createdAt={project.createdAt} />

  return <DataState loading={loading} error={error} empty={!project} onRetry={reload}
    emptyText="找不到这个项目"
    emptyHint="它可能已经被删除，或者你参与的需求都不在这个项目下。">
    {project && <>
      <section className="project-detail-hero">
        <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate('/projects')}>返回项目列表</Button>
        <div className="project-detail-heading">
          <div>
            {mobile
              ? <ProjectIdentity project={project} pinning={pinning} onPin={() => void togglePin()} />
              : <Space><Tag variant="filled">项目 #{project.id}</Tag>
                  <Tag color={isEvent ? 'purple' : 'default'} variant="filled">
                    {isEvent ? '活动选题' : '创作选题'}</Tag>
                  <StatusTag value={project.status} /></Space>}
            <Typography.Title>{project.title}</Typography.Title>
            {!mobile && projectInfo}
          </div>
          <Space wrap className="project-actions">
            {!mobile && <Button icon={project.pinned ? <PushpinFilled /> : <PushpinOutlined />} loading={pinning}
              aria-pressed={!!project.pinned} onClick={() => void togglePin()}>
              {project.pinned ? '取消置顶' : '置顶'}</Button>}
            {project.canSelect && <Button type="primary" icon={<ScissorOutlined />}
              {...quickButton(() => navigate(`/projects/${projectId}/select`))}>进入选片</Button>}
            {showAddButton && <Button icon={<FileImageOutlined />} type={mobile ? 'primary' : 'default'}
              {...quickButton(openGallery)}>从图库添加图片</Button>}
            {canShare && <Button icon={<ShareAltOutlined />}
              {...quickButton(() => { setShareSelectedOnOpen(false); setShareOpen(true) })}>分享链接</Button>}
            {mobile
              ? <PageActionMenu items={[...tools, ...management]} ariaLabel="更多项目操作" />
              : tools.map(item => <Button key={item.label} icon={item.icon} {...quickButton(item.onClick)}>{item.label}</Button>)}
          </Space>
        </div>
      </section>

      {mobile ? <>
        <div className="project-jumps">
          <button type="button" aria-label="跳转到图片需求" aria-describedby="project-request-count"
            onClick={() => jumpToSection(requestsRef.current)}>
            图片需求 <strong id="project-request-count">{project.requestCount ?? 0}</strong><DownOutlined />
          </button>
          <button type="button" aria-label="跳转到项目相册" aria-describedby="project-photo-count"
            onClick={() => jumpToSection(galleryRef.current)}>
            项目相册 <strong id="project-photo-count">{project.photoCount ?? 0}</strong><DownOutlined />
          </button>
          <span>已采纳 <strong>{project.adoptionCount ?? 0}</strong></span>
        </div>
        <details className="project-info">
          <summary>项目资料{project.creator && <span>创建人 · {creatorHeading(project.creator)}</span>}<DownOutlined /></summary>
          <p>项目 #{project.id} · {projectStateCopy[project.status].description}</p>
          {projectInfo}
          {creator}
        </details>
      </> : <>
        <Row gutter={[16, 16]} className="project-summary">
          <Col span={8}><Card><Statistic title="图片需求" value={project.requestCount || 0} prefix={<UnorderedListOutlined />} /></Card></Col>
          <Col span={8}><Card><Statistic title="项目图片" value={project.photoCount || 0} prefix={<FileImageOutlined />} /></Card></Col>
          <Col span={8}><Card><Statistic title="已采纳" value={project.adoptionCount || 0} prefix={<CheckCircleOutlined />} /></Card></Col>
        </Row>
        {creator}
        <Card className={`state-guide state-${project.status.toLowerCase()}`}>
          <div>
            <Typography.Title level={4}>{projectStateCopy[project.status].title}</Typography.Title>
            <Typography.Paragraph>{projectStateCopy[project.status].description}</Typography.Paragraph>
          </div>
          <Space wrap>
            {management.map(item => {
              const button = <Button key={item.label} type={item.danger ? 'default' : 'primary'}
                icon={item.icon} danger={item.danger} disabled={item.disabled} onClick={item.onClick}>{item.label}</Button>
              // 禁用按钮不派发鼠标事件，提示挂在外层。
              return item.disabled && item.reason
                ? <Tooltip key={item.label} title={item.reason}><span style={{ display: 'inline-block' }}>{button}</span></Tooltip>
                : button
            })}
          </Space>
        </Card>
      </>}

      <Card ref={requestsRef} className="project-requests" tabIndex={mobile ? -1 : undefined}
        title="图片需求" extra={canCreateRequest && ['DRAFT', 'ACTIVE'].includes(project.status) &&
        <Button type="primary" icon={<PlusOutlined />} {...quickButton(() => setRequestOpen(true))}>新建需求</Button>}>
        <ProjectRequestTable requests={data.requests} campuses={data.campuses} onOpen={onOpenRequest} mobile={mobile}
          emptyText={canViewRequests ? '这个项目还没有图片需求'
            : '你的权限组没有需求访问权限，这里不显示需求'} />
      </Card>

      <Card
        ref={galleryRef}
        tabIndex={mobile ? -1 : undefined}
        className="project-photo-gallery"
        title={albumLoading ? '项目相册（加载中）' : albumError ? '项目相册' : filtersActive
          ? `项目相册（${filteredPhotos.length} / ${data.photos.length}）`
          : `项目相册（${data.photos.length}）`}
        extra={canSelectPhotos && <Button type="link" disabled={!albumReady || !hasSelectablePhotos || batchDownloading}
          onClick={selectAllVisiblePhotos}>{filtersActive ? '全选筛选结果' : '全选'}</Button>}
      >
        <DataState loading={albumLoading} fallback={<PhotoGridPlaceholder />} error={albumError} onRetry={reloadAlbum}>
        {!!data.photos.length && <ProjectPhotoFilterBar value={photoFilters} onChange={updatePhotoFilters} compact={mobile}
          tagOptions={tagFilterOptions} photographerOptions={photographerOptions}
          historyScope={`project:${projectId}`} />}
        {filteredPhotos.length ? <>
          <Row gutter={[16, 20]} className="photo-grid">
            {pagedPhotos.map(photo => {
              const selected = selectedAlbumIdSet.has(photo.id)
              const downloadable = isDownloadableStatus(photo.status)
              return <Col xs={24} sm={12} lg={8} xxl={6} key={photo.id} data-photo-id={photo.id}>
                <ProjectPhotoCard
                  photo={photo}
                  requestLabel={requestTitles.get(String(photo.requestId))
                    || (photo.requestId ? `需求 #${photo.requestId}` : '未关联需求')}
                  adopted={adoptedPhotoIds.has(String(photo.id))}
                  selected={selected}
                  selectable={canSelectPhotos && downloadable}
                  selectDisabled={batchDownloading || (selectionFull && !selected)}
                  downloadable={canBatchDownload && downloadable}
                  canAdopt={canAdopt}
                  adoptDisabled={project.status !== 'ACTIVE' || photo.status !== 'AVAILABLE'}
                  marking={markingPhotoId === photo.id}
                  activeTags={photoFilters.tags}
                  placeholderImages={placeholderImages}
                  shortcuts={shortcuts}
                  onToggleSelect={onToggleAlbumPhoto}
                  onSelectRange={onSelectAlbumRange}
                  onOpenDetail={hasPermission(user, 'PHOTO_VIEW') ? onOpenPhotoDetail : undefined}
                  onDownload={onDownloadPhoto}
                  onToggleAdoption={onToggleAdoption}
                  onTagClick={onPhotoTagClick} />
              </Col>
            })}
          </Row>
          {/* 勾选跨页保留（selectedAlbumPhotoIds 按 id 累加），翻页和改每页张数都不清空。 */}
          <ListPagination className="project-photo-pagination"
            page={currentPhotoPage} pageSize={photoPage.pageSize} total={filteredPhotos.length}
            sizes={PHOTO_PAGE_SIZES} showTotal={total => `共 ${total} 张`}
            onChange={changePhotoPage} />
        </> : <div className="empty-state">
          {data.photos.length ? '没有符合筛选条件的图片' : '这个选题还没有上传图片'}
          {!data.photos.length && filtersActive && <Button type="link" onClick={() => updatePhotoFilters(emptyProjectPhotoFilters)}>
            清空筛选</Button>}
        </div>}
        </DataState>
      </Card>

      {albumReady && !!selectedAlbumPhotoIds.length && (
        <div className="photo-selection-dock liquid-glass-host" role="region" aria-label="选题已选图片快捷操作">
          <LiquidGlassSurface
            preset="floatingDock"
            snapshot=".app-shell-main"
            refreshKey={`project:${projectId}:${currentPhotoPage}`}
          />
          <div className="photo-selection-dock-inner" data-liquid-ignore="">
            <span className="photo-selection-dock-count">
              已选 <strong>{selectedAlbumPhotoIds.length}</strong> 张
            </span>
            <Space size={8} wrap>
              <PhotoSelectionActions actions={albumActions} />
              {canBatchDownload && <Button size="small" type="primary" icon={<DownloadOutlined />}
                loading={batchDownloading} onClick={() => void batchDownload()}>打包下载</Button>}
              <Button size="small" type="text" disabled={batchDownloading}
                onClick={clearAlbumSelection}>清空</Button>
            </Space>
          </div>
        </div>
      )}

      {reopenPrompt && <ReasonDialog prompt={reopenPrompt} onClose={() => setReopenPrompt(null)} />}
      <Modal title="新建图片需求" width={780} open={requestOpen} onCancel={() => setRequestOpen(false)}
        onOk={createRequest} okText={publishMode === 'publish' ? '创建并发布' : '保存草稿'} confirmLoading={saving}>
        <Typography.Paragraph type="secondary">{project.title}</Typography.Paragraph>
        <Form form={requestForm} layout="vertical"
          initialValues={{ publishMode: project.status === 'ACTIVE' ? 'publish' : 'draft' }} requiredMark={false}>
          <Form.Item label="建立方式" name="publishMode">
            <Radio.Group optionType="button" buttonStyle="solid" options={[
              { value: 'publish', label: '立即向多校区发布', disabled: project.status !== 'ACTIVE' },
              { value: 'draft', label: '保存单校区草稿' },
            ]} />
          </Form.Item>
          <Form.Item label="需求标题" name="title" rules={[{ required: true, message: '请输入需求标题' }, { max: 200 }]}>
            <Input placeholder="例如：毕业典礼现场图片" />
          </Form.Item>
          <Form.Item label="拍摄说明" name="description">
            <MarkdownEditor placeholder="使用 Markdown 说明场景、人物、构图和交付标准；可上传说明图片" />
          </Form.Item>
          <Form.Item label={publishMode === 'publish' ? '发布校区' : '草稿校区'} name="campusIds"
            extra={publishMode === 'publish' ? '每个校区独立建立；个别校区失败不会撤销其他已成功需求' : '草稿仍按原流程保存，检查后可单独发布'}
            rules={[{ required: true, message: '请至少选择一个校区' }]}>
            <Select mode="multiple" maxCount={publishMode === 'draft' ? 1 : undefined}
              showSearch optionFilterProp="label" maxTagCount="responsive"
              options={data.campuses.filter(c => c.enabled).map(c => ({ value: c.id, label: c.name }))}
              placeholder={publishMode === 'publish' ? '可同时选择多个校区' : '选择一个校区'} />
          </Form.Item>
          <Form.Item label="指派给" name="assigneeId"
            extra="可选。被指派人需有「需求访问、接受和提交」权限并能访问所选校区；发布后直接成为参与人">
            <RequestAssigneeSelect campusIds={requestCampusIds} />
          </Form.Item>
          <Form.Item label="截止时间" name="deadline" rules={[{ required: true, message: '请选择截止时间' }]}>
            <DatePicker showTime format="YYYY-MM-DD HH:mm" disabledDate={date => date.isBefore(dayjs(), 'day')} style={{ width: '100%' }} />
          </Form.Item>
        </Form>
      </Modal>

      <Modal title="编辑项目信息" width={760} open={editOpen} onCancel={() => setEditOpen(false)} onOk={updateProject}
        okText="保存修改" confirmLoading={saving}>
        <Form form={editForm} layout="vertical" requiredMark={false}>
          <Form.Item label="项目名称" name="title" rules={[{ required: true, message: '请输入项目名称' }, { max: 200 }]}><Input /></Form.Item>
          <Form.Item label="项目说明" name="description">
            <MarkdownEditor placeholder="使用 Markdown 说明选题方向、内容范围和交付目标；可上传说明图片" />
          </Form.Item>
          <Form.Item label="预设标签" name="tags" rules={tagRules}
            extra="需求上传图片时只能从这些标签中选择（清空则允许自定义）；在选题里给图片加标签和上传链接的上传者打标签时，预设只是候选，也可以自己输入。修改不会改动图片上已有的标签。">
            <TagSelect placeholder="输入后回车添加预设标签" />
          </Form.Item>
          <Form.Item name="publicPhotosOnly" valuePropName="checked"
            extra="打开后，需求交付、选题相册直传、批量上传、上传链接，以及从图库添加 / 复制 / 移动进来的图，拍摄者都必须是「公共照片」。公共照片不属于任何人、不计入被引；上传链接里传公共照片不能申报工时。修改不会改动相册里已有的图。">
            <Checkbox>本选题仅接收公共照片</Checkbox>
          </Form.Item>
        </Form>
      </Modal>

      {/* 和下面几个弹窗一样按需加载：只有点了「从图库添加图片」才需要这段代码。 */}
      {galleryOpen && canAdopt && hasPermission(user, 'PHOTO_VIEW') && <Suspense fallback={null}>
        <LibraryPickerModal open={galleryOpen} projectId={projectId}
          onClose={() => setGalleryOpen(false)} onAdded={() => void reload()} />
      </Suspense>}
      {worklogsOpen && <Suspense fallback={null}>
        <ProjectWorklogsDrawer open={worklogsOpen} projectId={projectId} projectTitle={project.title}
          onClose={() => setWorklogsOpen(false)} />
      </Suspense>}
      <Modal title="指定选片人" width={620} open={selectorsOpen} onCancel={() => setSelectorsOpen(false)}
        onOk={saveSelectors} okText="保存名单" confirmLoading={saving}>
        <Typography.Paragraph type="secondary">
          选片人可以打开这个选题的选片页，逐张打标签、标记{DEPRECATED_TAG_LABEL}，并对图片做裁切和旋转。
          被指派本身就是查看这个选题的凭据——不必先让他接一条需求，也不需要图库权限。
          新加入的人会收到一条站内通知。
          {isEvent
            ? `活动选题完成后，标记为${DEPRECATED_TAG_LABEL}的图片可由负责人确认清理。`
            : `创作选题结束时不会删除任何图片，${DEPRECATED_TAG_LABEL}只是一个标记。`}
        </Typography.Paragraph>
        {/*
          唯一的前置条件，写在这里而不是等他打开页面报 403：指派放行的是「看不看得到
          这一个选题」，不是「进不进得了选题模块」，后者仍由权限组决定。三个内置权限组
          都带这条权限，所以只有自建的「无任何选题权限」权限组会撞上。
        */}
        <Typography.Paragraph type="secondary">
          前提：对方的权限组要有「选题查看」权限。内置的管理员、部长和校区负责人都有；
          若自建的权限组一条选题权限都没勾，他会打不开选片页。
        </Typography.Paragraph>
        <Select mode="multiple" style={{ width: '100%' }} loading={candidatesLoading}
          value={selectorIds} onChange={setSelectorIds} showSearch
          optionFilterProp="label" maxCount={50} allowClear placeholder="搜索姓名或账号"
          options={selectorCandidates.map(candidate => ({
            value: String(candidate.userId),
            label: `${candidate.displayName}（${candidate.username}）`,
          }))} />
      </Modal>

      <BatchTagModal mode={tagMode} photos={selectedAlbumPhotos} projectId={projectId}
        presets={tagFilterOptions} onClose={() => setTagMode(null)} onDone={applyTaggedPhotos} />
      {shareOpen && <Suspense fallback={null}>
        <ProjectShareLinksModal projectId={projectId} open onClose={() => setShareOpen(false)}
          uploadLinksAvailable={project.status === 'ACTIVE'}
          selectedPhotoIds={selectedAlbumPhotoIds}
          startWithSelected={shareSelectedOnOpen} />
      </Suspense>}
      {transferOpen && <Suspense fallback={null}>
        <ProjectPhotoTransferModal open projectId={projectId} projectActive={project.status === 'ACTIVE'}
          photos={selectedAlbumPhotos} adoptedIds={adoptedPhotoIds}
          onClose={() => setTransferOpen(false)} onDone={finishTransfer} />
      </Suspense>}
      {photographersOpen && <Suspense fallback={null}>
        <AdoptedPhotographersModal projectId={projectId} open
          onClose={() => setPhotographersOpen(false)} />
      </Suspense>}
      {cleanupMode && <Suspense fallback={null}>
        <SelectionCleanupModal key={cleanupMode} open mode={cleanupMode} project={project} photos={data.photos}
          onCancel={() => setCleanupMode(null)} onComplete={markCompleted} onFinished={reload} />
      </Suspense>}
      {batchProgress.modal}
    </>}
  </DataState>
}
