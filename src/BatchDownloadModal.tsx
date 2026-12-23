import { App, Button, Modal, Progress, Space, Typography } from 'antd'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useAuth } from './auth'
import { api } from './api'
import {
  BatchDownloadCancelled, describeExportProgress, waitForExportJob, type ExportJobProgress, type WaitOptions,
} from './batchDownloadProgress'
import { historyFor, memberScope, type DownloadKind } from './downloadHistory'
import { guestDownloadScope } from './projectShare'
import { getDownloadJob, taskTitle } from './DownloadTasks'

interface ProgressState {
  stage: 'running' | 'done' | 'failed'
  count: number
  kind: DownloadKind
  id?: string
  job?: ExportJobProgress
  error?: string
}

export interface RunOptions {
  /** 例如访客会话失效，交给分享页清掉会话并回到密码页。 */
  handleError?: (error: unknown) => void
  kind?: DownloadKind
}

type Starter = (options: Pick<WaitOptions, 'onProgress' | 'signal' | 'onCreated'>) => Promise<string>

/** 收起只停止本页等待。建任务的请求可能还未返回，迟到的 ID 仍要登记在原会话下。 */
export function useBatchDownloadProgress(guest?: { token: string; session: string | null }) {
  const { user } = useAuth()
  const { message } = App.useApp()
  const { token, session } = guest ?? {}
  const scope = useMemo(() => token
    ? (session ? guestDownloadScope(token, session) : null)
    : (user ? memberScope(user.id) : null), [token, session, user])
  const [state, setState] = useState<ProgressState | null>(null)
  const [redownloading, setRedownloading] = useState(false)
  const controller = useRef<AbortController | null>(null)
  const activeScope = useRef(scope)
  const handleError = useRef<RunOptions['handleError']>(undefined)

  const close = useCallback(() => {
    controller.current?.abort()
    controller.current = null
    setState(null)
    setRedownloading(false)
  }, [])

  useEffect(() => {
    activeScope.current = scope
    close()
    return () => {
      activeScope.current = null
      controller.current?.abort()
    }
  }, [scope, close])

  const run = useCallback(async (count: number, start: Starter, options: RunOptions = {}): Promise<boolean> => {
    if (!scope || controller.current) return false
    const kind = options.kind ?? 'photos'
    let created = false
    const current = new AbortController()
    controller.current = current
    handleError.current = options.handleError
    setState({ stage: 'running', count, kind })
    try {
      const url = await start({
        signal: current.signal,
        onCreated: id => {
          created = true
          historyFor(scope).remember({ id, count, kind, started: Date.now() })
          if (!current.signal.aborted) setState(previous => previous && { ...previous, id })
        },
        onProgress: job => {
          if (!current.signal.aborted) setState(previous => previous && { ...previous, job })
        },
      })
      if (current.signal.aborted) return false
      setState(previous => previous && { ...previous, stage: 'done' })
      window.location.assign(url)
      return true
    } catch (error) {
      if (error instanceof BatchDownloadCancelled || activeScope.current !== scope) return false
      if (current.signal.aborted) {
        if (!created) {
          options.handleError?.(error)
          message.error((error as Error).message || '未取得任务编号，请重新提交')
        }
        return false
      }
      options.handleError?.(error)
      setState(previous => previous && {
        ...previous, stage: 'failed', error: (error as Error).message || '生成文件失败，请稍后重试',
      })
      return false
    } finally {
      if (controller.current === current) controller.current = null
    }
  }, [scope, message])

  const retryDownload = async (id: string) => {
    if (controller.current) return
    const current = new AbortController()
    controller.current = current
    setRedownloading(true)
    setState(previous => previous && { ...previous, error: undefined })
    try {
      const view = await getDownloadJob(id, current.signal, token && session ? { token, session } : undefined)
      if (current.signal.aborted) return
      if (!view.downloadUrl) throw new Error('文件已过期，请重新生成')
      window.location.assign(view.downloadUrl)
    } catch (error) {
      if (current.signal.aborted) return
      handleError.current?.(error)
      setState(previous => previous && { ...previous, error: (error as Error).message })
    } finally {
      if (controller.current === current) {
        controller.current = null
        setRedownloading(false)
      }
    }
  }

  const running = state?.stage === 'running'
  const progress = state && state.kind === 'photos' && describeExportProgress(state.job, state.count)
  const failedTitle = !state?.id ? '未取得任务编号' : state.job?.status === 'FAILED' ? '生成失败'
    : state.job?.status === 'SUCCEEDED' ? '文件已过期' : '暂时无法查询结果'
  const modal = <Modal open={!!state} title={state && taskTitle(state)}
    mask={{ closable: !running }} onCancel={close} destroyOnHidden
    footer={<Button type="primary" onClick={close}>{running ? '收起，稍后查看' : '关闭'}</Button>}>
    {state && <Space orientation="vertical" size={10} style={{ width: '100%' }}>
      {progress && state.id && <Progress percent={progress.percent}
        status={state.stage === 'failed' ? 'exception' : running ? 'active' : 'success'} />}
      <Typography.Text strong role="status">{state.stage === 'failed' ? failedTitle
        : !state.id ? '正在提交任务…'
          : running ? (progress ? progress.title : '正在生成表格…') : '文件已生成，已发起下载'}</Typography.Text>
      {running && progress && progress.detail && <Typography.Text type="secondary">{progress.detail}</Typography.Text>}
      {state.error && <Typography.Text type="danger" role="alert">{state.error}</Typography.Text>}
      {state.stage === 'done' && state.id && <Button loading={redownloading}
        onClick={() => state.id && void retryDownload(state.id)}>手动下载 {state.kind === 'photos' ? 'ZIP' : 'XLSX'}</Button>}
      {(running || state.id) && <Typography.Text type="secondary">
        {!state.id ? '收到任务编号后，可在页面顶部的“下载任务”中查看。'
          : <>{running && '收起后任务会继续，不会自动下载。'}可在页面顶部的“下载任务”中查看。</>}
      </Typography.Text>}
    </Space>}
  </Modal>
  return { run, modal, running }
}

/** 两种报表沿用图片打包的等待、收起和恢复流程，不再因 30 次轮询到期而重复创建。 */
export function useSpreadsheetExport(kind: 'statistics' | 'worklogs') {
  const { run, modal, running } = useBatchDownloadProgress()
  const start = (from: string, to: string) => run(0, async options => {
    const statistics = kind === 'statistics'
    const job = await api<{ id?: string; jobId?: string }>({
      method: 'POST', url: statistics ? '/statistics/members/export' : '/worklogs/export',
      data: { from, to, format: 'XLSX', ...(statistics && { projectId: null, campusId: null }) },
    })
    const id = job.id || job.jobId
    if (!id) throw new Error('未取得导出任务编号，请重新导出')
    options.onCreated?.(id)
    return waitForExportJob(() => getDownloadJob(id, options.signal), {
      ...options, failureMessage: '表格未能生成，请核对时间范围后重新导出。',
      expiredMessage: '表格已过期，请重新导出',
    })
  }, { kind })
  return { start, modal, running }
}
