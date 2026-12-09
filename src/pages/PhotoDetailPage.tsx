import {
  Alert, App, Button, Card, Col, Descriptions, Image, Input, Modal, Row, Skeleton, Space, Tag, Typography,
} from 'antd'
import {
  ArrowLeftOutlined, DeleteOutlined, DownloadOutlined, EditOutlined, FolderAddOutlined, LeftOutlined,
  RightOutlined, StarFilled, StarOutlined,
} from '@ant-design/icons'
import { lazy, Suspense, useCallback, useEffect, useMemo, useState } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router-dom'
import dayjs from 'dayjs'
import { api, emptyPage, qs } from '../api'
import { DataState, formatBytes, PageTitle, PhotoStatusTag } from '../components'
import { useAuth } from '../auth'
import { useLoad, useRefreshOnResume } from '../hooks'
import { hasPermission, isAdministrator } from '../permissions'
import PhotoMetadataModal from '../PhotoMetadataModal'
import PhotoHistogram from '../PhotoHistogram'
import { AnimatedPhotoStage } from '../AnimatedPhoto'
import { useLocalImageUrl } from '../useLocalImageUrl'
import { refreshPhotoPreviewUrl } from '../previewRefresh'
import { PhotoPlaceholder } from '../photoPlaceholder'
import type { EntityId, PageData, Photo, Project } from '../types'
import {
  photoLibraryRequestParams, readPhotoLibraryFilters, withPhotoLibrarySearch, writePhotoLibraryFilters,
} from '../photoLibrarySearch'
import { findPhotoNeighbors, pickEdgePhotoId } from '../photoNeighbors'
import {
  neighborsInList, projectPhotoDetailPath, readProjectContext, readProjectNavState, rememberProjectAlbumFocus,
} from '../projectPhotoContext'

const ProjectPickerTable = lazy(() => import('../ProjectPickerTable'))

/** 详情页连续翻「上一张 / 下一张」时复用同一屏图库列表，避免因路由重挂每翻一张都重拉整页 /photos。 */
const LIBRARY_PAGE_CACHE_TTL_MS = 60_000
let cachedLibraryPage: { key: string; at: number; data: PageData<Photo> } | null = null
if (typeof window !== 'undefined') {
  window.addEventListener('preview-generation-succeeded', () => { cachedLibraryPage = null })
}
import type { ProjectPhotoNavState } from '../projectPhotoContext'

function isLinkedToProject(photo: Photo, projectId: EntityId) {
  return photo.relatedProjects?.some(project => String(project.id) === String(projectId))
    || photo.relatedProjectIds?.some(id => String(id) === String(projectId))
    || false
}

function withProjectLink(photo: Photo, project: Project): Photo {
  if (isLinkedToProject(photo, project.id)) return photo
  const onlyHasLegacyProjectIds = !photo.relatedProjects?.length && !!photo.relatedProjectIds?.length
  return {
    ...photo,
    relatedProjectIds: [...new Set([...(photo.relatedProjectIds || []), project.id])],
    relatedProjects: onlyHasLegacyProjectIds
      ? photo.relatedProjects
      : [...(photo.relatedProjects || []), { id: project.id, title: project.title }],
  }
}

