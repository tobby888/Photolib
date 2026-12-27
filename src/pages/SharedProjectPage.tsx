import {
  Alert, App, Button, Card, Checkbox, Col, Empty, Form, Input, Result, Row, Skeleton, Space, Tag, Tooltip, Typography,
} from 'antd'
import { useBatchDownloadProgress } from '../BatchDownloadModal'
import { SharedDownloadTasks } from '../DownloadTasks'
import PhotoCardTitle from '../PhotoCardTitle'
import PhotoGridPlaceholder from '../PhotoGridPlaceholder'
import {
  AppstoreOutlined, DownloadOutlined, EyeOutlined, KeyOutlined, LinkOutlined, LockOutlined,
} from '@ant-design/icons'
import dayjs from 'dayjs'
import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Navigate, useParams } from 'react-router-dom'
import { ApiError } from '../api'
import { BrandGlyph, useBranding } from '../branding'
import SiteFooter from '../SiteFooter'
import LiquidGlassSurface from '../LiquidGlassSurface'
import { PhotoPlaceholder, pickPlaceholderImage, usePlaceholderImages } from '../photoPlaceholder'
import PreviewPhoto from '../PreviewPhoto'
import { useRefreshOnResume } from '../hooks'
import {
  clearShareSession, prepareSharedBatchDownload, readStoredShareSession, shareApi, storeShareSession,
} from '../projectShare'
import type { ShareFilterOptions } from '../projectShare'
import { emptyProjectPhotoFilters, hasActiveFilters, tagDisplayName } from '../photoTags'
import type { ProjectPhotoFilters } from '../photoTags'
import { isPublicPhoto } from '../publicPhoto'
import ProjectPhotoFilterBar from '../ProjectPhotoFilterBar'
import { shareTagHistoryScope } from '../photoTagHistory'
import { selectPhotoRange } from '../photoSelection'
import { MAX_SHARE_BATCH, dropFromSelection, isFullySelected, mergeSelection } from '../shareSelection'
import { isPortalEvent, selectablePreview, usePhotoCardClick } from '../usePhotoCardClick'
import { matchPhotoCardShortcut, photoCardHint, usePhotoCardShortcuts } from '../photoCardShortcuts'

const PhotoCardShortcutsModal = lazy(() => import('../PhotoCardShortcutsModal'))
const SharedSelectionWorkbench = lazy(() => import('../SharedSelectionWorkbench'))
import type { ShareGuestAccess, ShareLinkPurpose, SharePhoto } from '../types'

const PAGE_SIZE = 60
// 「全选全部」自己翻页把 id 取回来，用后端允许的最大页长（`@Max(100)`）少发几次请求。
const SELECT_ALL_PAGE_SIZE = 100

/**
 * 分享链接的访客页，不需要登录。
 *
 * <p>两个状态：没有会话时是密码页，拿到会话后是图片墙。会话失效（链接被撤销、
 * 权限被改到不可用、密码被重置、6 小时到期）在任何一次请求上都会以 403 回来，
 * 统一退回密码页——比停在一屏点什么都报错的画面清楚得多。</p>
 *
 * <p>能力（下载、标记被引）**不缓存在前端**：每次进入页面重新取一遍 access，
 * 并且服务端每个写接口都会再判一次。前端隐藏按钮只是体验，不是权限。</p>
 */
export default function SharedProjectPage() {
  const { token = '' } = useParams()
  return <SharedAlbum key={token} token={token} />
}

