import {
  Alert, App, Button, DatePicker, Dropdown, Empty, Input, Modal, Segmented, Select, Space, Table, Tabs, Tag,
  Tooltip, Typography,
} from 'antd'
import {
  CheckCircleOutlined, CloseCircleOutlined, DownloadOutlined, EyeOutlined, FileExcelOutlined, HistoryOutlined,
  ReloadOutlined, SearchOutlined, SendOutlined,
} from '@ant-design/icons'
import { useEffect, useMemo, useState } from 'react'
import dayjs from 'dayjs'
import { api, http } from './api'
import { DataState } from './components'
import MailPreviewFrame from './MailPreviewFrame'
import { useLoad } from './hooks'
import { clientTablePagination } from './pagination'
import { blobErrorMessage, fileNameFromContentDisposition, saveBlobAs } from './exportDownload'
import {
  EMPTY_EXPORT_MAIL_FILTER, EXPORT_MAIL_FILES, distinctCandidateValues, filterExportCandidates, formatHoursShort,
  formatTtlMinutes, groupPermissionOptions, hasCandidateRecords, isFilteringExportCandidates,
  keepExistingCandidateIds, summarizeSelection, userKey,
} from './statisticsExportMail'
import type {
  CandidateRecordFilter, ExportMailCandidate, ExportMailCandidatesPayload, ExportMailFileKey, ExportMailFilter,
  ExportMailPreview, ExportMailRecord, ExportMailStatus, PermissionMatchMode,
} from './statisticsExportMail'

interface Props {
  open: boolean
  initialRange: [string, string]
  onClose: () => void
}

/**
 * 数据统计面板「发送导出信息」：按自定义时间范围与成员范围（支持按权限组、具体权限、姓名、校区、记录情况筛选），
 * 生成工时排名、被引用排名、有记录名单、无记录名单与无工时名单（附 Excel 表格下载链接），发送到当前用户本人邮箱。
 */
export default function StatisticsExportMailModal({ open, initialRange, onClose }: Props) {
  return <Modal open={open} onCancel={onClose} destroyOnHidden width={1200} footer={null}
    title={<Space><FileExcelOutlined />发送导出信息</Space>}>
    {open && <StatisticsExportMailContent initialRange={initialRange} />}
  </Modal>
}

type View = 'compose' | 'history'

