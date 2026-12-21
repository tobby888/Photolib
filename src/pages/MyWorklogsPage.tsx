import { ReloadOutlined, SearchOutlined } from '@ant-design/icons'
import { Button, Card, DatePicker, Grid, Input, Select } from 'antd'
import dayjs from 'dayjs'
import 'dayjs/locale/zh-cn'
import { useEffect, useState } from 'react'
import { api, emptyPage, qs } from '../api'
import { useAuth } from '../auth'
import { DataState, formatMinutes, PageTitle, StatusTag, statusText } from '../components'
import { useLoad } from '../hooks'
import ListPagination from '../ListPagination'
import { TABLE_PAGE_SIZES, turnPage } from '../pagination'
import { hasPermission } from '../permissions'
import type { MyWorklog, MyWorklogResult } from '../types'
import {
  initialWorklogFilters, myWorklogParams, worklogDatePresets, worklogProjectOptions,
} from '../worklogFilters'
import type { MyWorklogFilters } from '../worklogFilters'
import './myWorklogs.css'

const statuses: MyWorklog['status'][] = ['CONFIRMED', 'SUBMITTED', 'REJECTED', 'DRAFT']
const eventLabel = { SUBMITTED: '提交工时', CONFIRMED: '审核确认', REJECTED: '审核退回' }

function timestamp(at: string, backfilled: boolean) {
  return (backfilled ? '约 ' : '') + dayjs(at).format('YYYY-MM-DD HH:mm:ss')
}

function WorklogRow({ entry }: { entry: MyWorklog }) {
  const [expanded, setExpanded] = useState(false)
  const source = entry.source === 'OPEN_PROJECT' ? '开放项目上传' : '站内填报'
  const origin = [source, entry.campusName, entry.requestTitle].filter(Boolean).join(' · ')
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
    {entry.status === 'REJECTED' && entry.rejectReason &&
      <div className="mine-reason">退回原因 · {entry.rejectReason}</div>}
    {entry.remark && <div className="mine-remark">说明 · {entry.remark}</div>}
    {expanded && <div className="mine-history">
      <strong>工时 #{entry.id}</strong>
      {entry.history.length ? <ol>
        {entry.history.map((event, index) => <li key={index}>
          <time>{timestamp(event.at, event.backfilled)}</time>
          <span>{eventLabel[event.action]}</span>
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
  const screens = Grid.useBreakpoint()
  const [filters, setFilters] = useState(initialWorklogFilters)
  const [keyword, setKeyword] = useState('')
  const update = (patch: Partial<MyWorklogFilters>) =>
    setFilters(previous => ({ ...previous, ...patch, page: 1 }))
  useEffect(() => {
    if (keyword.trim() === filters.keyword) return
    const timer = window.setTimeout(() => update({ keyword: keyword.trim() }), 350)
    return () => window.clearTimeout(timer)
  }, [keyword, filters.keyword])
  const reset = () => {
    setKeyword('')
    setFilters({ ...initialWorklogFilters, pageSize: filters.pageSize })
  }
  const filtered = !!(filters.keyword || filters.project || filters.from || filters.to || filters.status)
  const { data, loading, error, reload } = useLoad<MyWorklogResult>(
    () => api({ url: '/worklogs/mine', params: qs(myWorklogParams(filters)) }),
    { records: emptyPage(), totals: [], projects: [] }, [user?.id, filters],
  )
  const { records, totals, projects } = data
  // 刷新时如果该页最后一条已被删除或变更状态，回到仍有结果的最后一页。
  useEffect(() => {
    if (!loading && !error && records.totalPages > 0 && records.page > records.totalPages) {
      setFilters(previous => ({ ...previous, page: records.totalPages }))
    }
  }, [loading, error, records])
  const total = totals.reduce((sum, item) => sum + item.count, 0)
  const from = filters.from ? dayjs(filters.from) : null
  const to = filters.to ? dayjs(filters.to) : null

  return <div className="my-worklogs">
    <PageTitle title="我的工时" description={hasPermission(user, 'WORKLOG_SUBMIT')
      ? '按申报账号汇总，含代他人填报的工时。' : '查看你在各个开放项目中申报的工时。'}
      extra={<Button icon={<ReloadOutlined />} loading={loading} onClick={() => void reload()}>刷新</Button>} />
    <Card className="mine-panel">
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
            options={[{ label: '申报时间', value: 'SUBMITTED_AT' }, { label: '工作日期', value: 'WORK_DATE' }]}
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
        <Button onClick={reset} disabled={!filtered && !keyword && filters.dateField === 'SUBMITTED_AT'}>重置</Button>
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
      <DataState loading={loading} error={error} onRetry={reload} empty={!records.items.length}
        emptyText={filtered ? '没有符合条件的工时' : '还没有填报记录'}
        emptyHint={filtered ? '可以换个时间范围，或重置筛选条件。' : '填报后可以在这里查看申报时间和审核结果。'}
        emptyAction={filtered && <Button onClick={reset}>重置筛选</Button>}>
        <div className="mine-head">
          <span>选题 / 申报来源</span><span>工作人员</span><span>最近申报 / 工作日期</span>
          <span>时长</span><span>状态 / 审核时间</span>
        </div>
        <ul className="mine-list">
          {records.items.map(entry => <WorklogRow key={entry.id} entry={entry} />)}
        </ul>
        <ListPagination page={filters.page} pageSize={filters.pageSize} sizes={TABLE_PAGE_SIZES}
          total={records.total} showTotal={count => `共 ${count} 条`}
          onChange={(page, pageSize) => setFilters(previous => turnPage(previous, page, pageSize))} />
      </DataState>
    </Card>
  </div>
}
