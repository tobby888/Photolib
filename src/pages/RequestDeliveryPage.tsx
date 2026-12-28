import { quickButton } from '../quickButton'
import {
  Alert, App, Button, Card, Checkbox, Col, DatePicker, Descriptions, Form, Input, Progress,
  Result, Row, Select, Space, Typography, Upload,
} from 'antd'
import { useBatchDownloadProgress } from '../BatchDownloadModal'
import {
  ArrowLeftOutlined, CheckCircleOutlined, CloudUploadOutlined, DeleteOutlined, DownloadOutlined, EyeOutlined,
  InboxOutlined, PictureOutlined, SendOutlined,
} from '@ant-design/icons'
import dayjs from 'dayjs'
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useNavigate, useParams } from 'react-router-dom'
import { api, emptyPage } from '../api'
import { AnimatedHoverLayer, useHoverPlayback } from '../AnimatedPhoto'
import { readTakenAt } from '../exif'
import { GALLERY_ACCEPT } from '../cameraRaw'
import { prepareImageForUpload } from '../prepareUploadImage'
import { uploadToObjectStorage } from '../storageUpload'
import { describeBytes } from '../uploadLimits'
import { useUploadLimits } from '../useUploadLimits'
import { useAuth } from '../auth'
import { DataState, StatusTag, PhotoStatusTag } from '../components'
import { useLoad, useRefreshOnResume, useStableCallback } from '../hooks'
import type { Campus, CampusMember, EntityId, PageData, Photo, PhotoRequest, Project, TagOptions } from '../types'
import MarkdownRenderer from '../MarkdownRenderer'
import CreatorCard from '../CreatorCard'
import { photoTitleFromFileName } from '../photoTitle'
import { hasPermission } from '../permissions'
import PreviewPhoto from '../PreviewPhoto'
import { refreshPhotoPreviewUrl } from '../previewRefresh'
import { PhotoPlaceholder, pickPlaceholderImage, usePlaceholderImages } from '../photoPlaceholder'
import { preparePhotoBatchDownload } from '../photoBatchDownload'
import { selectPhotoRange } from '../photoSelection'
import TagSelect from '../TagSelect'
import { normalizeTags, tagRules } from '../photoTags'
import {
  PUBLIC_PHOTOGRAPHER_VALUE, PUBLIC_PHOTO_HINT, photographerOptionsFor, photographerPayload,
} from '../publicPhoto'
import { isPortalEvent, selectablePreview, usePhotoCardClick } from '../usePhotoCardClick'
import { matchPhotoCardShortcut, photoCardHint, usePhotoCardShortcuts } from '../photoCardShortcuts'
import { sendDeliveryFiles, type DeliveryFailure, type DeliveryFile, type DeliveryProgress } from '../deliveryUploads'
import { useUploadLeaveGuard } from '../useUploadLeaveGuard'
import { sha256Hex } from '../photoEdit'
import { turnPage } from '../pagination'
import { PHOTO_LIBRARY_PAGE_SIZE } from '../photoLibrarySearch'
import ListPagination from '../ListPagination'
import PhotoCardTitle from '../PhotoCardTitle'
import './uploads.css'

type UploadValues = {
  files: DeliveryFile[]
  photographerContactId: EntityId
  takenAt: dayjs.Dayjs
  tags?: string[]
  description?: string
}

const photoStatuses = [
  { value: 'AVAILABLE', label: '可用图片' },
  { value: 'PROCESSING', label: '处理中' },
  { value: 'UPLOADING', label: '上传中 / 处理失败' },
  { value: 'ARCHIVED', label: '已归档' },
]

export default function RequestDeliveryPage() {
  const { requestId = '' } = useParams()
  return <RequestDelivery key={requestId} requestId={requestId} />
}

