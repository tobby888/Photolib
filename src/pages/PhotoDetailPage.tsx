import PageActionMenu from '../PageActionMenu'
import './photoDetail.css'
import {
  Alert, App, Button, Card, Col, Descriptions, Image, Input, Modal, Row, Skeleton, Space, Tag, Typography,
} from 'antd'
import {
  ArrowLeftOutlined, DeleteOutlined, DownloadOutlined, EditOutlined, FolderAddOutlined, LeftOutlined,
  RightOutlined, StarFilled, StarOutlined,
} from '@ant-design/icons'
import { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router-dom'
import dayjs from 'dayjs'
import { api, emptyPage, qs } from '../api'
import { DataState, PhotoStatusTag } from '../components'
import { useAuth } from '../auth'
import { useDetailTitle } from '../branding'
import { useLoad, useRefreshOnResume } from '../hooks'
import { useAlbumLoader } from '../useAlbumLoader'
import {
  collectAlbumPages, forgetSelectedPhoto, photoListKey, photoScope, readPhotoTab, rememberPhotoList, rememberViewedPhoto,
} from '../photoBrowse'
import { hasPermission, isAdministrator } from '../permissions'
import PhotoMetadataModal from '../PhotoMetadataModal'
import PhotoAnalysis from '../photoAnalysis/PhotoAnalysis'
import TechnicalPanel from '../photoAnalysis/TechnicalPanel'
import { useTechnicalInfo } from '../photoAnalysis/usePhotoAnalysis'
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
let cachedLibraryPage: { key: string; at: number; data: PageData<Pick<Photo, 'id'>> } | null = null
if (typeof window !== 'undefined') {
  window.addEventListener('preview-generation-succeeded', () => { cachedLibraryPage = null })
}
import type { ProjectPhotoNavState } from '../projectPhotoContext'

function AnalysisPlaceholder() {
  return <Row gutter={[24, 24]} className="photo-detail-layout" aria-busy="true" aria-label="正在加载图片">
    <Col span={24}>
      <section className="pa-workbench pa-placeholder">
        <div className="pa-layout">
          <div className="pa-visual">
            <div className="pa-stage" />
            <div className="pa-sampling"><Skeleton title={false} paragraph={{ rows: 2 }} /></div>
          </div>
          <div className="pa-panel"><Skeleton paragraph={{ rows: 7 }} /></div>
        </div>
      </section>
    </Col>
    <Col xs={24} lg={14}><div className="pa-placeholder"><Skeleton paragraph={{ rows: 3 }} /></div></Col>
    <Col xs={24} lg={10}><div className="pa-placeholder"><Skeleton paragraph={{ rows: 3 }} /></div></Col>
  </Row>
}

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
  const { user } = useAuth()
  const libraryRoot = favoritesOnly ? '/favorites' : '/photos'
  // 从选题相册点进来的（URL 带 ?project=）：返回回到那个选题，上一张 / 下一张在那个相册里翻。
  // 见 src/projectPhotoContext.ts。
  const projectContext = favoritesOnly ? null : readProjectContext(location.search)
  const scope = photoScope(user, projectContext ?? libraryRoot)
  const [source] = useState(() => readPhotoTab(scope, photoId))
  const origin = source?.scope === scope && source.focusId === photoId ? source : undefined
  const navProjectPhotoIds = readProjectNavState(location.state) ?? origin?.projectPhotoIds
  const listKey = photoListKey(location.state) ?? origin?.listKey
  useEffect(() => {
    if (!origin || location.state) return
    rememberPhotoList(origin)
    // 让浏览器后退到第一张、刷新详情页时也能按原相册翻图。勾选只留在本页内存里。
    navigate(location.pathname + location.search, {
      replace: true, state: { photoListKey: origin.listKey, projectPhotoIds: origin.projectPhotoIds },
    })
  }, [origin, location, navigate])
  const { message, modal } = App.useApp()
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
  // 路由先于 useLoad 的 effect 切换。此时上一张的错误或空态都不属于新图片。
  const [requestedId, setRequestedId] = useState(photoId)
  useEffect(() => { setRequestedId(photoId) }, [photoId])
  const { data: loadedPhoto, setData: setPhoto, loading, error, reload, refresh } = useLoad(
    () => photoId
      ? api<Photo>({ url: `/photos/${photoId}` })
      : Promise.reject(new Error('图片 ID 无效')),
    null as Photo | null,
    [photoId],
  )
  useRefreshOnResume(refresh)
  const photo = requestedId === photoId && !loading && !error && loadedPhoto && String(loadedPhoto.id) === photoId
    ? loadedPhoto : null
  useDetailTitle(photo?.title || `图片 #${photoId}`)
  const technical = useTechnicalInfo(photo)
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
  // JSON.stringify(URLSearchParams) 总是 "{}"。用实际查询串隔离页码、收藏与筛选，缓存仅存顺序。
  const libraryPageCacheKey = `${scope}:${libraryPageParams(libraryFilters.page)}`
  const { data: loadedPage } = useLoad(
    async () => {
      if (projectContext) return null
      if (cachedLibraryPage && cachedLibraryPage.key === libraryPageCacheKey
          && Date.now() - cachedLibraryPage.at < LIBRARY_PAGE_CACHE_TTL_MS) {
        return cachedLibraryPage
      }
      const pageData = await api<PageData<Photo>>({ url: '/photos', params: libraryPageParams(libraryFilters.page) })
      const data = { ...pageData, items: pageData.items.map(({ id }) => ({ id })) }
      cachedLibraryPage = { key: libraryPageCacheKey, at: Date.now(), data }
      return cachedLibraryPage
    },
    null,
    [libraryFilters.page, libraryFilters.pageSize, libraryFilters.keyword, libraryFilters.status,
      libraryTagKey, favoritesOnly, projectContext, libraryPageCacheKey],
  )
  const libraryPage = loadedPage?.key === libraryPageCacheKey ? loadedPage.data : emptyPage<Photo>()
  const photoAsList = useMemo(() => (photo ? [photo] : []), [photo])
  // 选题里的顺序优先用点进来时带的那一份（套过相册筛选）；直链或刷新丢了 state 时，
  // 退回按整个相册的顺序翻——和选题详情页不加筛选时看到的一样。
  const { data: fallbackProjectPhotoIds } = useAlbumLoader(async signal => {
    if (!projectContext || navProjectPhotoIds) return null
    const params = { pageSize: 100, projectId: projectContext, includeAllStatuses: true }
    const photosAt = (page: number) => api<PageData<Photo>>({ url: '/photos', params: { ...params, page }, signal })
    const photos = await collectAlbumPages(await photosAt(1), photosAt, signal)
    return photos.map(item => String(item.id))
  }, null as string[] | null, [projectContext, !!navProjectPhotoIds])
  const projectPhotoIds = navProjectPhotoIds ?? fallbackProjectPhotoIds
  const projectNeighbors = neighborsInList(projectPhotoIds, photoId)
  const libraryNeighbors = findPhotoNeighbors(libraryPage, photoId)
  const neighbors = projectContext
    ? { positioned: projectNeighbors.positioned, previous: projectNeighbors.previous, next: projectNeighbors.next }
    : libraryNeighbors
  const [movingTo, setMovingTo] = useState<'previous' | 'next' | null>(null)
  const neighborRequest = useRef<AbortController | null>(null)
  // 跨页取下一张时用户仍能返回。旧请求即使稍后完成，也不能把用户带回详情页。
  useLayoutEffect(() => {
    setMovingTo(null)
    return () => {
      neighborRequest.current?.abort()
      neighborRequest.current = null
    }
  }, [location.key])
  const currentIndex = projectContext ? projectPhotoIds?.indexOf(photoId ?? '') ?? -1
    : libraryPage.items.findIndex(item => item.id === photoId)
  useEffect(() => {
    if (!photoId) return
    rememberViewedPhoto(listKey, photoId, currentIndex)
    if (projectContext) rememberProjectAlbumFocus(`${user?.id}:${projectContext}`, photoId)
  }, [projectContext, photoId, listKey, currentIndex, user?.id])
  const backToProject = (replace = false) => {
    if (projectContext) navigate(`/projects/${projectContext}`, { replace, state: { photoListKey: listKey } })
  }
  const backToLibrary = (replace = false) => navigate(withPhotoLibrarySearch(libraryRoot, location.search),
    { replace, state: { photoListKey: listKey } })

  const goToNeighbor = async (direction: 'previous' | 'next') => {
    if (projectContext) {
      const targetId = direction === 'previous' ? projectNeighbors.previous : projectNeighbors.next
      if (!targetId) return
      const state: ProjectPhotoNavState = { projectPhotoIds: projectPhotoIds ?? [], photoListKey: listKey }
      navigate(projectPhotoDetailPath(targetId, projectContext), { state })
      return
    }
    const neighbor = direction === 'previous' ? libraryNeighbors.previous : libraryNeighbors.next
    if (!neighbor || neighborRequest.current) return
    const controller = new AbortController()
    neighborRequest.current = controller
    setMovingTo(direction)
    try {
      // 同页内相邻图片的 ID 已经在手上，只有跨页才需要再取一页拿边上那张。
      const targetId = neighbor.id ?? pickEdgePhotoId(
        await api<PageData<Photo>>({ url: '/photos', params: libraryPageParams(neighbor.page), signal: controller.signal }),
        direction === 'previous' ? 'last' : 'first',
      )
      if (controller.signal.aborted) return
      if (targetId === null) {
        message.warning('这个方向上已经没有图片了，可能刚被删除或移出了当前筛选条件。')
        return
      }
      navigate(withPhotoLibrarySearch(
        `${libraryRoot}/${targetId}`,
        `?${writePhotoLibraryFilters({ ...libraryFilters, page: neighbor.page })}`,
      ), { state: { photoListKey: listKey } })
    } catch (reason) {
      if (!controller.signal.aborted) message.error(`切换图片失败：${(reason as Error).message}`)
    } finally {
      if (neighborRequest.current === controller) {
        neighborRequest.current = null
        setMovingTo(null)
      }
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
      if (favoritesOnly && !nextFavorited) {
        forgetSelectedPhoto(listKey, photo.id)
        cachedLibraryPage = null
      }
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
        forgetSelectedPhoto(listKey, photo.id)
        cachedLibraryPage = null
        if (projectContext) backToProject(true)
        else backToLibrary(true)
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
      setPhoto(current => current?.id === photo.id ? withProjectLink(current, project) : current)
      closeProjectPicker()
      message.success(`已将图片添加到选题项目“${project.title}”`)
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setProjectSaving(false)
    }
  }

  const backLabel = projectContext ? '返回选题' : favoritesOnly ? '返回收藏图片' : '返回图片库'
  const favoriteLabel = photo?.favorited ? '取消收藏当前图片' : '收藏当前图片'
  return <>
    <div className="page-heading photo-heading">
      <div className="photo-heading-title">
        <Button type="text" icon={<ArrowLeftOutlined />} aria-label={backLabel} title={backLabel}
          onClick={() => projectContext ? backToProject() : backToLibrary()} />
        <Typography.Title level={2}>{photo?.title || '图片详情'}</Typography.Title>
      </div>
      <div className="photo-tools" role="group" aria-label="图片操作">
        <Space.Compact className="photo-paging">
          <Button icon={<LeftOutlined />} disabled={!neighbors.previous || !!movingTo} loading={movingTo === 'previous'}
            aria-label="上一张" title={neighborTitle('previous')} onClick={() => void goToNeighbor('previous')} />
          <Button icon={<RightOutlined />} disabled={!neighbors.next || !!movingTo} loading={movingTo === 'next'}
            aria-label="下一张" title={neighborTitle('next')} onClick={() => void goToNeighbor('next')} />
        </Space.Compact>
        <Button className="photo-star" type="text" icon={photo?.favorited ? <StarFilled /> : <StarOutlined />}
          disabled={!photo} loading={favoriteSaving} aria-pressed={photo?.favorited}
          aria-label={favoriteLabel} title={favoriteLabel} onClick={() => void toggleFavorite()} />
        <PageActionMenu ariaLabel="更多图片操作" items={[
          canAddToProject && { label: '添加到项目', icon: <FolderAddOutlined />, quick: true,
            disabled: photo?.status !== 'AVAILABLE', reason: '仅可用图片可以添加到项目', onClick: openProjectPicker },
          canEditMetadata && { label: '编辑信息', icon: <EditOutlined />, quick: true,
            disabled: photo?.status !== 'AVAILABLE' && photo?.status !== 'ARCHIVED',
            reason: '图片处理完成后才能修改信息', onClick: () => setEditingMetadata(true) },
          canDelete && { label: '删除图片', icon: <DeleteOutlined />, disabled: !photo, danger: true, onClick: remove },
        ]} />
        {canDownload && <Button disabled={!photo} type="primary" icon={<DownloadOutlined />}
          onClick={() => void download()}>下载原图</Button>}
      </div>
    </div>

    <DataState loading={requestedId !== photoId || loading || (!!photo && !photo.animated && localImage.status === 'loading')}
      fallback={<AnalysisPlaceholder />} error={error} empty={!photo} onRetry={reload}
      emptyText="找不到这张图片"
      emptyHint="它可能已经被删除，或者不在你有权查看的校区里。">
      {photo && <Row gutter={[24, 24]} className="photo-detail-layout">
        <Col span={24}>
          {!photo.animated && localImage.status === 'ready'
            ? <PhotoAnalysis key={localImage.url} url={localImage.url} photo={photo} canDownload={canDownload}
                technical={technical} />
            : <Card className="photo-detail-preview-card">
              <div className="photo-detail-image">
                {(() => {
                  const poster = localImage.status === 'ready'
                    ? <Image src={localImage.url} alt={photo.title || `图片 ${photo.id}`} />
                    : localImage.status === 'loading'
                      ? <Skeleton.Image active />
                      : <PhotoPlaceholder seed={photo.id}
                        note={photo.animated && localImage.status === 'error' ? localImage.message : undefined}>
                        <span>{photo.title?.slice(0, 1) || '图'}</span>
                      </PhotoPlaceholder>
                  return photo.animated && photo.animationUrl
                    ? <AnimatedPhotoStage key={photo.id} src={photo.animationUrl} poster={poster}
                      alt={photo.title || `图片 ${photo.id}`} />
                    : poster
                })()}
              </div>
              {localImage.status === 'error' && !photo.animated &&
                <Alert type="info" title={localImage.message}
                  action={<Button size="small" onClick={localImage.retry}>重新加载图片</Button>} />}
            </Card>}
        </Col>
        <Col xs={24} lg={14}>
          <TechnicalPanel key={photo.id} photo={photo} technical={technical}
            previewType={localImage.status === 'ready' ? localImage.contentType : undefined} />
        </Col>
        <Col xs={24} lg={10}>
          <Card className="photo-detail-info-card" title="图片信息">
            {photo.description && <Typography.Paragraph className="photo-detail-description" type="secondary">
              {photo.description}
            </Typography.Paragraph>}
            {!!photo.tags?.length && <Space className="photo-detail-tags" size={[4, 6]} wrap>
              {photo.tags.map(tag => <Tag variant="filled" key={tag}>{tag}</Tag>)}
            </Space>}
            <Descriptions column={1} size="small" items={[
              { key: 'id', label: '图片编号', children: '#' + photo.id },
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
              { key: 'photographer', label: '拍摄者', children: [photo.photographerName, photo.photographerStudentId].filter(Boolean).join(' · ') },
              { key: 'taken', label: '拍摄时间', children: dayjs(photo.takenAt).format('YYYY-MM-DD HH:mm') },
            ]} />
          </Card>
        </Col>
      </Row>}
    </DataState>

    {photo && canEditMetadata && <PhotoMetadataModal key={`${photo.id}:${photo.version}`} photo={photo}
      open={editingMetadata} onClose={() => setEditingMetadata(false)}
      onSaved={saved => {
        setPhoto(current => current?.id === saved.id ? saved : current)
        setEditingMetadata(false)
      }} />}

    <Modal title="添加图片到选题项目" width={760} open={projectPickerOpen}
      onCancel={() => { if (!projectSaving) closeProjectPicker() }}
      onOk={() => void addToProject()}
      okText="添加到所选项目" okButtonProps={{ disabled: !selectedProjectId }}
      confirmLoading={projectSaving} mask={{ closable: !projectSaving }} closable={!projectSaving}
      cancelButtonProps={{ disabled: projectSaving }} destroyOnHidden>
      <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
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
