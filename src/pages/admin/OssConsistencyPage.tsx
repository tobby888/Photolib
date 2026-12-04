import {
  Alert, App, Button, Card, Col, Descriptions, InputNumber, Popconfirm, Progress, Row, Segmented, Select, Space,
  Statistic, Tabs, Tag, Tooltip, Typography,
} from 'antd'
import {
  CloudServerOutlined, FileSearchOutlined, IdcardOutlined, RedoOutlined, SaveOutlined, SyncOutlined,
  ThunderboltOutlined, UndoOutlined,
} from '@ant-design/icons'
import { useEffect, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { api, emptyPage } from '../../api'
import { ContentFitTable, TableEllipsisText } from '../../ContentFitTable'
import { DataState, formatBytes } from '../../components'
import { useLoad } from '../../hooks'
import { LEGACY_TAB } from '../../legacyStudentId'
import {
  DURATION_UNITS, RECORD_FILTERS, RESULT_LABELS, RUN_MODE_LABELS, RUN_STATUS_LABELS, describeDuration,
  expectedHeads, runPercent, splitDuration, toMinutes, validateSettings,
  type DurationUnit, type RecordFilter,
} from '../../ossConsistency'
import { serverTablePagination } from '../../pagination'
import LegacyStudentIdPanel from './LegacyStudentIdPanel'
import type {
  OssCheckRecord, OssConsistencyOverview, OssConsistencyRun, OssConsistencySettings, PageData,
} from '../../types'

const formatTime = (value?: string | null) => value ? value.replace('T', ' ').slice(0, 19) : '—'

interface DurationDraft { value: number | null; unit: DurationUnit }

const draftOf = (minutes: number): DurationDraft => splitDuration(minutes)

const emptyOverview: OssConsistencyOverview = {
  settings: { cacheTtlMinutes: 0, recheckIntervalMinutes: 0, updatedBy: null, updatedAt: null },
  limits: { minCacheTtlMinutes: 60, maxCacheTtlMinutes: 90 * 1440 },
  counts: { total: 0, exists: 0, missing: 0, error: 0, unchecked: 0, dueForRecheck: 0, lastCheckedAt: null },
  activeRun: null,
  recentRuns: [],
}

/**
 * 管理员面板 → OSS 文件核对。两个页签：「文件核对」和「迁移学号修正」（`LegacyStudentIdPanel`）。
 * 当前页签记在地址栏 `?tab=` 里，刷新、分享链接都还停在原来那一页。
 */
export default function OssConsistencyPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const tab = searchParams.get('tab') === LEGACY_TAB ? LEGACY_TAB : 'check'
  return <Tabs activeKey={tab} destroyOnHidden
    onChange={key => setSearchParams(current => {
      const next = new URLSearchParams(current)
      if (key === LEGACY_TAB) next.set('tab', key)
      else next.delete('tab')
      return next
    }, { replace: true })}
    items={[
      { key: 'check', label: <span><FileSearchOutlined /> 文件核对</span>, children: <StorageCheckPanel /> },
      { key: LEGACY_TAB, label: <span><IdcardOutlined /> 迁移学号修正</span>, children: <LegacyStudentIdPanel /> },
    ]} />
}

/**
 * 「文件核对」页签。核对图库记录的成品图在对象存储里是否真的存在。
 *
 * HEAD 按次计费，所以结果落库缓存：冷却期内不再重复 HEAD，重新部署也不丢。这里只负责展示和发起；
 * 「同一时间只跑一次」「冷却期 / 保留时长」都由后端（OssConsistencyCheckService）把关。
 */
