import { Alert, App, Button, Card, Checkbox, Divider, Form, Input, Space, Typography } from 'antd'
import {
  ArrowLeftOutlined, ArrowRightOutlined, IdcardOutlined, LockOutlined, ReadOutlined, TeamOutlined, UserOutlined,
} from '@ant-design/icons'
import { useState } from 'react'
import { api, LOGIN_NOTICE_KEY, type LoginResult } from '../api'
import { loginWithCode, loginWithSecurityKey } from '../mfa'
import TwoFactorVerify from '../TwoFactorVerify'
import { useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from '../auth'
import { afterLoginRoute } from '../loginRedirect'
import { BrandGlyph, useBranding } from '../branding'
import LiquidGlassSurface from '../LiquidGlassSurface'
import SiteFooter from '../SiteFooter'
import { useLoad } from '../hooks'
import AuthShell from '../idp/AuthShell'
import LoadingMark from '../idp/LoadingMark'

type IdpConfig = { enabled: boolean; idpOnly?: boolean; registerUrl?: string }

export default function LoginPage() {
  const { login, updateSession } = useAuth()
  const branding = useBranding()
  const { message } = App.useApp()
  const navigate = useNavigate()
  const location = useLocation()
  const [loading, setLoading] = useState(false)
  const [idpLoading, setIdpLoading] = useState(false)
  const { data: idpConfig, loading: checkingLogin } = useLoad<IdpConfig | null>(
    () => api<IdpConfig>({ url: '/auth/idp/config' }), null)
  /** 密码对了、还差两步验证时的票据与可用方式。 */
  const [challenge, setChallenge] = useState<{ ticket: string; methods: ('TOTP' | 'WEBAUTHN')[] } | null>(null)
  const [trustDevice, setTrustDevice] = useState(false)
  const idpOnly = Boolean(idpConfig?.enabled && idpConfig?.idpOnly)
  const startIdpLogin = async () => {
    setIdpLoading(true)
    try {
      const res = await api<{ authorizeUrl: string }>({
        method: 'POST',
        url: '/auth/idp/start',
        data: { redirectUri: `${window.location.origin}/auth/callback` },
      })
      window.location.assign(res.authorizeUrl)
    } catch (error) {
      message.error((error as Error).message)
      setIdpLoading(false)
    }
  }
  // 只读一次：刷新或下次再来登录页就不再显示。
  const [sessionNotice] = useState(() => {
    try {
      const value = sessionStorage.getItem(LOGIN_NOTICE_KEY)
      sessionStorage.removeItem(LOGIN_NOTICE_KEY)
      return value
    } catch {
      return null
    }
  })
  const headline = branding.loginHeadline?.trim()
  const subheadline = branding.loginSubheadline?.trim()
  const highlights = branding.loginHighlights ?? []
  const notice = branding.loginNotice?.trim()
  const enter = (result: LoginResult) => {
    message.success(`欢迎回来，${result.user.displayName}`)
    // 去向的判定只有一处（`src/loginRedirect.ts`），这里和 App 里那条 /login 路由
    // 共用它——两边在赛跑，答案必须一致，理由见那个文件的注释。
    navigate(afterLoginRoute(result.user, location.state))
  }
  const submit = async (values: { identifier: string; password: string }) => {
    setLoading(true)
    try {
      const result = await login(values.identifier, values.password)
      if (result.mfaRequired) {
        setTrustDevice(false)
        setChallenge({ ticket: result.mfaTicket, methods: result.mfaMethods })
        return
      }
      enter(result)
    } catch (error) {
      message.error((error as Error).message)
    } finally { setLoading(false) }
  }
  const finishMfa = (result: LoginResult) => {
    updateSession(result)
    enter(result)
  }
  // 配置返回前不短暂展示密码表单，单点模式下也不会提前挂载旧版登录背景。
  if (checkingLogin) return <main className="idp-checking"><LoadingMark label="正在检查登录方式…" /></main>

  const controls = <>
    {challenge ? <>
      <Typography.Text className="eyebrow">两步验证</Typography.Text>
      <Typography.Title level={2}>验证你的身份</Typography.Title>
      <TwoFactorVerify methods={challenge.methods}
        onCode={async code => finishMfa(await loginWithCode(challenge.ticket, code, trustDevice))}
        onSecurityKey={async () => finishMfa(await loginWithSecurityKey(challenge.ticket, trustDevice))}
        extra={<Checkbox className="two-factor-trust" checked={trustDevice}
          onChange={event => setTrustDevice(event.target.checked)}>
          信任此浏览器，30 天内在这里登录不再验证
        </Checkbox>} />
      <Button block type="text" icon={<ArrowLeftOutlined />} onClick={() => setChallenge(null)}>
        返回重新输入密码
      </Button>
    </> : <>
      {idpConfig?.enabled ? <h1>登录 {branding.title}</h1> : <Typography.Title level={2}>登录 {branding.title}</Typography.Title>}
      {sessionNotice && <Alert className="login-notice" type="info" showIcon title={sessionNotice} />}
      {!idpOnly && (
        <Form layout="vertical" size="large" onFinish={submit} requiredMark={false}>
          <Form.Item label="账号或邮箱" name="identifier" rules={[{ required: true, message: '请输入账号或邮箱' }]}>
            <Input prefix={<UserOutlined />} placeholder="请输入账号或邮箱" autoComplete="username" />
          </Form.Item>
          <Form.Item label="密码" name="password" rules={[{ required: true, message: '请输入密码' }]}>
            <Input.Password prefix={<LockOutlined />} placeholder="请输入密码" autoComplete="current-password" />
          </Form.Item>
          <div className="form-between"><Checkbox>记住账号</Checkbox>
            {idpConfig?.enabled && <Typography.Text type="secondary">密码由统一认证中心管理</Typography.Text>}
          </div>
          <Button block type="primary" htmlType="submit" loading={loading}>登录 <ArrowRightOutlined /></Button>
        </Form>
      )}
      {idpConfig?.enabled && <Button block size="large" type={idpOnly ? 'primary' : 'default'}
        className="idp-start" disabled={idpLoading} aria-busy={idpLoading}
        onClick={() => void startIdpLogin()}>
        <span className="idp-start-label">统一身份登录 {idpOnly && <ArrowRightOutlined />}</span>
        {idpLoading && <LoadingMark />}
      </Button>}
      {idpConfig?.enabled && idpConfig.registerUrl && <Button block type="link" className="register-entry" icon={<IdcardOutlined />}
        href={idpConfig.registerUrl}>
        前往统一认证中心注册
      </Button>}
    </>}
    <Divider plain>访客入口</Divider>
    <Space.Compact block>
      <Button size="large" style={{ width: '50%' }} icon={<TeamOutlined />}
        onClick={() => navigate('/recruitment')}>我要报名</Button>
      <Button size="large" style={{ width: '50%' }} icon={<ReadOutlined />}
        onClick={() => navigate('/docs')}>查看文档</Button>
    </Space.Compact>
    {notice && <Typography.Text className="login-help">{notice}</Typography.Text>}
  </>
  const footer = <SiteFooter className="login-footer" />
  const description = <>{subheadline && <Typography.Paragraph>{subheadline}</Typography.Paragraph>}</>
  const keywords = !!highlights.length && <div className={idpConfig?.enabled ? 'idp-keywords' : 'story-meta'}>
    {highlights.map(item => <span key={item}>{item}</span>)}
  </div>

  if (idpConfig?.enabled) {
    return <AuthShell caption={<>{description}{keywords}</>}>
      <div className="idp-controls" key={challenge ? 'verify' : 'login'}>{controls}</div>
      {footer}
    </AuthShell>
  }

  return <main className="login-page">
    <section className="login-story">
      <div className="login-brand liquid-glass-host liquid-glass-hero-pill">
        <LiquidGlassSurface preset="heroBadge" snapshot=".login-story" refreshKey={branding.title} />
        <span className="brand-glyph" data-liquid-ignore=""><BrandGlyph branding={branding} /></span>
        <span data-liquid-ignore="">{branding.title}</span>
      </div>
      <div className="story-copy">
        <Typography.Text>{branding.slogan}</Typography.Text>
        {headline && <Typography.Title className="story-headline">{headline}</Typography.Title>}
        {description}
      </div>
      <div className="frame-marks"><i /><i /><i /><i /></div>
      {keywords}
    </section>
    <section className="login-form-side">
      <Card className="login-card" variant="borderless">{controls}</Card>
      {footer}
    </section>
  </main>
}
