import {
  Alert, App, Button, Card, Checkbox, DatePicker, Form, Input, Progress, Result, Select,
  Space, Spin, Steps, Typography, Upload,
} from 'antd'
import { ArrowLeftOutlined, FileZipOutlined, InboxOutlined } from '@ant-design/icons'
import dayjs from 'dayjs'
import { useEffect, useRef, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { api } from '../api'
import { useAuth } from '../auth'
import { PageTitle } from '../components'
import { useLoad, useStableCallback } from '../hooks'
import { uploadToObjectStorage } from '../storageUpload'
import { describeBytes } from '../uploadLimits'
import { useUploadLimits } from '../useUploadLimits'
import type {
  BatchUploadView, CampusMember, DedupedMember, EntityId, PhotoRequest, Project, TagOptions,
} from '../types'
import {
  PUBLIC_PHOTOGRAPHER_VALUE, PUBLIC_PHOTO_HINT, photographerOptionsFor, resolveUploadPhotographerPayload,
} from '../publicPhoto'
import TagSelect from '../TagSelect'
import { normalizeTags, tagRules } from '../photoTags'
import ZipTagReviewModal from '../ZipTagReviewModal'
import { pollZipBatch, prepareZipMetadata, useZipUploadSignal, zipFinished } from '../zipUploadPolling'
import { hasFolderTags, itemTagsPayload } from '../zipFolderTags'
import type { ArchiveItem, ItemTags } from '../zipFolderTags'
import { useUploadLeaveGuard } from '../useUploadLeaveGuard'
import './uploads.css'

type FormValues = {
  archive: { originFileObj?: File }[]
  publicPhoto?: boolean
  photographerContactId?: EntityId
  takenAt: dayjs.Dayjs
  tags?: string[]
  description?: string
}

const steps = [
  { title: '上传 ZIP' }, { title: '后台解压' }, { title: '确认标签' }, { title: '整理图片' }, { title: '生成成品' },
]
const phaseStep = { ready: 0, uploading: 0, extracting: 1, reviewing: 2, organizing: 3 }
type Phase = keyof typeof phaseStep
type Checkpoint = { id: string; file: File; stage: 'extracting' | 'organizing' }

// 只记已提交整理的批次 ID。恢复入口只读，不持久化文件、链接、表单或待确认的标签。
function readBatchIds(scope: string): string[] {
  try {
    const ids: unknown = JSON.parse(sessionStorage.getItem(scope) || '[]')
    return Array.isArray(ids)
      ? ids.filter(id => typeof id === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(id)).slice(0, 5)
      : []
  } catch {
    return []
  }
}

function loadBatch(id: string, signal: AbortSignal) {
  return api<BatchUploadView>({ url: `/photos/batches/${id}`, params: { compact: true }, signal })
}

/** 「确认标签」对话框打开期间的状态：提交成功或放弃时 resolve，submit 才继续往下走。 */
type TagReview = {
  items: ArchiveItem[]
  archive: File
  sharedTags: string[]
  finish: (tags: ItemTags) => Promise<void>
  resolve: (confirmed: boolean) => void
}

/** 上传者在对话框里放弃了这一包：不是错误，不弹红色提示。 */
class ReviewCancelled extends Error {}

export default function BatchUploadPage() {
  const { user } = useAuth()
  const [params] = useSearchParams()
  const requestId = params.get('requestId') || undefined
  const requestedProjectId = params.get('projectId') || undefined
  const scope = 'photolib:zip:' + JSON.stringify([user?.id, requestId, requestedProjectId])
  return <BatchUpload key={scope} scope={scope} requestId={requestId} requestedProjectId={requestedProjectId} />
}

function BatchUpload({ scope, requestId, requestedProjectId }: {
  scope: string; requestId?: string; requestedProjectId?: string
}) {
  const navigate = useNavigate()
  const startZipUpload = useZipUploadSignal()
  const { user } = useAuth()
  const { message } = App.useApp()
  const uploadLimits = useUploadLimits()
  const zipTooLarge = `ZIP 压缩包不得超过 ${describeBytes(uploadLimits.PHOTO_ZIP_MAX_BYTES)}`
  const [form] = Form.useForm<FormValues>()
  const asPublicPhoto = Boolean(Form.useWatch('publicPhoto', form))
  const [phase, setPhase] = useState<Phase>('ready')
  const [uploadPercent, setUploadPercent] = useState<number>()
  const [checkpoint, setCheckpoint] = useState<Checkpoint>()
  const [error, setError] = useState('')
  const [history, setHistory] = useState(() => readBatchIds(scope))
  const [tracking, setTracking] = useState<{ id: string; fresh: boolean }>()
  const active = useRef(false)
  const [submitting, setSubmitting] = useState(false)
  const [review, setReview] = useState<TagReview | null>(null)
  const mustStay = submitting || !!checkpoint
  useUploadLeaveGuard(mustStay, '整理尚未确认。离开后无法在此页继续本次上传，确定离开吗？')
  const returnPath = requestId ? `/requests/${requestId}` : '/photos'

  const context = useLoad(async () => {
    let request: PhotoRequest | null = null
    // 需求批次受所属选题的预设标签约束；直接传图库的批次不受限。
    let tagOptions: TagOptions = { restricted: false, tags: [] }
    if (requestId) {
      [request, tagOptions] = await Promise.all([
        api<PhotoRequest>({ url: `/requests/${requestId}` }),
        api<TagOptions>({ url: `/requests/${requestId}/tag-options` }),
      ])
    } else if (requestedProjectId) {
      // 直接传进选题相册：只为知道选题是否仅收公共照片。读不到就按不限处理，后端照样会拦。
      const project = await api<Project>({ url: `/projects/${requestedProjectId}` }).catch(() => null)
      tagOptions = { ...tagOptions, publicPhotosOnly: !!project?.publicPhotosOnly }
    }
    const members = request
      ? (await api<CampusMember[]>({
          url: '/campus-members', params: { enabled: true, campusId: request.campusId },
        })).map(member => ({ value: member.id, label: `${member.name} · ${member.studentId}` }))
      : user?.dataScope === 'CAMPUS'
        ? (await api<CampusMember[]>({ url: '/campus-members', params: { enabled: true } }))
            .map(member => ({ value: member.id, label: `${member.name} · ${member.studentId}` }))
        : (await api<DedupedMember[]>({ url: '/campus-members/deduped' }))
            .map(member => ({ value: member.id, label: `${member.name} · ${member.studentId}` }))
    return { request, members, tagOptions }
  }, { request: null as PhotoRequest | null, members: [] as { value: EntityId; label: string }[],
    tagOptions: { restricted: false, tags: [] } as TagOptions },
  [requestId, requestedProjectId, user?.dataScope])
  const publicPhotosOnly = !!context.data.tagOptions.publicPhotosOnly
  // 选题只收公共照片：固定勾选公共照片并锁住。
  useEffect(() => {
    if (publicPhotosOnly) {
      form.setFieldsValue({ publicPhoto: true, photographerContactId: PUBLIC_PHOTOGRAPHER_VALUE })
    }
  }, [form, publicPhotosOnly])

  function saveHistory(ids: string[]) {
    setHistory(ids)
    try { sessionStorage.setItem(scope, JSON.stringify(ids)) } catch { /* 隐私模式只在当前页保留入口 */ }
  }

  const reset = () => {
    setCheckpoint(undefined)
    setPhase('ready')
    setUploadPercent(undefined)
    setError('')
  }

  const transfer = async (file: File, signal: AbortSignal) => {
    setPhase('uploading')
    setUploadPercent(undefined)
    const ticket = await api<{
      batchId: string
      tickets: { uploadUrl: string; contentType: string }[]
    }>({
      method: 'POST', url: '/photos/batch-upload-tickets', signal,
      data: {
        mode: 'ZIP',
        requestId: requestId || null,
        projectId: context.data.request?.projectId || requestedProjectId || null,
        archiveFileName: file.name,
        archiveSize: file.size,
      },
    })
    signal.throwIfAborted()
    const uploadTicket = ticket.tickets[0]
    if (!uploadTicket) throw new Error('未能创建 ZIP 上传地址')
    setUploadPercent(0)
    await uploadToObjectStorage(uploadTicket, file, percent => {
      if (!signal.aborted) setUploadPercent(percent)
    })
    signal.throwIfAborted()
    setCheckpoint({ id: ticket.batchId, file, stage: 'extracting' })
    return ticket.batchId
  }

  const submit = async (values: FormValues) => {
    if (active.current || tracking) return
    const file = values.archive?.[0]?.originFileObj
    if (!file) return
    const resume = checkpoint?.file === file ? checkpoint : undefined
    const signal = startZipUpload()
    active.current = true
    setSubmitting(true)
    setError('')
    try {
      const id = resume?.id ?? await transfer(file, signal)
      signal.throwIfAborted()
      setPhase(resume?.stage ?? 'extracting')
      const load = () => loadBatch(id, signal)
      const extracted = await prepareZipMetadata(resume?.stage ?? 'new', signal, load, () =>
        api({ method: 'POST', url: `/photos/batches/${id}/complete-upload`, signal }))
      signal.throwIfAborted()
      if (extracted.batch.status === 'FAILED' && resume?.stage !== 'organizing') {
        setCheckpoint(undefined)
        throw new Error(extracted.batch.failureReason
          || '压缩包没能解开。请确认它是完整的 .zip，且里面有 JPG / PNG / GIF / RAW 图片，然后重新上传。')
      }

      if (extracted.batch.status === 'WAITING_METADATA') {
        const sharedTags = normalizeTags(values.tags)
        let attemptedMetadata = false
        const alreadySubmitted = async () => {
          const current = await load()
          signal.throwIfAborted()
          if (current.batch.status === 'PROCESSING' || zipFinished(current)) return true
          if (current.batch.status === 'WAITING_METADATA') return false
          throw new Error('请先核对当前批次状态')
        }
        const organize = async (itemTags?: { itemId: EntityId; tags: string[] }[]) => {
          signal.throwIfAborted()
          setPhase('organizing')
          setCheckpoint({ id, file, stage: 'organizing' })
          // 标签弹窗内再次确认也必须先核对，不能把上次未收到响应的 PUT 直接重发。
          if (attemptedMetadata && await alreadySubmitted()) return
          attemptedMetadata = true
          await api<BatchUploadView>({
            method: 'PUT', url: `/photos/batches/${id}/metadata`, signal,
            params: { compact: true },
            data: {
              ...resolveUploadPhotographerPayload(publicPhotosOnly || values.publicPhoto, values.photographerContactId),
              takenAt: values.takenAt.format('YYYY-MM-DDTHH:mm:ss'),
              tags: sharedTags,
              description: values.description,
              itemTags: itemTags ?? null,
            },
          })
          signal.throwIfAborted()
        }
        const archiveItems: ArchiveItem[] = extracted.items
          .filter(item => item.status === 'WAITING_METADATA')
          .map(item => ({ id: item.id, fileName: item.originalFileName, folderPath: item.folderPath }))
        if (hasFolderTags(archiveItems)) {
          setPhase('reviewing')
          const confirmed = await new Promise<boolean>(resolve => setReview({
            items: archiveItems, archive: file, sharedTags, resolve,
            finish: async tags => {
              try {
                await organize(itemTagsPayload(archiveItems, tags))
              } catch (error) {
                if (!signal.aborted) setPhase('reviewing')
                throw error
              }
            },
          }))
          if (!confirmed) {
            if (!attemptedMetadata) throw new ReviewCancelled()
            // 放弃前一次确认的响应可能丢失，已经导入的批次仍需显示处理进度。
            signal.throwIfAborted()
            setPhase('organizing')
            if (!await alreadySubmitted()) throw new ReviewCancelled()
          }
        } else {
          await organize()
        }
      }

      signal.throwIfAborted()
      saveHistory([id, ...history.filter(item => item !== id)].slice(0, 5))
      reset()
      form.setFieldValue('archive', [])
      setTracking({ id, fresh: true })
    } catch (error) {
      if (signal.aborted) return
      if (error instanceof ReviewCancelled) {
        reset()
        message.info('已退出标签确认，本页不会继续提交')
        return
      }
      setError((error as Error).message)
    } finally {
      active.current = false
      if (!signal.aborted) setSubmitting(false)
    }
  }

  if (context.error) {
    return <Result status="403" title="无法进入批量上传" subTitle={context.error}
      extra={<Button onClick={() => navigate(returnPath)}>返回</Button>} />
  }

  const retryLabel = checkpoint?.stage === 'organizing' ? '核对并继续整理'
    : checkpoint ? '继续解压' : '重新上传 ZIP'

  return <>
    <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate(returnPath)} disabled={mustStay}>
      返回{requestId ? '需求交付' : '图片库'}
    </Button>
    <PageTitle title="ZIP 批量上传"
      description="支持 JPG、PNG、GIF 和 RAW。服务器将 RAW 转为 JPEG，动图保留原文件。文件名用作标题，各级文件夹名用作标签，导入前可修改。" />
    <Card loading={context.loading}>
      {context.data.request && <Alert showIcon type="info" style={{ marginBottom: 20 }}
        title={`上传到需求：${context.data.request.title}`}
        description="解压后的图片会自动关联到该需求及其项目。" />}
      {tracking && <ZipProgress key={tracking.id} id={tracking.id} onDone={count => {
        saveHistory(history.filter(id => id !== tracking.id))
        if (tracking.fresh) {
          message.success(`批量上传完成，共整理 ${count} 张图片`)
          navigate(returnPath)
        }
      }} onClose={() => setTracking(undefined)} />}
      <div hidden={!!tracking}>
        {!!history.length && !mustStay && <details className="upload-feedback zip-history">
          <summary>最近提交的批次（{history.length}）</summary>
          {history.map(id => <div key={id}>
            <span title={id}>批次 …{id.slice(-8)}</span>
            <Space>
              <Button size="small" onClick={() => setTracking({ id, fresh: false })}>查看进度</Button>
              <Button size="small" type="link" onClick={() => saveHistory(history.filter(item => item !== id))}>
                移除记录
              </Button>
            </Space>
          </div>)}
        </details>}
        <Steps size="small" className="zip-steps" current={phaseStep[phase]} items={steps}
          status={error ? 'error' : phase === 'ready' ? 'wait' : 'process'} />
        <Form form={form} layout="vertical" requiredMark={false} initialValues={{ takenAt: dayjs() }}
          onFinish={submit} scrollToFirstError disabled={submitting}>
          <Form.Item name="archive" valuePropName="fileList" getValueFromEvent={event => event.fileList}
            rules={[{ required: true, message: '请选择 ZIP 压缩包' }]}>
            <Upload.Dragger accept=".zip,application/zip" maxCount={1} disabled={submitting} onChange={reset}
              beforeUpload={(file) => {
                if (!file.name.toLowerCase().endsWith('.zip') || file.size > uploadLimits.PHOTO_ZIP_MAX_BYTES) {
                  message.error(file.size > uploadLimits.PHOTO_ZIP_MAX_BYTES ? zipTooLarge : '仅支持 ZIP 压缩包')
                  return Upload.LIST_IGNORE
                }
                return false
              }}>
              <p className="ant-upload-drag-icon"><InboxOutlined /></p>
              <p className="ant-upload-text">拖入 ZIP，或点击选择文件</p>
              <p className="ant-upload-hint">
                最大 {describeBytes(uploadLimits.PHOTO_ZIP_MAX_BYTES)}；包内最多 {uploadLimits.PHOTO_ZIP_MAX_IMAGES} 张 JPG / PNG / GIF / RAW；
                单张不超过 {describeBytes(uploadLimits.PHOTO_IMAGE_MAX_BYTES)}
              </p>
            </Upload.Dragger>
          </Form.Item>
          <Form.Item name="publicPhoto" valuePropName="checked"
            extra={publicPhotosOnly ? '这个选题只收公共照片，拍摄者固定为「公共照片」。'
              : asPublicPhoto ? PUBLIC_PHOTO_HINT : undefined}>
            <Checkbox disabled={publicPhotosOnly || submitting}>作为公共照片上传</Checkbox>
          </Form.Item>
          {!publicPhotosOnly && !asPublicPhoto && (
            <Form.Item label="拍摄者" name="photographerContactId" extra={PUBLIC_PHOTO_HINT}
              rules={[{ required: true, message: '请从通讯录选择拍摄者，或勾选「作为公共照片上传」' }]}>
              <Select showSearch optionFilterProp="label" disabled={submitting}
                options={photographerOptionsFor(context.data.members, false)}
                placeholder={context.data.members.length ? '按姓名或学号选择' : '通讯录中没有可用成员，可勾选「作为公共照片上传」'} />
            </Form.Item>
          )}
          <Form.Item label="统一拍摄时间" name="takenAt" rules={[{ required: true }]}>
            <DatePicker showTime style={{ width: '100%' }} />
          </Form.Item>
          <Form.Item label="统一标签" name="tags" rules={tagRules}
            extra={context.data.tagOptions.restricted
              ? '需求所属选题设置了预设标签，只能从中选择，也可以不加标签' : undefined}>
            <TagSelect restricted={context.data.tagOptions.restricted} presets={context.data.tagOptions.tags} />
          </Form.Item>
          <Form.Item label="统一说明" name="description"><Input.TextArea rows={3} /></Form.Item>
          {mustStay && <Alert className="upload-feedback" type="info" showIcon
            title="请留在此页，提交整理后才能离开"
            description="有文件夹的 ZIP 解压后还需确认标签。离开或刷新会中断后续步骤。" />}
          {submitting && <div className="upload-feedback">
            <Space role="status" wrap>
              <Spin size="small" />
              {phase === 'uploading' && (uploadPercent === undefined ? '正在申请上传地址' : '正在上传 ZIP')}
              {phase === 'extracting' && '上传完成，正在排队或解压'}
              {phase === 'reviewing' && '请在对话框中核对标签，确认后才能导入'}
              {phase === 'organizing' && '正在核对并提交图片信息'}
            </Space>
            {phase === 'uploading' && uploadPercent !== undefined && <Progress percent={uploadPercent} status="active" />}
          </div>}
          {error && <Alert type="error" showIcon className="upload-feedback"
            title={`${steps[phaseStep[phase]].title}未完成`}
            description={<>{error}{checkpoint && <div>重试将核对当前批次，无需再次上传 ZIP。</div>}</>} />}
          <Button type="primary" size="large" block icon={<FileZipOutlined />} loading={submitting} htmlType="submit">
            {submitting ? steps[phaseStep[phase]].title : error ? retryLabel : '上传并自动整理'}
          </Button>
        </Form>
      </div>
    </Card>
    {review && <ZipTagReviewModal items={review.items} archive={review.archive} sharedTags={review.sharedTags}
      candidates={context.data.tagOptions.tags}
      rules={{ restricted: context.data.tagOptions.restricted, presets: context.data.tagOptions.tags,
        forbidReserved: false }}
      onConfirm={async tags => {
        await review.finish(tags)
        review.resolve(true)
        setReview(null)
      }}
      onCancel={() => {
        review.resolve(false)
        setReview(null)
      }} />}
  </>
}