function StorageCheckPanel() {
  const { message } = App.useApp()
  const { data: overview, setData: setOverview, loading, error, reload, refresh } = useLoad(
    () => api<OssConsistencyOverview>({ url: '/oss-consistency' }), emptyOverview, [],
  )
  const [filter, setFilter] = useState<{ result: RecordFilter; page: number; pageSize: number }>(
    { result: 'PROBLEM', page: 1, pageSize: 20 })
  const { data: records, loading: recordsLoading, error: recordsError, reload: reloadRecords,
    refresh: refreshRecords } = useLoad(
    () => api<PageData<OssCheckRecord>>({ url: '/oss-consistency/records', params: filter }),
    emptyPage<OssCheckRecord>(), [filter.result, filter.page, filter.pageSize],
  )
  const [starting, setStarting] = useState(false)

  // 核对在后台跑：进行中时每 2 秒取一次进度，结束的那一刻顺手刷新记录列表。
  const active = overview.activeRun
  const wasRunning = useRef(false)
  const poll = useRef(() => {})
  poll.current = () => { void refresh() }
  useEffect(() => {
    if (!active) {
      if (wasRunning.current) void refreshRecords()
      wasRunning.current = false
      return
    }
    wasRunning.current = true
    const timer = window.setInterval(() => poll.current(), 2000)
    return () => window.clearInterval(timer)
  }, [active, refreshRecords])

  const start = async (force: boolean) => {
    setStarting(true)
    try {
      const run = await api<OssConsistencyRun>({ method: 'POST', url: '/oss-consistency/runs', data: { force } })
      setOverview(current => ({ ...current, activeRun: run.status === 'RUNNING' ? run : null }))
      message.success(force ? '已发起强制重新核对' : '已发起增量核对')
      void refresh()
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setStarting(false)
    }
  }

  const counts = overview.counts
  const heads = expectedHeads(counts)

  return <>
    <div className="tab-toolbar">
      <div>
        <Typography.Title level={4}><FileSearchOutlined /> OSS 文件核对</Typography.Title>
        <Typography.Text type="secondary">
          逐张核对图库记录的成品图在对象存储中是否存在。每次 HEAD 都按次计费，核对结果会持久保存：
          复查间隔内不会重复请求，应用重启或重新部署后依然有效。核对只读存储、不会删除任何图片记录。
        </Typography.Text>
      </div>
      <Space wrap>
        <Button icon={<RedoOutlined />} onClick={() => { void reload(); void reloadRecords() }}>刷新</Button>
        <Popconfirm
          title="强制重新核对"
          description={`将无视复查间隔，对图库全部 ${counts.total} 张图片重新发起 HEAD 请求（按次计费）。确定继续？`}
          okText="强制核对" cancelText="取消" onConfirm={() => void start(true)}
          disabled={!!active || starting}>
          <Button danger icon={<ThunderboltOutlined />} disabled={!!active || starting}>强制重新核对</Button>
        </Popconfirm>
        <Tooltip title={`只核对没查过的、过了复查间隔的和上次失败的图片，预计 HEAD 约 ${heads} 次`}>
          <Button type="primary" icon={<SyncOutlined />} loading={starting} disabled={!!active}
            onClick={() => void start(false)}>增量核对</Button>
        </Tooltip>
      </Space>
    </div>
    <DataState loading={loading} error={error} onRetry={() => void reload()}>
      <Space orientation="vertical" size={16} style={{ width: '100%' }}>
        {active ? <RunProgress run={active} /> : <LatestRunNotice run={overview.recentRuns[0]} />}
        <Card size="small" title="核对概况" extra={<Typography.Text type="secondary">
          最近一次 HEAD：{formatTime(counts.lastCheckedAt)}
        </Typography.Text>}>
          <Row gutter={[16, 16]}>
            <Col xs={12} md={4}><Statistic title="图库图片" value={counts.total} /></Col>
            <Col xs={12} md={4}><Statistic title="存在" value={counts.exists} /></Col>
            <Col xs={12} md={4}>
              <Statistic title="缺失" value={counts.missing}
                styles={{ content: counts.missing ? { color: 'var(--ant-color-error)' } : undefined }} />
            </Col>
            <Col xs={12} md={4}>
              <Statistic title="HEAD 失败" value={counts.error}
                styles={{ content: counts.error ? { color: 'var(--ant-color-warning)' } : undefined }} />
            </Col>
            <Col xs={12} md={4}><Statistic title="未核对" value={counts.unchecked} /></Col>
            <Col xs={12} md={4}><Statistic title="待复查" value={counts.dueForRecheck} /></Col>
          </Row>
          <Typography.Paragraph type="secondary" style={{ margin: '12px 0 0' }}>
            下一次增量核对预计发起 HEAD 约 <Typography.Text strong>{heads}</Typography.Text> 次；
            其余 {Math.max(0, counts.total - heads)} 张在复查间隔内，直接使用已保存的结论。
          </Typography.Paragraph>
        </Card>
        <SettingsCard overview={overview} onSaved={settings => {
          setOverview(current => ({ ...current, settings }))
          void refresh()
          void refreshRecords()
        }} />
        <Card size="small" title="核对结果" extra={<Segmented size="small" value={filter.result}
          options={RECORD_FILTERS.map(item => ({ value: item.value, label: item.label }))}
          onChange={value => setFilter(current => ({ ...current, result: value as RecordFilter, page: 1 }))} />}>
          <DataState loading={recordsLoading} error={recordsError} onRetry={() => void reloadRecords()}
            empty={!records.items.length}
            emptyText={filter.result === 'PROBLEM' ? '没有缺失或核对失败的图片' : '没有符合条件的核对记录'}
            emptyHint={counts.unchecked ? `还有 ${counts.unchecked} 张图片没有核对过，可以发起一次增量核对。` : undefined}>
            <ContentFitTable<OssCheckRecord> rowKey="photoId" dataSource={records.items}
              pagination={serverTablePagination(filter, records.total,
                (page, pageSize) => setFilter(current => ({
                  ...current, pageSize, page: pageSize === current.pageSize ? page : 1,
                })),
                { showTotal: total => `共 ${total} 条` })}
              columns={[
                {
                  title: '图片', render: (_, item) => <div className="table-title">
                    <a href={`#/photos/${item.photoId}`} target="_blank" rel="noreferrer">
                      {item.title || `图片 #${item.photoId}`}
                    </a>
                    <Typography.Text type="secondary" style={{ display: 'block', fontSize: 12 }}>
                      #{item.photoId}{item.photographerName ? ` · ${item.photographerName}` : ''}
                    </Typography.Text>
                  </div>,
                },
                {
                  title: '结论', render: (_, item) => <Tag color={RESULT_LABELS[item.result].color}>
                    {RESULT_LABELS[item.result].text}
                  </Tag>,
                },
                { title: '对象路径', render: (_, item) => <TableEllipsisText value={item.objectKey} maxWidth={280} /> },
                { title: '大小', render: (_, item) => item.objectSize === null ? '—' : formatBytes(item.objectSize) },
                { title: '核对时间', render: (_, item) => formatTime(item.checkedAt) },
                {
                  title: '可复查', render: (_, item) => item.result === 'ERROR'
                    ? <Typography.Text type="secondary">下次核对即重试</Typography.Text>
                    : formatTime(item.recheckAfter),
                },
                { title: '记录过期', render: (_, item) => formatTime(item.expiresAt) },
                {
                  title: '说明', render: (_, item) => <TableEllipsisText value={item.errorMessage ?? undefined}
                    maxWidth={260} />,
                },
              ]} />
          </DataState>
        </Card>
        <Card size="small" title="最近的核对">
          <ContentFitTable<OssConsistencyRun> rowKey="id" dataSource={overview.recentRuns} pagination={false}
            locale={{ emptyText: '还没有发起过核对' }}
            columns={[
              { title: '开始时间', render: (_, run) => formatTime(run.startedAt) },
              { title: '方式', render: (_, run) => RUN_MODE_LABELS[run.mode] },
              {
                title: '状态', render: (_, run) => <Tag color={RUN_STATUS_LABELS[run.status].color}>
                  {RUN_STATUS_LABELS[run.status].text}
                </Tag>,
              },
              { title: '发起人', render: (_, run) => run.startedByName ?? '系统' },
              { title: '进度', render: (_, run) => `${run.processed} / ${run.total}` },
              {
                title: 'HEAD / 缓存命中', render: (_, run) => <Tooltip title="缓存命中的图片没有发起请求">
                  {run.heads} / {run.cacheHits}
                </Tooltip>,
              },
              {
                title: '结论', render: (_, run) => <Space size={4} wrap>
                  <Tag color="green">存在 {run.exists}</Tag>
                  {run.missing > 0 && <Tag color="red">缺失 {run.missing}</Tag>}
                  {run.errors > 0 && <Tag color="orange">失败 {run.errors}</Tag>}
                </Space>,
              },
              { title: '结束时间', render: (_, run) => formatTime(run.finishedAt) },
              { title: '说明', render: (_, run) => <TableEllipsisText value={run.message ?? undefined} maxWidth={300} /> },
            ]} />
        </Card>
      </Space>
    </DataState>
  </>
}