function SharedAlbum({ token }: { token: string }) {
  const { message } = App.useApp()
  const branding = useBranding()
  const placeholderImages = usePlaceholderImages()
  const [passwordForm] = Form.useForm<{ password: string }>()

  const [session, setSession] = useState<string | null>(() => readStoredShareSession(token))
  const [access, setAccess] = useState<ShareGuestAccess | null>(null)
  const [linkUsable, setLinkUsable] = useState<boolean | null>(null)
  /**
   * 这条链接是用来看的还是用来传的。`null` 表示还没问过（`greet` 未回）。
   *
   * 所有访客请求都等它变成 `BROWSE` 之后再发：上传链接在浏览侧一律被服务端 403 挡回，
   * 而这一页对 403 的处理是"清掉会话、退回密码页"。不等这一下，一个手里拿着有效
   * 上传会话的人只要打开 /share/<token>，会话就在跳去上传页之前被自己清掉了。
   */
  const [purpose, setPurpose] = useState<ShareLinkPurpose | null>(null)
  const [checking, setChecking] = useState(true)
  const [unlocking, setUnlocking] = useState(false)
  const opening = useRef(false)

  const [page, setPage] = useState(1)
  const [keyword, setKeyword] = useState('')
  // 搜索框受控：「清空筛选」要连关键字一起清，否则清完了框里还留着字、结果却变了。
  const [searchText, setSearchText] = useState('')
  const [filters, setFilters] = useState<ProjectPhotoFilters>(emptyProjectPhotoFilters)
  const [filterOptions, setFilterOptions] = useState<ShareFilterOptions>({ tags: [], photographers: [] })
  const listQuery = useMemo(() => ({ ...filters, keyword: keyword || undefined }), [filters, keyword])
  // 一次查询对应一份结果。即使 A → B → A 的第一次 A 最晚返回，也不能覆盖第二次 A。
  const query = useMemo(() => ({ listQuery, page, session, token }), [listQuery, page, session, token])
  const activeQuery = useRef<typeof query | null>(query)
  activeQuery.current = query
  const sequence = useRef(0)
  const [result, setResult] = useState<{
    query: typeof query; photos: SharePhoto[]; total: number; error?: string
  } | null>(null)
  const current = result?.query === query ? result : null
  const photos = current?.photos
  const total = current?.total ?? 0
  const loadingPhotos = !current
  const [selected, setSelected] = useState<string[]>([])
  const [selectionAnchor, setSelectionAnchor] = useState<string | null>(null)
  const [previewPhotoId, setPreviewPhotoId] = useState<string | null>(null)
  const [shortcutSettingsOpen, setShortcutSettingsOpen] = useState(false)
  const shortcuts = usePhotoCardShortcuts()
  const [selectingAll, setSelectingAll] = useState(false)
  // 选图台（站内活动选题选片页的访客版）。和相册共用同一份勾选，来回切换不丢。
  const [workbenchOpen, setWorkbenchOpen] = useState(false)
  const batchProgress = useBatchDownloadProgress({ token, session })
  const batchDownloading = batchProgress.running
  const [markingPhotoId, setMarkingPhotoId] = useState<string | null>(null)

  const dropSession = useCallback((notice?: string) => {
    clearShareSession(token)
    setSession(null)
    setAccess(null)
    activeQuery.current = null
    setResult(null)
    setFilters(emptyProjectPhotoFilters)
    setSearchText('')
    setKeyword('')
    setPage(1)
    setShortcutSettingsOpen(false)
    setFilterOptions({ tags: [], photographers: [] })
    setPreviewPhotoId(null)
    setSelected([])
    setWorkbenchOpen(false)
    if (notice) message.warning(notice)
  }, [message, token])

  // 访问相册失败时统一退回密码页。下载权限和单个任务的失效另行核对。
  const handleGuestError = useCallback((reason: unknown) => {
    if (activeQuery.current?.session !== session) return
    if (reason instanceof ApiError && (reason.status === 403 || reason.status === 404)) {
      dropSession('分享访问已失效，请重新输入密码')
      return
    }
    message.error((reason as Error).message)
  }, [dropSession, message, session])

  const checkingDownloadAccess = useRef<string | null>(null)
  const recheckDownloadAccess = useCallback((reason: unknown) => {
    if (!session || activeQuery.current?.session !== session || checkingDownloadAccess.current === session
      || !(reason instanceof ApiError) || (reason.status !== 403 && reason.status !== 404)) return
    // 任务被清理、管理员单独关掉下载也可能返回 404 / 403，先核对浏览权限，保留有效会话。
    checkingDownloadAccess.current = session
    void shareApi.access(token, session).then(current => {
      if (activeQuery.current?.session !== session) return
      setAccess(current)
      if (!current.allowDownload) {
        setSelected([])
        setWorkbenchOpen(false)
        message.warning('分享链接已关闭下载，仍可浏览相册')
      }
    }, handleGuestError).finally(() => {
      if (checkingDownloadAccess.current === session) checkingDownloadAccess.current = null
    })
  }, [handleGuestError, message, session, token])

  useEffect(() => {
    let cancelled = false
    const check = async () => {
      setChecking(true)
      try {
        const greeting = await shareApi.greet(token)
        if (cancelled) return
        setPurpose(greeting.purpose)
        setLinkUsable(true)
      } catch {
        if (!cancelled) setLinkUsable(false)
      } finally {
        if (!cancelled) setChecking(false)
      }
    }
    void check()
    return () => { cancelled = true }
  }, [token])

  useEffect(() => {
    if (!session || purpose !== 'BROWSE') return
    // 新会话的响应自带当前权限。从本地恢复时仍重新核对。
    if (access) return
    let cancelled = false
    const load = async () => {
      try {
        const current = await shareApi.access(token, session)
        if (!cancelled) setAccess(current)
      } catch (reason) {
        if (!cancelled) handleGuestError(reason)
      }
    }
    void load()
    return () => { cancelled = true }
  }, [access, handleGuestError, purpose, session, token])

  // 筛选条件与选题详情页同一组（ProjectPhotoFilterBar），但访客这边是服务端分页，
  // 所以每次都随列表请求发给后端，而不是在前端对一页图片做筛选。
  useEffect(() => {
    if (!session || purpose !== 'BROWSE') return
    let cancelled = false
    // 候选取不到也能用：下拉为空而已，会话失效会由图片列表那一路请求说清楚。
    shareApi.photoFilterOptions(token, session)
      .then(options => { if (!cancelled) setFilterOptions(options) })
      .catch(() => undefined)
    return () => { cancelled = true }
  }, [purpose, session, token])

  const loadPhotos = useCallback(async (quiet = false) => {
    if (!session || purpose !== 'BROWSE') return
    if (activeQuery.current !== query) return
    const request = ++sequence.current
    if (!quiet) setResult(null)
    try {
      const result = await shareApi.photos(token, session, { ...listQuery, page, pageSize: PAGE_SIZE })
      if (activeQuery.current !== query || request !== sequence.current) return
      // 在「未被引」下标完最后一页的最后一张，这一页就空了，退回到还有图的最后一页。
      if (!result.items.length && page > 1 && result.total > 0) {
        setPage(Math.ceil(result.total / PAGE_SIZE))
        return
      }
      setResult({ query, photos: result.items, total: result.total })
    } catch (reason) {
      if (activeQuery.current !== query || request !== sequence.current) return
      if (reason instanceof ApiError && (reason.status === 403 || reason.status === 404)) handleGuestError(reason)
      else setResult(previous => quiet && previous?.query === query ? previous
        : { query, photos: [], total: 0, error: (reason as Error).message || '图片加载失败' })
    }
  }, [handleGuestError, listQuery, page, purpose, query, session, token])

  const changeFilters = (next: ProjectPhotoFilters) => {
    setFilters(next)
    setPage(1)
  }
  const searching = hasActiveFilters(filters) || !!keyword
  const clearAllFilters = () => {
    setFilters(emptyProjectPhotoFilters)
    setKeyword('')
    setSearchText('')
    setPage(1)
  }
  // 与选题详情页一样：点卡片上的标签就把它加进标签筛选（同时包含）。
  const filterByTag = (tag: string) => {
    if (!filters.tags.includes(tag)) changeFilters({ ...filters, tags: [...filters.tags, tag] })
  }

  useEffect(() => {
    activeQuery.current = query
    void loadPhotos()
    return () => { activeQuery.current = null }
  }, [loadPhotos, query])
  // 预签名预览地址只活 10 分钟，页面切回前台时静默重取一遍，理由见 src/previewFreshness.ts。
  useRefreshOnResume(useCallback(() => { void loadPhotos(true) }, [loadPhotos]))

  // 访客通道没有"单张图重签地址"的接口，重取这一页就是最小的办法——而且一屏
  // 图片的签名本来就是一起过期的，重取一次正好把整屏都换新。几十张图几乎同时
  // 失败，所以在途的那一次请求要共用，不能一张图一次。
  const refreshingPhotos = useRef<{ query: typeof query; promise: Promise<SharePhoto[]> } | null>(null)
  const refreshPreviewUrl = useCallback(async (photoId: string) => {
    if (!session || activeQuery.current !== query) return undefined
    // 只给发起重试的卡片换签名，不让晚到的重签覆盖列表、被引状态或页码。
    if (refreshingPhotos.current?.query !== query) {
      const promise = shareApi.photos(token, session, { ...listQuery, page, pageSize: PAGE_SIZE })
        .then(result => result.items)
        .catch((reason: unknown) => {
          if (activeQuery.current === query && reason instanceof ApiError
              && (reason.status === 403 || reason.status === 404)) handleGuestError(reason)
          return []
        })
        .finally(() => {
          if (refreshingPhotos.current?.query === query) refreshingPhotos.current = null
        })
      refreshingPhotos.current = { query, promise }
    }
    const items = await refreshingPhotos.current.promise
    if (activeQuery.current !== query) return undefined
    return items.find(item => item.id === photoId)?.thumbnailUrl
  }, [handleGuestError, listQuery, page, query, session, token])

  const unlock = async (values: { password: string }) => {
    if (opening.current || session) return
    opening.current = true
    setUnlocking(true)
    try {
      const opened = await shareApi.openSession(token, values.password)
      storeShareSession(token, opened)
      setSession(opened.sessionToken)
      setAccess(opened.access)
      setPage(1)
      passwordForm.resetFields()
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      opening.current = false
      setUnlocking(false)
    }
  }

  // 勾选是跨页累加的（见 src/shareSelection.ts），所以每张卡片都要问一次"勾上了吗"，
  // 在数组里线性查找就是 图片数 x 已选数 的开销，这里一次建好索引。
  const selectedIds = useMemo(() => new Set(selected), [selected])
  const pageIds = useMemo(() => photos?.map(photo => photo.id) ?? [], [photos])
  const selectedHere = pageIds.filter(id => selectedIds.has(id)).length
  const pageFullySelected = isFullySelected(pageIds, selectedIds)

  const notifyTruncated = () =>
    message.info(`单次最多下载 ${MAX_SHARE_BATCH} 张，已选到上限`)

  const toggleSelected = (photoId: string, checked: boolean) => {
    if (checked && selected.length >= MAX_SHARE_BATCH && !selectedIds.has(photoId)) {
      notifyTruncated()
      return
    }
    setSelected(current => checked
      ? mergeSelection(current, [photoId]).selected
      : dropFromSelection(current, [photoId]))
    if (checked) setSelectionAnchor(photoId)
  }

  const selectRangeTo = (photoId: string) => {
    if (!access?.allowDownload) return
    if (!selectionAnchor || !pageIds.includes(selectionAnchor)) {
      toggleSelected(photoId, !selectedIds.has(photoId))
      return
    }
    const result = selectPhotoRange(selected, pageIds, selectionAnchor, photoId, MAX_SHARE_BATCH)
    setSelected(result.selected)
    setSelectionAnchor(result.anchorId)
    if (result.truncated) notifyTruncated()
  }
  const selecting = !!access?.allowDownload && !batchDownloading && !selectingAll
  const openPreview = (photo: SharePhoto) => {
    if (photo.thumbnailUrl) setPreviewPhotoId(photo.id)
  }
  const { click: queuePhotoSelect, doubleClick: handlePhotoDoubleClick, cancel } = usePhotoCardClick<SharePhoto>(
    photo => {
      if (!selecting || !pageIds.includes(photo.id)) return
      toggleSelected(photo.id, !selectedIds.has(photo.id))
    },
    openPreview,
  )
  useEffect(() => {
    cancel()
    setPreviewPhotoId(null)
    setSelectionAnchor(null)
    setSelectingAll(false)
  }, [cancel, query])
  useEffect(() => {
    if (!selected.length) setSelectionAnchor(null)
  }, [selected.length])

  const downloadOne = async (photo: SharePhoto) => {
    if (!session) return
    try {
      const result = await shareApi.downloadUrl(token, session, photo.id)
      window.open(result.downloadUrl, '_blank', 'noopener')
    } catch (reason) {
      recheckDownloadAccess(reason)
      message.error((reason as Error).message)
    }
  }

  const batchDownload = async () => {
    if (!session || !selected.length) return
    const ids = selected
    const started = await batchProgress.run(ids.length,
      options => prepareSharedBatchDownload(token, session, ids, options), {
        handleError: recheckDownloadAccess,
      })
    if (started && activeQuery.current?.session === session) setSelected([])
  }

  const toggleAdoption = async (photo: SharePhoto) => {
    if (!session) return
    setMarkingPhotoId(photo.id)
    try {
      const result = photo.adopted
        ? await shareApi.cancelAdoption(token, session, photo.id)
        : await shareApi.adopt(token, session, photo.id)
      if (activeQuery.current !== query) return
      ++sequence.current
      setResult(previous => previous?.query === query ? { ...previous, photos: previous.photos.map(item =>
        item.id === photo.id ? { ...item, adopted: result.adopted } : item) } : previous)
      message.success(result.adopted ? '已标记为被引' : '已取消被引标记')
      // 按被引状态筛选时，改完的这张已不符合条件：静默重取这一页，让它移出、后面的图补上来。
      if (filters.adoption) void loadPhotos(true)
    } catch (reason) {
      handleGuestError(reason)
    } finally {
      setMarkingPhotoId(null)
    }
  }

  // 「全选本页」并入这一页、再点一次撤掉这一页，两个方向都只动当前页——别的页
  // 上勾的图片在这一屏根本看不见，替换掉就等于无声地丢选择。
  const togglePageSelection = () => {
    if (!pageIds.length || !selecting || activeQuery.current !== query) return
    if (pageFullySelected) {
      setSelected(current => dropFromSelection(current, pageIds))
      return
    }
    const merged = mergeSelection(selected, pageIds)
    setSelected(merged.selected)
    if (merged.truncated) notifyTruncated()
  }

  // 服务端分页，一页只有 60 张，想一次打包更多就得把后面的页自己取回来。取到
  // 上限就停，不会为了勾选而把整个项目的图片都拉一遍。
  const selectAllMatching = async () => {
    if (!session || !pageIds.length || !selecting || activeQuery.current !== query) return
    setSelectingAll(true)
    try {
      const ids: string[] = []
      for (let cursor = 1; ids.length < MAX_SHARE_BATCH; cursor += 1) {
        const result = await shareApi.photos(token, session, {
          ...listQuery, page: cursor, pageSize: SELECT_ALL_PAGE_SIZE,
        })
        if (activeQuery.current !== query) return
        ids.push(...result.items.map(photo => photo.id))
        if (!result.items.length || ids.length >= result.total) break
      }
      const merged = mergeSelection(selected, ids)
      setSelected(merged.selected)
      if (merged.truncated) notifyTruncated()
    } catch (reason) {
      if (activeQuery.current === query) handleGuestError(reason)
    } finally {
      if (activeQuery.current === query) setSelectingAll(false)
    }
  }

  const header = <header className="share-header liquid-glass-host liquid-glass-dark">
    <LiquidGlassSurface
      preset="darkHeader"
      snapshot=".share-page"
      refreshKey={`${session ? 'open' : 'locked'}:${access?.projectTitle ?? ''}`}
    />
    <Space size={12} className="glass-header-group" data-liquid-ignore="">
      <span className="brand-glyph"><BrandGlyph branding={branding} /></span>
      <div>
        <Typography.Title level={4} style={{ color: 'white', margin: 0 }}>
          {access?.projectTitle || `${branding.title} 图片分享`}
        </Typography.Title>
        <Typography.Text style={{ color: 'rgba(255,255,255,.62)' }}>
          {access ? (access.linkName || '通过分享链接查看项目图片') : '这是一个受密码保护的图片分享'}
        </Typography.Text>
      </div>
    </Space>
    {access && <Space wrap className="glass-header-group" data-liquid-ignore="">
      {access.allowDownload && <Tag color="green">可下载</Tag>}
      {access.allowDownload && session && <SharedDownloadTasks token={token} session={session} onError={recheckDownloadAccess} />}
      {access.allowAdoption && <Tag color="gold">可标记被引</Tag>}
      {access.expiresAt && <Tag>有效期至 {dayjs(access.expiresAt).format('YYYY-MM-DD HH:mm')}</Tag>}
    </Space>}
  </header>

  if (purpose === 'UPLOAD') return <Navigate to={`/upload/${token}`} replace />

  if (checking) return <main className="share-page">{header}
    <div className="share-body"><Skeleton active paragraph={{ rows: 6 }} /></div>
    <SiteFooter />
  </main>

  if (linkUsable === false) return <main className="share-page">{header}
    <div className="share-body">
      <Result status="404" title="这个分享链接打不开了"
        subTitle="它可能已经被撤销或超过了有效期。请向分享给你的同学要一个新的链接。" />
    </div>
    <SiteFooter />
  </main>

  if (!session) return <main className="share-page">{header}
    <div className="share-body">
      <Card className="share-gate">
        <Typography.Title level={5}><LockOutlined /> 输入分享密码</Typography.Title>
        <Typography.Paragraph type="secondary">
          密码由分享给你的同学提供。通过后可以浏览这个选题项目里的图片。
        </Typography.Paragraph>
        <Form form={passwordForm} layout="vertical" requiredMark={false} onFinish={unlock}>
          <Form.Item label="分享密码" name="password" rules={[{ required: true, message: '请输入分享密码' }]}>
            <Input.Password autoFocus placeholder="请输入分享密码" maxLength={64} />
          </Form.Item>
          <Button type="primary" htmlType="submit" block loading={unlocking}>进入相册</Button>
        </Form>
      </Card>
    </div>
    <SiteFooter />
  </main>

  // 选图台只给开了下载的链接：挑图就是为了打包下载，原图地址服务端也只签给这种链接。
  // 链接的下载开关被关掉后，下一次取到的 access 会让这里自动退回相册。
  if (workbenchOpen && access?.allowDownload) return <main className="share-page">{header}
    <div className="share-body is-selecting">
      <Suspense fallback={<Skeleton active paragraph={{ rows: 6 }} />}>
        <SharedSelectionWorkbench token={token} session={session} projectTitle={access.projectTitle}
          query={listQuery} searching={searching} selected={selected} selectedIds={selectedIds}
          onToggle={toggleSelected} onClear={() => setSelected([])}
          onBatchDownload={() => void batchDownload()} batchDownloading={batchDownloading}
          onDownloadOne={photo => void downloadOne(photo)} onExit={() => setWorkbenchOpen(false)}
          onError={handleGuestError} />
      </Suspense>
    </div>
    <SiteFooter />
    {batchProgress.modal}
  </main>

  return <main className="share-page">{header}
    <div className="share-body">
      <Card className="shared-photo-album"
        title={<span role="status">
          {loadingPhotos ? '项目图片（更新中）' : current.error ? '项目图片'
            : searching ? `项目图片（符合筛选 ${total} 张）` : `项目图片（${total}）`}
          {!!selected.length && access?.allowDownload && current && !current.error &&
            <small>本页已选 {selectedHere} 张 · 页外 {selected.length - selectedHere} 张</small>}
        </span>}
        extra={<Space wrap>
          <Input.Search allowClear placeholder="搜索图片标题、描述或标签" style={{ maxWidth: 260 }}
            value={searchText} onChange={event => setSearchText(event.target.value)}
            onSearch={value => { setKeyword(value.trim()); setPage(1) }} />
          {searching && <Button type="link" onClick={clearAllFilters}>清空筛选和搜索</Button>}
          {access?.allowDownload && <>
            <Tooltip title="像站内选片那样逐张或整墙看大图，边看边挑，挑完一起打包下载">
              <Button icon={<AppstoreOutlined />} disabled={!pageIds.length || batchDownloading || selectingAll}
                onClick={() => setWorkbenchOpen(true)}>选图</Button>
            </Tooltip>
            {/* 访客没有账号菜单，快捷键设置从这里进。 */}
            <Button type="link" icon={<KeyOutlined />} onClick={() => setShortcutSettingsOpen(true)}>快捷键</Button>
            <Button type="link" disabled={!pageIds.length || batchDownloading || selectingAll}
              onClick={togglePageSelection}>{pageFullySelected ? '取消本页' : '全选本页'}</Button>
            {total > pageIds.length && <Button type="link" loading={selectingAll}
              disabled={!pageIds.length || batchDownloading}
              onClick={() => void selectAllMatching()}>全选全部（最多 {MAX_SHARE_BATCH} 张）</Button>}
            <Button type="link" disabled={!selected.length || batchDownloading || selectingAll}
              onClick={() => setSelected([])}>清空选择</Button>
            <Button type="primary" icon={<DownloadOutlined />} loading={batchDownloading}
              disabled={!selected.length || selectingAll} onClick={() => void batchDownload()}>
              打包下载{selected.length ? `（${selected.length}）` : ''}
            </Button>
          </>}
        </Space>}
      >
        <ProjectPhotoFilterBar value={filters} onChange={changeFilters}
          tagOptions={filterOptions.tags} photographerOptions={filterOptions.photographers}
          historyScope={shareTagHistoryScope(token)} tagLabel={tagDisplayName} />
        {loadingPhotos ? <PhotoGridPlaceholder />
          : current.error ? <Alert type="error" title="加载图片失败" description={current.error}
            action={<Button onClick={() => void loadPhotos()}>重试</Button>} />
          : photos?.length ? <Row gutter={[16, 20]} className="photo-grid">
            {photos.map(photo => <Col xs={24} sm={12} lg={8} xxl={6} key={photo.id}>
              <Card className={`photo-card${selectedIds.has(photo.id) ? ' photo-card-selected' : ''}`}
                cover={<div className="photo-cover"
                  role={access?.allowDownload ? 'button' : undefined}
                  tabIndex={access?.allowDownload ? 0 : undefined}
                  aria-pressed={access?.allowDownload ? selectedIds.has(photo.id) : undefined}
                  aria-label={access?.allowDownload ? `选择图片 ${photo.title || photo.id}` : undefined}
                  title={access?.allowDownload ? photoCardHint(shortcuts, '查看大图') : undefined}
                  onClick={event => {
                    if (!selecting || isPortalEvent(event)) return
                    if (event.shiftKey) {
                      event.preventDefault()
                      selectRangeTo(photo.id)
                      return
                    }
                    queuePhotoSelect(photo)
                  }}
                  onDoubleClick={event => {
                    if (!selecting || isPortalEvent(event)) return
                    event.preventDefault()
                    handlePhotoDoubleClick(photo)
                  }}
                  onKeyDown={event => {
                    if (event.target !== event.currentTarget || !selecting) return
                    // 键盘没有双击：「打开」键看大图，「选择」键勾选（Shift 连选），键位由用户设置。
                    const action = matchPhotoCardShortcut(event, shortcuts)
                    if (!action) return
                    event.preventDefault()
                    if (action === 'open') openPreview(photo)
                    else if (event.shiftKey) selectRangeTo(photo.id)
                    else toggleSelected(photo.id, !selectedIds.has(photo.id))
                  }}>
                  {photo.thumbnailUrl
                    ? <PreviewPhoto src={photo.thumbnailUrl} alt={photo.title || '项目图片'} loading="lazy"
                        tabIndex={selecting ? -1 : undefined}
                        preview={selecting
                          ? selectablePreview(previewPhotoId === photo.id, () => setPreviewPhotoId(null))
                          : undefined}
                        refresh={() => refreshPreviewUrl(photo.id)}
                        fallback={pickPlaceholderImage(placeholderImages, photo.id)} />
                    : <PhotoPlaceholder seed={photo.id}>
                      <span>{photo.title?.slice(0, 1) || '图'}</span>
                    </PhotoPlaceholder>}
                  <div className="photo-overlay" onClick={event => event.stopPropagation()}
                    onDoubleClick={event => event.stopPropagation()}
                    onKeyDown={event => event.stopPropagation()}>
                    {access?.allowDownload && <>
                      <Checkbox className="photo-select-checkbox" checked={selectedIds.has(photo.id)}
                        disabled={batchDownloading || selectingAll
                          || (selected.length >= MAX_SHARE_BATCH && !selectedIds.has(photo.id))}
                        onChange={event => toggleSelected(photo.id, event.target.checked)}
                        aria-label={`选择图片 ${photo.title || photo.id}`} />
                      <Space size={8} className="photo-card-actions">
                        {/* 触屏上没有可靠的双击，单击又用来选图，看大图得有个看得见的入口。 */}
                        {selecting && photo.thumbnailUrl &&
                          <Button className="photo-view-button" shape="circle" icon={<EyeOutlined />}
                            aria-label={`查看大图 ${photo.title || photo.id}`} title="查看大图"
                            onClick={() => openPreview(photo)} />}
                        <Button className="photo-download-button" shape="circle" icon={<DownloadOutlined />}
                          aria-label={`下载图片 ${photo.title || photo.id}`}
                          onClick={() => void downloadOne(photo)} />
                      </Space>
                    </>}
                  </div>
                  {photo.adopted && <div className="photo-badges"><Tag color="gold">已被引</Tag></div>}
                </div>}
              >
                <PhotoCardTitle title={photo.title} />
                <div className="photo-card-tags">
                  {photo.tags?.length
                    ? photo.tags.map(tag => <Tag key={tag} variant="filled" className="clickable-tag"
                        color={filters.tags.includes(tag) ? 'blue' : undefined}
                        onClick={() => filterByTag(tag)}>
                        {tagDisplayName(tag)}</Tag>)
                    : <Typography.Text type="secondary">无标签</Typography.Text>}
                </div>
                <div className="photo-meta">
                  <span>{photo.photographerName}</span>
                  <span>{dayjs(photo.takenAt).format('YYYY.MM.DD')}</span>
                </div>
                {access?.allowAdoption && (isPublicPhoto(photo.photographerName) && !photo.adopted
                  ? <Button block icon={<LinkOutlined />} disabled>公共照片不计被引</Button>
                  : <Button block type={photo.adopted ? 'default' : 'primary'}
                      danger={photo.adopted} icon={<LinkOutlined />} loading={markingPhotoId === photo.id}
                      onClick={() => void toggleAdoption(photo)}>
                      {photo.adopted ? '取消被引' : '标记被引'}
                    </Button>)}
              </Card>
            </Col>)}
          </Row> : searching
            ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="没有符合筛选条件的图片">
              <Button type="link" onClick={clearAllFilters}>清空筛选和搜索</Button>
            </Empty>
            : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="这个项目还没有可查看的图片" />}
        {total > PAGE_SIZE && <div className="share-pager">
          <Space wrap>
            <Button disabled={page <= 1 || loadingPhotos} onClick={() => setPage(current => current - 1)}>上一页</Button>
            <Typography.Text type="secondary">第 {page} / {Math.ceil(total / PAGE_SIZE)} 页</Typography.Text>
            <Button disabled={page >= Math.ceil(total / PAGE_SIZE) || loadingPhotos}
              onClick={() => setPage(current => current + 1)}>下一页</Button>
            {/* 翻页后上一页的勾选还在，但那些卡片已经看不见了，这里把数目说出来。 */}
            {!!selected.length && access?.allowDownload
              && <Typography.Text type="secondary">已跨页选择 {selected.length} 张</Typography.Text>}
          </Space>
        </div>}
      </Card>
    </div>
    <SiteFooter />
    {shortcutSettingsOpen && <Suspense fallback={null}>
      <PhotoCardShortcutsModal open onClose={() => setShortcutSettingsOpen(false)} />
    </Suspense>}
    {batchProgress.modal}
  </main>
}