/** 只有确认过整理的批次会挂载这里。收起、离页和再次查看都只需要读接口。 */
function ZipProgress({ id, onDone, onClose }: {
  id: string
  onDone: (successCount: number) => void
  onClose: () => void
}) {
  const [batch, setBatch] = useState<BatchUploadView>()
  const [attempt, setAttempt] = useState(0)
  const [error, setError] = useState('')
  const [waiting, setWaiting] = useState(true)
  const done = useStableCallback(onDone)

  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    const poll = async () => {
      try {
        const result = await pollZipBatch(() => loadBatch(id, signal), setBatch, signal, zipFinished, 10 * 60_000)
        if (!signal.aborted && result.batch.status === 'SUCCEEDED') done(result.batch.successCount)
      } catch (reason) {
        if (!signal.aborted) setError((reason as Error).message)
      } finally {
        if (!signal.aborted) setWaiting(false)
      }
    }
    void poll()
    return () => controller.abort()
  }, [id, attempt, done])

  const summary = batch?.batch
  const processed = summary ? summary.successCount + summary.failureCount : 0
  const finished = batch && zipFinished(batch)
  const failed = summary?.status === 'FAILED'
  const partial = summary?.status === 'PARTIALLY_SUCCEEDED'
  return <section aria-label="ZIP 处理进度">
    <Steps size="small" className="zip-steps" current={4} items={steps}
      status={failed ? 'error' : finished ? 'finish' : 'process'} />
    {!finished && <Alert className="upload-feedback" type="info" showIcon
      title="整理已提交，可以离开此页"
      description="后台会继续生成成品。可在本标签页回到这里，从「最近提交的批次」查看结果。" />}
    <div className="upload-feedback" role="status">
      <Typography.Text type="secondary">批次 {id}</Typography.Text>
      {summary?.totalCount ? <>
        <div>已处理 {processed} / {summary.totalCount} 张，成功 {summary.successCount} 张，失败 {summary.failureCount} 张</div>
        <Progress showInfo={false} percent={Math.floor(processed / summary.totalCount * 100)}
          status={failed || partial ? 'exception' : finished ? 'success' : waiting ? 'active' : 'normal'} />
      </> : waiting && <div>正在查询进度…</div>}
    </div>
    {error && <Alert type="warning" className="upload-feedback" showIcon title="进度暂时无法刷新" description={error} />}
    {!waiting && !error && !finished && <p>处理时间较长，已暂停自动刷新，后台任务仍在继续。</p>}
    {failed && <Alert showIcon type="error" className="upload-feedback" title="生成成品失败"
      description={summary.failureReason || '请先核对图片库，再重新上传失败的图片。'} />}
    {partial && <Alert showIcon type="warning" className="upload-feedback" title="部分图片未能导入，请只重传失败项"
      description={<ul className="zip-failures">
        {batch?.items.filter(item => item.status === 'FAILED').map(item =>
          <li key={item.id}>{item.originalFileName} · {item.failureReason || '处理失败'}</li>)}
      </ul>} />}
    {summary?.status === 'SUCCEEDED' && <Alert showIcon type="success" className="upload-feedback"
      title="已完成全部图片的整理" />}
    <Space wrap>
      {!finished && !waiting && <Button type="primary" onClick={() => {
        setWaiting(true)
        setError('')
        setAttempt(attempt + 1)
      }}>继续查看进度</Button>}
      <Button onClick={onClose}>{finished ? '返回上传表单' : '收起进度'}</Button>
    </Space>
  </section>
}
