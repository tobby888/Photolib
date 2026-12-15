import { ExportOutlined, MailOutlined } from '@ant-design/icons'
import { Alert, Button, Card, Descriptions, Segmented, Space, Tabs, Tag, Typography } from 'antd'
import { useState } from 'react'
import { api } from '../../api'
import { useLoad } from '../../hooks'
import { useRouteTab } from '../../useDialogCommand'
import NotificationMailEditor from './NotificationMailEditor'
import SettlementMailContentPanel from './SettlementMailContentPanel'
import SmtpAccountsPanel from './SmtpAccountsPanel'
import StatisticsExportMailContentPanel from './StatisticsExportMailContentPanel'

const submission = 'WORKLOG_SUBMITTED'
const approval = 'WORKLOG_APPROVED'
const settlement = 'SETTLEMENT'
const statisticsExport = 'STATISTICS_EXPORT'

interface MailServiceConfig {
  external: boolean
  consoleUrl: string | null
  connected?: boolean
  configured: boolean
  fromAddress: string | null
  providerCount: number
  error?: string | null
}

const DEFAULT_CONFIG: MailServiceConfig = {
  external: false,
  consoleUrl: null,
  connected: true,
  configured: false,
  fromAddress: null,
  providerCount: 0,
  error: null,
}

export default function MailTemplatePage() {
  const [kind, setKind] = useState<typeof submission | typeof approval | typeof settlement | typeof statisticsExport>(submission)
  const [layoutRevision, setLayoutRevision] = useState(0)
  const [smtpRevision, setSmtpRevision] = useState(0)
  const [tab, setTab] = useRouteTab(['smtp', 'layout', 'content'])
  const { data: serviceConfig, reload } = useLoad(
    () => api<MailServiceConfig>({ url: '/mail-templates/service-config' }),
    DEFAULT_CONFIG,
    [],
  )

  if (serviceConfig.external) {
    const connected = serviceConfig.connected !== false
    const alertType = !connected ? 'error' : serviceConfig.configured ? 'info' : 'warning'
    const alertTitle = !connected
      ? 'PhotolibMail 统一邮件服务连接或鉴权失败'
      : '发信服务商与邮件模板已托管至 PhotolibMail 统一邮件服务'
    const alertDescription = !connected
      ? (serviceConfig.error || '无法连接 PhotolibMail 或访问令牌无效，请核对 PhotoLib 服务器 .env 中的 MAIL_SERVICE_URL 与 MAIL_SERVICE_TOKEN。')
      : '当前 PhotoLib 的全部外发邮件（工时通知、工作清算单、统计导出）与公共版式、业务邮件模板均已交由独立服务 PhotolibMail 统一管理；管理员与获授权部长也可以在 PhotolibMail 中直接发送自定义消息邮件。'
    const statusTag = !connected
      ? <Tag color="error">连接/鉴权失败</Tag>
      : serviceConfig.configured
        ? <Tag color="success">{`已配置 ${serviceConfig.providerCount} 个发信通道`}</Tag>
        : <Tag color="warning">尚未配置发信服务商</Tag>

    return (
      <Space orientation="vertical" size={16} style={{ width: '100%' }}>
        <Alert
          type={alertType}
          showIcon
          message={alertTitle}
          description={alertDescription}
        />
        <Card>
          <Space orientation="vertical" size={16} style={{ width: '100%' }}>
            <Descriptions column={1} bordered size="small">
              <Descriptions.Item label="托管服务">
                <Space>
                  <MailOutlined />
                  <Typography.Text strong>PhotolibMail 统一邮件服务</Typography.Text>
                  {statusTag}
                </Space>
              </Descriptions.Item>
              {!connected && serviceConfig.error && (
                <Descriptions.Item label="失败原因">
                  <Typography.Text type="danger">{serviceConfig.error}</Typography.Text>
                </Descriptions.Item>
              )}
              <Descriptions.Item label="当前首选发件地址">
                {serviceConfig.fromAddress ? <Typography.Text code>{serviceConfig.fromAddress}</Typography.Text> : '—'}
              </Descriptions.Item>
              <Descriptions.Item label="控制台地址">
                {serviceConfig.consoleUrl ? <Typography.Text code>{serviceConfig.consoleUrl}</Typography.Text> : '未配置 MAIL_SERVICE_PUBLIC_URL'}
              </Descriptions.Item>
              <Descriptions.Item label="权限管理说明">
                登录与发信权限（如授予部长自定义发信权限）统一在 PhotolibIdp 中维护。
              </Descriptions.Item>
            </Descriptions>
            <Space wrap>
              {serviceConfig.consoleUrl && (
                <Button
                  type="primary"
                  icon={<ExportOutlined />}
                  href={serviceConfig.consoleUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  打开 PhotolibMail 发信控制台
                </Button>
              )}
              <Button onClick={() => void reload()}>刷新连接状态</Button>
            </Space>
          </Space>
        </Card>
      </Space>
    )
  }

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
