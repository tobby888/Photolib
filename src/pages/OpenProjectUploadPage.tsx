import {
  Alert, App, Button, Card, Checkbox, DatePicker, Empty, Form, Input, InputNumber, List, Pagination, Progress, Result,
  Segmented, Select, Skeleton, Space, Tag, Typography, Upload,
} from 'antd'
import {
  ClockCircleOutlined, CloudUploadOutlined, FileZipOutlined, IdcardOutlined, InboxOutlined, PictureOutlined,
  ReloadOutlined,
} from '@ant-design/icons'
import dayjs from 'dayjs'
import { useCallback, useEffect, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import PreviewPhoto from '../PreviewPhoto'
import TagSelect from '../TagSelect'
import ZipTagReviewModal from '../ZipTagReviewModal'
import { openUploadApi } from '../openProjectUpload'
import {
  canDeclareOpenWorklog, effectiveOpenPublicPhoto, identityState, normalizeStudentId, studentIdProblem,
} from '../openProjectUploadRules'
import { PhotoPlaceholder, pickPlaceholderImage, usePlaceholderImages } from '../photoPlaceholder'
import { PUBLIC_PHOTOGRAPHER } from '../publicPhoto'
import { prepareImageForUpload } from '../prepareUploadImage'
import { sha256Hex } from '../recruitmentUpload'
import {
  MAX_QUEUE_SIZE, addToQueue, createUploadPump, describeBatchOutcome, isTerminalBatchStatus, markFailedForRetry,
  progressOf, rejectArchiveReason, summarize,
} from '../shareUpload'
import type { ShareUploadItem } from '../shareUpload'
import {
  MAX_WORKLOG_MINUTES, declaredCountOn, describeMinutes, describeWorklogStatus, rejectWorklogReason,
} from '../shareWorklog'
import { uploadToObjectStorage } from '../storageUpload'
import type {
  EntityId, OpenOwnPhoto, OpenOwnWorklog, OpenProject, OpenProjectTags, OpenUploadMe, PageData, ShareUploadBatch,
} from '../types'
import { describeBytes } from '../uploadLimits'
import { useUploadLimits } from '../useUploadLimits'
import { hasFolderTags, itemTagsPayload } from '../zipFolderTags'
import type { ArchiveItem, ItemTags } from '../zipFolderTags'

/** 单张处理结果的轮询上限，与上传链接页一致。 */
const PROCESSING_TIMEOUT_MS = 90_000
/** 一包最多上百张，要解码、压缩、生成预览，给的时间比单张宽得多。 */
const BATCH_TIMEOUT_MS = 20 * 60_000
const OWN_PAGE_SIZE = 24

type UploadMode = 'files' | 'archive'
type ArchivePhase = 'uploading' | 'extracting' | 'reviewing' | 'organizing' | 'processing'

const ARCHIVE_PHASE_TEXT: Record<ArchivePhase, string> = {
  uploading: '正在上传压缩包',
  extracting: '上传完成，后台正在安全解压并筛选出图片',
  reviewing: '已按压缩包里的文件夹识别出标签，请在弹出的对话框里确认',
  organizing: '正在按包内文件名生成标题',
  processing: '正在生成成品图和缩略图',
}

type TagReview = {
  items: ArchiveItem[]
  archive: File
  sharedTags: string[]
  finish: (tags: ItemTags) => Promise<void>
  resolve: (finished: boolean) => void
}

const errorText = (reason: unknown) => (reason as Error)?.message || '操作失败，请稍后重试'

/**
 * 开放项目上传页：有「向开放的项目上传图片和申报工时」权限的成员，往进行中的选题里交本人拍的图、
 * 报本人的工时。
 *
 * <p>只能传自己的：页面上没有任何「拍摄者」输入，签票据、整理压缩包和申报工时时服务端都按登录账号
 * 解析姓名、按统一认证中心解析学号（{@code OpenProjectUploadService}）。学号只存在统一认证中心：
 * 那边还没有时，先在这里填一次，PhotoLib 把它写回统一认证中心，之后再进入上传。</p>
 *
 * <p>传上去的图同时进选题相册和图片库（一行照片 + 一条选题关联），上传通道、限额、标签规则
 * 和 ZIP 文件夹标签确认都与上传链接同一套。</p>
 */
export default function OpenProjectUploadPage() {
  const { message } = App.useApp()
  const uploadLimits = useUploadLimits()
  const placeholderImages = usePlaceholderImages()
  const [searchParams, setSearchParams] = useSearchParams()
  const projectId = searchParams.get('projectId') || undefined

  const [me, setMe] = useState<OpenUploadMe | null>(null)
  const [meError, setMeError] = useState<string | null>(null)
  const [studentIdForm] = Form.useForm<{ studentId: string }>()
  const [fillingStudentId, setFillingStudentId] = useState(false)

  const [projects, setProjects] = useState<OpenProject[] | null>(null)
  const [tags, setTags] = useState<OpenProjectTags | null>(null)
  const [batchTags, setBatchTags] = useState<string[]>([])
  const [asPublicPhoto, setAsPublicPhoto] = useState(false)

  const [mode, setMode] = useState<UploadMode>('files')
  const [items, setItems] = useState<ShareUploadItem[]>([])
  const itemsRef = useRef<ShareUploadItem[]>([])
  const [queueRunning, setQueueRunning] = useState(false)
  const [running, setRunning] = useState(false)
  const [archivePhase, setArchivePhase] = useState<ArchivePhase | null>(null)
  const [archivePercent, setArchivePercent] = useState(0)
  const [archiveBatch, setArchiveBatch] = useState<ShareUploadBatch | null>(null)
  const [archiveBatchPublic, setArchiveBatchPublic] = useState(false)
  const [review, setReview] = useState<TagReview | null>(null)

  const [ownPhotos, setOwnPhotos] = useState<PageData<OpenOwnPhoto> | null>(null)
  const [ownPage, setOwnPage] = useState(1)
  const [ownSignal, setOwnSignal] = useState(0)

  const [worklogs, setWorklogs] = useState<OpenOwnWorklog[]>([])
  const [worklogForm] = Form.useForm()
  const worklogDate = Form.useWatch('workDate', worklogForm)
  const [declaring, setDeclaring] = useState(false)

  const projectRef = useRef(projectId)
  projectRef.current = projectId

  const loadMe = useCallback(async () => {
    setMeError(null)
    try {
      setMe(await openUploadApi.me())
    } catch (reason) {
      setMeError(errorText(reason))
    }
  }, [])

  useEffect(() => { void loadMe() }, [loadMe])

  const identity = identityState(me)

  useEffect(() => {
    if (identity !== 'ready') return
    openUploadApi.projects().then(setProjects).catch(reason => {
      setProjects([])
      message.error(errorText(reason))
    })
  }, [identity, message])

  // 换选题：清掉上一选题的标签、公共照片勾选和列表，免得把这边的选项带到那边去。
  useEffect(() => {
    setTags(null)
    setBatchTags([])
    setAsPublicPhoto(false)
    setOwnPhotos(null)
    setOwnPage(1)
    setWorklogs([])
    setArchiveBatch(null)
    setArchiveBatchPublic(false)
    if (!projectId || identity !== 'ready') return
    let cancelled = false
    openUploadApi.tags(projectId).then(result => { if (!cancelled) setTags(result) })
      .catch(reason => message.error(errorText(reason)))
    openUploadApi.worklogs(projectId).then(result => { if (!cancelled) setWorklogs(result) })
      .catch(reason => message.error(errorText(reason)))
    return () => { cancelled = true }
  }, [projectId, identity, message])

  useEffect(() => {
    if (!projectId || identity !== 'ready') return
    let cancelled = false
    openUploadApi.ownPhotos(projectId, ownPage, OWN_PAGE_SIZE)
      .then(result => { if (!cancelled) setOwnPhotos(result) })
      .catch(reason => message.error(errorText(reason)))
    return () => { cancelled = true }
  }, [projectId, identity, ownPage, ownSignal, message])

  const fillStudentId = async () => {
    const { studentId } = await studentIdForm.validateFields()
    setFillingStudentId(true)
    try {
      const updated = await openUploadApi.fillStudentId(normalizeStudentId(studentId))
      setMe(updated)
      message.success('学号已保存到统一认证中心')
    } catch (reason) {
      message.error(errorText(reason))
    } finally {
      setFillingStudentId(false)
    }
  }

  const updateItems = (change: (current: ShareUploadItem[]) => ShareUploadItem[]) => {
    itemsRef.current = change(itemsRef.current)
    setItems(itemsRef.current)
  }
  const patch = (key: string, changes: Partial<ShareUploadItem>) =>
    updateItems(current => current.map(item => item.key === key ? { ...item, ...changes } : item))

  const waitForProcessing = async (item: ShareUploadItem, photoId: EntityId) => {
    const deadline = Date.now() + PROCESSING_TIMEOUT_MS
    while (Date.now() < deadline) {
      await new Promise(resolve => window.setTimeout(resolve, 1500))
      const status = await openUploadApi.status(photoId)
      if (status.status === 'AVAILABLE' || status.status === 'ARCHIVED') {
        patch(item.key, { stage: 'done', percent: 100 })
        setOwnSignal(current => current + 1)
        return
      }
      if (status.status === 'UPLOADING') {
        patch(item.key, {
          stage: 'failed',
          error: status.failureReason || '这张图片没能处理完成，换一张 JPG / PNG / GIF 再试。',
        })
        return
      }
    }
    // 还在排队不是失败：已经交上去了，后台继续处理。
    patch(item.key, { stage: 'done', percent: 100, error: undefined })
    setOwnSignal(current => current + 1)
  }

  // 每张图带上自己入队时所在的选题和公共照片选项：传的途中切状态，排着的那几张仍按入队时的设置上传。
  const itemProjects = useRef(new Map<string, string>())
  const itemPublic = useRef(new Map<string, boolean>())

  const uploadOne = async (item: ShareUploadItem) => {
    const target = itemProjects.current.get(item.key)
    const targetPublic = Boolean(itemPublic.current.get(item.key))
    if (!target) {
      patch(item.key, { stage: 'failed', error: '请先选择选题' })
      return
    }
    patch(item.key, { stage: 'uploading', percent: 0, error: undefined })
    try {
      const uploadFile = await prepareImageForUpload(item.file)
      const ticket = await openUploadApi.ticket(target, {
        fileName: uploadFile.name,
        contentType: uploadFile.type,
        size: uploadFile.size,
        sha256: await sha256Hex(uploadFile),
        takenAt: dayjs(uploadFile.lastModified).format('YYYY-MM-DDTHH:mm:ss'),
        publicPhoto: targetPublic,
      })
      patch(item.key, { photoId: ticket.photoId })
      if (ticket.status === 'AVAILABLE' || ticket.status === 'ARCHIVED') {
        patch(item.key, { stage: 'done', percent: 100 })
        setOwnSignal(current => current + 1)
        return
      }
      if (ticket.uploadUrl) {
        await uploadToObjectStorage(
          { ...ticket, uploadUrl: ticket.uploadUrl, method: ticket.method ?? undefined },
          uploadFile, percent => patch(item.key, { percent }),
        )
        patch(item.key, { stage: 'processing', percent: 100 })
        await openUploadApi.complete(ticket.photoId, { title: item.file.name.slice(0, 200), tags: item.tags })
      } else {
        patch(item.key, { stage: 'processing', percent: 100 })
      }
      await waitForProcessing(item, ticket.photoId)
    } catch (reason) {
      patch(item.key, { stage: 'failed', error: errorText(reason) })
    }
  }

  const runItemRef = useRef<(item: ShareUploadItem) => Promise<void>>(async () => {})
  runItemRef.current = uploadOne
  const [pump] = useState(() => createUploadPump<ShareUploadItem>(
    item => runItemRef.current(item),
    () => setQueueRunning(false),
  ))

  const startQueue = (queued: ShareUploadItem[]) => {
    if (!queued.length) return
    setQueueRunning(true)
    pump.push(queued)
  }

  const project = projects?.find(item => String(item.id) === projectId)
  const projectPublicOnly = Boolean(project?.publicPhotosOnly || tags?.publicPhotosOnly)
  const uploadAsPublic = effectiveOpenPublicPhoto(projectPublicOnly, asPublicPhoto)

  const enqueue = (files: File[]) => {
    if (!projectId) {
      message.warning('请先选择选题')
      return
    }
    const added = addToQueue(itemsRef.current, files, uploadLimits, batchTags)
    added.errors.forEach(error => message.error(error))
    if (added.dropped) message.warning(`一次最多 ${MAX_QUEUE_SIZE} 张，多出的 ${added.dropped} 张请分批上传`)
    added.items.forEach(item => {
      itemProjects.current.set(item.key, projectId)
      itemPublic.current.set(item.key, uploadAsPublic)
    })
    updateItems(current => [...current, ...added.items])
    startQueue(added.items)
  }

  const retryFailed = () => {
    const { items: next, retried } = markFailedForRetry(itemsRef.current)
    updateItems(() => next)
    startQueue(retried)
  }

  const pollBatch = async (batchId: string, done: (batch: ShareUploadBatch) => boolean) => {
    const deadline = Date.now() + BATCH_TIMEOUT_MS
    let latest = await openUploadApi.batchStatus(batchId)
    while (!done(latest) && Date.now() < deadline) {
      await new Promise(resolve => window.setTimeout(resolve, 2000))
      latest = await openUploadApi.batchStatus(batchId)
      setArchiveBatch(latest)
    }
    setArchiveBatch(latest)
    return latest
  }

  const uploadArchive = async (file: File) => {
    if (!projectId || running) return
    const reason = rejectArchiveReason(file, uploadLimits)
    if (reason) {
      message.error(`${file.name}：${reason}`)
      return
    }
    const archiveTags = [...batchTags]
    const archivePublic = uploadAsPublic
    setRunning(true)
    setArchiveBatch(null)
    setArchiveBatchPublic(archivePublic)
    setArchivePercent(0)
    setArchivePhase('uploading')
    try {
      const ticket = await openUploadApi.createBatch(projectId, {
        archiveFileName: file.name, archiveSize: file.size, publicPhoto: archivePublic,
      })
      const target = ticket.tickets[0]
      if (!target) throw new Error('没能创建压缩包的上传地址，请重试')
      await uploadToObjectStorage(target, file, setArchivePercent)

      setArchivePhase('extracting')
      setArchiveBatch(await openUploadApi.completeBatch(ticket.batchId))
      const extracted = await pollBatch(ticket.batchId,
        batch => batch.status === 'WAITING_METADATA' || isTerminalBatchStatus(batch.status))
      if (extracted.status !== 'WAITING_METADATA') throw new Error(describeBatchOutcome(extracted).message)

      const finish = async (itemTags?: { itemId: EntityId; tags: string[] }[]) => {
        setArchiveBatch(await openUploadApi.finishBatch(ticket.batchId,
          dayjs(file.lastModified).format('YYYY-MM-DDTHH:mm:ss'), archiveTags, itemTags, archivePublic))
      }
      const archiveItems: ArchiveItem[] = (extracted.items ?? [])
        .map(item => ({ id: item.itemId, fileName: item.originalFileName, folderPath: item.folderPath }))
      if (hasFolderTags(archiveItems)) {
        setArchivePhase('reviewing')
        const finished = await new Promise<boolean>(resolve => setReview({
          items: archiveItems, archive: file, sharedTags: archiveTags, resolve,
          finish: async itemTags => {
            setArchivePhase('organizing')
            try {
              await finish(itemTagsPayload(archiveItems, itemTags))
            } catch (error) {
              setArchivePhase('reviewing')
              throw error
            }
          },
        }))
        if (!finished) {
          setArchiveBatch(null)
          return
        }
      } else {
        setArchivePhase('organizing')
        await finish()
      }

      setArchivePhase('processing')
      const finished = await pollBatch(ticket.batchId, batch => isTerminalBatchStatus(batch.status))
      const outcome = describeBatchOutcome(finished)
      if (finished.successCount) setOwnSignal(current => current + 1)
      if (outcome.tone === 'success') message.success(outcome.message)
      else if (outcome.tone === 'warning') message.warning(outcome.message)
      else message.error(outcome.message)
    } catch (thrown) {
      message.error(errorText(thrown))
    } finally {
      setRunning(false)
      setArchivePhase(null)
    }
  }

  // 每张图的标签保存排成一条链，连点两个标签不会并发撞上服务端的版本条件。
  const tagSaves = useRef(new Map<string, { chain: Promise<void>; seq: number; confirmed: string[] }>())
  const retag = (photo: OpenOwnPhoto, next: string[]) => {
    const key = String(photo.id)
    const state = tagSaves.current.get(key) ?? { chain: Promise.resolve(), seq: 0, confirmed: photo.tags }
    tagSaves.current.set(key, state)
    const seq = ++state.seq
    const apply = (value: string[]) => setOwnPhotos(current => current && {
      ...current, items: current.items.map(item => String(item.id) === key ? { ...item, tags: value } : item),
    })
    apply(next)
    state.chain = state.chain.then(async () => {
      try {
        state.confirmed = (await openUploadApi.updateTags(photo.id, next)).tags
      } catch (reason) {
        message.error(errorText(reason))
      }
      if (seq === state.seq) apply(state.confirmed)
    })
  }

  /** 缩略图的签名地址过期时重取一次：重新拉当前这一页，取同一张的新地址。 */
  const refreshThumbnail = (photoId: EntityId) => async () => {
    if (!projectRef.current) return null
    const result = await openUploadApi.ownPhotos(projectRef.current, ownPage, OWN_PAGE_SIZE)
    return result.items.find(item => String(item.id) === String(photoId))?.thumbnailUrl ?? null
  }

  const declareWorklog = async () => {
    if (!projectId) return
    const values = await worklogForm.validateFields()
    const draft = {
      workDate: values.workDate.format('YYYY-MM-DD'),
      shootingMinutes: values.shootingMinutes ?? 0,
      retouchingMinutes: values.retouchingMinutes ?? 0,
    }
    const problem = rejectWorklogReason(draft, dayjs().format('YYYY-MM-DD'))
    if (problem) {
      message.error(problem)
      return
    }
    setDeclaring(true)
    try {
      const created = await openUploadApi.declareWorklog(projectId, { ...draft, remark: values.remark?.trim() || null })
      setWorklogs(current => [created, ...current])
      worklogForm.setFieldsValue({ shootingMinutes: 0, retouchingMinutes: 0, remark: undefined })
      message.success('工时已提交，等待部长或管理员确认')
    } catch (reason) {
      message.error(errorText(reason))
    } finally {
      setDeclaring(false)
    }
  }

  if (meError) {
    return <Result status="warning" title="暂时读不到你的身份" subTitle={meError}
      extra={<Button icon={<ReloadOutlined />} onClick={() => void loadMe()}>重试</Button>} />
  }
  if (identity === 'loading') return <Card><Skeleton active /></Card>
  if (identity === 'unavailable') {
    return <Result status="warning" title="现在还不能上传"
      subTitle={me?.studentIdProblem || '暂时读不到你在统一认证中心的学号，请稍后再试或联系管理员。'}
      extra={<Button icon={<ReloadOutlined />} onClick={() => void loadMe()}>重试</Button>} />
  }
  if (identity === 'needs-student-id') {
    return <Card title={<Space><IdcardOutlined />先填写你的学号</Space>} style={{ maxWidth: 560 }}>
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
          统一认证中心里还没有你的学号。上传的照片和申报的工时都要记在你的学号名下，
          请先填一次——它会保存到统一认证中心你自己的账号上，以后不用再填。保存后只能由管理员修改，请仔细核对。
        </Typography.Paragraph>
        <Form form={studentIdForm} layout="vertical" requiredMark={false} onFinish={() => void fillStudentId()}>
          <Form.Item label="姓名">
            <Input value={me?.displayName} disabled />
          </Form.Item>
          <Form.Item label="学号" name="studentId"
            rules={[{
              validator: (_rule, value: string | undefined) => {
                const problem = studentIdProblem(value)
                return problem ? Promise.reject(new Error(problem)) : Promise.resolve()
              },
            }]}>
            <Input placeholder="例如：20230001" maxLength={64} autoComplete="off" />
          </Form.Item>
          <Button type="primary" htmlType="submit" loading={fillingStudentId}>保存学号并继续</Button>
        </Form>
      </Space>
    </Card>
  }

  const summary = summarize(items)
  const progress = progressOf(items)
  const uploadBusy = queueRunning || running
  const tagCandidates = [...new Set([
    ...(tags?.presetTags ?? []), ...(tags?.existingTags ?? []), ...batchTags, ...items.flatMap(item => item.tags),
  ])]
  const personalDoneThisVisit = items.filter(item =>
    item.stage === 'done'
    && itemProjects.current.get(item.key) === projectId
    && !itemPublic.current.get(item.key),
  ).length + (!archiveBatchPublic ? (archiveBatch?.successCount ?? 0) : 0)
  const hasPersonalPhotos = Boolean(tags?.hasPersonalPhotos)
    || Boolean(ownPhotos?.items.some(item => !item.publicPhoto))
  const worklogAllowed = canDeclareOpenWorklog(projectPublicOnly, personalDoneThisVisit, hasPersonalPhotos)
  const sameDayCount = worklogDate ? declaredCountOn(worklogs, worklogDate.format('YYYY-MM-DD')) : 0

  return <Space direction="vertical" size="large" style={{ width: '100%' }}>
    <Card title="开放项目上传" extra={<Link to="/my-worklogs">我的工时</Link>}>
      <Space direction="vertical" size="middle" style={{ width: '100%' }}>
        <Typography.Text>
          本人身份：{' '}
          <Typography.Text strong>{me?.displayName}（{me?.studentId}）</Typography.Text>。
          默认传在你本人名下，也可以在下方勾选「作为公共照片上传」（不计入被引，也不能申报工时）。
        </Typography.Text>
        <Select<string> style={{ width: '100%', maxWidth: 480 }} placeholder="选择要上传到的选题"
          loading={!projects} value={projectId} disabled={uploadBusy} showSearch optionFilterProp="label"
          notFoundContent={projects ? '现在没有开放上传的选题' : undefined}
          options={(projects ?? []).map(item => ({
            value: String(item.id),
            label: item.publicPhotosOnly ? `${item.title}（仅收公共照片）` : item.title,
          }))}
          onChange={value => setSearchParams(value ? { projectId: value } : {})} />
        {project?.description && <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
          {project.description}
        </Typography.Paragraph>}
        {projectPublicOnly && <Alert type="info" showIcon
          message="这个选题仅接收公共照片"
          description={`传进来的照片拍摄者都固定为「${PUBLIC_PHOTOGRAPHER}」，不属于任何成员、不计入被引，也不能申报工时。`} />}
        {uploadBusy && <Typography.Text type="secondary">正在上传，传完这一批再切换选题或上传模式</Typography.Text>}
      </Space>
    </Card>

    {!projectId ? <Card><Empty description="先在上面选择一个选题" /></Card> : <>
      <Card title={mode === 'files'
        ? `上传照片${summary.total ? `（${summary.done} / ${summary.total}）` : ''}` : '打包上传'}
        extra={mode === 'files' ? <Space wrap>
          {queueRunning && <Tag icon={<CloudUploadOutlined />} color="processing">
            正在上传，还剩 {summary.pending} 张
          </Tag>}
          {!!summary.done && <Button
            onClick={() => updateItems(current => current.filter(item => item.stage !== 'done'))}>清掉已完成</Button>}
          {!!summary.failed && <Button type="primary" danger onClick={retryFailed}>
            重试失败的 {summary.failed} 张
          </Button>}
        </Space> : null}>
        <Space direction="vertical" size="middle" style={{ width: '100%' }}>
          {projectPublicOnly ? (
            <Tag icon={<PictureOutlined />} color="cyan">
              拍摄者固定为「{PUBLIC_PHOTOGRAPHER}」 · 不计被引 · 不计工时
            </Tag>
          ) : (
            <Space direction="vertical" size={4} style={{ width: '100%' }}>
              <Space wrap align="center">
                <Checkbox checked={asPublicPhoto} disabled={uploadBusy}
                  onChange={event => setAsPublicPhoto(event.target.checked)}>
                  作为公共照片上传
                </Checkbox>
                {asPublicPhoto
                  ? <Tag icon={<PictureOutlined />} color="cyan">公共照片 · 不计被引 · 不计工时</Tag>
                  : <Typography.Text type="secondary">
                      当前记在：{me?.displayName}（{me?.studentId}）名下
                    </Typography.Text>}
              </Space>
              {asPublicPhoto && <Typography.Text type="secondary">
                拍摄者记为「{PUBLIC_PHOTOGRAPHER}」：不属于任何成员、不计入被引，也不能用来申报工时。
              </Typography.Text>}
            </Space>
          )}

          <Space direction="vertical" size={4} style={{ width: '100%' }}>
            <Typography.Text>这批照片的标签（可不选）</Typography.Text>
            <TagSelect presets={tagCandidates} value={batchTags} onChange={value => setBatchTags(value ?? [])}
              disabled={running} style={{ width: '100%' }}
              placeholder="选择预设或已有标签，也可以输入新标签后回车；之后放进来的照片都会带上" />
            <Typography.Text type="secondary">
              {mode === 'files'
                ? '改了之后只影响接下来放进来的照片；传完的可以在下面「我在这个选题传的图片」里逐张改。'
                : '整个压缩包共用这一组标签；压缩包里的每一层文件夹名还会识别成标签，导入前可以逐张确认、修改。'}
            </Typography.Text>
          </Space>

          <Segmented value={mode} disabled={uploadBusy} onChange={value => setMode(value as UploadMode)}
            options={[
              { label: '逐张上传', value: 'files', icon: <CloudUploadOutlined /> },
              { label: '打包上传（ZIP）', value: 'archive', icon: <FileZipOutlined /> },
            ]} />

          <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
            {mode === 'files'
              ? `支持 JPG、PNG 和 GIF，单张不超过 ${describeBytes(uploadLimits.PHOTO_IMAGE_MAX_BYTES)}，一次最多 ${MAX_QUEUE_SIZE} 张。`
              : `一个压缩包最大 ${describeBytes(uploadLimits.PHOTO_ZIP_MAX_BYTES)}，里面最多 `
                + `${uploadLimits.PHOTO_ZIP_MAX_IMAGES} 张 JPG / PNG / GIF，单张不超过 `
                + `${describeBytes(uploadLimits.PHOTO_IMAGE_MAX_BYTES)}；包里的其他文件会被自动跳过。`}
            照片会同时进入这个选题的相册和图片库。
          </Typography.Paragraph>

          {mode === 'files' ? <>
            <Upload.Dragger multiple accept="image/jpeg,image/png,image/gif" showUploadList={false}
              beforeUpload={(file, fileList) => {
                if (file === fileList[0]) enqueue(fileList as File[])
                return Upload.LIST_IGNORE
              }}>
              <p className="ant-upload-drag-icon"><InboxOutlined /></p>
              <p className="ant-upload-text">把照片拖到这里，或者点击选择</p>
              <p className="ant-upload-hint">放进来就会立刻开始上传，传的时候也可以接着添加</p>
            </Upload.Dragger>

            {!!progress.total && (progress.settled < progress.total || queueRunning) &&
              <Space direction="vertical" size={4} style={{ width: '100%' }}>
                <Progress percent={progress.percent} status="active" />
                <Typography.Text type="secondary">
                  已完成 {progress.settled} / {progress.total} 张
                  {!!progress.uploading && `，上传中 ${progress.uploading} 张`}
                  {!!progress.processing && `，后台压缩中 ${progress.processing} 张`}
                  {!!progress.waiting && `，排队 ${progress.waiting} 张`}
                </Typography.Text>
              </Space>}

            {items.length ? <List size="small" dataSource={items} rowKey="key"
              renderItem={item => <List.Item>
                <List.Item.Meta
                  title={<Space wrap>
                    <span>{item.file.name}</span>
                    {itemPublic.current.get(item.key) && <Tag color="cyan">公共照片</Tag>}
                    {item.stage === 'done' && <Tag color="green">已完成</Tag>}
                    {item.stage === 'processing' && <Tag color="blue">处理中</Tag>}
                    {item.stage === 'uploading' && <Tag color="processing">上传中</Tag>}
                    {item.stage === 'waiting' && <Tag>排队中</Tag>}
                    {item.stage === 'failed' && <Tag color="red">失败</Tag>}
                  </Space>}
                  description={item.stage === 'failed'
                    ? <Typography.Text type="danger">{item.error}</Typography.Text>
                    : item.stage === 'done'
                      ? (item.tags.length ? <Space wrap size={4}>{item.tags.map(tag => <Tag key={tag}>{tag}</Tag>)}</Space> : null)
                      : <Progress percent={item.percent} size="small"
                          status={item.stage === 'processing' ? 'active' : undefined}
                          format={item.stage === 'processing' ? () => '处理中' : undefined} />} />
              </List.Item>} />
              : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="还没有选择照片" />}
          </> : <>
            <Upload.Dragger accept=".zip,application/zip" maxCount={1} showUploadList={false} disabled={running}
              beforeUpload={(file, fileList) => {
                if (file !== fileList[0]) return Upload.LIST_IGNORE
                if (fileList.length > 1) message.warning('一次只能传一个压缩包，这里只取了第一个')
                void uploadArchive(file as File)
                return Upload.LIST_IGNORE
              }}>
              <p className="ant-upload-drag-icon"><FileZipOutlined /></p>
              <p className="ant-upload-text">把 ZIP 拖到这里，或者点击选择</p>
              <p className="ant-upload-hint">选好之后会立刻开始上传，解压和整理都在后台完成；这期间请不要关闭页面</p>
            </Upload.Dragger>
            {archivePhase && <Space direction="vertical" style={{ width: '100%' }}>
              <Progress status="active"
                percent={archivePhase === 'uploading' ? archivePercent
                  : archivePhase === 'processing' && archiveBatch?.totalCount
                    ? Math.floor((archiveBatch.successCount + archiveBatch.failureCount) * 100 / archiveBatch.totalCount)
                    : 100} />
              <Typography.Text type="secondary">
                {ARCHIVE_PHASE_TEXT[archivePhase]}
                {archivePhase === 'uploading' && `… ${archivePercent}%`}
              </Typography.Text>
            </Space>}
            {!archivePhase && archiveBatch && isTerminalBatchStatus(archiveBatch.status) && (() => {
              const outcome = describeBatchOutcome(archiveBatch)
              return <Alert showIcon type={outcome.tone === 'success' ? 'success'
                : outcome.tone === 'warning' ? 'warning' : 'error'}
                message={outcome.tone === 'success' ? '打包上传完成' : '打包上传没有全部成功'}
                description={outcome.message} />
            })()}
          </>}
        </Space>
      </Card>

      <Card title={`我在这个选题传的图片${ownPhotos ? `（${ownPhotos.total}）` : ''}`}>
        {!ownPhotos ? <Skeleton active /> : ownPhotos.items.length ? <>
          <List grid={{ gutter: 16, xs: 1, sm: 2, md: 3, lg: 4 }} dataSource={ownPhotos.items} rowKey="id"
            renderItem={photo => {
              // 与后端 updateTags 同一条线：处理中改标签会让压缩管线提交成品时的版本比对失败。
              const editable = photo.status === 'AVAILABLE'
              return <List.Item>
                <Card size="small" cover={photo.thumbnailUrl
                  ? <PreviewPhoto src={photo.thumbnailUrl} alt={photo.title || '我传的图片'} height={160}
                      style={{ objectFit: 'cover' }} refresh={refreshThumbnail(photo.id)}
                      fallback={pickPlaceholderImage(placeholderImages, photo.id)} />
                  : <PhotoPlaceholder seed={photo.id}><span>处理中</span></PhotoPlaceholder>}>
                  <Space direction="vertical" size={4} style={{ width: '100%' }}>
                    <Space size={4} wrap>
                      <Typography.Text ellipsis={{ tooltip: photo.title }}>{photo.title || '未命名'}</Typography.Text>
                      {photo.publicPhoto && <Tag color="cyan" style={{ marginInlineEnd: 0 }}>公共照片</Tag>}
                    </Space>
                    <TagSelect presets={tagCandidates} size="small" value={photo.tags} disabled={!editable}
                      onChange={value => retag(photo, value ?? [])} placeholder="打标签（可不选）"
                      style={{ width: '100%' }} />
                  </Space>
                </Card>
              </List.Item>
            }} />
          {ownPhotos.total > OWN_PAGE_SIZE && <Pagination current={ownPage} pageSize={OWN_PAGE_SIZE}
            total={ownPhotos.total} showSizeChanger={false} onChange={setOwnPage} />}
        </> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="还没有在这个选题传过照片" />}
      </Card>

      {!projectPublicOnly && <Card title="申报工时" extra={<Tag icon={<ClockCircleOutlined />}>传完照片后填写</Tag>}>
        <Space direction="vertical" size="middle" style={{ width: '100%' }}>
          <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
            在这个选题传成功至少一张本人的照片之后（不含公共照片），可以在这里申报这次拍摄和修图花的时间。
            提交后直接进入部长和管理员的工时审核，结果显示在下面，也会出现在「工时记录」里。
          </Typography.Paragraph>
          {!worklogAllowed && <Alert type="info" showIcon
            message={uploadAsPublic
              ? '公共照片不计入工时：先取消勾选「作为公共照片上传」并以本人身份传成功至少一张照片，再申报工时'
              : '先在上面传成功至少一张本人的照片，再申报工时'} />}
          <Form form={worklogForm} layout="vertical" requiredMark={false}
            disabled={!worklogAllowed || declaring}
            initialValues={{ workDate: dayjs(), shootingMinutes: 0, retouchingMinutes: 0 }}
            onFinish={() => void declareWorklog()}>
            <Form.Item label="工作日期" name="workDate" rules={[{ required: true, message: '请选择工作日期' }]}
              extra={sameDayCount
                ? `这一天你已经报过 ${sameDayCount} 条。是另一段工作就继续提交；同一段工作不要重复报。` : undefined}>
              <DatePicker maxDate={dayjs()} allowClear={false} style={{ width: '100%' }} />
            </Form.Item>
            <Space size={16} align="start" wrap>
              <Form.Item label="拍摄时长" name="shootingMinutes">
                <InputNumber min={0} max={MAX_WORKLOG_MINUTES} precision={0} suffix="分钟" />
              </Form.Item>
              <Form.Item label="修图时长" name="retouchingMinutes">
                <InputNumber min={0} max={MAX_WORKLOG_MINUTES} precision={0} suffix="分钟" />
              </Form.Item>
            </Space>
            <Form.Item label="工作说明" name="remark" rules={[{ max: 1000 }]}>
              <Input.TextArea rows={3} maxLength={1000} placeholder="简要说明完成的工作，例如：开幕式全程跟拍，精修 20 张" />
            </Form.Item>
            <Button type="primary" htmlType="submit" loading={declaring}>提交工时</Button>
          </Form>
          {!!worklogs.length && <List size="small" header="我在这个选题申报过的工时" dataSource={worklogs} rowKey="id"
            renderItem={worklog => {
              const status = describeWorklogStatus(worklog)
              return <List.Item>
                <List.Item.Meta
                  title={<Space wrap>
                    <span>{worklog.workDate}</span>
                    <Tag color={status.color}>{status.text}</Tag>
                    <Typography.Text type="secondary">
                      拍摄 {describeMinutes(worklog.shootingMinutes)} · 修图 {describeMinutes(worklog.retouchingMinutes)}
                    </Typography.Text>
                  </Space>}
                  description={<>
                    {worklog.remark && <div>{worklog.remark}</div>}
                    <Typography.Text type={worklog.status === 'REJECTED' ? 'danger' : 'secondary'}>
                      {status.hint}
                    </Typography.Text>
                  </>} />
              </List.Item>
            }} />}
        </Space>
      </Card>}
    </>}

    {review && <ZipTagReviewModal items={review.items} archive={review.archive} sharedTags={review.sharedTags}
      candidates={tagCandidates}
      rules={{ restricted: false, presets: tags?.presetTags ?? [], forbidReserved: true }}
      onConfirm={async confirmed => {
        await review.finish(confirmed)
        setReview(null)
        review.resolve(true)
      }}
      onCancel={() => {
        setReview(null)
        review.resolve(false)
        message.info('已放弃这一包，里面的图片没有导入')
      }} />}
  </Space>
}