export default function PhotoDetailPage({ favoritesOnly = false }: { favoritesOnly?: boolean }) {
  const { photoId } = useParams()
  const navigate = useNavigate()
  const location = useLocation()
  const libraryRoot = favoritesOnly ? '/favorites' : '/photos'
  // 从选题相册点进来的（URL 带 ?project=）：返回回到那个选题，上一张 / 下一张在那个相册里翻。
  // 见 src/projectPhotoContext.ts。
  const projectContext = favoritesOnly ? null : readProjectContext(location.search)
  const navProjectPhotoIds = readProjectNavState(location.state)
  const { message, modal } = App.useApp()
  const { user } = useAuth()
  const canAddToProject = hasPermission(user, 'PROJECT_ADOPT')
  const canDelete = hasPermission(user, 'PHOTO_DELETE')
  const canDownload = hasPermission(user, 'PHOTO_DOWNLOAD')
  // 管理员可以直接改拍摄者等信息（不经通讯录）；上传中 / 处理中的图片后端不让改。
  const canEditMetadata = isAdministrator(user)
  const [editingMetadata, setEditingMetadata] = useState(false)
  const [favoriteSaving, setFavoriteSaving] = useState(false)
  const [projectPickerOpen, setProjectPickerOpen] = useState(false)
  const [projectSaving, setProjectSaving] = useState(false)
  const [selectedProjectId, setSelectedProjectId] = useState<EntityId | null>(null)
  const [projectFilters, setProjectFilters] = useState({ page: 1, keyword: '' })
  const { data: photo, setData: setPhoto, loading, error, reload, refresh } = useLoad(
    () => photoId
      ? api<Photo>({ url: `/photos/${photoId}` })
      : Promise.reject(new Error('图片 ID 无效')),
    null as Photo | null,
    [photoId],
  )
  useRefreshOnResume(refresh)
  // 预览图取不回来多半只是签名过期，先重取一次地址（详见 src/previewRetry.ts）。
  // 大图和直方图共用这一份结果，所以重试一次两处一起恢复。
  const localImage = useLocalImageUrl(
    photo?.thumbnailUrl,
    useCallback(() => (photoId ? refreshPhotoPreviewUrl(photoId) : Promise.resolve(undefined)), [photoId]),
  )
  useEffect(() => {
    const onPreviewRegenerated = () => void reload()
    window.addEventListener('preview-generation-succeeded', onPreviewRegenerated)
    return () => window.removeEventListener('preview-generation-succeeded', onPreviewRegenerated)
  }, [reload])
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

  // 「上一张 / 下一张」的顺序就是用户进来时那一屏图库的顺序：详情页 URL 里带着
  // 同一套筛选条件，照它重新取一页列表就能把当前图片定位回去（见 src/photoNeighbors.ts）。
  const libraryFilters = readPhotoLibraryFilters(new URLSearchParams(location.search))
  const libraryTagKey = JSON.stringify(libraryFilters.tags)
  const libraryPageParams = (page: number) => photoLibraryRequestParams(libraryFilters, { page, favoritesOnly })
  const libraryPageCacheKey = JSON.stringify(libraryPageParams(libraryFilters.page))
  const { data: libraryPage } = useLoad(
    async () => {
      if (projectContext) return emptyPage<Photo>()
      if (cachedLibraryPage && cachedLibraryPage.key === libraryPageCacheKey
          && Date.now() - cachedLibraryPage.at < LIBRARY_PAGE_CACHE_TTL_MS) {
        return cachedLibraryPage.data
      }
      const pageData = await api<PageData<Photo>>({ url: '/photos', params: libraryPageParams(libraryFilters.page) })
      cachedLibraryPage = { key: libraryPageCacheKey, at: Date.now(), data: pageData }
      return pageData
    },
    emptyPage<Photo>(),
    [libraryFilters.page, libraryFilters.pageSize, libraryFilters.keyword, libraryFilters.status,
      libraryTagKey, favoritesOnly, projectContext, libraryPageCacheKey],
  )
  const photoAsList = useMemo(() => (photo ? [photo] : []), [photo])
  // 选题里的顺序优先用点进来时带的那一份（套过相册筛选）；直链或刷新丢了 state 时，
  // 退回按整个相册的顺序翻——和选题详情页不加筛选时看到的一样。
  const { data: fallbackProjectPhotoIds } = useLoad(async () => {
    if (!projectContext || navProjectPhotoIds) return null
    const params = { pageSize: 100, projectId: projectContext, includeAllStatuses: true }
    const first = await api<PageData<Photo>>({ url: '/photos', params: { ...params, page: 1 } })
    const rest = await Promise.all(Array.from({ length: Math.max(0, first.totalPages - 1) },
      (_, index) => api<PageData<Photo>>({ url: '/photos', params: { ...params, page: index + 2 } })))
    return [first, ...rest].flatMap(page => page.items).map(item => String(item.id))
  }, null as string[] | null, [projectContext, !!navProjectPhotoIds])
  const projectPhotoIds = navProjectPhotoIds ?? fallbackProjectPhotoIds
  const projectNeighbors = neighborsInList(projectPhotoIds, photoId)
  const libraryNeighbors = findPhotoNeighbors(libraryPage, photoId)
  const neighbors = projectContext
    ? { positioned: projectNeighbors.positioned, previous: projectNeighbors.previous, next: projectNeighbors.next }
    : libraryNeighbors
  const [movingTo, setMovingTo] = useState<'previous' | 'next' | null>(null)
  useEffect(() => {
    // 记下最后看的那张，回到选题时滚到它那里。
    if (projectContext && photoId) rememberProjectAlbumFocus(projectContext, photoId)
  }, [projectContext, photoId])
  const backToProject = (replace = false) => {
    if (projectContext) navigate(`/projects/${projectContext}`, { replace })
  }

  const goToNeighbor = async (direction: 'previous' | 'next') => {
    if (projectContext) {
      const targetId = direction === 'previous' ? projectNeighbors.previous : projectNeighbors.next
      if (!targetId) return
      const state: ProjectPhotoNavState = { projectPhotoIds: projectPhotoIds ?? [] }
      navigate(projectPhotoDetailPath(targetId, projectContext), { state })
      return
    }
    const neighbor = direction === 'previous' ? libraryNeighbors.previous : libraryNeighbors.next
    if (!neighbor || movingTo) return
    setMovingTo(direction)
    try {
      // 同页内相邻图片的 ID 已经在手上，只有跨页才需要再取一页拿边上那张。
      const targetId = neighbor.id ?? pickEdgePhotoId(
        await api<PageData<Photo>>({ url: '/photos', params: libraryPageParams(neighbor.page) }),
        direction === 'previous' ? 'last' : 'first',
      )
      if (targetId === null) {
        message.warning('这个方向上已经没有图片了，可能刚被删除或移出了当前筛选条件。')
        return
      }
      navigate(withPhotoLibrarySearch(
        `${libraryRoot}/${targetId}`,
        `?${writePhotoLibraryFilters({ ...libraryFilters, page: neighbor.page })}`,
      ))
    } catch (reason) {
      message.error(`切换图片失败：${(reason as Error).message}`)
    } finally {
      setMovingTo(null)
    }
  }

  const neighborTitle = (direction: 'previous' | 'next') => {
    const label = direction === 'previous' ? '上一张' : '下一张'
    if (direction === 'previous' ? neighbors.previous : neighbors.next) return `查看${label}图片`
    if (!neighbors.positioned) {
      return `无法确定这张图片在${projectContext ? '选题相册' : '图片库'}中的位置，${label}不可用`
    }
    return direction === 'previous' ? '已经是第一张图片' : '已经是最后一张图片'
  }

  const download = async () => {
    if (!photo) return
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

  const toggleFavorite = async () => {
    if (!photo || favoriteSaving) return
    const nextFavorited = !photo.favorited
    setFavoriteSaving(true)
    setPhoto(current => current ? { ...current, favorited: nextFavorited } : current)
    try {
      await api<void>({
        method: nextFavorited ? 'PUT' : 'DELETE',
        url: `/photos/${photo.id}/favorite`,
      })
      message.success(nextFavorited ? '已收藏图片' : '已取消收藏')
    } catch (reason) {
      setPhoto(current => current?.id === photo.id ? { ...current, favorited: photo.favorited } : current)
      message.error(`${nextFavorited ? '收藏' : '取消收藏'}失败：${(reason as Error).message}`)
    } finally {
      setFavoriteSaving(false)
    }
  }

  const remove = () => {
    if (!photo) return
    modal.confirm({
      title: '确认删除图片？',
      content: '图片记录及 OSS 中的成品图、缩略图和保留原图都将被永久删除，此操作无法撤销。',
      okText: '确认删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      async onOk() {
        await api({ method: 'DELETE', url: `/photos/${photo.id}` })
        message.success('图片已删除')
        if (projectContext) backToProject(true)
        else navigate(withPhotoLibrarySearch(libraryRoot, location.search), { replace: true })
      },
    })
  }

  const openProjectPicker = () => {
    setProjectFilters({ page: 1, keyword: '' })
    setSelectedProjectId(null)
    setProjectPickerOpen(true)
  }

  const closeProjectPicker = () => {
    setProjectPickerOpen(false)
    setSelectedProjectId(null)
  }

  const addToProject = async () => {
    if (!photo || !selectedProjectId) {
      message.warning('请选择一个选题项目')
      return
    }
    const project = activeProjects.items.find(item => String(item.id) === String(selectedProjectId))
    if (!project) {
      message.error('所选项目已不在当前列表中，请重新选择')
      setSelectedProjectId(null)
      return
    }

    setProjectSaving(true)
    try {
      await api({
        method: 'POST',
        url: `/projects/${project.id}/photos`,
        data: { photoIds: [photo.id] },
      })
      setPhoto(current => current ? withProjectLink(current, project) : current)
      closeProjectPicker()
      message.success(`已将图片添加到选题项目“${project.title}”`)
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setProjectSaving(false)
    }
  }

  return <>
    <PageTitle eyebrow="PHOTO DETAIL" title={photo?.title || '图片详情'}
      description={photo ? `图片 #${photo.id} · ${photo.photographerName}` : '正在读取图片信息…'}
      extra={<>
        {projectContext
          ? <Button icon={<ArrowLeftOutlined />} onClick={() => backToProject()}>返回选题</Button>
          : <Button icon={<ArrowLeftOutlined />}
              onClick={() => navigate(withPhotoLibrarySearch(libraryRoot, location.search))}>
              {favoritesOnly ? '返回收藏图片' : '返回图片库'}
            </Button>}
        <Button icon={<LeftOutlined />} disabled={!neighbors.previous} loading={movingTo === 'previous'}
          title={neighborTitle('previous')} onClick={() => void goToNeighbor('previous')}>上一张</Button>
        <Button icon={<RightOutlined />} disabled={!neighbors.next} loading={movingTo === 'next'}
          title={neighborTitle('next')} onClick={() => void goToNeighbor('next')}>下一张</Button>
        {photo && <Button icon={photo.favorited ? <StarFilled /> : <StarOutlined />}
          loading={favoriteSaving} aria-pressed={photo.favorited}
          aria-label={photo.favorited ? '取消收藏当前图片' : '收藏当前图片'}
          title={photo.favorited ? '取消收藏当前图片' : '收藏当前图片'}
          onClick={event => { event.stopPropagation(); void toggleFavorite() }}>
          {photo.favorited ? '取消收藏' : '收藏图片'}
        </Button>}
        {photo && canAddToProject && <Button icon={<FolderAddOutlined />}
          disabled={photo.status !== 'AVAILABLE'}
          title={photo.status === 'AVAILABLE' ? undefined : '仅可用图片可以添加到项目'}
          onClick={openProjectPicker}>添加到项目</Button>}
        {photo && canEditMetadata && <Button icon={<EditOutlined />}
          disabled={photo.status !== 'AVAILABLE' && photo.status !== 'ARCHIVED'}
          title={photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED' ? undefined : '图片处理完成后才能修改信息'}
          onClick={() => setEditingMetadata(true)}>编辑信息</Button>}
        {photo && canDelete && <Button danger icon={<DeleteOutlined />} onClick={remove}>删除图片</Button>}
        {photo && canDownload && <Button type="primary" icon={<DownloadOutlined />}
          onClick={() => void download()}>下载原图</Button>}
      </>} />

    <DataState loading={loading} error={error} empty={!photo} onRetry={reload}
      emptyText="找不到这张图片"
      emptyHint="它可能已经被删除，或者不在你有权查看的校区里。">
      {photo && <Row gutter={[24, 24]} className="photo-detail-layout">
        <Col xs={24} xl={16}>
          <Space direction="vertical" size="large" style={{ width: '100%' }}>
            <Card className="photo-detail-preview-card">
              <div className="photo-detail-image">
                {(() => {
                  const staticPreview = localImage.status === 'ready'
                    ? <Image src={localImage.url} alt={photo.title || `图片 ${photo.id}`} />
                    : localImage.status === 'loading'
                      ? <Skeleton.Image active />
                      : <PhotoPlaceholder seed={photo.id}
                        note={localImage.status === 'error' ? localImage.message : undefined}>
                        <span>{photo.title?.slice(0, 1) || '图'}</span>
                      </PhotoPlaceholder>
                  // 动图：进来就循环播放，暂停回到首帧；静态首帧预览在加载期间和失败时顶上。
                  return photo.animated && photo.animationUrl
                    ? <AnimatedPhotoStage key={photo.id} src={photo.animationUrl} poster={staticPreview}
                      alt={photo.title || `图片 ${photo.id}`} />
                    : staticPreview
                })()}
              </div>
            </Card>
            {/* 动图不画直方图：首帧代表不了整段动画的曝光。 */}
            {!photo.animated && <Card title="曝光直方图" extra={<Typography.Text type="secondary">浏览器本地生成</Typography.Text>}>
              {localImage.status === 'ready'
                ? <PhotoHistogram imageUrl={localImage.url} alt={photo.title || `图片 ${photo.id}`} />
                : localImage.status === 'loading'
                  ? <Skeleton active paragraph={{ rows: 3 }} title={false} />
                  : localImage.status === 'error'
                    ? <Alert type="info" showIcon message={`${localImage.message}，无法生成曝光直方图。`} />
                    : <Alert type="info" showIcon message="预览图生成后即可分析曝光分布。" />}
            </Card>}
          </Space>
        </Col>
        <Col xs={24} xl={8}>
          <Card className="photo-detail-info-card" title="图片信息">
            <Typography.Paragraph className="photo-detail-description" type="secondary">
              {photo.description || '暂无图片说明'}
            </Typography.Paragraph>
            {!!photo.tags?.length && <Space className="photo-detail-tags" size={[4, 6]} wrap>
              {photo.tags.map(tag => <Tag variant="filled" key={tag}>{tag}</Tag>)}
            </Space>}
            <Descriptions column={1} size="small" items={[
              { key: 'status', label: '状态', children: <PhotoStatusTag photo={photo} /> },
              // 悬浮提示在手机上看不到，详情页把失败原因单独列一行。
              ...(photo.status === 'UPLOADING' && photo.failureReason
                ? [{ key: 'failure', label: '失败原因', children: photo.failureReason }] : []),
              { key: 'adoption', label: '采纳状态', children: photo.adoptionCount
                ? <Tag color="gold">已采纳 × {photo.adoptionCount}</Tag> : '未采纳' },
              { key: 'projects', label: '关联项目', children: photo.relatedProjects?.length
                ? <Space size={4} wrap>{photo.relatedProjects.map(project =>
                    <Tag key={project.id} color="blue">{project.title}</Tag>)}</Space>
                : photo.relatedProjectIds?.length
                  ? <Space size={4} wrap>{photo.relatedProjectIds.map(projectId =>
                      <Tag key={projectId} color="blue">项目 #{projectId}</Tag>)}</Space>
                  : '无关联项目' },
              { key: 'photographer', label: '拍摄者', children: `${photo.photographerName} · ${photo.photographerStudentId}` },
              { key: 'taken', label: '拍摄时间', children: dayjs(photo.takenAt).format('YYYY-MM-DD HH:mm') },
              { key: 'size', label: '文件信息', children: `${photo.width || '-'} × ${photo.height || '-'} · ${formatBytes(photo.size)}`
                + (photo.animated ? ' · 动图（原样保存，未压缩）' : '') },
              { key: 'previewSize', label: '预览图体积', children: photo.thumbnailSize == null ? '-' : formatBytes(photo.thumbnailSize) },
              { key: 'file', label: '归档文件名', children: photo.storedFileName },
            ]} />
          </Card>
        </Col>
      </Row>}
    </DataState>

    {photo && canEditMetadata && <PhotoMetadataModal key={`${photo.id}:${photo.version}`} photo={photo}
      open={editingMetadata} onClose={() => setEditingMetadata(false)}
      onSaved={saved => {
        setPhoto(saved)
        setEditingMetadata(false)
      }} />}

    <Modal title="添加图片到选题项目" width={760} open={projectPickerOpen}
      onCancel={() => { if (!projectSaving) closeProjectPicker() }}
      onOk={() => void addToProject()}
      okText="添加到所选项目" okButtonProps={{ disabled: !selectedProjectId }}
      confirmLoading={projectSaving} maskClosable={!projectSaving} closable={!projectSaving}
      cancelButtonProps={{ disabled: projectSaving }} destroyOnHidden>
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
          添加后图片只会进入项目相册，不会自动标记为采纳。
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
              photos={photoAsList}
              selectedProjectId={selectedProjectId}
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
  </>
}