function StatisticsExportMailContent({ initialRange }: { initialRange: [string, string] }) {
  const { message, modal } = App.useApp()
  const [view, setView] = useState<View>('compose')
  const [range, setRange] = useState<[string, string]>(initialRange)
  const [filter, setFilter] = useState<ExportMailFilter>(EMPTY_EXPORT_MAIL_FILTER)
  const patchFilter = (patch: Partial<ExportMailFilter>) => setFilter(current => ({ ...current, ...patch }))
  const [selected, setSelected] = useState<string[]>([])
  const [sending, setSending] = useState(false)
  const [previewState, setPreviewState] = useState<{ open: boolean; loading: boolean; data?: ExportMailPreview; error?: string }>({
    open: false, loading: false,
  })
  const [historyRevision, setHistoryRevision] = useState(0)

  const status = useLoad(() => api<ExportMailStatus>({ url: '/statistics-export-mails/status' }),
    null as ExportMailStatus | null, [])
  const payload = useLoad(
    () => api<ExportMailCandidatesPayload>({
      url: '/statistics-export-mails/candidates',
      params: { from: range[0], to: range[1] },
    }),
    { candidates: [], permissions: [] } as ExportMailCandidatesPayload,
    [range[0], range[1]],
  )

  const candidates = payload.data.candidates
  useEffect(() => {
    setSelected(current => keepExistingCandidateIds(current, candidates))
  }, [candidates])

  const groups = useMemo(() => distinctCandidateValues(candidates, 'groupName'), [candidates])
  const campuses = useMemo(() => distinctCandidateValues(candidates, 'campus'), [candidates])
  const permissionGroups = useMemo(() => groupPermissionOptions(payload.data.permissions), [payload.data.permissions])
  const rows = useMemo(() => filterExportCandidates(candidates, filter), [candidates, filter])
  const selectedCandidates = useMemo(
    () => candidates.filter(candidate => selected.includes(userKey(candidate.userId))),
    [candidates, selected],
  )
  const summary = useMemo(() => summarizeSelection(selectedCandidates), [selectedCandidates])
  const filtering = isFilteringExportCandidates(filter)

  const configured = status.data?.configured ?? false
  const recipientEmail = status.data?.recipientEmail ?? null
  const sendBlocked = !configured
    ? (status.data?.unconfiguredReason || '邮件服务未配置，请先由管理员在「系统管理 → 邮件模板 → 发信邮箱」配置 SMTP')
    : !recipientEmail
      ? '你的账号还没有填写邮箱，请先补全邮箱后再发送'
      : undefined

  const openPreview = async () => {
    if (!selected.length) return
    setPreviewState({ open: true, loading: true })
    try {
      const data = await api<ExportMailPreview>({
        method: 'POST',
        url: '/statistics-export-mails/preview',
        data: { from: range[0], to: range[1], userIds: selected },
      })
      setPreviewState({ open: true, loading: false, data })
    } catch (error) {
      setPreviewState({ open: true, loading: false, error: (error as Error).message })
    }
  }

  const send = () => {
    if (!selected.length || sendBlocked) return
    modal.confirm({
      title: `发送统计导出信息到 ${recipientEmail}？`,
      icon: <SendOutlined />,
      width: 520,
      content: <div>
        <p style={{ marginBottom: 8 }}>统计周期：<strong>{range[0]} 至 {range[1]}</strong>（按选题结束时间清算）</p>
        <p style={{ marginBottom: 8 }}>
          统计成员：<strong>{summary.total}</strong> 人（有记录 {summary.withRecords} 人 · 无记录 {summary.withoutRecords} 人 · 无工时 {summary.withoutWorklog} 人）
        </p>
        <p style={{ marginBottom: 8 }}>
          邮件将包含工时排名（{summary.worklogRanked} 人）、被引用排名（{summary.adoptionRanked} 人）、三份名单以及对应的 Excel 表格下载链接，发送到你的邮箱 <strong>{recipientEmail}</strong>。
        </p>
        {status.data && <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          Excel {status.data.cdnEnabled ? 'CDN ' : ''}下载链接有效期：{formatTtlMinutes(status.data.downloadTtlMinutes)}（到期自动失效，可在发送记录中重新下载）。
        </Typography.Text>}
      </div>,
      okText: '确认发送',
      onOk: async () => {
        setSending(true)
        try {
          await api<ExportMailRecord>({
            method: 'POST',
            url: '/statistics-export-mails/send',
            data: { from: range[0], to: range[1], userIds: selected },
          })
          message.success(`统计导出邮件已发送到 ${recipientEmail}`)
          setHistoryRevision(rev => rev + 1)
          setView('history')
        } catch (error) {
          message.error((error as Error).message)
          setHistoryRevision(rev => rev + 1)
        } finally {
          setSending(false)
        }
      },
    })
  }

  const selectAllFiltered = () => {
    setSelected(current => [...new Set([...current, ...rows.map(item => userKey(item.userId))])])
  }

  const unselectFiltered = () => {
    const filteredIds = new Set(rows.map(item => userKey(item.userId)))
    setSelected(current => current.filter(id => !filteredIds.has(id)))
  }

  return <div className="settlement-mail">
    {status.data && !configured && <Alert type="warning" showIcon className="settlement-mail-alert"
      title="邮件服务还没有配置"
      description={status.data.unconfiguredReason || '请管理员在「系统管理 → 邮件模板 → 发信邮箱」添加可用的 SMTP 邮箱，或在服务器 .env 中配置 SMTP 后再发送。现在可以先筛选成员并预览邮件效果。'} />}
    {status.data && configured && !recipientEmail && <Alert type="warning" showIcon className="settlement-mail-alert"
      title="你的账号没有填写邮箱"
      description="统计导出信息会通过邮件发送到当前登录账号的邮箱，请先在个人资料或联系管理员补全邮箱。" />}
    {status.data && (configured || recipientEmail) && <Typography.Text type="secondary" className="settlement-mail-from">
      收件邮箱：{recipientEmail || '未填写'}
      {status.data.fromAddress ? ` · 发信邮箱：${status.data.fromAddress}` : ''}
      {` · 链接有效期：${formatTtlMinutes(status.data.downloadTtlMinutes)}${status.data.cdnEnabled ? '（CDN 鉴权链接）' : ''}`}
    </Typography.Text>}

    <Tabs activeKey={view} onChange={key => setView(key as View)} items={[
      { key: 'compose', label: <span><SendOutlined /> 选择统计范围</span> },
      { key: 'history', label: <span><HistoryOutlined /> 发送记录</span> },
    ]} />

    {view === 'compose' && <>
      <div className="settlement-mail-filters">
        <Space wrap>
          <span>清算周期（选题结束）</span>
          <DatePicker.RangePicker allowClear={false} value={[dayjs(range[0]), dayjs(range[1])]}
            onChange={values => values?.[0] && values[1]
              && setRange([values[0].format('YYYY-MM-DD'), values[1].format('YYYY-MM-DD')])} />
          <Input allowClear prefix={<SearchOutlined />} placeholder="搜索姓名、账号或邮箱" style={{ width: 200 }}
            value={filter.keyword} onChange={event => patchFilter({ keyword: event.target.value })} />
          <Select mode="multiple" allowClear maxTagCount="responsive" placeholder="按权限组筛选（可多选）"
            style={{ minWidth: 190, maxWidth: 280 }} value={filter.groups}
            options={groups.map(value => ({ value, label: value }))}
            onChange={next => patchFilter({ groups: next })} />
          <Select allowClear placeholder="全部校区" style={{ width: 130 }} value={filter.campus}
            options={campuses.map(value => ({ value, label: value }))}
            onChange={campus => patchFilter({ campus })} />
        </Space>
        <Space wrap style={{ width: '100%', justifyContent: 'space-between' }}>
          <Space wrap>
            <Select mode="multiple" allowClear showSearch maxTagCount="responsive"
              placeholder="按具体权限筛选（可搜索中文名或权限码）"
              style={{ minWidth: 280, maxWidth: 420 }}
              value={filter.permissions}
              options={permissionGroups}
              optionFilterProp="label"
              onChange={next => patchFilter({ permissions: next })} />
            {filter.permissions.length > 1 && <Segmented<PermissionMatchMode> size="small"
              value={filter.permissionMatch}
              onChange={permissionMatch => patchFilter({ permissionMatch })}
              options={[
                { value: 'any', label: '含任一权限' },
                { value: 'all', label: '同时具备' },
              ]} />}
          </Space>
          <Space wrap>
            <Segmented<CandidateRecordFilter> value={filter.records}
              onChange={records => patchFilter({ records })}
              options={[
                { value: 'all', label: '全部账号' },
                { value: 'with', label: '有记录' },
                { value: 'without', label: '无记录' },
                { value: 'noWorklog', label: '无工时' },
              ]} />
            <Button type="link" disabled={!filtering} onClick={() => setFilter(EMPTY_EXPORT_MAIL_FILTER)}>重置筛选</Button>
          </Space>
        </Space>
      </div>

      <Typography.Paragraph type="secondary" className="settlement-mail-hint">
        勾选要纳入本次统计导出的成员范围（跨筛选条件勾选会自动保留）。发出的邮件只发送到你的个人邮箱，不向被统计成员群发；
        邮件包含工时排名、被引用排名、有记录名单、无记录名单与无工时名单，并附带可直接下载的 Excel 表格链接。
      </Typography.Paragraph>

      <DataState loading={payload.loading} error={payload.error} onRetry={payload.reload}>
        <Table<ExportMailCandidate> size="small" rowKey={item => userKey(item.userId)} dataSource={rows}
          scroll={{ x: 1020 }}
          pagination={clientTablePagination(rows.length, { size: 'small' })}
          locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="没有符合筛选条件的成员" /> }}
          rowSelection={{
            selectedRowKeys: selected,
            preserveSelectedRowKeys: true,
            onChange: keys => setSelected(keys.map(String)),
          }}
          columns={[
            {
              title: '姓名', dataIndex: 'displayName', fixed: 'left', width: 150,
              render: (value, candidate) => <Space size={4}>
                <span className="nowrap">{value}</span>
                {candidate.sameNameCount > 0 && <Tooltip title={`另有 ${candidate.sameNameCount} 个在用账号同名，记录按姓名汇总`}>
                  <Tag color="orange">同名</Tag>
                </Tooltip>}
              </Space>,
            },
            { title: '账号', dataIndex: 'username', width: 130, ellipsis: true },
            { title: '权限组', dataIndex: 'groupName', width: 130, render: value => value || '—' },
            { title: '校区', dataIndex: 'campus', width: 110, render: value => value || '—' },
            {
              title: '已确认工时', dataIndex: 'confirmedMinutes', width: 190,
              sorter: (a, b) => a.confirmedMinutes - b.confirmedMinutes,
              render: (_, candidate) => candidate.confirmedMinutes > 0
                ? <Space size={4} wrap>
                  <strong>{formatHoursShort(candidate.confirmedMinutes)}</strong>
                  {candidate.pendingCount > 0 && <Tag color="gold">待审 {candidate.pendingCount}</Tag>}
                  {candidate.rejectedCount > 0 && <Tag color="red">退回 {candidate.rejectedCount}</Tag>}
                </Space>
                : <Space size={4} wrap>
                  <Typography.Text type="secondary">无工时</Typography.Text>
                  {candidate.pendingCount > 0 && <Tag color="gold">待审 {candidate.pendingCount}</Tag>}
                  {candidate.rejectedCount > 0 && <Tag color="red">退回 {candidate.rejectedCount}</Tag>}
                </Space>,
            },
            {
              title: '被引张数', dataIndex: 'adoptedPhotos', width: 100,
              sorter: (a, b) => a.adoptedPhotos - b.adoptedPhotos,
              render: (_, candidate) => candidate.adoptedPhotos > 0
                ? `${candidate.adoptedPhotos} 张`
                : <Typography.Text type="secondary">0</Typography.Text>,
            },
            {
              title: '参与上传', dataIndex: 'uploadedPhotos', width: 130,
              sorter: (a, b) => a.uploadedPhotos - b.uploadedPhotos,
              render: (_, candidate) => candidate.uploadedPhotos > 0 || candidate.ongoingPhotos > 0
                ? <span>{candidate.uploadedPhotos > 0 ? `${candidate.projectCount} 选题 · ${candidate.uploadedPhotos} 张`
                  : `进行中 ${candidate.ongoingPhotos} 张`}</span>
                : <Typography.Text type="secondary">无</Typography.Text>,
            },
            {
              title: '名单归类', key: 'classification', fixed: 'right', width: 130,
              render: (_, candidate) => <Space size={4} wrap={false}>
                {hasCandidateRecords(candidate) ? <Tag color="blue">有记录</Tag> : <Tag>无记录</Tag>}
                {candidate.confirmedMinutes <= 0 && <Tag color="orange">无工时</Tag>}
              </Space>,
            },
          ]} />
      </DataState>

      <div className="settlement-mail-footer">
        <Space wrap>
          <span>
            已选 <strong>{summary.total}</strong> 人
            {summary.total > 0 && <Typography.Text type="secondary" style={{ marginLeft: 8 }}>
              有记录 {summary.withRecords} · 无记录 {summary.withoutRecords} · 无工时 {summary.withoutWorklog} · 工时合计 {formatHoursShort(summary.totalConfirmedMinutes)}
            </Typography.Text>}
          </span>
          <Button size="small" disabled={!rows.length} onClick={selectAllFiltered}>
            全选筛选结果（{rows.length} 人）
          </Button>
          {filtering && rows.length > 0 && selected.length > 0 && (
            <Button size="small" onClick={unselectFiltered}>取消当前筛选勾选</Button>
          )}
          <Button size="small" disabled={!selected.length} onClick={() => setSelected([])}>清空已选</Button>
        </Space>
        <Space wrap className="settlement-mail-actions">
          <Button icon={<EyeOutlined />} disabled={!selected.length} onClick={() => void openPreview()}>
            预览邮件
          </Button>
          <Tooltip title={sendBlocked}>
            <Button type="primary" icon={<SendOutlined />} loading={sending}
              disabled={!selected.length || !!sendBlocked} onClick={send}>
              发送到我的邮箱{selected.length ? `（${selected.length} 人）` : ''}
            </Button>
          </Tooltip>
        </Space>
      </div>
    </>}

    {view === 'history' && <ExportMailHistory revision={historyRevision} />}

    <Modal open={previewState.open} onCancel={() => setPreviewState({ open: false, loading: false })}
      width={780} destroyOnHidden title="统计导出邮件预览"
      footer={<Button onClick={() => setPreviewState({ open: false, loading: false })}>关闭</Button>}>
      <DataState loading={previewState.loading} error={previewState.error} onRetry={() => void openPreview()}>
        {previewState.data && <MailPreviewFrame subject={previewState.data.subject} html={previewState.data.html} />}
      </DataState>
    </Modal>
  </div>
}