function RunProgress({ run }: { run: OssConsistencyRun }) {
  return <Card size="small" title={<Space>
    <Tag color="processing">{RUN_MODE_LABELS[run.mode]}进行中</Tag>
    <Typography.Text type="secondary">
      {run.startedByName ?? '系统'} 于 {formatTime(run.startedAt)} 发起
    </Typography.Text>
  </Space>}>
    <Progress percent={runPercent(run)} status="active" />
    <Descriptions size="small" column={{ xs: 2, md: 6 }} style={{ marginTop: 8 }} items={[
      { key: 'progress', label: '已处理', children: `${run.processed} / ${run.total}` },
      { key: 'heads', label: '已发 HEAD', children: run.heads },
      { key: 'hits', label: '缓存命中', children: run.cacheHits },
      { key: 'exists', label: '存在', children: run.exists },
      { key: 'missing', label: '缺失', children: run.missing },
      { key: 'errors', label: 'HEAD 失败', children: run.errors },
    ]} />
  </Card>
}

function LatestRunNotice({ run }: { run?: OssConsistencyRun }) {
  if (!run) {
    return <Alert showIcon type="info" icon={<CloudServerOutlined />} title="还没有核对过"
      description="发起一次增量核对后，每张图片的结论和核对时间都会保存下来；之后的核对在复查间隔内直接复用，不再重复 HEAD。" />
  }
  const summary = `${RUN_MODE_LABELS[run.mode]} · ${formatTime(run.finishedAt ?? run.updatedAt)} · 共 ${run.total} 张，`
    + `HEAD ${run.heads} 次、缓存命中 ${run.cacheHits} 张；存在 ${run.exists}，缺失 ${run.missing}，失败 ${run.errors}`
  if (run.status === 'SUCCEEDED') {
    return <Alert showIcon type={run.missing || run.errors ? 'warning' : 'success'}
      title={run.missing || run.errors ? '上次核对发现问题' : '上次核对未发现问题'} description={summary} />
  }
  return <Alert showIcon type={run.status === 'FAILED' ? 'error' : 'warning'}
    title={`上次核对${RUN_STATUS_LABELS[run.status].text}`}
    description={<>{summary}{run.message && <div style={{ marginTop: 4 }}>{run.message}</div>}</>} />
}

