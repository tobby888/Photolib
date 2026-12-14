import { useRouteTab } from '../../useDialogCommand'
import { Segmented, Space, Tabs } from 'antd'
import { useState } from 'react'
import NotificationMailEditor from './NotificationMailEditor'
import SettlementMailContentPanel from './SettlementMailContentPanel'
import SmtpAccountsPanel from './SmtpAccountsPanel'
import StatisticsExportMailContentPanel from './StatisticsExportMailContentPanel'

const submission = 'WORKLOG_SUBMITTED'
const approval = 'WORKLOG_APPROVED'
const settlement = 'SETTLEMENT'
const statisticsExport = 'STATISTICS_EXPORT'

export default function MailTemplatePage() {
  const [kind, setKind] = useState<typeof submission | typeof approval | typeof settlement | typeof statisticsExport>(submission)
  const [layoutRevision, setLayoutRevision] = useState(0)
  const [smtpRevision, setSmtpRevision] = useState(0)

  const [tab, setTab] = useRouteTab(['smtp', 'layout', 'content'])
  return <Tabs activeKey={tab} onChange={setTab} items={[
    { key: 'smtp', label: '发信邮箱', children: <SmtpAccountsPanel onChanged={() => setSmtpRevision(revision => revision + 1)} /> },
    { key: 'layout', label: '公共模板', children: <NotificationMailEditor smtpRevision={smtpRevision}
      onLayoutSaved={() => setLayoutRevision(revision => revision + 1)} /> },
    { key: 'content', label: '邮件内容', children: <Space orientation="vertical" size={16} style={{ width: '100%' }}>
      <Segmented aria-label="邮件类型" value={kind} onChange={setKind} options={[
        { value: submission, label: '工时申报成功' },
        { value: approval, label: '工时审核通过' },
        { value: settlement, label: '清算单' },
        { value: statisticsExport, label: '统计导出' },
      ]} />
      {kind === settlement
        ? <SettlementMailContentPanel layoutRevision={layoutRevision} smtpRevision={smtpRevision} />
        : kind === statisticsExport
          ? <StatisticsExportMailContentPanel layoutRevision={layoutRevision} smtpRevision={smtpRevision} />
          : <NotificationMailEditor key={kind} kind={kind} layoutRevision={layoutRevision} smtpRevision={smtpRevision} />}
    </Space> },
  ]} />
}
