import { DownloadOutlined, LinkOutlined, LoginOutlined } from '@ant-design/icons'
import { Alert, App, Button, Form, Input, Skeleton, Space, Tag, Typography } from 'antd'
import { useEffect, useState } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router-dom'
import { api, ApiError, fileReaderApi, http } from '../api'
import { useAuth } from '../auth'
import { BrandGlyph, useBranding } from '../branding'
import DocFilePreview from '../DocFilePreview'
import { formatFileSize } from '../docAudience'
import { fileSessionHeaders, onShareExpiry, readFileSession, shareExpiryMs, startBrowserDownload, storeFileSession } from '../docFileShare'
import { useLoad } from '../hooks'
import SiteFooter from '../SiteFooter'
import type { DocFileAccess, DocFileDownload, DocFileTicket } from '../types'

export default function SharedFilePage() {
  const { token = '' } = useParams()
  const { user } = useAuth()
  const branding = useBranding()
  return <main className="docs-page">
    <header className="docs-header" style={{ background: 'var(--studio-green)' }}>
      <Space size={12}>
        <span className="brand-glyph"><BrandGlyph branding={branding} /></span>
        <Typography.Title level={4} style={{ color: 'white', margin: 0 }}>{branding.title} · 文件分享</Typography.Title>
      </Space>
      {user && <span>{user.displayName}</span>}
    </header>
    <div className="docs-files-body">
      <SharedFile key={`${token}:${user?.id}`} token={token} />
    </div>
    <SiteFooter />
  </main>
}

function SharedFile({ token }: { token: string }) {
  const { message } = App.useApp()
  const { user, sessionVerified } = useAuth()
  const navigate = useNavigate()
  const location = useLocation()
  const path = `/public/doc-file-shares/${encodeURIComponent(token)}`
  const [session, setSession] = useState(() => readFileSession(token))
  const [password, setPassword] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const access = useLoad(async () => ({
    ...await fileReaderApi<DocFileAccess>({ url: path, headers: fileSessionHeaders(session) },
      access => access.membersEnabled && !access.file),
    checkedSession: session,
  }), null, [session, sessionVerified])
  const data = access.data
  const file = data?.file
  const version = access.loading || access.error ? undefined : data?.version
  const reload = access.reload
  const rejected = !!session && data?.checkedSession === session && !file
  const expiresAt = data?.expiresAt
  const expiryLabel = expiresAt && `有效至 ${expiresAt.replace('T', ' ').slice(0, 19)}（北京时间）`

  useEffect(() => {
    if (expiresAt) return onShareExpiry(shareExpiryMs(expiresAt), reload)
  }, [expiresAt, reload])

  useEffect(() => {
    if (!version) return
    const controller = new AbortController()
    let timer: number
    // 收到权限变更后重新鉴权，已失效的预览票据不能继续使用。
    const watch = async () => {
      try {
        const changed = await api<boolean>({
          url: `${path}/changes`, params: { version }, signal: controller.signal, timeout: 35_000,
        })
        if (controller.signal.aborted) return
        if (changed) void reload()
        else timer = window.setTimeout(watch, 0)
      } catch {
        if (!controller.signal.aborted) timer = window.setTimeout(watch, 3000)
      }
    }
    void watch()
    return () => {
      controller.abort()
      window.clearTimeout(timer)
    }
  }, [path, version, reload])

  useEffect(() => {
    if (!session || data?.byMember) return
    const expire = () => {
      // 其他标签页可能已重新验证，不要用旧计时器清除新凭证。
      const current = readFileSession(token)
      if (current && current.token !== session.token) {
        setSession(current)
        return
      }
      storeFileSession(token, null)
      setSession(null)
      setError('验证已失效，请重新输入分享密码')
    }
    const timer = window.setTimeout(expire, rejected ? 0 : Math.max(0, session.expiresAtMs - Date.now()))
    return () => window.clearTimeout(timer)
  }, [session, token, data?.byMember, rejected])

  const unlock = async () => {
    if (busy || !password.trim()) return
    setBusy(true)
    setError('')
    try {
      const proof = await api<DocFileTicket>({
        method: 'POST', url: `${path}/session`, data: { password: password.trim() },
      })
      storeFileSession(token, proof)
      setSession(proof)
      setPassword('')
    } catch (reason) {
      setError((reason as Error).message)
    } finally {
      setBusy(false)
    }
  }

  const download = async () => {
    setBusy(true)
    try {
      const signed = await fileReaderApi<DocFileDownload>({
        method: 'POST', url: `${path}/download`, headers: fileSessionHeaders(session),
      })
      startBrowserDownload(new URL(signed.downloadUrl, new URL(http.getUri(), window.location.href)).href)
    } catch (reason) {
      message.error((reason as Error).message)
      if (reason instanceof ApiError && [403, 404].includes(reason.status ?? 0)) void access.reload()
    } finally {
      setBusy(false)
    }
  }

  if (access.loading) return <Skeleton active />
  if (access.error || !data) return <Alert type="warning" showIcon title={access.error || '链接不可用'}
    action={<Button onClick={() => void access.reload()}>重试</Button>} />

  if (!file) return <section className="doc-files-panel" style={{ maxWidth: 460, margin: '5vh auto' }}>
    <Space orientation="vertical" size={16} style={{ width: '100%' }}>
      <Typography.Title level={4} style={{ margin: 0 }}><LinkOutlined /> 查看分享文件</Typography.Title>
      {expiryLabel && <Typography.Text type="secondary">{expiryLabel}</Typography.Text>}
      {data.membersEnabled && (user
        ? <Alert type="info" showIcon title="当前账号不在可查看范围内" />
        : <Button block icon={<LoginOutlined />} onClick={() => navigate('/login', { state: { from: location } })}>
          使用系统账号登录
        </Button>)}
      {data.hasPassword && <Form layout="vertical" onFinish={unlock}>
        <Form.Item label={data.membersEnabled && !user ? '或输入分享密码' : '分享密码'}
          help={error || '验证成功后，此浏览器最多记住 2 小时。'} validateStatus={error ? 'error' : undefined}>
          <Input.Password placeholder="请输入分享密码" aria-label="分享密码" value={password} maxLength={64} autoComplete="off"
            onChange={event => { setPassword(event.target.value); setError('') }} />
        </Form.Item>
        <Button block type="primary" htmlType="submit" disabled={!password.trim()} loading={busy}
          style={{ marginTop: 24 }}>查看文件</Button>
      </Form>}
    </Space>
  </section>

  return <section className="doc-files-panel" style={{ maxWidth: file.previewType ? 1000 : 600, margin: '0 auto' }}>
    <div className="doc-files-toolbar">
      <div style={{ minWidth: 0, overflowWrap: 'anywhere' }}>
        <Typography.Title level={4} style={{ margin: 0 }}>{file.title}</Typography.Title>
        <Typography.Text type="secondary">{file.fileName} · {formatFileSize(file.size)}</Typography.Text>
        {expiryLabel && <div><Typography.Text type="secondary">{expiryLabel}</Typography.Text></div>}
      </div>
      {file.allowDownload
        ? <Button type="primary" icon={<DownloadOutlined />} loading={busy} onClick={() => void download()}>下载文件</Button>
        : <Tag color="green">仅预览</Tag>}
    </div>
    {file.description && <Typography.Paragraph>{file.description}</Typography.Paragraph>}
    {file.previewType
      ? <DocFilePreview key={data.version} path={path} file={file} session={data.byMember ? null : session} allowDownload={file.allowDownload} />
      : <Typography.Text type="secondary">此格式不支持在线预览，请下载后打开。</Typography.Text>}
  </section>
}
