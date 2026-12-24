import { useSpreadsheetExport } from '../BatchDownloadModal'
import { useDialogCommand, usePageCommand } from '../useDialogCommand'
import {
  Alert, App, Button, Card, DatePicker, Dropdown, Form, Input, InputNumber, Modal, Segmented, Select, Space, Tag,
  Typography,
} from 'antd'
import {
  CheckOutlined, ClockCircleOutlined, DeleteOutlined, DownloadOutlined, EditOutlined, MoreOutlined, PlusOutlined, StopOutlined,
} from '@ant-design/icons'
import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import dayjs from 'dayjs'
import { api, emptyPage, qs } from '../api'
import { useAuth } from '../auth'
import type {
  Campus, CampusMember, EntityId, PageData, PhotoRequest, Project, Worklog, WorklogMemberPair,
} from '../types'
import { DataState, formatMinutes, PageTitle, StatusTag } from '../components'
import { ContentFitTable } from '../ContentFitTable'
import WorklogMemberAutoComplete from '../WorklogMemberAutoComplete'
import { useLoad } from '../hooks'
import { canViewProjects, hasPermission } from '../permissions'
import {
  campusNameOf, canFileWithoutRequest, membersForRequest, memberOptionsAnyCampus, requestSelectOptions,
} from '../worklogForm'
import {
  WORKLOG_CHECKBOX_WIDTH,
  WORKLOG_COLUMNS,
  WORKLOG_OWNER_ACTION_MIN_WIDTH,
  WORKLOG_REVIEW_ACTION_MIN_WIDTH,
  worklogTableMinWidth,
} from '../tableActionWidths'
import ListPagination from '../ListPagination'
import WorklogCorrectionModal from '../WorklogCorrectionModal'
import { TABLE_PAGE_SIZES, turnPage } from '../pagination'
import { keepSelectedRows } from '../rowSelection'
import { worklogDatePresets } from '../worklogFilters'
import ResponsiveDateRange from '../ResponsiveDateRange'
import ReasonDialog, { type ReasonPrompt } from '../ReasonDialog'
import useRowActions from '../useRowActions'
import WorklogReviewList from '../WorklogReviewList'
import { afterWorklogBatch, settleWorklogs, type WorklogBatchResult } from '../worklogBatch'
import './worklogs.css'

interface WorklogFilters {
  page: number
  pageSize: number
  status: '' | Worklog['status']
  source: '' | 'IN_APP' | 'SHARE_LINK' | 'OPEN_PROJECT'
  keyword: string
  campusId: string
  /** 工作日期区间，YYYY-MM-DD，两端都含。 */
  from: string
  to: string
}

const EMPTY_FILTERS: WorklogFilters = {
  page: 1, pageSize: 20, status: '', source: '', keyword: '', campusId: '', from: '', to: '',
}

const STATUS_OPTIONS = [
  { value: 'DRAFT', label: '草稿' },
  { value: 'SUBMITTED', label: '待确认' },
  { value: 'CONFIRMED', label: '已确认' },
  { value: 'REJECTED', label: '已退回' },
]

const SOURCE_OPTIONS = [
  { value: 'IN_APP', label: '站内填报' },
  { value: 'SHARE_LINK', label: '上传链接' },
  { value: 'OPEN_PROJECT', label: '开放项目' },
]

function useWorklogLayout(reviewer: boolean) {
  const panel = useRef<HTMLDivElement>(null)
  const [compact, setCompact] = useState(true)
  useLayoutEffect(() => {
    const node = panel.current
    if (!node) return
    // 侧栏展开、收起也会改变表格可用宽度。只在跨过阈值时切换渲染分支。
    const threshold = worklogTableMinWidth(reviewer)
    const measure = () => setCompact(node.clientWidth < threshold)
    measure()
    const observer = new ResizeObserver(measure)
    observer.observe(node)
    return () => observer.disconnect()
  }, [reviewer])
  return { panel, compact }
}