function RequestDelivery({ requestId }: { requestId: string }) {
  const navigate = useNavigate()
  const { user } = useAuth()
  const { message, modal } = App.useApp()
  // 动图格子：鼠标停住 3 秒播放（src/AnimatedPhoto.tsx）。
  const hoverPlayback = useHoverPlayback()
  const placeholderImages = usePlaceholderImages()
  const [query, setQuery] = useState({ page: 1, pageSize: PHOTO_LIBRARY_PAGE_SIZE, status: 'AVAILABLE' })
  const { status: photoStatus, page, pageSize } = query
  const galleryHeading = useRef<HTMLSpanElement>(null)
  const uploadTarget = useRef<HTMLDivElement>(null)
  const [uploading, setUploading] = useState(false)
  const [actioning, setActioning] = useState(false)
  const [selectedPhotoIds, setSelectedPhotoIds] = useState<EntityId[]>([])
  const [selectionAnchor, setSelectionAnchor] = useState<string | null>(null)
  const [previewPhotoId, setPreviewPhotoId] = useState<string | null>(null)
  const shortcuts = usePhotoCardShortcuts()
  const [batchWorking, setBatchWorking] = useState(false)
  const batchProgress = useBatchDownloadProgress()

  const requestState = useLoad(async () => {
    const request = await api<PhotoRequest>({ url: `/requests/${requestId}` })
    const [project, campuses] = await Promise.all([
      api<Project>({ url: `/projects/${request.projectId}` }).catch(() => null),
      // 只用来显示校区名，已停用校区的需求也要显示真实名称。
      api<Campus[]>({ url: '/campuses' }),
    ])
    return { request, project, campuses }
  }, { request: null as PhotoRequest | null, project: null as Project | null,
    campuses: [] as Campus[] }, [requestId])

  const photosState = useLoad(
    async () => ({
      ...await api<PageData<Photo>>({ url: '/photos', params: { requestId, ...query } }),
      status: photoStatus,
    }),
    { ...emptyPage<Photo>(), status: '' },
    [requestId, query],
  )
  useRefreshOnResume(photosState.refresh)
  const { data, loading, error } = photosState
  const pageMatches = data.status === photoStatus && data.page === page && data.pageSize === pageSize
  const lastPage = Math.max(1, data.totalPages)
  // 批量删除末页最后几张图片后退回仍然存在的一页。
  useEffect(() => {
    if (pageMatches && !loading && !error && page > lastPage) {
      setQuery(current => ({ ...current, page: lastPage }))
    }
  }, [pageMatches, loading, error, page, lastPage])

  const request = requestState.data.request
  const campusScoped = user?.dataScope === 'CAMPUS'
  const canManagePhotos = hasPermission(user, 'REQUEST_PHOTO_MANAGE')
  const canUpload = canManagePhotos && request?.status === 'ACCEPTED'
  const canDelete = canManagePhotos && request?.status !== 'COMPLETED' && request?.status !== 'CANCELLED'
  const campusName = useMemo(() => request
    ? requestState.data.campuses.find(campus => campus.id === request.campusId)?.name || `校区 #${request.campusId}`
    : '', [request, requestState.data.campuses])

  const canSelectPhoto = (photo: Photo) =>
    canManagePhotos && (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED')
  const toggleDeliveryPhoto = (photoId: string, checked: boolean) => {
    if (checked && selectedPhotoIds.length >= 200 && !selectedPhotoIds.includes(photoId)) {
      message.info('单次最多选择 200 张，已选到上限')
      return
    }
    setSelectedPhotoIds(current => checked
      ? [...new Set([...current, photoId])].slice(0, 200)
      : current.filter(id => id !== photoId))
    if (checked) setSelectionAnchor(photoId)
  }
  const selectDeliveryRange = (photoId: string) => {
    // 只在可勾选的图片里连选：处理中的图片没有勾选框，被连选进去就取消不掉。
    const orderedIds = photosState.data.items.filter(canSelectPhoto).map(photo => photo.id)
    if (!selectionAnchor || !orderedIds.includes(selectionAnchor)) {
      toggleDeliveryPhoto(photoId, !selectedPhotoIds.includes(photoId))
      return
    }
    const result = selectPhotoRange(selectedPhotoIds, orderedIds, selectionAnchor, photoId, 200)
    setSelectedPhotoIds(result.selected)
    setSelectionAnchor(result.anchorId)
    if (result.truncated) message.info('单次最多选择 200 张，已选到上限')
  }
  const openPreview = (photo: Photo) => {
    if (photo.thumbnailUrl) setPreviewPhotoId(photo.id)
  }
  const { click: queuePhotoSelect, doubleClick: handlePhotoDoubleClick, cancel: cancelPhotoClick } = usePhotoCardClick<Photo>(
    photo => {
      if (!canSelectPhoto(photo)) return
      toggleDeliveryPhoto(photo.id, !selectedPhotoIds.includes(photo.id))
    },
    openPreview,
  )
  const changeStatus = (status: string) => {
    cancelPhotoClick()
    setSelectedPhotoIds([])
    setSelectionAnchor(null)
    setPreviewPhotoId(null)
    if (status === photoStatus && page === 1) void photosState.reload()
    else setQuery({ page: 1, pageSize, status })
  }
  const uploadFinished = useStableCallback((complete: boolean) => {
    if (complete) changeStatus('PROCESSING')
    else void photosState.refresh()
  })
  const selectedElsewhere = selectedPhotoIds.length - data.items.filter(p => selectedPhotoIds.includes(p.id)).length
  useEffect(() => {
    if (!selectedPhotoIds.length) setSelectionAnchor(null)
  }, [selectedPhotoIds.length])

  const accept = async () => {
    if (!request) return
    setActioning(true)
    try {
      await api({ method: 'POST', url: `/requests/${request.id}/accept` })
      message.success('任务已接受，现在可以上传交付图片')
      await requestState.reload()
    } catch (error) {
      message.error((error as Error).message)
    } finally {
      setActioning(false)
    }
  }

  const submit = async () => {
    if (!request) return
    setActioning(true)
    try {
      await api({ method: 'POST', url: `/requests/${request.id}/submit`, data: { version: request.version } })
      message.success('图片交付已提交，等待确认')
      await requestState.reload()
    } catch (error) {
      message.error((error as Error).message)
    } finally {
      setActioning(false)
    }
  }

  const batchDownload = async () => {
    if (!selectedPhotoIds.length) return
    const ids = selectedPhotoIds
    await batchProgress.run(ids.length, options => preparePhotoBatchDownload(ids, options))
  }

  const batchDelete = () => {
    if (!selectedPhotoIds.length) return
    const selectedCount = selectedPhotoIds.length
    modal.confirm({
      title: `删除 ${selectedCount} 张需求图片？`,
      content: '删除后图片记录和存储对象会被清理，且无法恢复。',
      okText: '确认删除', okButtonProps: { danger: true }, cancelText: '取消',
      onOk: async () => {
        setBatchWorking(true)
        try {
          await api({ method: 'POST', url: '/photos/batch-delete', data: { photoIds: selectedPhotoIds } })
          setSelectedPhotoIds([])
          message.success(`已删除 ${selectedCount} 张需求图片`)
          await photosState.reload()
        } finally {
          setBatchWorking(false)
        }
      },
    })
  }

  if (requestState.error) {
    return <Result status="403" title="无法访问这个需求" subTitle={requestState.error}
      extra={<Button onClick={() => navigate('/requests')}>返回需求列表</Button>} />
  }

  const deadline = dayjs(request?.deadline)
  const now = dayjs()
  const pastDeadline = deadline.isBefore(now)
  const deadlineLabel = pastDeadline ? '已截止' : deadline.isSame(now, 'day') ? '今天截止' : '截止'

  return <DataState loading={requestState.loading} error={undefined} empty={!request} onRetry={requestState.reload}
    emptyText="找不到这个需求"
    emptyHint="它可能已经被删除，或者已经不在你的授权校区里。">
    {request && <div className="request-delivery">
      <Button type="text" icon={<ArrowLeftOutlined />} disabled={uploading} onClick={() => navigate('/requests')}>返回需求列表</Button>

      <section className="delivery-hero">
        <div className="delivery-summary">
          <Typography.Text type="secondary">需求 #{request.id}</Typography.Text>
          <Typography.Title>{request.title}</Typography.Title>
          <div className="delivery-meta">
            <StatusTag value={request.status} />
            <span>{campusName}</span>
            <span>项目 {requestState.data.project?.title || `#${request.projectId}`}</span>
            <time dateTime={request.deadline} className={pastDeadline ? 'is-overdue' : undefined}>
              {deadlineLabel} {deadline.format('YYYY-MM-DD HH:mm')}
            </time>
          </div>
          {request.description && <MarkdownRenderer value={request.description} />}
        </div>
        <Space wrap>
          {canUpload && <Button className="delivery-upload-shortcut" size="large" icon={<CloudUploadOutlined />}
            onClick={() => {
              uploadTarget.current?.focus({ preventScroll: true })
              uploadTarget.current?.scrollIntoView({ block: 'start' })
            }}>上传图片</Button>}
          {campusScoped && request.status === 'PUBLISHED' &&
            <Button size="large" type="primary" loading={actioning} onClick={() => void accept()}>接受任务</Button>}
          {campusScoped && request.status === 'ACCEPTED' &&
            <Button size="large" icon={<SendOutlined />} loading={actioning} disabled={uploading}
              onClick={() => void submit()}>提交交付</Button>}
        </Space>
      </section>

      {request.status === 'ACCEPTED' && request.returnReason && <Alert showIcon type="warning"
        title="需求已被退回，请修改后重新提交"
        description={<Space direction="vertical" size={2}>
          <span>{request.returnReason}</span>
          {request.returnedAt && <Typography.Text type="secondary">
            退回时间：{dayjs(request.returnedAt).format('YYYY-MM-DD HH:mm')}
          </Typography.Text>}
        </Space>} />}

      <CreatorCard title="需求创建人" creator={request.creator} createdAt={request.createdAt} />

      <Row gutter={[20, 20]}>
        <Col xs={24} xl={canUpload ? 15 : 24}>
          <Card className="delivery-gallery-card" title={<span ref={galleryHeading} tabIndex={-1}>
            需求图片<small role="status">{data.status === photoStatus && !error ? data.total : '—'} 张</small>
          </span>}
            extra={<Select aria-label="图片状态" value={photoStatus} options={photoStatuses}
              onChange={changeStatus} disabled={batchWorking} style={{ width: 168 }} />}>
            {canManagePhotos && <div className="delivery-actions">
              <Button icon={<DownloadOutlined />} disabled={!selectedPhotoIds.length || batchWorking}
                loading={batchProgress.running} onClick={() => void batchDownload()}>批量下载</Button>
              {canDelete && <Button danger icon={<DeleteOutlined />} disabled={!selectedPhotoIds.length}
                loading={batchWorking} onClick={batchDelete}>批量删除</Button>}
              <Typography.Text role="status">
                已选 {selectedPhotoIds.length} / 200 张
                {pageMatches && !loading && !error && selectedElsewhere > 0 && `（其他页 ${selectedElsewhere} 张）`}
              </Typography.Text>
              <Button type="link" disabled={!selectedPhotoIds.length || batchWorking}
                onClick={() => { cancelPhotoClick(); setSelectedPhotoIds([]) }}>清空选择</Button>
            </div>}
            <DataState loading={loading || (!error && (!pageMatches || page > lastPage))} error={error}
              fallback={<div className="delivery-gallery" role="status" aria-label="正在加载需求图片">
                {Array.from({ length: 6 }, (_, index) => <article key={index} aria-hidden><div /></article>)}
              </div>}
              empty={!photosState.data.items.length} onRetry={photosState.reload}
              emptyText="暂无此状态的图片"
              emptyHint="新图可在“处理中”查看。">
              <div className="delivery-gallery">
                {photosState.data.items.map(photo => <article key={photo.id}>
                  <div
                    {...hoverPlayback.bind(String(photo.id), !!photo.animated && !!photo.animationUrl)}
                    role={canSelectPhoto(photo) ? 'button' : undefined}
                    tabIndex={canSelectPhoto(photo) ? 0 : undefined}
                    aria-pressed={canSelectPhoto(photo) ? selectedPhotoIds.includes(photo.id) : undefined}
                    aria-label={canSelectPhoto(photo) ? `选择图片 ${photo.title || photo.id}` : undefined}
                    title={canSelectPhoto(photo) ? photoCardHint(shortcuts, '查看大图') : undefined}
                    onClick={event => {
                      if (!canSelectPhoto(photo) || isPortalEvent(event)) return
                      if (event.shiftKey) {
                        event.preventDefault()
                        selectDeliveryRange(photo.id)
                        return
                      }
                      queuePhotoSelect(photo)
                    }}
                    onDoubleClick={event => {
                      if (!canSelectPhoto(photo) || isPortalEvent(event)) return
                      if ((event.target as HTMLElement).closest('.ant-checkbox-wrapper, .delivery-view-button')) return
                      event.preventDefault()
                      handlePhotoDoubleClick(photo)
                    }}
                    onKeyDown={event => {
                      if (event.target !== event.currentTarget || !canSelectPhoto(photo)) return
                      // 键盘没有双击：「打开」键看大图，「选择」键勾选（Shift 连选），键位由用户设置。
                      const action = matchPhotoCardShortcut(event, shortcuts)
                      if (!action) return
                      event.preventDefault()
                      if (action === 'open') openPreview(photo)
                      else if (event.shiftKey) selectDeliveryRange(photo.id)
                      else toggleDeliveryPhoto(photo.id, !selectedPhotoIds.includes(photo.id))
                    }}>
                    {canManagePhotos && (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED') &&
                      <Checkbox aria-label={`勾选图片 ${photo.title || photo.id}`} checked={selectedPhotoIds.includes(photo.id)}
                        disabled={selectedPhotoIds.length >= 200 && !selectedPhotoIds.includes(photo.id)}
                        onClick={event => event.stopPropagation()}
                        onChange={event => toggleDeliveryPhoto(photo.id, event.target.checked)} />}
                    {/* 触屏上没有可靠的双击，单击又用来选图，看大图得有个看得见的入口。 */}
                    {canSelectPhoto(photo) && photo.thumbnailUrl &&
                      <Button className="delivery-view-button" size="small" shape="circle" icon={<EyeOutlined />}
                        aria-label={`查看大图 ${photo.title || photo.id}`} title="查看大图"
                        onClick={event => { event.stopPropagation(); openPreview(photo) }}
                        onKeyDown={event => event.stopPropagation()} />}
                    {photo.thumbnailUrl
                      ? <PreviewPhoto loading="lazy" tabIndex={canSelectPhoto(photo) ? -1 : undefined}
                          preview={canSelectPhoto(photo)
                          ? selectablePreview(previewPhotoId === photo.id, () => setPreviewPhotoId(null))
                          : true}
                          src={photo.thumbnailUrl} alt={photo.title}
                          refresh={() => refreshPhotoPreviewUrl(photo.id)}
                          fallback={pickPlaceholderImage(placeholderImages, photo.id)} />
                      : <PhotoPlaceholder className="delivery-placeholder" seed={photo.id}>
                        <PictureOutlined />
                      </PhotoPlaceholder>}
                    {photo.animated && <AnimatedHoverLayer src={photo.animationUrl} alt={photo.title}
                      playing={hoverPlayback.playingKey === String(photo.id)} />}
                    {photo.status !== 'AVAILABLE' && <PhotoStatusTag photo={photo} />}
                  </div>
                  <PhotoCardTitle title={photo.title} />
                  {photo.failureReason && <Typography.Text className="delivery-failure" type="danger">{photo.failureReason}</Typography.Text>}
                  <span>{dayjs(photo.createdAt).format('MM-DD HH:mm')}</span>
                </article>)}
              </div>
              <ListPagination page={page} pageSize={pageSize} total={data.total}
                showTotal={total => `共 ${total} 张`}
                onChange={(page, pageSize) => {
                  cancelPhotoClick()
                  setSelectionAnchor(null)
                  setPreviewPhotoId(null)
                  setQuery(turnPage(query, page, pageSize))
                  galleryHeading.current?.focus({ preventScroll: true })
                  galleryHeading.current?.scrollIntoView({ block: 'start' })
                }} />
            </DataState>
          </Card>
        </Col>

        {canUpload && <Col xs={24} xl={9} ref={uploadTarget} tabIndex={-1} className="delivery-upload-target">
          <DeliveryUploadCard request={request} actioning={actioning} uploading={uploading} setUploading={setUploading}
            onFinished={uploadFinished} />
        </Col>}
      </Row>

      {!canUpload && <Card className="delivery-state-card">
        <Descriptions column={{ xs: 1, sm: 2, lg: 4 }} items={[
          { key: 'published', label: '1. 接受任务', children: request.status === 'PUBLISHED' ? '等待你接受' : <CheckCircleOutlined /> },
          { key: 'upload', label: '2. 上传图片', children: request.status === 'ACCEPTED' ? '当前阶段' : '接单后开放' },
          { key: 'submit', label: '3. 提交交付', children: request.status === 'SUBMITTED' ? '等待确认' : '上传后提交' },
          { key: 'complete', label: '4. 确认完成', children: request.status === 'COMPLETED' ? <CheckCircleOutlined /> : '由发布者确认' },
        ]} />
      </Card>}
    </div>}
    {batchProgress.modal}
  </DataState>
}

const stageLabels = { preparing: '准备上传', uploading: '正在上传', confirming: '提交处理', checking: '核对处理状态' }

// 直传进度只更新表单，不让整个图片网格跟着每次进度回调重绘。
function DeliveryUploadCard({ request, actioning, uploading, setUploading, onFinished }: {
  request: PhotoRequest
  actioning: boolean
  uploading: boolean
  setUploading: (active: boolean) => void
  onFinished: (complete: boolean) => void
}) {
  const navigate = useNavigate()
  const { message } = App.useApp()
  const uploadLimits = useUploadLimits()
  const [form] = Form.useForm<UploadValues>()
  const files: DeliveryFile[] = Form.useWatch('files', form) ?? []
  const [progress, setProgress] = useState<DeliveryProgress>()
  const [lastFailure, setLastFailure] = useState<DeliveryFailure>()
  const [completed, setCompleted] = useState(0)
  const failure = files[0]?.uid === lastFailure?.uid ? lastFailure : undefined
  const active = useRef<AbortController | null>(null)
  const disabled = uploading || actioning
  useLayoutEffect(() => () => active.current?.abort(), [])
  useUploadLeaveGuard(uploading, '图片还没有全部上传。离开后需要重新选择剩余文件，确定离开吗？')
  const membersState = useLoad(
    () => api<CampusMember[]>({
      url: '/campus-members', params: { enabled: true, campusId: request.campusId },
    }),
    [] as CampusMember[],
    [request.campusId],
  )
  // 上传者不一定能看选题详情，预设标签单独从需求取，见 GET /requests/{id}/tag-options。
  const tagOptionsState = useLoad(
    () => api<TagOptions>({ url: `/requests/${request.id}/tag-options` }),
    { restricted: false, tags: [] } as TagOptions,
    [request.id],
  )
  const tagOptions = tagOptionsState.data
  const publicPhotosOnly = !!tagOptions.publicPhotosOnly
  // 需求所属选题只收公共照片：拍摄者直接选好并锁住（后端同样会拦）。
  useEffect(() => {
    if (publicPhotosOnly) form.setFieldValue('photographerContactId', PUBLIC_PHOTOGRAPHER_VALUE)
  }, [form, publicPhotosOnly])

  const upload = async (values: UploadValues) => {
    if (active.current || actioning) return
    active.current = new AbortController()
    const { signal } = active.current
    setUploading(true)
    try {
      const result = await sendDeliveryFiles(values.files, failure, {
        signal, progress: setProgress,
        lookup: id => api<Photo>({ url: `/photos/${id}`, signal }),
        transfer: async (original, onProgress) => {
          const file = await prepareImageForUpload(original)
          const hash = await sha256Hex(file)
          signal.throwIfAborted()
          const ticket = await api<{ photoId: string; uploadUrl: string; method: string; contentType: string }>({
            method: 'POST', url: '/photos/upload-tickets', signal,
            data: {
              requestId: request.id,
              projectId: request.projectId,
              fileName: file.name,
              contentType: file.type,
              size: file.size,
              sha256: hash,
              ...photographerPayload(values.photographerContactId),
              takenAt: values.takenAt.format('YYYY-MM-DDTHH:mm:ss'),
            },
          })
          signal.throwIfAborted()
          await uploadToObjectStorage(ticket, file, onProgress)
          return ticket.photoId
        },
        complete: (id, file) => api<void>({
          method: 'POST', url: `/photos/${id}/complete-upload`, signal,
          data: {
            title: photoTitleFromFileName(file.name),
            description: values.description,
            tags: normalizeTags(values.tags),
          },
        }),
      })
      if (signal.aborted) return
      setLastFailure(result.failure)
      if (result.failure) {
        setCompleted(completed + result.completed)
        form.setFieldValue('files', values.files.slice(result.completed))
      } else {
        message.success(`${completed + result.completed} 张图片已上传，正在后台处理`)
        form.resetFields()
        setCompleted(0)
        if (publicPhotosOnly) form.setFieldValue('photographerContactId', PUBLIC_PHOTOGRAPHER_VALUE)
      }
      onFinished(!result.failure)
    } catch (error) {
      if (!signal.aborted) throw error
    } finally {
      if (!signal.aborted) {
        setProgress(undefined)
        setUploading(false)
        active.current = null
      }
    }
  }

  return <Card className="delivery-upload-card" title={<Space><CloudUploadOutlined />上传交付图片</Space>}
    extra={<Button type="link" disabled={disabled} icon={<InboxOutlined />}
      {...(!disabled && quickButton(() => navigate(`/photos/batch-upload?requestId=${request.id}&projectId=${request.projectId}`)))}>
      上传 ZIP
    </Button>}>
    {membersState.error && <Alert showIcon type="warning"
      title="拍摄者通讯录加载失败"
      description={membersState.error} />}
    <Form form={form} layout="vertical" requiredMark={false} disabled={disabled} onFinish={upload} scrollToFirstError
      initialValues={{ takenAt: dayjs() }}>
      <Form.Item name="files" valuePropName="fileList" getValueFromEvent={event => event.fileList}
        rules={[{ required: true, message: '请选择图片' }]}>
        <Upload.Dragger multiple accept={GALLERY_ACCEPT} beforeUpload={async (file, fileList) => {
          if (file.size > uploadLimits.PHOTO_IMAGE_MAX_BYTES) {
            message.error(`${file.name}：单张图片不得超过 ${describeBytes(uploadLimits.PHOTO_IMAGE_MAX_BYTES)}`)
            return Upload.LIST_IGNORE
          }
          // 批量上传共用一个拍摄时间，自动读取取自第一张
          if (fileList[0] === file && !form.getFieldValue('files')?.length) {
            const takenAt = await readTakenAt(file)
            if (takenAt) {
              form.setFieldsValue({ takenAt })
              message.info('已根据第一张照片的 EXIF 自动填入拍摄时间')
            } else {
              message.warning('未能识别照片拍摄时间，请手动选择')
            }
          }
          return false
        }}>
          <p className="ant-upload-drag-icon"><InboxOutlined /></p>
          <p className="ant-upload-text">拖入或选择需求图片</p>
          <p className="ant-upload-hint">
            支持多张 JPG / PNG / GIF / RAW（服务器将 RAW 转为 JPEG，动图原样保存），单张不超过 {describeBytes(uploadLimits.PHOTO_IMAGE_MAX_BYTES)}
          </p>
        </Upload.Dragger>
      </Form.Item>
      <Form.Item label="拍摄者" name="photographerContactId"
        extra={publicPhotosOnly
          ? '这个选题只收公共照片，拍摄者固定为「公共照片」。'
          : `从需求所属校区通讯录选择，通讯录在「通讯录」页维护。${PUBLIC_PHOTO_HINT}`}
        rules={[{ required: true, message: '请从通讯录选择拍摄者，或选「公共照片」' }]}>
        <Select showSearch optionFilterProp="label" loading={membersState.loading}
          disabled={publicPhotosOnly || disabled || !!failure?.pendingPhotoId}
          placeholder={membersState.data.length ? '按姓名或学号选择' : '该校区通讯录为空，可选「公共照片」'}
          notFoundContent="该校区通讯录中没有可用成员"
          options={photographerOptionsFor(membersState.data.map(member => ({
            value: member.id, label: `${member.name} · ${member.studentId}`,
          })), publicPhotosOnly)} />
      </Form.Item>
      <Form.Item label="拍摄时间" name="takenAt" rules={[{ required: true }]}
        extra="批量上传统一采用该时间，已自动取自第一张照片的 EXIF，可手动调整">
        <DatePicker disabled={disabled || !!failure?.pendingPhotoId} showTime style={{ width: '100%' }} />
      </Form.Item>
      <Form.Item label="标签" name="tags" rules={tagRules}
        extra={tagOptions.restricted
          ? '这个选题设置了预设标签，只能从中选择，也可以不加标签'
          : '这个选题没有预设标签，可以自定义'}>
        <TagSelect restricted={tagOptions.restricted} presets={tagOptions.tags}
          loading={tagOptionsState.loading} />
      </Form.Item>
      <Form.Item label="统一说明" name="description"><Input.TextArea rows={2} /></Form.Item>
      {progress && <div className="upload-feedback">
        <div role="status">
          <strong>{stageLabels[progress.stage]} · {files[progress.index]?.name}</strong>
          <div>已完成 {completed + progress.index} 张，另有 {files.length - progress.index - 1} 张待上传。请保持页面打开。</div>
        </div>
        {progress.stage === 'uploading' && <Progress percent={progress.percent} status="active" />}
      </div>}
      {!uploading && failure && <Alert className="upload-feedback" type="error" showIcon
        title={`${files[0]?.name} · ${failure.reason}`}
        description={`已完成 ${completed} 张，另有 ${files.length - 1} 张待上传。` +
          (failure.pendingPhotoId ? '继续时先核对这张图片的处理状态。' : '可移除失败项后继续。') +
          '已完成的图片不会重复上传。'} />}
      {!uploading && !failure && completed > 0 && <Alert className="upload-feedback" showIcon
        title={`已完成 ${completed} 张，还有 ${files.length} 张待上传`} />}
      <Button block size="large" type="primary" icon={<CloudUploadOutlined />}
        loading={uploading} htmlType="submit">
        {uploading ? '正在上传' : failure ? (failure.pendingPhotoId ? '核对并继续' : '重试并继续') : completed ? '继续上传' : '开始上传'}
      </Button>
    </Form>
  </Card>
}
