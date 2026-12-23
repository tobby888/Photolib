import { useDialogCommand } from './useDialogCommand'
import {
  Alert, App as AntApp, Badge, Button, Dropdown, Grid, Layout, Menu, Popover, Progress, Result, Space,
} from 'antd'
import {
  BarChartOutlined, BellOutlined, BookOutlined, CameraOutlined, CloudUploadOutlined, ContactsOutlined, ControlOutlined,
  ClockCircleOutlined, FormOutlined,
  AppstoreOutlined, DownOutlined, EnvironmentOutlined, FilePdfOutlined, FolderOutlined, KeyOutlined, LogoutOutlined, MenuFoldOutlined, MenuUnfoldOutlined,
  SafetyCertificateOutlined,
  MessageOutlined, ReadOutlined, StarOutlined, TeamOutlined, TrophyOutlined,
  UnorderedListOutlined, UserOutlined,
} from '@ant-design/icons'
import { lazy, Suspense, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import DownloadTaskEntry from './DownloadTaskEntry'
import { applyNotificationRead, markNotificationRead, notificationRead } from './notificationRead'
import { Navigate, Outlet, Route, Routes, useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from './auth'
import { NotFound } from './components'
import { api } from './api'
import type { BrandingSettings, Notification, PreviewGenerationStatus } from './types'
import { BrandGlyph, useBranding } from './branding'
import { afterLoginRoute } from './loginRedirect'
import { feedbackThreadUrl } from './feedback'
import {
  canManageTwoFactor, canViewProjects, hasAnyPermission, hasPermission, hasSystemAccess,
} from './permissions'
import RouteErrorBoundary from './RouteErrorBoundary'
import SiteFooter from './SiteFooter'
import UserAvatar from './UserAvatar'
import LiquidGlassSurface from './LiquidGlassSurface'
import { LibrarySearch } from './PhotoSearch'
import { Personalization, QuickAccessButton } from './Personalization'
import { WorkspaceNav } from './workspaceNav'
import SlidingNavStage from './SlidingNavIndicator'

const LoginPage = lazy(() => import('./pages/LoginPage'))
const RegisterPage = lazy(() => import('./pages/RegisterPage'))
const InitialPasswordPage = lazy(() => import('./pages/InitialPasswordPage'))
const TwoFactorPage = lazy(() => import('./pages/TwoFactorPage'))
const DashboardPage = lazy(() => import('./pages/DashboardPage'))
const ProjectsPage = lazy(() => import('./pages/ProjectsPage'))
const ProjectDetailPage = lazy(() => import('./pages/ProjectDetailPage'))
const PhotoSelectionPage = lazy(() => import('./pages/PhotoSelectionPage'))
const RequestsPage = lazy(() => import('./pages/RequestsPage'))
const RequestDeliveryPage = lazy(() => import('./pages/RequestDeliveryPage'))
const PhotosPage = lazy(() => import('./pages/PhotosPage'))
const PhotoDetailPage = lazy(() => import('./pages/PhotoDetailPage'))
const BatchUploadPage = lazy(() => import('./pages/BatchUploadPage'))
const WorklogsPage = lazy(() => import('./pages/WorklogsPage'))
const MyWorklogsPage = lazy(() => import('./pages/MyWorklogsPage'))
const DirectoryPage = lazy(() => import('./pages/DirectoryPage'))
const StatisticsPage = lazy(() => import('./pages/StatisticsPage'))
const ManagerCampusesPage = lazy(() => import('./pages/ManagerCampusesPage'))
const NotificationsPage = lazy(() => import('./pages/NotificationsPage'))
const NotificationDetailPage = lazy(() => import('./pages/NotificationDetailPage'))
const SettlementStatementPage = lazy(() => import('./pages/SettlementStatementPage'))
const FeedbackDetailPage = lazy(() => import('./pages/FeedbackDetailPage'))
const PublicRecruitmentPage = lazy(() => import('./pages/PublicRecruitmentPage'))
const SharedProjectPage = lazy(() => import('./pages/SharedProjectPage'))
const SharedFilePage = lazy(() => import('./pages/SharedFilePage'))
const SharedUploadPage = lazy(() => import('./pages/SharedUploadPage'))
const OpenProjectUploadPage = lazy(() => import('./pages/OpenProjectUploadPage'))
const DocsPage = lazy(() => import('./pages/DocsPage'))
const DocumentsPage = lazy(() => import('./pages/DocumentsPage'))
const TeachingPage = lazy(() => import('./pages/TeachingPage'))
const FeaturedCollectionsPage = lazy(() => import('./pages/FeaturedCollectionsPage'))
const FeaturedCollectionDetailPage = lazy(() => import('./pages/FeaturedCollectionDetailPage'))
const RecruitmentsPage = lazy(() => import('./pages/RecruitmentsPage'))
const RecruitmentDetailPage = lazy(() => import('./pages/RecruitmentDetailPage'))
const RecruitmentApplicationDetailPage = lazy(() => import('./pages/RecruitmentApplicationDetailPage'))
const SurveysPage = lazy(() => import('./pages/SurveysPage'))
const SurveyDetailPage = lazy(() => import('./pages/SurveyDetailPage'))
const SurveyFillPage = lazy(() => import('./pages/SurveyFillPage'))
const SurveyResponseDetailPage = lazy(() => import('./pages/SurveyResponseDetailPage'))
const DeplytAuthorizePage = lazy(() => import('./pages/DeplytAuthorizePage'))
const IdpCallbackPage = lazy(() => import('./pages/IdpCallbackPage'))
const McpAuthorizePage = lazy(() => import('./pages/McpAuthorizePage'))
// 管理员面板是独立的一套外壳（侧栏、顶栏都不同），挂在 /admin/* 上，不在图库外壳里。
const AdminShell = lazy(() => import('./AdminShell'))
const AvatarSettingsModal = lazy(() => import('./AvatarSettingsModal'))
const PhotoCardShortcutsModal = lazy(() => import('./PhotoCardShortcutsModal'))
const TwoFactorSettingsModal = lazy(() => import('./TwoFactorSettingsModal'))
const StepUpHost = lazy(() => import('./StepUpHost'))
const NotificationPanel = lazy(() => import('./NotificationPanel'))

const { Header, Sider, Content } = Layout

function BrandCopy({ title, slogan }: Pick<BrandingSettings, 'title' | 'slogan'>) {
  const copyRef = useRef<HTMLDivElement>(null)
  const titleRef = useRef<HTMLElement>(null)

  useLayoutEffect(() => {
    const copy = copyRef.current
    const titleElement = titleRef.current
    if (!copy || !titleElement) return

    let active = true
    const fitTitle = () => {
      titleElement.style.fontSize = ''
      const availableWidth = copy.clientWidth
      const requiredWidth = titleElement.scrollWidth
      const maximumFontSize = Number.parseFloat(window.getComputedStyle(titleElement).fontSize)
      if (!availableWidth || !requiredWidth || !maximumFontSize || requiredWidth <= availableWidth) return

      const calculatedFontSize = Math.floor(maximumFontSize * availableWidth / requiredWidth * 10) / 10
      titleElement.style.fontSize = `${Math.max(10, calculatedFontSize)}px`
    }

    fitTitle()
    const observer = new ResizeObserver(fitTitle)
    observer.observe(copy)
    void document.fonts.ready.then(() => {
      if (active) fitTitle()
    })
    return () => {
      active = false
      observer.disconnect()
    }
  }, [title])

  return <div className="brand-copy" ref={copyRef}>
    <strong className="brand-title" ref={titleRef} title={title}>{title}</strong>
    <span title={slogan}>{slogan}</span>
  </div>
}

const notificationLoading = <div className="notification-panel notification-loading">正在加载消息…</div>

function ShellNotificationBell({ shellPollingEnabled }: { shellPollingEnabled: boolean }) {
  const navigate = useNavigate()
  // 列表只在铃铛面板打开时才取；在此之前是 null，面板显示"正在加载"而不是"暂无消息"。
  const [notifications, setNotifications] = useState<Notification[] | null>(null)
  const [unreadCount, setUnreadCount] = useState(0)
  const [notificationOpen, setNotificationOpen] = useState(false)
  const [listFailed, setListFailed] = useState(false)
  const [marking, setMarking] = useState(false)
  const [markFailed, setMarkFailed] = useState(false)
  const listVersion = useRef(0)
  const countVersion = useRef(0)

  const loadUnreadCount = useCallback(async () => {
    const version = ++countVersion.current
    try {
      const unread = await api<{ count: number }>({ url: '/notifications/unread-count' })
      if (version === countVersion.current) setUnreadCount(unread.count)
    } catch {
      // 角标取不到就先保持原样，不影响列表。
    }
  }, [])
  const loadNotifications = async () => {
    const version = ++listVersion.current
    void loadUnreadCount()
    setListFailed(false)
    try {
      const items = await api<Notification[]>({ url: '/notifications' })
      if (version === listVersion.current) setNotifications(items)
    } catch {
      if (version === listVersion.current) setListFailed(true)
    }
  }

  // 轮询只为铃铛上的角标，所以只取未读数；整张列表等面板打开时再取（见 Popover 的 onOpenChange）。
  // 标签页在后台时停掉：一个人常常开着好几个标签页，看不见的角标没必要每 30 秒各问一次，
  // 切回来时立刻补一次。
  useEffect(() => {
    if (!shellPollingEnabled) return
    let timer: number | undefined
    const start = () => {
      timer ??= window.setInterval(() => void loadUnreadCount(), 30_000)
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
      void loadUnreadCount()
      start()
    }
    void loadUnreadCount()
    if (document.visibilityState !== 'hidden') start()
    const onRead = (event: Event) => {
      const id = (event as CustomEvent<string | null>).detail
      setNotifications(current => current && applyNotificationRead(current, id))
      if (id === null) {
        ++listVersion.current
        ++countVersion.current
        setUnreadCount(0)
      } else void loadUnreadCount()
    }
    window.addEventListener(notificationRead, onRead)
    document.addEventListener('visibilitychange', onVisibilityChange)
    return () => {
      stop()
      window.removeEventListener(notificationRead, onRead)
      document.removeEventListener('visibilitychange', onVisibilityChange)
    }
  }, [shellPollingEnabled, loadUnreadCount])

  const openNotification = (item: Notification) => {
    const target = feedbackThreadUrl(item) || (!item.contentHtml && item.actionUrl)
    // 普通详情页在拿到内容后自行标记，避免发两次回执。
    if (target && !item.readAt) void markNotificationRead(item.id)
    setNotificationOpen(false)
    navigate(target || `/notifications/${item.id}`)
  }
  const markAllRead = async () => {
    if (marking) return
    setMarking(true)
    setMarkFailed(false)
    try {
      await api<void>({ method: 'post', url: '/notifications/read-all' })
      window.dispatchEvent(new CustomEvent(notificationRead, { detail: null }))
    } catch {
      setMarkFailed(true)
    } finally {
      setMarking(false)
    }
  }

  return (
    <Popover open={notificationOpen} onOpenChange={(open) => {
      setNotificationOpen(open)
      if (open) void loadNotifications()
    }} trigger="click" placement="bottom" content={
      // The element itself must stay truthy even while closed: antd keeps a popover with
      // empty content shut, which would leave the bell dead until the panel loads.
      <Suspense fallback={notificationLoading}>
        {notificationOpen && (notifications || listFailed
          ? <NotificationPanel notifications={notifications} unreadCount={unreadCount}
            listFailed={listFailed} onRetry={() => void loadNotifications()}
            marking={marking} markFailed={markFailed}
            onOpen={openNotification} onMarkAllRead={() => void markAllRead()}
            onViewAll={() => { setNotificationOpen(false); navigate('/notifications') }} />
          : notificationLoading)}
      </Suspense>}>
      <Badge count={unreadCount} size="small" overflowCount={99} offset={[-2, 4]}>
        <Button aria-label="消息通知" type="text" shape="circle" icon={<BellOutlined />} />
      </Badge>
    </Popover>
  )
}

function PreviewGenerationBanner({ shellPollingEnabled }: { shellPollingEnabled: boolean }) {
  const { message } = AntApp.useApp()
  const [previewStatus, setPreviewStatus] = useState<PreviewGenerationStatus | null>(null)
  const previousPreviewState = useRef<PreviewGenerationStatus['status'] | undefined>(undefined)

  useEffect(() => {
    if (!shellPollingEnabled) return
    let cancelled = false
    let timer: number | undefined
    const loadPreviewStatus = async () => {
      try {
        const current = await api<PreviewGenerationStatus>({ url: '/preview-generation/status' })
        if (cancelled) return
        if (previousPreviewState.current === 'GENERATING' && current.status === 'SUCCEEDED') {
          message.success('预览图生成完成，图库已自动刷新')
          window.dispatchEvent(new Event('preview-generation-succeeded'))
        }
        previousPreviewState.current = current.status
        setPreviewStatus(current)
        if (current.status === 'PENDING' || current.status === 'GENERATING') {
          timer = window.setTimeout(() => void loadPreviewStatus(), 3_000)
        }
      } catch {
        if (!cancelled) timer = window.setTimeout(() => void loadPreviewStatus(), 10_000)
      }
    }
    void loadPreviewStatus()
    return () => {
      cancelled = true
      if (timer !== undefined) window.clearTimeout(timer)
    }
  }, [message, shellPollingEnabled])

  if (previewStatus?.status === 'PENDING' || previewStatus?.status === 'GENERATING') {
    return (
      <Alert className="preview-generation-alert" type="info" showIcon
        message="预览图正在后台生成"
        description={<div>
          <div>您可以正常使用系统；生成期间部分图片可能暂时没有预览图。</div>
          {previewStatus.status === 'GENERATING' && previewStatus.total > 0 &&
            <Progress size="small" percent={previewStatus.percentage}
              format={() => `${previewStatus.processed}/${previewStatus.total}`} />}
        </div>} />
    )
  }
  if (previewStatus?.status === 'FAILED') {
    return (
      <Alert className="preview-generation-alert" type="warning" showIcon
        message={previewStatus.message} description={previewStatus.errorMessage} />
    )
  }
  return null
}

// 没有工作台权限或任何工时权限的成员也可能从外链申报过。只检查登记状态，
// 不为渲染菜单加载整页工时；从认证中心补录回来时重新检查。
function useMyWorklogsEntry() {
  const { user, sessionVerified } = useAuth()
  const regular = hasSystemAccess(user) && hasAnyPermission(user,
    'WORKLOG_SUBMIT', 'PROJECT_OPEN_UPLOAD', 'WORKLOG_CONFIRM', 'WORKLOG_EXPORT')
  const checkFor = !regular && sessionVerified && !user?.mustChangePassword && !user?.mfa?.enrollmentRequired
    ? user?.id : undefined
  const [registeredFor, setRegisteredFor] = useState<string>()
  useEffect(() => {
    if (!checkFor) return
    let current: AbortController | undefined
    const check = () => {
      if (document.hidden) return
      current?.abort()
      current = new AbortController()
      const { signal } = current
      void api<boolean>({ url: '/worklogs/mine/availability', signal }).then(available => {
        if (!signal.aborted) setRegisteredFor(available ? checkFor : undefined)
      }).catch(() => {
        if (!signal.aborted) setRegisteredFor(undefined)
      })
    }
    check()
    document.addEventListener('visibilitychange', check)
    return () => {
      current?.abort()
      document.removeEventListener('visibilitychange', check)
    }
  }, [checkFor])
  return regular || (!!checkFor && registeredFor === checkFor)
}

function Shell({ showMyWorklogs }: { showMyWorklogs: boolean }) {
  const { user, logout } = useAuth()
  const { message } = AntApp.useApp()
  const navigate = useNavigate()
  const location = useLocation()
  const screens = Grid.useBreakpoint()
  const [collapsed, setCollapsed] = useState(() => window.innerWidth < 768)
  const branding = useBranding()
  const [avatarSettingsOpen, setAvatarSettingsOpen] = useDialogCommand('avatarSettings', !!user)
  const [shortcutSettingsOpen, setShortcutSettingsOpen] = useDialogCommand('photoKeys', !!user)
  const [twoFactorOpen, setTwoFactorOpen] = useState(false)
  const mobile = screens.md === undefined ? window.innerWidth < 768 : !screens.md
  useEffect(() => {
    setCollapsed(mobile)
  }, [mobile])
  // 未登录时外壳只是"马上跳登录页"的一层壳（早退发生在下面的 Navigate），但 Hook
  // 已经跑过了：不挡住下面两个轮询，匿名访客每次落到外壳（首页，或路径式深链被
  // 弹回来的那一下）都会去打需要鉴权的接口，连带触发一次注定失败的 /auth/refresh。
  const shellPollingEnabled = !!user && user.dataScope !== 'NONE'
  // 原「系统管理」已经搬进独立的管理员面板；图库这边只留入口（顶栏按钮 + 头像菜单）。
  const isAdmin = user?.permissionGroupCode === 'ADMIN'
  const sections = useContext(WorkspaceNav)
  useEffect(() => {
    if (!mobile || collapsed) return
    const dismiss = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setCollapsed(true)
    }
    window.addEventListener('keydown', dismiss)
    return () => window.removeEventListener('keydown', dismiss)
  }, [mobile, collapsed])

  if (!user) return <Navigate to="/login" replace state={{ from: location }} />
  // 被强制两步验证却还没绑定：先去绑定，排在首次改密之前（后端在绑定前也不放行改密）。
  if (user.mfa?.enrollmentRequired) {
    return <Navigate to={`/two-factor?next=${encodeURIComponent(`${location.pathname}${location.search}`)}`} replace />
  }
  if (user.mustChangePassword) return <Navigate to="/initial-password" replace />
  // 未分配权限组的成员也可能通过外链交过图。只给个人查询单独的入口，不加载工作台。
  if (!hasSystemAccess(user) && location.pathname === '/my-worklogs') return <main className="content">
    <Button type="link" onClick={() => navigate('/')}>返回</Button>
    <MyWorklogsPage />
    <SiteFooter />
  </main>
  if (!hasSystemAccess(user)) return <div className="access-pending-page">
    <Result status="403" title="账号暂未分配可用权限"
      subTitle={showMyWorklogs ? '请联系管理员分配工作台权限。你仍可查看文档中心和本人学号下的工时。'
        : '请联系管理员分配工作台权限。你仍可查看文档中心，在统一认证中心登记学号后也可查询工时。'}
      extra={<Space wrap>
        <Button type="primary" icon={<ReadOutlined />}
          onClick={() => navigate('/docs')}>查看文档中心</Button>
        {showMyWorklogs && <Button icon={<ClockCircleOutlined />}
          onClick={() => navigate('/my-worklogs')}>我的工时</Button>}
        <Button onClick={async () => {
          await logout(); navigate('/login')
        }}>退出登录</Button>
      </Space>} />
    <SiteFooter />
  </div>
  const selected = location.pathname.startsWith('/recruitment-applications/')
    ? '/recruitments'
    : location.pathname.startsWith('/survey-responses/')
      ? '/surveys'
      : location.pathname === '/' ? '/' : `/${location.pathname.split('/')[1]}`
  const showSearch = !/^\/(photos|favorites)\/?$/.test(location.pathname)
  return <Layout className="app-shell workspace">
    <div className="app-shell-ambient" aria-hidden="true" />
    {mobile && !collapsed && <button type="button" className="nav-scrim" aria-label="关闭菜单" onClick={() => setCollapsed(true)} />}
    <Sider className="side-nav liquid-glass-host" width={218} collapsedWidth={mobile ? 0 : 72}
      collapsed={collapsed} breakpoint="md" trigger={null} theme="light">
      <LiquidGlassSurface
        preset="sidebar"
        snapshot=".app-shell-ambient"
        refreshKey={collapsed ? 'collapsed' : 'expanded'}
        disabled={mobile}
      />
      <button type="button" className="brand" data-liquid-ignore="" aria-label={branding.title} title={branding.slogan}
        onClick={() => { navigate('/'); if (mobile) setCollapsed(true) }}>
        <div className={`brand-mark ${(branding.displayIconType ?? branding.iconType) === 'custom' ? 'brand-mark-custom' : ''}`}>
          <BrandGlyph branding={branding} />
        </div>
        {!collapsed && <BrandCopy title={branding.title} slogan={branding.slogan} />}
      </button>
      <div className="side-nav-scroll" data-liquid-ignore="">
        <SlidingNavStage activeKey={selected} collapsed={collapsed} variant="light">
          <Menu theme="light" mode="inline" selectedKeys={[selected]} items={sections}
            onClick={({ key }) => { navigate(key); if (mobile) setCollapsed(true) }} />
        </SlidingNavStage>
      </div>
    </Sider>
    <Layout className="app-shell-main">
      <Header className="topbar liquid-glass-host">
        <LiquidGlassSurface
          preset="topbar"
          snapshot=".app-shell-main"
          refreshKey={`${location.pathname}${location.search}:${collapsed}`}
          disabled={mobile}
        />
        <div className="topbar-leading" data-liquid-ignore="">
          <Button type="text" className="collapse-button" aria-label={collapsed ? '展开侧栏' : '收起侧栏'} aria-expanded={!collapsed}
            icon={collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
            onClick={() => setCollapsed(!collapsed)} />
          {mobile
            ? <strong className="bar-brand">{branding.title}</strong>
            : showSearch && <LibrarySearch key={location.pathname} mobile={false} />}
        </div>
        <div className="topbar-actions" data-liquid-ignore="">
          {mobile && showSearch && <LibrarySearch key={location.pathname} mobile />}
          <QuickAccessButton />
          {isAdmin && <Button className="admin-entry-button" icon={<ControlOutlined />}
            aria-label="进入管理员面板" onClick={() => navigate('/admin')}>
            {!mobile && '管理员面板'}
          </Button>}
          <DownloadTaskEntry userId={user.id} />
          <ShellNotificationBell key={user.id} shellPollingEnabled={shellPollingEnabled} />
          <Dropdown trigger={['click']} menu={{ items: [
            { key: 'profile', icon: <UserOutlined />, label: '个人头像', onClick: () => setAvatarSettingsOpen(true) },
            { key: 'shortcuts', icon: <KeyOutlined />, label: '图片快捷键', onClick: () => setShortcutSettingsOpen(true) },
            ...(canManageTwoFactor(user) ? [{ key: 'two-factor', icon: <SafetyCertificateOutlined />,
              label: '两步验证', onClick: () => setTwoFactorOpen(true) }] : []),
            ...(isAdmin ? [{ key: 'admin', icon: <ControlOutlined />, label: '管理员面板',
              onClick: () => navigate('/admin') }] : []),
            { type: 'divider' },
            { key: 'logout', icon: <LogoutOutlined />, label: '退出登录', danger: true,
              onClick: async () => { await logout(); message.success('已安全退出'); navigate('/login') } },
            ] }}>
            <button type="button" className="user-menu" title={user.permissionGroupName || user.role} aria-label={`${user.displayName} 的账号菜单`}>
              <UserAvatar avatarUrl={user.avatarUrl} label={user.displayName} />
              {!mobile && <><strong>{user.displayName}</strong><DownOutlined /></>}
            </button>
          </Dropdown>
        </div>
      </Header>
      <Content className="content">
        <PreviewGenerationBanner shellPollingEnabled={shellPollingEnabled} />
        <div className="route-stage" key={location.pathname}>
          <RouteErrorBoundary><Suspense fallback={<div className="route-loading">加载中…</div>}><Routes>
            <Route path="/" element={<DashboardPage />} />
            <Route path="/projects" element={canViewProjects(user) ? <ProjectsPage /> : <Navigate to="/" />} />
            <Route path="/projects/:projectId" element={canViewProjects(user) ? <ProjectDetailPage /> : <Navigate to="/" />} />
            {/*
              活动选题的选片页。这里只挡「能不能进选题模块」，「是不是这个选题的选片人」
              由后端的 /projects/{id}/selection/** 判定——前端藏按钮不是访问控制。
            */}
            <Route path="/projects/:projectId/select" element={canViewProjects(user) ? <PhotoSelectionPage /> : <Navigate to="/" />} />
            <Route path="/requests" element={hasPermission(user, 'REQUEST_VIEW') ? <RequestsPage /> : <Navigate to="/" />} />
            {/* 前端按权限收起只是方便，访问控制在后端 /open-project-uploads/** 的 PROJECT_OPEN_UPLOAD 判定。 */}
            <Route path="/open-project-upload" element={hasPermission(user, 'PROJECT_OPEN_UPLOAD') ? <OpenProjectUploadPage /> : <Navigate to="/" />} />
            <Route path="/requests/:requestId" element={hasPermission(user, 'REQUEST_VIEW') ? <RequestDeliveryPage /> : <Navigate to="/" />} />
            <Route path="/photos" element={hasPermission(user, 'PHOTO_VIEW') ? <PhotosPage /> : <Navigate to="/" />} />
            <Route path="/photos/batch-upload" element={hasAnyPermission(user, 'PHOTO_UPLOAD', 'REQUEST_PHOTO_MANAGE') ? <BatchUploadPage /> : <Navigate to="/" />} />
            <Route path="/photos/:photoId" element={hasPermission(user, 'PHOTO_VIEW') ? <PhotoDetailPage /> : <Navigate to="/" />} />
            <Route path="/favorites" element={hasPermission(user, 'PHOTO_VIEW') ? <PhotosPage favoritesOnly /> : <Navigate to="/" />} />
            <Route path="/favorites/:photoId" element={hasPermission(user, 'PHOTO_VIEW') ? <PhotoDetailPage favoritesOnly /> : <Navigate to="/" />} />
            {/* 工时通知指向 /worklogs。没有工时管理入口的成员从这里回到个人记录。 */}
            <Route path="/worklogs" element={hasAnyPermission(user, 'WORKLOG_SUBMIT', 'WORKLOG_CONFIRM', 'WORKLOG_EXPORT')
              ? <WorklogsPage /> : <Navigate to="/my-worklogs" replace />} />
            <Route path="/my-worklogs" element={<MyWorklogsPage />} />
            <Route path="/directory" element={hasAnyPermission(user, 'DIRECTORY_VIEW', 'DIRECTORY_MANAGE') ? <DirectoryPage /> : <Navigate to="/" />} />
            <Route path="/featured" element={<FeaturedCollectionsPage />} />
            <Route path="/featured/:collectionId" element={<FeaturedCollectionDetailPage />} />
            <Route path="/notifications" element={<NotificationsPage />} />
            <Route path="/notifications/feedback/:feedbackId" element={<FeedbackDetailPage />} />
            <Route path="/notifications/:notificationId" element={<NotificationDetailPage />} />
            <Route path="/settlements/:statementId" element={<SettlementStatementPage />} />
            <Route path="/statistics" element={hasPermission(user, 'STATISTICS_DOWNLOAD') ? <StatisticsPage /> : <Navigate to="/" />} />
            <Route path="/manager-campuses" element={hasPermission(user, 'MANAGER_CAMPUS_ASSIGN') ? <ManagerCampusesPage /> : <Navigate to="/" />} />
            <Route path="/recruitments" element={hasPermission(user, 'RECRUITMENT_VIEW') ? <RecruitmentsPage /> : <Navigate to="/" />} />
            <Route path="/recruitments/:taskId" element={hasPermission(user, 'RECRUITMENT_VIEW') ? <RecruitmentDetailPage /> : <Navigate to="/" />} />
            <Route path="/recruitment-applications/:applicationId" element={hasPermission(user, 'RECRUITMENT_VIEW') ? <RecruitmentApplicationDetailPage /> : <Navigate to="/" />} />
            <Route path="/surveys" element={hasAnyPermission(user, 'SURVEY_ACCESS', 'SURVEY_CREATE', 'SURVEY_RESULT_VIEW') ? <SurveysPage /> : <Navigate to="/" />} />
            <Route path="/surveys/:surveyId" element={hasAnyPermission(user, 'SURVEY_CREATE', 'SURVEY_RESULT_VIEW') ? <SurveyDetailPage /> : <Navigate to="/surveys" />} />
            <Route path="/surveys/:surveyId/fill" element={hasPermission(user, 'SURVEY_ACCESS') ? <SurveyFillPage /> : <Navigate to="/" />} />
            <Route path="/survey-responses/:responseId" element={hasPermission(user, 'SURVEY_RESULT_VIEW') ? <SurveyResponseDetailPage /> : <Navigate to="/" />} />
            <Route path="/documents" element={<DocumentsPage />} />
            <Route path="/documents/files" element={<DocumentsPage section="files" />} />
            <Route path="/documents/:publicId" element={<DocumentsPage />} />
            <Route path="/teaching" element={hasPermission(user, 'PHOTO_VIEW') ? <TeachingPage /> : <Navigate to="/" />} />
            <Route path="/teaching/:publicId" element={hasPermission(user, 'PHOTO_VIEW') ? <TeachingPage /> : <Navigate to="/" />} />
            {/*
              MCP 客户端的批准页。不挂任何权限：MCP 不是一个新的权限边界，它拿到的
              就是这个成员自己的会话，能做的事由他原本的权限决定。放在外壳里是为了
              借外壳那道登录守卫——批准必须由一个真实的登录会话做出。
            */}
            <Route path="/deplyt/authorize" element={<DeplytAuthorizePage />} />
            <Route path="/mcp/authorize" element={<McpAuthorizePage />} />
            <Route path="*" element={<NotFound />} />
          </Routes></Suspense></RouteErrorBoundary>
        </div>
        {/* 页脚对每个能进工作台的角色都显示，内容由管理员配置。 */}
        <SiteFooter className="shell-footer" />
      </Content>
    </Layout>
    {avatarSettingsOpen && <Suspense fallback={null}>
      <AvatarSettingsModal open onClose={() => setAvatarSettingsOpen(false)} />
    </Suspense>}
    {shortcutSettingsOpen && <Suspense fallback={null}>
      <PhotoCardShortcutsModal open onClose={() => setShortcutSettingsOpen(false)} />
    </Suspense>}
    {twoFactorOpen && <Suspense fallback={null}>
      <TwoFactorSettingsModal open onClose={() => setTwoFactorOpen(false)} />
    </Suspense>}
    {/* 所在权限组不使用两步验证的账号永远不会被要求再验证，不必加载这段代码。不按
        `mfa.active` 判断：全站开关刚打开的那一刻，本地缓存的身份还没更新，请求就可能已经被拦下。 */}
    {canManageTwoFactor(user) && <Suspense fallback={null}><StepUpHost /></Suspense>}
  </Layout>
}

export default function App() {
  const { user, sessionVerified } = useAuth()
  const showMyWorklogs = useMyWorklogsEntry()
  const branding = useBranding()
  const location = useLocation()
  const sections = useMemo(() => {
    const common = [{ key: '/', icon: <AppstoreOutlined />, label: '工作台', section: '工作空间' }]
    if (canViewProjects(user)) common.push(
      { key: '/projects', icon: <FolderOutlined />, label: '选题项目', section: '工作空间' })
    if (hasPermission(user, 'REQUEST_VIEW')) common.push(
      { key: '/requests', icon: <UnorderedListOutlined />, label: '图片需求', section: '工作空间' })
    // 开放项目上传只看这一个权限：能交图报工时的成员不一定能浏览全部选题。
    if (hasPermission(user, 'PROJECT_OPEN_UPLOAD')) common.push(
      { key: '/open-project-upload', icon: <CloudUploadOutlined />, label: '开放项目上传', section: '工作空间' })
    if (hasPermission(user, 'PHOTO_VIEW')) common.push(
      { key: '/photos', icon: <CameraOutlined />, label: '图片库', section: '影像' },
      { key: '/favorites', icon: <StarOutlined />, label: '收藏图片', section: '影像' })
    if (showMyWorklogs) common.push(
      { key: '/my-worklogs', icon: <ClockCircleOutlined />, label: '我的工时', section: '工作空间' })
    if (hasAnyPermission(user, 'WORKLOG_SUBMIT', 'WORKLOG_CONFIRM', 'WORKLOG_EXPORT')) common.push(
      { key: '/worklogs', icon: <BookOutlined />, label: '工时记录', section: '工作空间' })
    if (hasAnyPermission(user, 'DIRECTORY_VIEW', 'DIRECTORY_MANAGE')) common.push(
      { key: '/directory', icon: <ContactsOutlined />, label: '通讯录', section: '团队' })
    common.push({ key: '/notifications', icon: <MessageOutlined />, label: '消息中心', section: '团队' })
    // 好图精选的查看与下载不设限，所以入口对每个能进系统的账号都显示；
    // 发布、删除和手动截止在页面内按 FEATURED_MANAGE 收起。
    common.push({ key: '/featured', icon: <TrophyOutlined />, label: '好图精选', section: '影像' })
    if (hasPermission(user, 'RECRUITMENT_VIEW')) common.push(
      { key: '/recruitments', icon: <TeamOutlined />, label: '成员招募', section: '团队' })
    // 三个问卷权限任一都能进：填写人看「发给我的」，发起人和看结果的人看「问卷管理」。
    if (hasAnyPermission(user, 'SURVEY_ACCESS', 'SURVEY_CREATE', 'SURVEY_RESULT_VIEW')) common.push(
      { key: '/surveys', icon: <FormOutlined />, label: '问卷', section: '团队' })
    // 文档中心对每个能进系统的账号都显示，不按 DOC_MANAGE 收起：
    // "需要登录才能看"的文档正是给普通成员准备的，按编辑权限藏入口
    // 等于让唯一能看到它们的人找不到入口。编辑器在页面内按权限收起。
    common.push({ key: '/documents', icon: <ReadOutlined />, label: '文档中心', section: '资料' })
    // 教学资料和图片库同受众：能进图库就能看，所以入口跟着 PHOTO_VIEW 显示。
    if (hasPermission(user, 'PHOTO_VIEW')) common.push(
      { key: '/teaching', icon: <FilePdfOutlined />, label: '教学资料', section: '资料' })
    if (hasPermission(user, 'STATISTICS_DOWNLOAD')) common.push(
      { key: '/statistics', icon: <BarChartOutlined />, label: '数据统计', section: '工作空间' })
    if (hasPermission(user, 'MANAGER_CAMPUS_ASSIGN')) common.push(
      { key: '/manager-campuses', icon: <EnvironmentOutlined />, label: '负责人校区', section: '团队' })
    return ['工作空间', '影像', '团队', '资料'].map(label => ({
      key: label, label, type: 'group' as const,
      children: common.filter(item => item.section === label).map(({ key, icon, label }) => ({ key, icon, label })),
    })).filter(group => group.children.length)
  }, [user, showMyWorklogs])
  const storageKey = `photolib.appearance.v1.${user?.id ?? 'guest'}.${user?.permissionGroupCode ?? ''}`
  return <WorkspaceNav value={sections}><Suspense fallback={<div className="route-loading">正在进入{branding.title}…</div>}><Routes>
    <Route path="/login" element={user ? <Navigate to={afterLoginRoute(user, location.state)} replace /> : <LoginPage />} />
    <Route path="/auth/callback" element={<IdpCallbackPage />} />
    {/* 注册页和报名页同理：只把后端确认过的成员弹回去，光看乐观读出的 `user` 会把访客也弹走。 */}
    <Route path="/register" element={user && sessionVerified
      ? <Navigate to={afterLoginRoute(user, null)} replace />
      : <RegisterPage />} />
    {/*
      报名页只把"后端确认过的成员"弹回工作台。光看 `user` 不行：它是从 localStorage
      乐观读出来的，浏览器上留着一份过期身份的人（在这台机器上登录过的部员，或者
      共用的电脑）会被当成已登录，于是没有账号的访客也跟着被弹去登录页——报名页
      "有时候打得开有时候打不开"就是这么来的（失败那一次顺手清掉了脏缓存，
      所以刷新一下又好了，更难查）。
    */}
    <Route path="/recruitment" element={user && sessionVerified
      ? <Navigate to={user.mustChangePassword ? '/initial-password' : '/'} replace />
      : <PublicRecruitmentPage />} />
    {/*
      文档中心和招募页不同，登录用户不会被弹回工作台：文档对所有人都是要读的东西，
      而且登录之后能多看到"仅成员可见"的那部分，把登录用户挡在外面反而没道理。
    */}
    <Route path="/docs" element={<DocsPage />} />
    <Route path="/docs/files" element={<DocsPage section="files" />} />
    <Route path="/docs/files/share/:token" element={<SharedFilePage />} />
    <Route path="/docs/:publicId" element={<DocsPage />} />
    {/*
      选题分享页同样不把登录用户弹回工作台：链接常常是部员自己转发出去的，
      他点开时应该看到访客看到的那一屏，而不是被送回工作台。这一页完全不看
      `user`，能力由"链接 + 密码"换来的分享会话决定。
    */}
    <Route path="/share/:token" element={<SharedProjectPage />} />
    {/*
      活动选题的上传链接。与 /share 同源同凭据，只是门后给的是上传台而不是相册，
      所以是独立的一页：两种用途的能力互斥，页面也就没有共享的必要。拿错了页面
      （相册链接开在 /upload，或者反过来）由两页各自按 greet 里的 purpose 互送。
    */}
    <Route path="/upload/:token" element={<SharedUploadPage />} />
    <Route path="/initial-password" element={!user ? <Navigate to="/login" replace /> :
      user.mfa?.enrollmentRequired ? <Navigate to="/two-factor" replace /> :
        user.mustChangePassword ? <InitialPasswordPage /> : <Navigate to="/" replace />} />
    {/* 两步验证的绑定 / 建议页。去向判定在页面里，见 TwoFactorPage。 */}
    <Route path="/two-factor" element={!user ? <Navigate to="/login" replace /> : <TwoFactorPage />} />
    {/* 管理员面板：登录、两步验证、首次改密和「是不是系统管理员」的守卫都在 AdminShell 里。 */}
    <Route element={<Personalization key={storageKey} storageKey={storageKey}><Outlet /></Personalization>}>
      <Route path="/admin/*" element={<AdminShell />} />
      <Route path="/*" element={<Shell showMyWorklogs={showMyWorklogs} />} />
    </Route>
  </Routes></Suspense></WorkspaceNav>
}
