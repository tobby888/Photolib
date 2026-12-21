import { Alert, Button, Skeleton } from 'antd'
import { useEffect, useRef, useState, type SyntheticEvent } from 'react'
import { fileReaderApi, http } from './api'
import { fileSessionHeaders } from './docFileShare'
import type { DocFile, DocFileTicket } from './types'

export default function DocFilePreview({ path, file, session, allowDownload = true }: {
  path: string
  file: Pick<DocFile, 'previewType' | 'fileName'>
  session?: DocFileTicket | null
  allowDownload?: boolean
}) {
  const [ticket, setTicket] = useState<DocFileTicket>()
  const [error, setError] = useState('')
  const [attempt, setAttempt] = useState(0)
  const resumeAt = useRef(0)

  useEffect(() => {
    setError('')
    setTicket(undefined)
    const controller = new AbortController()
    // 严格模式初次挂载会立即卸载再挂载。延后签发，避免重复扣流量。
    const start = window.setTimeout(() => {
      void fileReaderApi<DocFileTicket>({
        method: 'POST', url: `${path}/preview`, headers: fileSessionHeaders(session), signal: controller.signal,
      }).then(setTicket).catch(reason => {
        if (!controller.signal.aborted) setError((reason as Error).message)
      })
    }, 0)
    return () => {
      window.clearTimeout(start)
      controller.abort()
    }
  }, [path, session, attempt])

  if (error) return <Alert type="warning" showIcon title={error}
    action={<Button size="small" onClick={() => setAttempt(n => n + 1)}>重试</Button>} />
  if (!ticket) return <Skeleton active paragraph={{ rows: 4 }} />

  // 浏览器凭短期票据分段读取文件，登录令牌和分享密码会话只放在签票请求头里。
  const src = http.getUri({ url: `/public/doc-files/previews/${ticket.token}` })
  if (file.previewType === 'application/pdf') {
    return <iframe className="docs-pdf-frame" style={{ height: '70vh' }} title={file.fileName}
      src={allowDownload ? src : `${src}#toolbar=0`} />
  }

  const media = {
    src, controls: true, controlsList: allowDownload ? undefined : 'nodownload',
    'aria-label': file.fileName,
    onContextMenu: allowDownload ? undefined : (event: SyntheticEvent) => event.preventDefault(),
    onError: (event: SyntheticEvent<HTMLMediaElement>) => {
      // 播放较长的音视频时，拖动进度可能触发新请求，此时原票据已经过期。
      if (ticket.expiresAtMs <= Date.now()) {
        resumeAt.current = event.currentTarget.currentTime
        setAttempt(n => n + 1)
      } else setError('无法播放此文件，请检查文件或浏览器是否支持该编码')
    },
    onLoadedMetadata: (event: SyntheticEvent<HTMLMediaElement>) => {
      if (resumeAt.current) event.currentTarget.currentTime = resumeAt.current
    },
  }
  return file.previewType === 'video/mp4'
    ? <video {...media} playsInline style={{ display: 'block', width: '100%', maxHeight: '70vh', background: '#111' }} />
    : <audio {...media} style={{ width: '100%' }} />
}