export default function WorklogsPage() {
  const { user } = useAuth()
  const { message, modal } = App.useApp()
  const [form] = Form.useForm()
  const [reasonPrompt, setReasonPrompt] = useState<ReasonPrompt | null>(null)
  const [batchResult, setBatchResult] = useState<WorklogBatchResult | null>(null)
  const { run, pending, buttonProps } = useRowActions()
  // 管理员更正已报上来的工时（姓名、学号、日期、时长、说明），后端只放行权限组 ADMIN。
  const [correcting, setCorrecting] = useState<Worklog | null>(null)
  const [saving, setSaving] = useState(false)
  const { start: startExport, running: exporting, modal: exportProgress } = useSpreadsheetExport('worklogs')
  const [exportOpen, setExportOpen] = useState(false)
  const [exportRange, setExportRange] = useState<[dayjs.Dayjs, dayjs.Dayjs]>([
    dayjs().startOf('year'),
    dayjs(),
  ])
  // 勾选跨页累加，存的是整行而不只是 id：批量批准要读状态和版本号，而翻到第 2 页之后
  // 第 1 页的那几行已经不在 data.items 里了（见 src/rowSelection.ts）。
  const [selectedItems, setSelectedItems] = useState<Worklog[]>([])
  const [filters, setFilters] = useState<WorklogFilters>(EMPTY_FILTERS)
  // 关键词输入框单独存：边打字边查太吵，回车或点搜索才生效。
  const [keywordText, setKeywordText] = useState('')
  const [projectSearch, setProjectSearch] = useState('')
  const [projectKeyword, setProjectKeyword] = useState('')
  // 从选题详情页「本选题工时」跳过来时带着 ?projectId=，只看这个选题的工时；清掉就回到全部。
  const [searchParams, setSearchParams] = useSearchParams()
  const projectFilter = /^\d+$/.test(searchParams.get('projectId') || '') ? searchParams.get('projectId')! : ''
  const clearProjectFilter = () => {
    const next = new URLSearchParams(searchParams)
    next.delete('projectId')
    setSearchParams(next, { replace: true })
    setFilters(current => ({ ...current, page: 1 }))
  }
  // 选题筛选仍放在地址栏里：选题详情页「本选题工时」靠它跳过来，刷新、转发链接也还在。
  const setProjectFilter = (projectId?: string) => {
    if (!projectId) {
      clearProjectFilter()
      return
    }
    const next = new URLSearchParams(searchParams)
    next.set('projectId', projectId)
    setSearchParams(next, { replace: true })
    setFilters(current => ({ ...current, page: 1 }))
  }
  const updateFilters = (changes: Partial<WorklogFilters>) =>
    setFilters(current => ({ ...current, ...changes, page: 1 }))
  const filtered = !!(projectFilter || filters.status || filters.source || filters.keyword
    || filters.campusId || filters.from || filters.to)
  const resetFilters = () => {
    setKeywordText('')
    setFilters(current => ({ ...EMPTY_FILTERS, pageSize: current.pageSize }))
    if (projectFilter) clearProjectFilter()
  }
  const reviewer = hasPermission(user, 'WORKLOG_CONFIRM')
  const { panel, compact } = useWorklogLayout(reviewer)
  const canExport = hasPermission(user, 'WORKLOG_EXPORT')
  usePageCommand('exportWorklog', canExport, () => setExportOpen(true))
  const canSubmit = hasPermission(user, 'WORKLOG_SUBMIT')
  const [open, setOpen] = useDialogCommand('submitWorklog', canSubmit)
  const canSubmitAny = hasPermission(user, 'WORKLOG_SUBMIT_ANY')
  const isAdmin = user?.permissionGroupCode === 'ADMIN'
  // /projects 要选题查看权限；没有的人（只管报工时的账号）就不显示选题下拉，免得一打开就报错。
  const canPickProject = canViewProjects(user)
  const { data, loading, error, reload } = useLoad(
    () => api<PageData<Worklog>>({ url: '/worklogs', params: qs({ ...filters, projectId: projectFilter }) }),
    emptyPage<Worklog>(), [filters.page, filters.pageSize, filters.status, filters.source, filters.keyword,
      filters.campusId, filters.from, filters.to, projectFilter],
  )
  // 搜索提示展示当前账号可见的全部有工时记录的（学号，姓名）配对。
  const { data: worklogMembers, reload: reloadMembers } = useLoad(
    () => api<WorklogMemberPair[]>({ url: '/worklogs/members' }),
    [] as WorklogMemberPair[], [user?.id],
  )
  const reloadWorklogs = async () => {
    await reload()
    reloadMembers()
  }
  useEffect(() => {
    const timer = window.setTimeout(() => setProjectKeyword(projectSearch.trim()), 300)
    return () => window.clearTimeout(timer)
  }, [projectSearch])
  const { data: projectOptions, loading: projectsLoading } = useLoad(
    () => canPickProject
      ? api<PageData<Project>>({ url: '/projects', params: qs({ page: 1, pageSize: 20, keyword: projectKeyword }) })
      : Promise.resolve(emptyPage<Project>()),
    emptyPage<Project>(), [canPickProject, projectKeyword],
  )
  // 从选题详情页带 ?projectId= 跳来时，候选里未必有它：单独取一次标题，下拉才显示名字而不是一串数字。
  const { data: pickedProject } = useLoad(
    () => canPickProject && projectFilter
      ? api<Project>({ url: `/projects/${projectFilter}` }).catch(() => null)
      : Promise.resolve(null),
    null as Project | null, [canPickProject, projectFilter],
  )
  const projectSelectOptions = [
    ...(pickedProject && !projectOptions.items.some(item => item.id === pickedProject.id) ? [pickedProject] : []),
    ...projectOptions.items,
  ].map(project => ({ value: String(project.id), label: project.title }))
  const selectedIds = selectedItems.map(item => item.id)
  const selectedBusy = selectedIds.some(id => pending.has(id))
  const batchBusy = [...pending.values()].find(type => type.startsWith('batch-'))
  const selectedForReview = selectedItems.filter(item => item.status === 'SUBMITTED')
  const selectRows = (keys: readonly React.Key[]) => setSelectedItems(
    keepSelectedRows(keys, [selectedItems, data.items], item => item.id))
  // 列表重取之后把勾着的行换成新数据：批准和删除都带版本号，拿着旧快照去提交会被乐观锁拒掉。
  useEffect(() => {
    setSelectedItems(current => current.length
      ? keepSelectedRows(current.map(item => item.id), [current, data.items], item => item.id)
      : current)
  }, [data.items])
  const { data: requestOptions, loading: requestsLoading } = useLoad(
    async () => {
      if (!open || !canSubmit || !user) return []
      if (canSubmitAny) {
        // 「向任意需求申报工时」不要求参与、也不看选题是否结束，所以列出所有看得到的需求；
        // 校区范围由 /requests 按授权校区裁剪，后端填报时也会再校验一次。
        const items: PhotoRequest[] = []
        for (let page = 1; ; page++) {
          const result = await api<PageData<PhotoRequest>>({ url: '/requests', params: { page, pageSize: 100 } })
          items.push(...result.items)
          if (result.items.length === 0 || items.length >= Number(result.total)) return items
        }
      }
      // 后端拒绝在已结束（已完成/已取消）项目的需求下填报工时，所以这里先把这些需求
      // 从下拉里去掉，别让人选完才吃一个报错。只查已结束的两种状态，是为了让 100 条的
      // 上限花在真正需要屏蔽的项目上；万一漏掉一个，后端仍会挡住。
      const [requests, completed, cancelled] = await Promise.all([
        api<PageData<PhotoRequest>>({
          url: '/requests',
          params: { page: 1, pageSize: 100, participantId: user.id },
        }),
        api<PageData<Project>>({ url: '/projects', params: { page: 1, pageSize: 100, status: 'COMPLETED' } }),
        api<PageData<Project>>({ url: '/projects', params: { page: 1, pageSize: 100, status: 'CANCELLED' } }),
      ])
      const endedProjectIds = new Set([...completed.items, ...cancelled.items].map(project => project.id))
      return requests.items.filter(item =>
        item.status !== 'CANCELLED' && !endedProjectIds.has(item.projectId))
    },
    [] as PhotoRequest[], [open, user?.id, canSubmit, canSubmitAny],
  )
  const { data: directory, loading: directoryLoading } = useLoad(
    () => open && canSubmit
      ? api<CampusMember[]>({ url: '/campus-members', params: { enabled: true } })
      : Promise.resolve([]),
    [] as CampusMember[], [open, user?.id, canSubmit],
  )
  // 不带 enabled 过滤：只是拿来显示需求所属校区的名字，已停用校区也要叫得出名字。
  // 审核的人还拿它做校区筛选。
  const { data: campuses } = useLoad(
    () => canSubmit || reviewer ? api<Campus[]>({ url: '/campuses' }) : Promise.resolve([]),
    [] as Campus[], [canSubmit, reviewer],
  )
  // 校区范围的账号只列授权校区：后端照样按授权裁剪，这里只是别让人选到注定为空的校区。
  const campusFilterOptions = campuses
    .filter(campus => user?.dataScope !== 'CAMPUS'
      || (user.campusIds || []).some(id => String(id) === String(campus.id)))
    .map(campus => ({ value: String(campus.id), label: campus.enabled ? campus.name : `${campus.name}（已停用）` }))
  const selectedRequestId = Form.useWatch('requestId', form) as EntityId | undefined
  const selectedRequest = requestOptions.find(item => item.id === selectedRequestId)
  const selectedCampusName = selectedRequest ? campusNameOf(campuses, selectedRequest.campusId) : ''
  const memberOptions = membersForRequest(directory, selectedRequest)
  // 不关联需求、只写自定义选题：系统里没有这个选题也就没有需求，工作人员从全部校区的通讯录里选。
  const withoutRequestAllowed = canFileWithoutRequest(user)
  const filingMode = Form.useWatch('mode', form) as 'request' | 'custom' | undefined
  const customMode = withoutRequestAllowed && filingMode === 'custom'

  // 换了需求之后，已选的工作人员如果不在新需求的校区里就清掉，否则保存时才被后端拒掉。
  // 切换填报方式时候选名单整个换了，已选的人也清掉。
  const onFormValuesChange = (changed: { requestId?: EntityId; mode?: string }) => {
    if ('mode' in changed) {
      form.setFieldValue('memberContactId', undefined)
      return
    }
    if (!('requestId' in changed)) return
    const request = requestOptions.find(item => item.id === changed.requestId)
    const memberId = form.getFieldValue('memberContactId') as EntityId | undefined
    if (memberId && !membersForRequest(directory, request).some(member => member.id === memberId)) {
      form.setFieldValue('memberContactId', undefined)
    }
  }

  const create = async () => {
    const values = await form.validateFields().catch(() => null)
    if (!values || saving) return
    setSaving(true)
    try {
      const { requestId, workDate, mode, ...rest } = values
      await api({
        method: 'POST',
        url: withoutRequestAllowed && mode === 'custom' ? '/worklogs' : `/requests/${requestId}/worklogs`,
        data: { ...rest, workDate: workDate.format('YYYY-MM-DD') },
      })
      message.success('工时记录已保存')
      setOpen(false)
      form.resetFields()
      await reloadWorklogs()
    } catch (e) {
      message.error((e as Error).message)
    } finally {
      setSaving(false)
    }
  }

  const action = async (item: Worklog, type: 'confirm' | 'submit') => {
    await api({ method: 'POST', url: `/worklogs/${item.id}/${type}`, data: { version: item.version } })
  }

  const clearRow = (id: EntityId) => setSelectedItems(current => current.filter(row => row.id !== id))

  const runAction = (item: Worklog, type: 'confirm' | 'submit') =>
    run([item.id], type, async () => {
      try {
        await action(item, type)
        clearRow(item.id)
        message.success(type === 'confirm' ? '工时已批准' : '工时已提交')
        await reload()
      } catch (e) {
        message.error((e as Error).message)
      }
    })

  // 后端把退回理由存进 rejectReason 并作为通知正文发出，填报人只会看到这段话。
  const rejectWorklog = (item: Worklog) => setReasonPrompt({
    title: '退回这条工时？',
    label: '退回原因',
    placeholder: '说明需要改什么，填报人会收到这段话',
    okText: '确认退回',
    onSubmit: reason => run([item.id], 'reject', async () => {
      await api({
        method: 'POST', url: `/worklogs/${item.id}/reject`,
        data: { reason, version: item.version },
      })
      clearRow(item.id)
      message.success(item.shareLinkId
        ? '工时已退回，申报人在上传页能看到原因，开链接的成员也会收到通知'
        : '工时已退回，填报人会收到通知')
      await reload()
    }),
  })

  const batchAction = (items: Worklog[], type: WorklogBatchResult['action']) => {
    const ids = items.map(item => item.id)
    return run(ids, 'batch-' + type, async () => {
      setBatchResult(null)
      const result = await settleWorklogs(items, type, item => type === 'confirm'
        ? action(item, 'confirm')
        : api<void>({ method: 'DELETE', url: `/worklogs/${item.id}` }))
      setSelectedItems(current => afterWorklogBatch(current, selectedIds, result))
      if (result.failures.length) setBatchResult(result)
      else message.success(`已${type === 'confirm' ? '批准' : '删除'} ${result.succeeded} 条工时`)
      // 部分成功、版本冲突、网络超时均需重新取得当前页的状态和版本。
      if (type === 'delete') await reloadWorklogs()
      else await reload()
    })
  }

  const confirmDelete = (item?: Worklog) => modal.confirm({
    title: item ? `删除${item.memberName} ${item.workDate} 的工时？` : `删除选中的 ${selectedItems.length} 条工时？`,
    content: '删除后无法恢复。',
    okText: '删除',
    okButtonProps: { danger: true },
    cancelText: '取消',
    onOk: () => item ? run([item.id], 'delete', async () => {
      try {
        await api({ method: 'DELETE', url: `/worklogs/${item.id}` })
        clearRow(item.id)
        message.success('工时已删除')
        await reloadWorklogs()
      } catch (e) {
        message.error((e as Error).message)
        throw e
      }
    }) : batchAction(selectedItems, 'delete'),
  })

  const renderActions = (item: Worklog) => {
    // 链接和开放项目申报被退回后，只能回到原上传页重新申报。
    const editable = ['DRAFT', 'REJECTED'].includes(item.status)
    const maySubmit = canSubmit && !item.shareLinkId && !item.openProjectId && item.userId === user?.id && editable
    const mayDelete = reviewer || (canSubmit && item.userId === user?.id && editable)
    const mayReview = reviewer && item.status === 'SUBMITTED'
    if (!maySubmit && !mayDelete && !mayReview && !isAdmin) return null
    return <Space wrap={compact} className="worklog-row-actions">
      {maySubmit && <Button className="row-action-plain" {...buttonProps(item.id, 'submit')}
        onClick={() => void runAction(item, 'submit')}>提交</Button>}
      {mayReview && <>
        <Button type="primary" icon={<CheckOutlined />} {...buttonProps(item.id, 'confirm')}
          onClick={() => void runAction(item, 'confirm')}>批准</Button>
        <Button icon={<StopOutlined />} {...buttonProps(item.id, 'reject')}
          onClick={() => rejectWorklog(item)}>退回</Button>
      </>}
      {(isAdmin || mayDelete) && <Dropdown trigger={['click']} placement="bottomRight" disabled={pending.has(item.id)}
        menu={{ items: [
          isAdmin ? { key: 'edit', label: '修改', icon: <EditOutlined />, onClick: () => setCorrecting(item) } : null,
          mayDelete ? { key: 'delete', label: '删除', danger: true, icon: <DeleteOutlined />, onClick: () => confirmDelete(item) } : null,
        ] }}>
        <Button type="text" aria-label={`更多工时操作，${item.memberName} ${item.workDate}`}
          icon={<MoreOutlined />} {...buttonProps(item.id, 'delete')} />
      </Dropdown>}
    </Space>
  }

  const renderText = (value?: string | null) => {
    if (!value || value.length <= 6) return <span>{value || '—'}</span>
    return <Typography.Paragraph className="worklog-review-title"
      ellipsis={{ rows: 2, expandable: 'collapsible', symbol: expanded => expanded ? '收起' : '展开' }}>
      {value}
    </Typography.Paragraph>
  }

  const renderSource = (item: Worklog) => {
    const origin = item.shareLinkId
      ? `${item.requestTitle || item.projectTitle || '已删除的选题'}${item.shareLinkName ? ` · ${item.shareLinkName}` : ''}`
      : item.requestTitle
    if (item.customProjectTitle) {
      return <div className="worklog-source">
        <Tag color="gold" variant="filled">自定义选题</Tag>
        {renderText(`${item.customProjectTitle}${origin ? ` · ${origin}` : ''}`)}
      </div>
    }
    if (item.openProjectId) {
      return <div className="worklog-source">
        <Tag color="cyan" variant="filled">开放项目</Tag>
        {renderText(item.projectTitle || '已删除的选题')}
      </div>
    }
    return item.shareLinkId
      ? <div className="worklog-source">
        <Tag color="purple" variant="filled">上传链接</Tag>
        {renderText(origin)}
      </div>
      : renderText(origin)
  }

  const exportWorklogs = () => {
    setExportOpen(false)
    void startExport(exportRange[0].format('YYYY-MM-DD'), exportRange[1].format('YYYY-MM-DD'))
  }

  return <>
    {reasonPrompt && <ReasonDialog prompt={reasonPrompt} onClose={() => setReasonPrompt(null)} />}
    <PageTitle
      title="工时记录"
      extra={<Space wrap>
        <Link to="/my-worklogs">我的工时</Link>
        {canExport && (
          <Button size="large" icon={<DownloadOutlined />} loading={exporting} onClick={() => setExportOpen(true)}>
            导出工时
          </Button>
        )}
        {canSubmit && (
          <Button type="primary" size="large" icon={<PlusOutlined />} onClick={() => setOpen(true)}>填报工时</Button>
        )}
      </Space>}
    />
    <Card className="filter-card worklog-filter-card">
      <Space wrap>
        <WorklogMemberAutoComplete
          variant="search"
          pairs={worklogMembers}
          placeholder="搜姓名、学号、说明或需求"
          style={{ width: 260 }}
          value={keywordText}
          onChange={next => {
            setKeywordText(next)
            if (!next) updateFilters({ keyword: '' })
          }}
          onPick={picked => updateFilters({ keyword: picked })}
          onSearch={value => updateFilters({ keyword: value })}
        />
        <Select allowClear placeholder="全部状态" style={{ width: 120 }} value={filters.status || undefined}
          options={STATUS_OPTIONS} onChange={(status?: Worklog['status']) => updateFilters({ status: status ?? '' })} />
        <Select allowClear placeholder="全部来源" style={{ width: 120 }} value={filters.source || undefined}
          options={SOURCE_OPTIONS} onChange={(source?: WorklogFilters['source']) => updateFilters({ source: source ?? '' })} />
        <ResponsiveDateRange allowEmpty={[true, true]} placeholder={['开始日期', '结束日期']} style={{ width: 250 }}
          value={[filters.from ? dayjs(filters.from) : null, filters.to ? dayjs(filters.to) : null]}
          presets={worklogDatePresets()}
          onChange={values => updateFilters({
            from: values?.[0]?.format('YYYY-MM-DD') || '',
            to: values?.[1]?.format('YYYY-MM-DD') || '',
          })} />
        {canPickProject && <Select allowClear showSearch placeholder="全部选题" style={{ width: 176 }}
          value={projectFilter || undefined} options={projectSelectOptions} loading={projectsLoading}
          filterOption={false} onSearch={setProjectSearch}
          notFoundContent={projectsLoading ? '加载中…' : '没有匹配的选题'}
          onChange={(projectId?: string) => { setProjectSearch(''); setProjectFilter(projectId) }} />}
        {!canPickProject && projectFilter && <Tag closable color="blue"
          onClose={event => { event.preventDefault(); clearProjectFilter() }}>只看选题 #{projectFilter} 的工时</Tag>}
        {reviewer && campusFilterOptions.length > 1 && <Select allowClear showSearch optionFilterProp="label"
          placeholder="全部校区" style={{ width: 120 }} value={filters.campusId || undefined}
          options={campusFilterOptions} onChange={(campusId = '') => updateFilters({ campusId })} />}
        {filtered && <Button type="link" onClick={resetFilters}>清空筛选</Button>}
      </Space>
      {reviewer && !!selectedItems.length && <Space wrap className="worklog-batch-actions">
        <span>已选择 {selectedItems.length} 条{
          selectedItems.some(item => !data.items.some(row => row.id === item.id)) ? '（含其他页）' : ''}</span>
        <Button type="link" disabled={!!batchBusy} onClick={() => setSelectedItems([])}>清空选择</Button>
        <Button type="primary" icon={<CheckOutlined />}
          disabled={selectedBusy || !!batchBusy || !selectedForReview.length}
          loading={batchBusy === 'batch-confirm' && { delay: 300 }}
          onClick={() => void batchAction(selectedForReview, 'confirm')}>
          批量批准（{selectedForReview.length}）
        </Button>
        <Button danger icon={<DeleteOutlined />} disabled={selectedBusy || !!batchBusy}
          loading={batchBusy === 'batch-delete' && { delay: 300 }}
          onClick={() => confirmDelete()}>
          批量删除（{selectedItems.length}）
        </Button>
      </Space>}
      <span className="summary-chip">
        <ClockCircleOutlined /> 当前页共 {formatMinutes(data.items.reduce((sum, item) => sum + item.shootingMinutes + item.retouchingMinutes, 0))}
      </span>
    </Card>
    <Card ref={panel} className="worklog-results">
      {batchResult && <Alert className="worklog-batch-result" role="alert" type="warning" showIcon
        closable={{ onClose: () => setBatchResult(null) }}
        title={`${batchResult.action === 'confirm' ? '批准' : '删除'}成功 ${batchResult.succeeded} 条，失败 ${batchResult.failures.length} 条`}
        description={<details>
          <summary>查看未完成的记录</summary>
          <ul>{batchResult.failures.map(({ item, message, retryable }) =>
            <li key={item.id}>{item.memberName} · {item.workDate} · #{item.id} {message}
              {retryable ? '（可重试）' : '（请重新核对）'}</li>)}</ul>
        </details>} />}
      <DataState loading={loading} error={error} empty={!data.items.length} onRetry={reload}
        emptyText={filtered ? '没有符合筛选条件的工时记录' : reviewer ? '还没有待审核的工时' : '还没有工时记录'}
        emptyHint={filtered
          ? '换个条件，或点「清空筛选」看全部。'
          : reviewer
            ? '成员提交工时、或有人通过上传链接申报工时后，会出现在这里等你确认或退回。'
            : '拍完、修完就来填一笔，导出统计时用的就是这些记录。'}>
        {compact ? <WorklogReviewList items={data.items} selectedIds={selectedIds}
          pending={pending} onSelect={reviewer ? selectRows : undefined}
          renderActions={renderActions} renderSource={renderSource} /> : <ContentFitTable
          rowKey="id"
          dataSource={data.items}
          pagination={false}
          rowSelection={reviewer ? {
            columnWidth: WORKLOG_CHECKBOX_WIDTH,
            // preserveSelectedRowKeys 不是可选的：没有它，antd 会在每次勾选时把不在当前页
            // （dataSource）里的 key 全部滤掉，翻页回来勾选就没了。见 src/rowSelection.ts。
            preserveSelectedRowKeys: true,
            selectedRowKeys: selectedIds,
            getCheckboxProps: item => ({ disabled: pending.has(item.id) }),
            onChange: selectRows,
          } : undefined}
          columns={[
            { title: '成员', dataIndex: 'memberName', width: WORKLOG_COLUMNS.member, render: (value, item: Worklog) =>
              <div className="worklog-member">
                <strong>{value || '—'}</strong>
                <span className="worklog-student-id">{item.memberStudentId || '—'}</span>
              </div> },
            { title: '日期', dataIndex: 'workDate', width: WORKLOG_COLUMNS.date,
              render: value => <span className="worklog-nowrap">{dayjs(value).format('YYYY-MM-DD')}</span> },
            { title: '需求 / 选题', dataIndex: 'requestTitle', minWidth: WORKLOG_COLUMNS.source,
              render: (_, item: Worklog) => <div className="worklog-topic">{renderSource(item)}</div> },
            { title: '拍摄', dataIndex: 'shootingMinutes', width: WORKLOG_COLUMNS.shooting, align: 'right',
              render: value => <span className="worklog-nowrap">{formatMinutes(value)}</span> },
            { title: '修图', dataIndex: 'retouchingMinutes', width: WORKLOG_COLUMNS.retouching, align: 'right',
              render: value => <span className="worklog-nowrap">{formatMinutes(value)}</span> },
            { title: '说明', dataIndex: 'remark', minWidth: WORKLOG_COLUMNS.remark,
              render: value => <div className="worklog-note">{renderText(value)}</div> },
            { title: '状态', dataIndex: 'status', width: WORKLOG_COLUMNS.status, render: value => <StatusTag value={value} /> },
            { title: '操作', fixed: 'right' as const, width: reviewer ? WORKLOG_REVIEW_ACTION_MIN_WIDTH : WORKLOG_OWNER_ACTION_MIN_WIDTH,
              className: 'table-action-cell', align: 'right', render: (_, item: Worklog) => renderActions(item) },
          ]}
        />}
        {/* 翻页不清空勾选：跨页选完一批再统一批准是审核时的常规动作。 */}
        <ListPagination page={filters.page} pageSize={filters.pageSize} total={data.total}
          sizes={TABLE_PAGE_SIZES} showTotal={total => `共 ${total} 条`}
          onChange={(page, pageSize) => setFilters(turnPage(filters, page, pageSize))} />
      </DataState>
    </Card>
    <Modal title="填报工时" open={open} onCancel={() => setOpen(false)} onOk={create} okText="保存记录" confirmLoading={saving}>
      <Form form={form} layout="vertical" initialValues={{ shootingMinutes: 0, retouchingMinutes: 0, status: 'SUBMITTED', mode: 'request' }} requiredMark={false}
        onValuesChange={onFormValuesChange}>
        {withoutRequestAllowed && <Form.Item label="填报方式" name="mode"
          extra={customMode ? '系统里没有这个选题时用：不关联需求，直接写自定义选题，工作人员可以选任意校区通讯录里的同学。' : undefined}>
          <Segmented block options={[
            { value: 'request', label: '关联需求' },
            { value: 'custom', label: '自定义选题（不关联需求）' },
          ]} />
        </Form.Item>}
        {!customMode && <Form.Item label="关联需求" name="requestId" rules={[{ required: true, message: '请选择需求' }]}
          extra={selectedRequest ? <>需求所属校区：<strong>{selectedCampusName}</strong></> : undefined}>
          <Select
            showSearch
            optionFilterProp="label"
            loading={requestsLoading}
            placeholder={requestOptions.length ? (canSubmitAny ? '请选择需求' : '请选择已接受的需求') : '暂无可填报工时的需求'}
            notFoundContent={requestsLoading ? '正在加载需求…' : canSubmitAny ? '暂无可填报工时的需求' : '暂无可填报工时的需求（已结束项目的需求不会出现在这里）'}
            options={requestSelectOptions(requestOptions, campuses)}
          />
        </Form.Item>}
        {/* 关联需求时选填；不关联需求时必填。填了之后这条工时在统计和工资结算里算在这个选题下（同名合并），按工作日期计入，不再算进需求所属选题。 */}
        <Form.Item label={customMode ? '自定义选题' : '自定义选题（选填）'} name="customProjectTitle"
          rules={[
            { required: customMode, whitespace: true, message: '不关联需求时请填写自定义选题' },
            { max: 200, message: '自定义选题最多 200 个字' },
          ]}
          extra={customMode
            ? '统计和工资结算都算在这个选题下（同名合并），按工作日期计入结算期。'
            : '不填就按关联需求所属的选题统计；填了则统计和工资结算都算在这个选题下（同名合并），按工作日期计入结算期。'}>
          <Input allowClear placeholder="例如：迎新晚会" />
        </Form.Item>
        <Form.Item label="工作人员" name="memberContactId" rules={[{ required: true, message: '请从校区通讯录选择工作人员' }]}
          extra={customMode
            ? '列出全部校区的通讯录成员，成员在「通讯录」页维护'
            : selectedRequest
              ? `只列出「${selectedCampusName}」通讯录中的成员，成员在「通讯录」页维护`
              : '工作人员按需求所属校区的通讯录列出，请先选择关联需求'}>
          <Select
            showSearch
            optionFilterProp="label"
            loading={directoryLoading}
            disabled={!customMode && !selectedRequest}
            placeholder={customMode
              ? '按姓名、学号或校区选择'
              : !selectedRequest
                ? '请先选择关联需求'
                : memberOptions.length || directoryLoading ? '按姓名或学号选择' : '该校区通讯录为空，请先添加成员'}
            notFoundContent={directoryLoading ? '正在加载通讯录…'
              : customMode ? '通讯录中没有可用成员' : `「${selectedCampusName}」通讯录中没有可用成员`}
            options={customMode ? memberOptionsAnyCampus(directory, campuses) : memberOptions.map(member => ({
              value: member.id,
              label: `${member.name} · ${member.studentId}`,
            }))}
          />
        </Form.Item>
        <Form.Item label="工作日期" name="workDate" rules={[{ required: true, message: '请选择工作日期' }]}>
          <DatePicker maxDate={dayjs()} style={{ width: '100%' }} />
        </Form.Item>
        <Space size={16} align="start" className="form-grid">
          <Form.Item label="拍摄时长" name="shootingMinutes"><InputNumber min={0} suffix="分钟" /></Form.Item>
          <Form.Item label="修图时长" name="retouchingMinutes"><InputNumber min={0} suffix="分钟" /></Form.Item>
        </Space>
        <Form.Item label="工作说明" name="remark"><Input.TextArea rows={3} placeholder="简要说明完成的工作" /></Form.Item>
        <Form.Item label="保存为" name="status">
          <Select options={[{ value: 'DRAFT', label: '草稿' }, { value: 'SUBMITTED', label: '直接提交' }]} />
        </Form.Item>
      </Form>
    </Modal>
    {correcting && <WorklogCorrectionModal worklog={correcting} currentUserId={user?.id}
      onClose={() => setCorrecting(null)} onSaved={reloadWorklogs} />}
    {exportProgress}
    <Modal
      title="导出工时"
      open={exportOpen}
      onCancel={() => setExportOpen(false)}
      onOk={() => void exportWorklogs()}
      okText="导出 XLSX"
      confirmLoading={exporting}
    >
      <Form layout="vertical" requiredMark={false}>
        <Form.Item label="选题结束时间" extra="按工时所属选题的结束时间筛选：只导出在这段时间内结束的选题里的工时和被引，选题没结束的工时不在表里。">
          <ResponsiveDateRange
            value={exportRange}
            maxDate={dayjs()}
            allowClear={false}
            style={{ width: '100%' }}
            onChange={values => {
              if (values?.[0] && values[1]) setExportRange([values[0], values[1]])
            }}
          />
        </Form.Item>
      </Form>
    </Modal>
  </>
}