function SettingsCard({ overview, onSaved }: {
  overview: OssConsistencyOverview
  onSaved: (settings: OssConsistencySettings) => void
}) {
  const { message } = App.useApp()
  const { settings, limits } = overview
  const [ttl, setTtl] = useState<DurationDraft>(() => draftOf(settings.cacheTtlMinutes))
  const [recheck, setRecheck] = useState<DurationDraft>(() => draftOf(settings.recheckIntervalMinutes))
  const [saving, setSaving] = useState(false)

  useEffect(() => {
    setTtl(draftOf(settings.cacheTtlMinutes))
    setRecheck(draftOf(settings.recheckIntervalMinutes))
  }, [settings.cacheTtlMinutes, settings.recheckIntervalMinutes])

  const ttlMinutes = toMinutes(ttl.value, ttl.unit)
  const recheckMinutes = toMinutes(recheck.value, recheck.unit)
  const invalid = validateSettings(ttlMinutes, recheckMinutes, limits)
  const changed = ttlMinutes !== settings.cacheTtlMinutes || recheckMinutes !== settings.recheckIntervalMinutes

  const save = async () => {
    if (invalid || ttlMinutes === null || recheckMinutes === null) return
    setSaving(true)
    try {
      const saved = await api<OssConsistencySettings>({
        method: 'PUT', url: '/oss-consistency/settings',
        data: { cacheTtlMinutes: ttlMinutes, recheckIntervalMinutes: recheckMinutes },
      })
      onSaved(saved)
      message.success('已保存，立即生效')
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setSaving(false)
    }
  }

  return <Card size="small" title="缓存与复查策略" extra={<Space>
    <Button size="small" icon={<UndoOutlined />} disabled={!changed || saving} onClick={() => {
      setTtl(draftOf(settings.cacheTtlMinutes))
      setRecheck(draftOf(settings.recheckIntervalMinutes))
    }}>撤销修改</Button>
    <Button size="small" type="primary" icon={<SaveOutlined />} loading={saving} disabled={!changed || !!invalid}
      onClick={() => void save()}>保存</Button>
  </Space>}>
    <Row gutter={[24, 16]}>
      <Col xs={24} md={12}>
        <Typography.Text strong>缓存保留时长</Typography.Text>
        <Typography.Paragraph type="secondary" style={{ margin: '4px 0 8px' }}>
          核对结论和时间戳保留多久。超过这个时长的记录会被自动删除（每小时清理一次，读取和核对时也会顺手清理）。
          可调 {describeDuration(limits.minCacheTtlMinutes)}–{describeDuration(limits.maxCacheTtlMinutes)}。
        </Typography.Paragraph>
        <DurationInput label="缓存保留时长" draft={ttl} onChange={setTtl} disabled={saving} />
      </Col>
      <Col xs={24} md={12}>
        <Typography.Text strong>复查间隔（冷却期）</Typography.Text>
        <Typography.Paragraph type="secondary" style={{ margin: '4px 0 8px' }}>
          一张图片核对过之后，多久之内的增量核对和启动清理直接沿用结论、不再发 HEAD。
          设为 0 表示每次都重新请求；不能长于缓存保留时长。强制重新核对不受它限制。
        </Typography.Paragraph>
        <DurationInput label="复查间隔" draft={recheck} onChange={setRecheck} disabled={saving} />
      </Col>
    </Row>
    {invalid && <Alert showIcon type="error" title={invalid} style={{ marginTop: 12 }} />}
    <Typography.Text type="secondary" style={{ display: 'block', marginTop: 12, fontSize: 12 }}>
      当前生效：保留 {describeDuration(settings.cacheTtlMinutes)}，复查间隔 {describeDuration(settings.recheckIntervalMinutes)}
      {settings.updatedAt ? ` · 最后修改于 ${formatTime(settings.updatedAt)}` : ' · 默认值'}
    </Typography.Text>
  </Card>
}

function DurationInput({ label, draft, onChange, disabled }: {
  label: string
  draft: DurationDraft
  onChange: (draft: DurationDraft) => void
  disabled: boolean
}) {
  return <Space.Compact>
    <InputNumber aria-label={label} min={0} precision={0} step={1} value={draft.value} disabled={disabled}
      style={{ width: 140 }}
      onChange={value => onChange({ ...draft, value: typeof value === 'number' ? value : null })} />
    <Select<DurationUnit> aria-label={`${label}单位`} value={draft.unit} disabled={disabled} style={{ width: 90 }}
      options={DURATION_UNITS.map(item => ({ value: item.unit, label: item.label }))}
      onChange={unit => onChange({ ...draft, unit })} />
  </Space.Compact>
}
