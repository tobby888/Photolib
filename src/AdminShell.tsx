import DownloadTaskEntry from './DownloadTaskEntry'
import {
  Alert, App as AntApp, Button, Card, Dropdown, Grid, Layout, Menu, Typography,
} from 'antd'
import type { MenuProps } from 'antd'
import {
  AppstoreOutlined, LogoutOutlined, MenuFoldOutlined, MenuUnfoldOutlined, SafetyCertificateOutlined,
} from '@ant-design/icons'
import { lazy, Suspense, useEffect, useState, type ReactNode } from 'react'
import { Navigate, Route, Routes, useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from './auth'
import { BrandGlyph, useBranding } from './branding'
import { DataState, NotFound, PageTitle } from './components'
import { canManageTwoFactor } from './permissions'
import { loadMfaOverview, loadStepUpStatus, stepUpWithCode, stepUpWithSecurityKey } from './mfa'
import {
  ADMIN_GROUPS, ADMIN_PAGES, ADMIN_SECTIONS, adminPath, adminSectionOf, legacyAdminRedirect, type AdminSection,
} from './adminNav'
import { ADMIN_SECTION_ICONS as ICONS } from './adminIcons'
import RouteErrorBoundary from './RouteErrorBoundary'
import TwoFactorVerify from './TwoFactorVerify'
import UserAvatar from './UserAvatar'
import LiquidGlassSurface from './LiquidGlassSurface'
import SlidingNavStage from './SlidingNavIndicator'
import { api, withoutStepUpPrompt } from './api'
import { LibrarySearch } from './PhotoSearch'
import { QuickAccessButton } from './Personalization'
import './pages/admin/admin.css'

const AdminDashboardPage = lazy(() => import('./pages/admin/AdminDashboardPage'))
const BrandingSettingsPage = lazy(() => import('./pages/admin/BrandingSettingsPage'))
const SiteContentPage = lazy(() => import('./pages/admin/SiteContentPage'))
const MailTemplatePage = lazy(() => import('./pages/admin/MailTemplatePage'))
const UsersPage = lazy(() => import('./pages/admin/UsersPage'))
const RegistrationCodesPage = lazy(() => import('./pages/admin/RegistrationCodesPage'))
const RegistrationReviewPanel = lazy(() => import('./RegistrationReviewPanel'))
const PermissionGroupsPanel = lazy(() => import('./PermissionGroupsPanel'))
const CampusesPage = lazy(() => import('./pages/admin/CampusesPage'))
const MfaSettingsPanel = lazy(() => import('./MfaSettingsPanel'))
const AuditLogsPanel = lazy(() => import('./AuditLogsPanel'))
const DatabaseBackupPanel = lazy(() => import('./DatabaseBackupPanel'))
const UploadLimitsPanel = lazy(() => import('./UploadLimitsPanel'))
const PerformancePage = lazy(() => import('./pages/admin/PerformancePage'))
const OssConsistencyPage = lazy(() => import('./pages/admin/OssConsistencyPage'))
const StepUpHost = lazy(() => import('./StepUpHost'))

const { Header, Sider, Content } = Layout


/** 各项管理页的外框：标题 + 卡片。数据面板自己排版，不套这一层。 */
function SectionPage({ section, children }: { section: AdminSection; children: ReactNode }) {
  return <>
    <PageTitle title={section.label} />
    <Card className="admin-section-card">{children}</Card>
  </>
}

const section = (key: string) => ADMIN_SECTIONS.find(item => item.key === key)!

function OssAlerts() {
  const [alerts, setAlerts] = useState<{ id: string; message: string }[]>([])
  useEffect(() => {
    const controller = new AbortController()
    let timer: number | undefined
    const refresh = () => {
      void api<typeof alerts>({
        ...withoutStepUpPrompt, url: '/admin-alerts/oss', signal: controller.signal,
      }).then(result => {
        if (!controller.signal.aborted) setAlerts(result)
      }).catch(() => { /* 已经显示的告警保留到下一次成功核对。 */ })
    }
    const start = () => {
      timer ??= window.setInterval(refresh, 30_000)
    }
    const stop = () => {
      if (timer !== undefined) window.clearInterval(timer)
      timer = undefined
    }
    const onVisibilityChange = () => {
      if (document.visibilityState === 'hidden') {
        stop()
        return
      }
      refresh()
      start()
    }
    refresh()
    if (document.visibilityState !== 'hidden') start()
    document.addEventListener('visibilitychange', onVisibilityChange)
    return () => {
      controller.abort()
      stop()
      document.removeEventListener('visibilitychange', onVisibilityChange)
    }
  }, [])

  return alerts.map(alert => <Alert key={alert.id} type="error" showIcon
    className="dashboard-alert" title="OSS 存储异常" description={alert.message} />)
}

/**
 * 进入管理员面板前先验证两步验证（对管理员生效时）。验证一次 15 分钟内有效；
 * 过期后面板里的下一次请求会被后端拦下，由 {@link StepUpHost} 的再验证框接住，不用重新进来。
 * 门挡在各页外面，是为了让一进来就发出的那一串请求（数据面板每几秒还要轮询一次）
 * 不会各自弹一次验证框。
 */
function StepUpGate({ children }: { children: ReactNode }) {
  const [state, setState] = useState<'checking' | 'locked' | 'open'>('checking')
  const [methods, setMethods] = useState<('TOTP' | 'WEBAUTHN')[]>()
  const [error, setError] = useState('')

  useEffect(() => {
    let cancelled = false
    void loadStepUpStatus().then(async status => {
      if (cancelled) return
      if (!status.required || status.verified) { setState('open'); return }
      const overview = await loadMfaOverview().catch(() => null)
      if (cancelled) return
      setMethods(overview ? [...new Set(overview.devices.map(device => device.type))] : undefined)
      setState('locked')
    }).catch(failure => { if (!cancelled) setError((failure as Error).message) })
    return () => { cancelled = true }
  }, [])

  if (state === 'open') return children
  return <>
    <PageTitle title="管理员面板" description="进入管理员面板前，请先完成两步验证。" />
    <DataState loading={state === 'checking' && !error} error={error}>
      <Card className="admin-step-up-card" title={<span><SafetyCertificateOutlined /> 验证身份</span>}>
        <Typography.Paragraph type="secondary">验证后 15 分钟内，管理操作和删除操作不再询问。</Typography.Paragraph>
        <TwoFactorVerify methods={methods}
          onCode={async code => { await stepUpWithCode(code); setState('open') }}
          onSecurityKey={async () => { await stepUpWithSecurityKey(); setState('open') }} />
      </Card>
    </DataState>
  </>
}

/**
 * 管理员面板：与图库工作台分开的一套外壳，只对系统管理员组开放（后端各接口同样只认
 * 系统管理员，这里的判断只是不让别人看到一个会全部 403 的空壳）。
 * 数据面板在 `/admin`，原「系统管理」的各个页签现在各占一页，清单见 `adminNav.ts`。
 */
export default function AdminShell() {
  const { user, logout } = useAuth()
  const { message } = AntApp.useApp()
  const branding = useBranding()
  const navigate = useNavigate()
  const location = useLocation()
  const screens = Grid.useBreakpoint()
  const mobile = screens.md === undefined ? window.innerWidth < 768 : !screens.md
  const [collapsed, setCollapsed] = useState(() => window.innerWidth < 768)
  useEffect(() => {
    document.querySelector('.admin-content')?.scrollTo(0, 0)
  }, [location.pathname])
  useEffect(() => {
    setCollapsed(mobile)
  }, [mobile])
  useEffect(() => {
    if (!mobile || collapsed) return
    const dismiss = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setCollapsed(true)
    }
    window.addEventListener('keydown', dismiss)
    return () => window.removeEventListener('keydown', dismiss)
  }, [mobile, collapsed])

  if (!user) return <Navigate to="/login" replace state={{ from: location }} />
  if (user.mfa?.enrollmentRequired) {
    return <Navigate to={`/two-factor?next=${encodeURIComponent(`${location.pathname}${location.search}`)}`} replace />
  }
  if (user.mustChangePassword) return <Navigate to="/initial-password" replace />
  if (user.permissionGroupCode !== 'ADMIN') return <Navigate to="/" replace />
  // 旧地址 /admin?tab=xxx（站内信里存着的注册审核链接、老书签）改写到新页面。
  const legacy = legacyAdminRedirect(location.pathname, location.search)
  if (legacy) return <Navigate to={legacy} replace />

  const current = adminSectionOf(location.pathname)
  const menuItems: MenuProps['items'] = ADMIN_GROUPS.map(group => ({
    type: 'group' as const,
    key: group,
    label: collapsed ? null : group,
    children: ADMIN_PAGES.filter(item => item.group === group).map(item => ({
      key: adminPath(item.key), icon: ICONS[item.key], label: item.label,
    })),
  }))
  const backToGallery = () => navigate('/')

  return <Layout className="app-shell admin-shell">
    <div className="app-shell-ambient admin-shell-ambient" aria-hidden="true" />
    {mobile && !collapsed && <button type="button" className="nav-scrim" aria-label="关闭菜单" onClick={() => setCollapsed(true)} />}
    <Sider className="side-nav admin-side-nav liquid-glass-host liquid-glass-dark" width={218} collapsedWidth={mobile ? 0 : 72}
      collapsed={collapsed} breakpoint="md" trigger={null} theme="light">
      <LiquidGlassSurface
        preset="adminSidebar"
        snapshot=".admin-shell-ambient"
        refreshKey={collapsed ? 'collapsed' : 'expanded'}
        disabled={mobile}
      />
      <button type="button" className="brand" data-liquid-ignore="" aria-label="管理员面板"
        onClick={() => { navigate('/admin'); if (mobile) setCollapsed(true) }}>
        <div className={`brand-mark ${(branding.displayIconType ?? branding.iconType) === 'custom' ? 'brand-mark-custom' : ''}`}>
          <BrandGlyph branding={branding} />
        </div>
        {!collapsed && <div className="brand-copy">
          <strong className="brand-title">管理员面板</strong>
          <span title={branding.title}>{branding.title}</span>
        </div>}
      </button>
      <div className="side-nav-scroll" data-liquid-ignore="">
        <SlidingNavStage activeKey={current ? adminPath(current.key) : ''} collapsed={collapsed} variant="dark">
          <Menu theme="light" mode="inline" selectedKeys={current ? [adminPath(current.key)] : []} items={menuItems}
            onClick={({ key }) => { navigate(key); if (mobile) setCollapsed(true) }} />
        </SlidingNavStage>
      </div>
      <div className="side-foot" data-liquid-ignore="">
        <Button block className="admin-back-button" icon={<AppstoreOutlined />} onClick={backToGallery}
          aria-label="返回图库面板">
          {!collapsed && '返回工作台'}
        </Button>
      </div>
    </Sider>
    <Layout className="app-shell-main admin-shell-main">
      <Header className="topbar liquid-glass-host">
        <LiquidGlassSurface
          preset="topbar"
          snapshot=".admin-shell-main"
          refreshKey={`${location.pathname}${location.search}:${collapsed}`}
          disabled={mobile}
        />
        <div className="topbar-leading" data-liquid-ignore="">
          <Button type="text" className="collapse-button" aria-label={collapsed ? '展开侧栏' : '收起侧栏'} aria-expanded={!collapsed}
            icon={collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
            onClick={() => setCollapsed(!collapsed)} />
          {mobile ? <strong className="bar-brand">管理员面板</strong> : <LibrarySearch key={location.pathname} mobile={false} />}
        </div>
        <div className="topbar-actions" data-liquid-ignore="">
          {mobile && <LibrarySearch key={location.pathname} mobile />}
          <QuickAccessButton />
          <DownloadTaskEntry userId={user.id} />
          <Dropdown trigger={['click']} menu={{ items: [
            { key: 'logout', icon: <LogoutOutlined />, label: '退出登录', danger: true,
              onClick: async () => { await logout(); message.success('已安全退出'); navigate('/login') } },
          ] }}>
            <button type="button" className="user-menu" aria-label={`${user.displayName} 的账号菜单`}>
              <UserAvatar avatarUrl={user.avatarUrl} label={user.displayName} style={{ background: '#edf3f0', color: '#28594f' }} />
              {!mobile && <div><strong>{user.displayName}</strong><span>{user.permissionGroupName || user.role}</span></div>}
            </button>
          </Dropdown>
        </div>
      </Header>
      <Content className="content admin-content">
        {/* 门放在按地址重挂的 route-stage 外面：切换管理页不必每次重查一遍再验证状态。 */}
        <StepUpGate><OssAlerts /><div className="route-stage" key={location.pathname}>
          <RouteErrorBoundary><Suspense fallback={<div className="route-loading">正在打开管理员面板…</div>}><Routes>
            <Route index element={<AdminDashboardPage />} />
            <Route path="branding" element={<SectionPage section={section('branding')}><BrandingSettingsPage /></SectionPage>} />
            <Route path="site" element={<SectionPage section={section('site')}><SiteContentPage /></SectionPage>} />
            <Route path="mail-template" element={<SectionPage section={section('mail-template')}><MailTemplatePage /></SectionPage>} />
            <Route path="users" element={<SectionPage section={section('users')}><UsersPage /></SectionPage>} />
            <Route path="registration-codes" element={<SectionPage section={section('registration-codes')}><RegistrationCodesPage /></SectionPage>} />
            <Route path="registration-review" element={<SectionPage section={section('registration-review')}><RegistrationReviewPanel /></SectionPage>} />
            <Route path="permissions" element={<SectionPage section={section('permissions')}><PermissionGroupsPanel /></SectionPage>} />
            <Route path="campuses" element={<SectionPage section={section('campuses')}><CampusesPage /></SectionPage>} />
            <Route path="two-factor" element={<SectionPage section={section('two-factor')}><MfaSettingsPanel /></SectionPage>} />
            <Route path="audit-logs" element={<SectionPage section={section('audit-logs')}><AuditLogsPanel /></SectionPage>} />
            <Route path="backups" element={<SectionPage section={section('backups')}><DatabaseBackupPanel /></SectionPage>} />
            <Route path="upload-limits" element={<SectionPage section={section('upload-limits')}><UploadLimitsPanel /></SectionPage>} />
            <Route path="performance" element={<SectionPage section={section('performance')}><PerformancePage /></SectionPage>} />
            <Route path="oss-consistency" element={<SectionPage section={section('oss-consistency')}><OssConsistencyPage /></SectionPage>} />
            <Route path="*" element={<NotFound />} />
          </Routes></Suspense></RouteErrorBoundary>
        </div></StepUpGate>
      </Content>
    </Layout>
    {canManageTwoFactor(user) && <Suspense fallback={null}><StepUpHost /></Suspense>}
  </Layout>
}
