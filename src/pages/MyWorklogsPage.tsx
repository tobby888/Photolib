import { ReloadOutlined, SearchOutlined } from '@ant-design/icons'
import { Button, Card, DatePicker, Grid, Input, Result, Segmented, Select, Tabs } from 'antd'
import dayjs from 'dayjs'
import 'dayjs/locale/zh-cn'
import { useEffect, useState } from 'react'
import { api, emptyPage, qs } from '../api'
import { useAuth } from '../auth'
import { DataState, formatMinutes, PageTitle, StatusTag, statusText } from '../components'
import { useLoad } from '../hooks'
import ListPagination from '../ListPagination'
import { TABLE_PAGE_SIZES, turnPage } from '../pagination'
import { hasPermission, hasSystemAccess } from '../permissions'
import type { MyWorklog, MyWorklogResult } from '../types'
import {
  initialWorklogFilters, myReviews, myWorklogParams, worklogDatePresets, worklogProjectOptions, worklogViewFilters,
} from '../worklogFilters'
import type { MyWorklogFilters } from '../worklogFilters'
import './myWorklogs.css'

const statuses: MyWorklog['status'][] = ['CONFIRMED', 'SUBMITTED', 'REJECTED', 'DRAFT']
const eventLabel = { SUBMITTED: '提交工时', CONFIRMED: '审核确认', REJECTED: '审核退回' }
const sourceLabel = { IN_APP: '站内填报', OPEN_PROJECT: '开放项目上传', SHARE_LINK: '外部上传链接' }
const reviewOptions = [
  { label: '全部操作', value: '' }, { label: '我批准过', value: 'CONFIRMED' }, { label: '我退回过', value: 'REJECTED' },
] as const

function reviewLabel(event: MyWorklog['history'][number]) {
  if (!event.reviewedByMe || event.action === 'SUBMITTED') return eventLabel[event.action]
  return event.action === 'CONFIRMED' ? '我批准' : '我退回'
}

function timestamp(at: string, backfilled: boolean) {
  return (backfilled ? '约 ' : '') + dayjs(at).format('YYYY-MM-DD HH:mm:ss')
}

function WorklogRow({ entry, filters }: { entry: MyWorklog; filters: MyWorklogFilters }) {
  const [expanded, setExpanded] = useState(false)
  const origin = [sourceLabel[entry.source], entry.campusName, entry.requestTitle].filter(Boolean).join(' · ')
  const reviews = myReviews(entry.history, filters)
  return <li className="mine-row" data-expanded={expanded}>
    <div className="mine-project">
      <strong>{entry.projectTitle}{entry.customProject && '（自定义）'}</strong>
      <span>{origin}</span>
    </div>
    <div className="mine-worker">
      <span>{entry.memberName || '未记录姓名'}</span>
      <span>{entry.memberStudentId}</span>
    </div>
    <div className="mine-dates">
      <span>{entry.submittedAt
        ? timestamp(entry.submittedAt, entry.backfilled)
        : entry.status === 'DRAFT' ? '尚未提交' : '申报时间未记录'}</span>
      <span>工作日期 {entry.workDate}</span>
    </div>
    <div className="mine-duration">
      <strong>{formatMinutes(entry.shootingMinutes + entry.retouchingMinutes)}</strong>
      <span>拍摄 {entry.shootingMinutes} 分 · 修图 {entry.retouchingMinutes} 分</span>
    </div>
    <div className="mine-status">
      <div><StatusTag value={entry.status} />
        <Button type="link" size="small" aria-expanded={expanded} aria-label={`工时 #${entry.id} ${expanded ? '收起' : '详情'}`}
          onClick={() => setExpanded(!expanded)}>{expanded ? '收起' : '详情'}</Button>
      </div>
      {entry.reviewedAt && <span>{dayjs(entry.reviewedAt).format('YYYY-MM-DD HH:mm')}</span>}
    </div>
    {!!reviews.length && <div className="mine-actions">
      {reviews.map((event, index) => <span key={index}>
        <strong data-action={event.action}>{reviewLabel(event)}</strong>
        <time>{timestamp(event.at, event.backfilled)}</time>
      </span>)}
    </div>}
    {entry.status === 'REJECTED' && entry.rejectReason &&
      <div className="mine-reason">退回原因 · {entry.rejectReason}</div>}
    {entry.remark && <div className="mine-remark">说明 · {entry.remark}</div>}
    {expanded && <div className="mine-history">
      <strong>工时 #{entry.id}</strong>
      {entry.history.length ? <ol>
        {entry.history.map((event, index) => <li key={index}>
          <time>{timestamp(event.at, event.backfilled)}</time>
          {event.reviewedByMe ? <strong data-action={event.action}>{reviewLabel(event)}</strong>
            : <span>{eventLabel[event.action]}</span>}
          {event.action === 'SUBMITTED' && event.shootingMinutes != null && event.retouchingMinutes != null &&
            <span>拍摄 {event.shootingMinutes} 分 · 修图 {event.retouchingMinutes} 分</span>}
          {event.reason && <span>{event.reason}</span>}
        </li>)}
      </ol> : '暂无申报或审核记录'}
    </div>}
  </li>
}

