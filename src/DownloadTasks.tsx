import { Badge, Button, Modal, Progress, Tooltip, Typography } from 'antd'
import { DownloadOutlined, ReloadOutlined } from '@ant-design/icons'
import { useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react'
import { api } from './api'
import { describeExportProgress, type ExportJobView } from './batchDownloadProgress'
import { historyFor, memberScope, type DownloadTask } from './downloadHistory'
import { guestDownloadScope, SHARE_SESSION_HEADER } from './projectShare'

interface Share {
  token: string
  session: string
  onError: (error: unknown) => void
}

export function getDownloadJob(id: string, signal?: AbortSignal, share?: Pick<Share, 'token' | 'session'>) {
  return api<ExportJobView>(share ? {
    url: `/public/shares/${share.token}/batch-downloads/${id}`,
    headers: { [SHARE_SESSION_HEADER]: share.session }, signal,
  } : { url: `/export-jobs/${id}`, signal })
}

export function taskTitle({ kind, count }: Pick<DownloadTask, 'kind' | 'count'>) {
  if (kind === 'photos') return `打包下载 ${count} 张图片`
  return kind === 'statistics' ? '导出成员统计' : '导出工时'
}

function TaskRow({ task, share, forget }: { task: DownloadTask; share?: Share; forget: () => void }) {
  const [attempt, setAttempt] = useState(0)
  const [checking, setChecking] = useState(false)
  const [job, setJob] = useState<ExportJobView['job']>()
  const [error, setError] = useState('')
  // 站内只在历史展开时轮询。访客与相册共用浏览限额，每次展开只查一次，之后按需刷新。
  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    let timer: number | undefined
    const check = async () => {
      try {
        const view = await getDownloadJob(task.id, signal, share)
        if (signal.aborted) return
        setJob(view.job)
        if (view.job.status === 'SUCCEEDED' && !view.downloadUrl) setError('文件已过期，请重新生成')
        if (view.job.status === 'FAILED') setError(view.job.errorMessage || '生成失败，请重新发起')
        if (!share && (view.job.status === 'PENDING' || view.job.status === 'PROCESSING')) {
          timer = window.setTimeout(check, 2500)
        }
      } catch (reason) {
        if (signal.aborted) return
        share?.onError(reason)
        setError((reason as Error).message || '查询失败，请重试')
      }
    }
    void check()
    return () => { controller.abort(); window.clearTimeout(timer) }
  }, [task.id, share, attempt])

  // 重新验证权限和有效期，不复用轮询时的临时签名。
  const request = useRef<AbortController | null>(null)
  useEffect(() => () => request.current?.abort(), [])
  const download = async () => {
    if (request.current) return
    const controller = new AbortController()
    request.current = controller
    setChecking(true)
    try {
      const { downloadUrl } = await getDownloadJob(task.id, controller.signal, share)
      if (controller.signal.aborted) return
      if (!downloadUrl) throw new Error('文件已过期，请重新生成')
      window.location.assign(downloadUrl)
    } catch (reason) {
      if (controller.signal.aborted) return
      share?.onError(reason)
      setError((reason as Error).message || '获取下载地址失败')
    } finally {
      request.current = null
      setChecking(false)
    }
  }
  const ready = job?.status === 'SUCCEEDED'
  const progress = job && task.kind === 'photos' ? describeExportProgress(job, task.count) : undefined
  return <li className="download-task">
    <div>
      <strong>{taskTitle(task)}</strong>
      <time>{new Date(task.started).toLocaleString('zh-CN', { hour12: false })}</time>
      {error ? <Typography.Text type="danger" role="alert">{error}</Typography.Text>
        : ready ? <Typography.Text type="success">文件已生成</Typography.Text>
          : <span role="status">{!job ? '正在查询进度…' : progress?.title ?? '正在生成表格…'}</span>}
      {!error && !ready && progress && <Progress size="small" percent={progress.percent} />}
    </div>
    <div>
      {error || (share && job && !ready) ? <Button icon={<ReloadOutlined />} onClick={() => {
        setError(''); setJob(undefined); setAttempt(n => n + 1)
      }}>{error ? '重新查询' : '刷新进度'}</Button> : ready && <Button type="primary" loading={checking}
        onClick={() => void download()}>下载 {task.kind === 'photos' ? 'ZIP' : 'XLSX'}</Button>}
      <Button type="text" disabled={checking} onClick={forget}>移除记录</Button>
    </div>
  </li>
}

function TaskMenu({ scope, share }: { scope: string; share?: Share }) {
  const history = historyFor(scope)
  const tasks = useSyncExternalStore(history.subscribe, history.list)
  const [open, setOpen] = useState(false)
  if (!tasks.length) return null
  return <>
    {share ? <Button icon={<DownloadOutlined />} onClick={() => setOpen(true)}>下载任务</Button>
      : <Tooltip title="下载任务" mouseEnterDelay={0.5}>
        <Badge className="download-task-entry" dot color="var(--v2-accent)">
          <Button aria-label="下载任务" type="text" shape="circle" icon={<DownloadOutlined />} onClick={() => setOpen(true)} />
        </Badge>
      </Tooltip>}
    <Modal title="下载任务" open={open} footer={null} onCancel={() => setOpen(false)} destroyOnHidden>
      <Typography.Text type="secondary">保留当前标签页近 24 小时内的 12 条记录。移除记录不会取消后台任务。</Typography.Text>
      {open && <ul className="download-tasks">{tasks.map(task =>
        <TaskRow key={task.id} task={task} share={share} forget={() => {
          if (tasks.length === 1) setOpen(false)
          history.forget(task.id)
        }} />)}</ul>}
    </Modal>
  </>
}

export function SharedDownloadTasks({ token, session, onError }: Share) {
  const share = useMemo(() => ({ token, session, onError }), [token, session, onError])
  const scope = useMemo(() => guestDownloadScope(token, session), [token, session])
  return <TaskMenu key={scope} scope={scope} share={share} />
}

export default function DownloadTasks({ userId }: { userId: string }) {
  return <TaskMenu key={userId} scope={memberScope(userId)} />
}
