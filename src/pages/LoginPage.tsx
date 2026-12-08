import { Alert, App, Button, Card, Checkbox, Divider, Form, Input, Space, Typography } from 'antd'
import {
  ArrowLeftOutlined, ArrowRightOutlined, IdcardOutlined, LockOutlined, ReadOutlined, TeamOutlined, UserOutlined,
} from '@ant-design/icons'
import { useEffect, useState } from 'react'
import { api, LOGIN_NOTICE_KEY, type LoginResult } from '../api'
import { loginWithCode, loginWithSecurityKey } from '../mfa'
import TwoFactorVerify from '../TwoFactorVerify'
import { useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from '../auth'
import { afterLoginRoute } from '../loginRedirect'
import { BrandGlyph, useBranding } from '../branding'
import LiquidGlassSurface from '../LiquidGlassSurface'
import SiteFooter from '../SiteFooter'

export default function LoginPage() {
  const { login, updateSession } = useAuth()
  const branding = useBranding()
  const { message } = App.useApp()
  const navigate = useNavigate()
  const location = useLocation()
  const [loading, setLoading] = useState(false)
  const [idpLoading, setIdpLoading] = useState(false)
  const [idpConfig, setIdpConfig] = useState<{ enabled: boolean; idpOnly?: boolean; registerUrl: string } | null>(null)
  /** 密码对了、还差两步验证时的票据与可用方式。 */
  const [challenge, setChallenge] = useState<{ ticket: string; methods: ('TOTP' | 'WEBAUTHN')[] } | null>(null)
  const [trustDevice, setTrustDevice] = useState(false)
  useEffect(() => {
    void api<{ enabled: boolean; idpOnly?: boolean; registerUrl: string }>({ url: '/auth/idp/config' })
      .then(setIdpConfig)
      .catch(() => setIdpConfig(null))
  }, [])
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
  return <main className="login-page">
    <section className="login-story">
      <div className="login-brand liquid-glass-host liquid-glass-hero-pill">
        <LiquidGlassSurface preset="heroBadge" snapshot=".login-story" refreshKey={branding.title} />
        <span className="brand-glyph" data-liquid-ignore=""><BrandGlyph branding={branding} /></span>
        <span data-liquid-ignore="">{branding.title}</span>
      </div>
      <div className="story-copy">
        <Typography.Text>{branding.slogan}</Typography.Text>
        {/* 主标题、副标题和下方关键词都由管理员配置；留空就整段不渲染，
            而不是退回一份写死的文案——写死的那份迟早和后台配置对不上。 */}
        {headline && <Typography.Title className="story-headline">{headline}</Typography.Title>}
        {subheadline && <Typography.Paragraph>{subheadline}</Typography.Paragraph>}
      </div>
      <div className="frame-marks"><i /><i /><i /><i /></div>
      {!!highlights.length && <div className="story-meta">
        {highlights.map(item => <span key={item}>{item}</span>)}
      </div>}
    </section>
    <section className="login-form-side">
      <Card className="login-card" variant="borderless">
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
        <Typography.Text className="eyebrow">欢迎回来</Typography.Text>
        <Typography.Title level={2}>登录{branding.title}</Typography.Title>
        <Typography.Paragraph type="secondary">
          {idpOnly ? '请通过统一身份认证中心 (PhotolibIdp) 登录工作台。' : '使用你的账号或邮箱继续工作。'}
        </Typography.Paragraph>
        {sessionNotice && <Alert className="login-notice" type="info" showIcon title={sessionNotice} />}
        {idpOnly ? (
          <Button block type="primary" size="large" loading={idpLoading}
            onClick={() => void startIdpLogin()}>
            使用统一认证中心 (PhotolibIdp) 单点登录 <ArrowRightOutlined />
          </Button>
        ) : (
          <>
            <Form layout="vertical" size="large" onFinish={submit} requiredMark={false}>
              <Form.Item label="账号或邮箱" name="identifier" rules={[{ required: true, message: '请输入账号或邮箱' }]}>
                <Input prefix={<UserOutlined />} placeholder="请输入账号或邮箱" autoComplete="username" />
              </Form.Item>
              <Form.Item label="密码" name="password" rules={[{ required: true, message: '请输入密码' }]}>
                <Input.Password prefix={<LockOutlined />} placeholder="请输入密码" autoComplete="current-password" />
              </Form.Item>
              <div className="form-between"><Checkbox>记住账号</Checkbox><Typography.Text type="secondary">忘记密码请联系管理员</Typography.Text></div>
              <Button block type="primary" htmlType="submit" loading={loading}>登录 <ArrowRightOutlined /></Button>
            </Form>
            {idpConfig?.enabled && <Button block size="large" style={{ marginTop: 10 }} loading={idpLoading}
              onClick={() => void startIdpLogin()}>使用统一认证中心 (PhotolibIdp) 单点登录</Button>}
          </>
        )}
        <Button block type="link" className="register-entry" icon={<IdcardOutlined />}
          onClick={() => idpConfig?.registerUrl ? window.location.assign(idpConfig.registerUrl) : navigate('/register')}>
          有注册码？前往统一认证中心申请注册账号
        </Button>
        </>}
        <Divider plain>不用登录也能看</Divider>
        <Space.Compact block>
          <Button size="large" style={{ width: '50%' }} icon={<TeamOutlined />}
            onClick={() => navigate('/recruitment')}>我要报名</Button>
          <Button size="large" style={{ width: '50%' }} icon={<ReadOutlined />}
            onClick={() => navigate('/docs')}>查看文档</Button>
        </Space.Compact>
        {notice && <Typography.Text className="login-help">{notice}</Typography.Text>}
      </Card>
      <SiteFooter className="login-footer" />
    </section>
  </main>
}