function ExportMailHistory({ revision }: { revision: number }) {
  const { message } = App.useApp()
  const records = useLoad(
    () => api<ExportMailRecord[]>({ url: '/statistics-export-mails/records', params: { limit: 20 } }),
    [] as ExportMailRecord[],
    [revision],
  )
  const [downloadingKey, setDownloadingKey] = useState<string | null>(null)

  const downloadFile = async (record: ExportMailRecord, fileKey: ExportMailFileKey) => {
    const busyId = `${record.id}-${fileKey}`
    setDownloadingKey(busyId)
    try {
      const response = await http.get<Blob>(`/statistics-export-mails/records/${record.id}/files/${fileKey}`, {
        responseType: 'blob',
      })
      const fileInfo = EXPORT_MAIL_FILES.find(item => item.key === fileKey)
      const fallback = `${fileInfo?.label ?? '统计导出'}-${record.from}至${record.to}.xlsx`
      const name = fileNameFromContentDisposition(response.headers['content-disposition']) ?? fallback
      saveBlobAs(response.data, name)
    } catch (error) {
      message.error(await blobErrorMessage(error, (error as Error).message || '下载失败'))
    } finally {
      setDownloadingKey(null)
    }
  }

  return <div>
    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
      <Typography.Text type="secondary">最近 20 次统计导出邮件记录，可直接在此重新下载各份 Excel 表格。</Typography.Text>
      <Button size="small" icon={<ReloadOutlined />} onClick={records.reload}>刷新</Button>
    </div>
    <DataState loading={records.loading} error={records.error} onRetry={records.reload}
      empty={!records.data.length} emptyText="还没有发送过统计导出信息邮件">
      <Table<ExportMailRecord> size="small" rowKey={item => String(item.id)} dataSource={records.data}
        scroll={{ x: 960 }}
        pagination={clientTablePagination(records.data.length, { size: 'small' })}
        columns={[
          { title: '统计周期', key: 'period', width: 195, render: (_, r) => `${r.from} 至 ${r.to}` },
          {
            title: '收件邮箱', dataIndex: 'recipientEmail', width: 190, ellipsis: true,
            render: (value, r) => <span>{value}<br /><Typography.Text type="secondary" style={{ fontSize: 12 }}>{r.createdByName}</Typography.Text></span>,
          },
          {
            title: '统计概览', key: 'summary', width: 250,
            render: (_, r) => <div>
              <div>共 <strong>{r.selectedCount}</strong> 人 · 工时 {formatHoursShort(r.totalConfirmedMinutes)} · 被引 {r.totalAdoptedPhotos} 张</div>
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                有记录 {r.withRecordsCount} · 无记录 {r.withoutRecordsCount} · 无工时 {r.withoutWorklogCount}
              </Typography.Text>
            </div>,
          },
          {
            title: '状态', dataIndex: 'status', width: 90,
            render: (status: ExportMailRecord['status'], r) => status === 'SENT'
              ? <Tag color="success" icon={<CheckCircleOutlined />}>已发送</Tag>
              : <Tooltip title={r.errorMessage || '发送失败'}><Tag color="error" icon={<CloseCircleOutlined />}>失败</Tag></Tooltip>,
          },
          {
            title: '发送时间 / 链接有效至', dataIndex: 'createdAt', width: 170,
            render: (value, r) => <div>
              <div>{dayjs(value).format('YYYY-MM-DD HH:mm')}</div>
              {r.downloadExpiresAt && <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                有效至 {dayjs(r.downloadExpiresAt).format('MM-DD HH:mm')}
              </Typography.Text>}
            </div>,
          },
          {
            title: '下载 Excel', key: 'download', fixed: 'right', width: 175,
            render: (_, r) => <Space size={4}>
              <Button size="small" type="link" icon={<DownloadOutlined />}
                loading={downloadingKey === `${r.id}-all`}
                onClick={() => void downloadFile(r, 'all')}>
                完整表格
              </Button>
              <Dropdown menu={{
                items: EXPORT_MAIL_FILES.filter(item => item.key !== 'all').map(item => ({
                  key: item.key,
                  label: item.label,
                  onClick: () => void downloadFile(r, item.key),
                })),
              }}>
                <Button size="small">分项下载</Button>
              </Dropdown>
            </Space>,
          },
        ]} />
    </DataState>
  </div>
}