export default function MyWorklogsPage() {
  const { user } = useAuth()
  const canReview = hasSystemAccess(user) && hasPermission(user, 'WORKLOG_CONFIRM')
  return <WorklogPanel key={`${user?.id}-${canReview}`} canReview={canReview} />
}

function WorklogPanel({ canReview }: { canReview: boolean }) {
  const screens = Grid.useBreakpoint()
  const [filters, setFilters] = useState(initialWorklogFilters)
  const [keyword, setKeyword] = useState('')
  const reviewing = filters.scope === 'REVIEWED'
  const update = (patch: Partial<MyWorklogFilters>) =>
    setFilters(previous => ({ ...previous, ...patch, page: 1 }))
  useEffect(() => {
    if (keyword.trim() === filters.keyword) return
    const timer = window.setTimeout(() => update({ keyword: keyword.trim() }), 350)
    return () => window.clearTimeout(timer)
  }, [keyword, filters.keyword])
  const switchView = (scope: MyWorklogFilters['scope']) => {
    setKeyword('')
    setFilters(worklogViewFilters(scope, filters.pageSize))
  }
  const reset = () => switchView(filters.scope)
  const filtered = !!(filters.keyword || filters.project || filters.from || filters.to || filters.status || filters.reviewAction)
  const { data, loading, error, reload } = useLoad<MyWorklogResult & { scope: MyWorklogFilters['scope'] }>(
    async () => ({
      ...await api<MyWorklogResult>({ url: '/worklogs/mine', params: qs(myWorklogParams(filters)) }),
      scope: filters.scope,
    }),
    { records: emptyPage<MyWorklog>(), totals: [], projects: [], studentId: null, scope: filters.scope }, [filters],
  )
  const { records, studentId, studentIdProblem } = data
  const switching = data.scope !== filters.scope
  const totals = switching ? [] : data.totals
  const projects = switching ? [] : data.projects
  // 刷新时如果该页最后一条已被删除或变更状态，回到仍有结果的最后一页。
  useEffect(() => {
    if (!switching && !loading && !error && records.totalPages > 0 && records.page > records.totalPages) {
      setFilters(previous => ({ ...previous, page: records.totalPages }))
    }
  }, [switching, loading, error, records])
  const total = totals.reduce((sum, item) => sum + item.count, 0)
  const from = filters.from ? dayjs(filters.from) : null
  const to = filters.to ? dayjs(filters.to) : null

  if (!studentId) return <div className="my-worklogs">
    <PageTitle title="我的工时" />
    <Card><DataState loading={loading} error={error} onRetry={reload}>
      <Result status="info" title="本页面暂不可用" subTitle={studentIdProblem || '请先在统一认证中心登记学号。'}
        extra={<Button icon={<ReloadOutlined />} onClick={() => void reload()}>重新检查</Button>} />
    </DataState></Card>
  </div>

  return <div className="my-worklogs">
    <PageTitle title="我的工时" description={reviewing
      ? '按你做过的审核操作查询。下方按工时当前状态汇总，每条只计算一次。'
      : `学号 ${studentId} · 包含站内填报、开放项目和外部上传链接的工时。`}
      extra={<Button icon={<ReloadOutlined />} loading={loading} onClick={() => void reload()}>刷新</Button>} />
    <Card className="mine-panel">
      {canReview && <Tabs className="mine-tabs" activeKey={filters.scope}
        items={[{ key: 'STUDENT', label: '我的学号' }, { key: 'REVIEWED', label: '我审核的' }]}
        onChange={key => switchView(key === 'REVIEWED' ? 'REVIEWED' : 'STUDENT')} />}
      {reviewing && <Segmented<MyWorklogFilters['reviewAction']> className="mine-review-filter"
        aria-label="按我的审核操作筛选" options={[...reviewOptions]} value={filters.reviewAction}
        onChange={reviewAction => update({ reviewAction })} />}
      <div className="mine-filters">
        <Input allowClear prefix={<SearchOutlined />} aria-label="搜索工时" maxLength={100}
          placeholder="姓名、学号、选题、需求或说明" value={keyword}
          onChange={event => setKeyword(event.target.value)}
          onPressEnter={() => update({ keyword: keyword.trim() })} />
        <Select allowClear showSearch optionFilterProp="label" aria-label="按选题筛选"
          placeholder="全部选题" options={worklogProjectOptions(projects)} value={filters.project || undefined}
          onChange={(project = '') => update({ project })} />
        <div className="mine-range">
          <Select aria-label="日期类型" value={filters.dateField}
            options={[...(reviewing ? [{ label: '审核时间', value: 'REVIEWED_AT' }] : []),
              { label: '申报时间', value: 'SUBMITTED_AT' }, { label: '工作日期', value: 'WORK_DATE' }]}
            onChange={dateField => update({ dateField })} />
          {screens.md ? <DatePicker.RangePicker allowEmpty={[true, true]} presets={worklogDatePresets()}
            value={[from, to]}
            placeholder={['开始日期', '结束日期']} onChange={dates => update({
              from: dates?.[0]?.format('YYYY-MM-DD') ?? '', to: dates?.[1]?.format('YYYY-MM-DD') ?? '',
            })} /> : <div className="mine-mobile-range">
            <DatePicker inputReadOnly placeholder="开始日期" value={from} maxDate={to ?? undefined}
              onChange={date => update({ from: date?.format('YYYY-MM-DD') ?? '' })} />
            <DatePicker inputReadOnly placeholder="结束日期" value={to} minDate={from ?? undefined}
              onChange={date => update({ to: date?.format('YYYY-MM-DD') ?? '' })} />
          </div>}
        </div>
        <Button onClick={reset} disabled={!filtered && !keyword &&
          filters.dateField === (reviewing ? 'REVIEWED_AT' : 'SUBMITTED_AT')}>重置</Button>
      </div>
      {!error && <div className="mine-totals" role="group" aria-label="按工时状态筛选" aria-busy={loading}>
        <button type="button" aria-pressed={!filters.status} onClick={() => update({ status: '' })}>
          <span>全部状态</span><strong>{total} 条</strong>
        </button>
        {statuses.map(status => {
          const bucket = totals.find(item => item.status === status)
          return <button key={status} type="button" aria-pressed={filters.status === status}
            onClick={() => update({ status: filters.status === status ? '' : status })}>
            <span>{statusText(status)} · {bucket?.count ?? 0} 条</span>
            <strong>{formatMinutes(bucket?.minutes ?? 0)}</strong>
          </button>
        })}
      </div>}
      <DataState loading={loading || (switching && !error)} error={error} onRetry={reload} empty={!records.items.length}
        emptyText={filtered ? '没有符合条件的工时' : reviewing ? '还没有审核记录' : '这个学号下还没有工时'}
        emptyHint={filtered ? '可以换个时间范围，或重置筛选条件。' : reviewing
          ? '你批准或退回的工时会显示在这里。' : '请核对申报时填写的学号是否与统一认证中心一致。'}
        emptyAction={filtered && <Button onClick={reset}>重置筛选</Button>}>
        <div className="mine-head">
          <span>选题 / 申报来源</span><span>工作人员</span><span>最近申报 / 工作日期</span>
          <span>时长</span><span>当前状态 / 审核时间</span>
        </div>
        <ul className="mine-list">
          {records.items.map(entry => <WorklogRow key={entry.id} entry={entry} filters={filters} />)}
        </ul>
        <ListPagination page={filters.page} pageSize={filters.pageSize} sizes={TABLE_PAGE_SIZES}
          total={records.total} showTotal={count => `共 ${count} 条`}
          onChange={(page, pageSize) => setFilters(previous => turnPage(previous, page, pageSize))} />
      </DataState>
    </Card>
  </div>
}
