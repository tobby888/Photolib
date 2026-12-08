import {
  Alert, App, Button, Card, Col, DatePicker, Input, InputNumber, Popconfirm, Row, Select, Space, Tag, Tooltip, Typography,
} from 'antd'
import { ClockCircleOutlined, FileExcelOutlined, RollbackOutlined, SaveOutlined, SendOutlined, SnippetsOutlined } from '@ant-design/icons'
import type { GetRef } from 'antd'
import { useEffect, useMemo, useRef, useState } from 'react'
import dayjs from 'dayjs'
import { api } from '../../api'
import { DataState } from '../../components'
import { useLoad } from '../../hooks'
import MailPreviewFrame from '../../MailPreviewFrame'
import { insertVariable, unknownVariables } from '../../settlementMail'
import type { MailTemplateView } from '../../settlementMail'
import {
  TTL_PRESETS, formatTtlMinutes, hasCandidateRecords, splitTtlMinutes, toTtlMinutes, userKey,
} from '../../statisticsExportMail'
import type {
  ExportMailCandidatesPayload, ExportMailPreview, ExportMailSettings, ExportMailStatus, TtlUnit,
} from '../../statisticsExportMail'

type TextAreaRef = GetRef<typeof Input.TextArea>

const lastMonth = (): [string, string] => [
  dayjs().subtract(1, 'month').startOf('month').format('YYYY-MM-DD'),
  dayjs().subtract(1, 'month').endOf('month').format('YYYY-MM-DD'),
]

/**
 * 管理员面板「邮件模板 → 邮件内容 → 统计导出」：自定义统计导出信息邮件的主题和 HTML 正文，
 * 右侧使用真实统计数据实时预览，并支持发测试邮件到管理员本人邮箱。
 */
export default function StatisticsExportMailContentPanel({ layoutRevision, smtpRevision = 0 }: {
  layoutRevision: number; smtpRevision?: number
}) {
  const [settingsRevision, setSettingsRevision] = useState(0)
  const template = useLoad(() => api<MailTemplateView>({ url: '/statistics-export-mails/template' }),
    null as MailTemplateView | null, [])
  const settings = useLoad(() => api<ExportMailSettings>({ url: '/statistics-export-mails/settings' }),
    null as ExportMailSettings | null, [])
  return <Space orientation="vertical" size={16} style={{ width: '100%' }}>
    {settings.data && <DownloadLinkTtlCard key={settings.data.downloadTtlMinutes}
      settings={settings.data}
      onSaved={next => {
        settings.setData(next)
        setSettingsRevision(rev => rev + 1)
      }} />}
    <DataState loading={template.loading} error={template.error} onRetry={template.reload}>
      {template.data && <TemplateEditor key={`${template.data.template.version}-${template.data.template.customized}`}
        view={template.data} layoutRevision={layoutRevision + settingsRevision} smtpRevision={smtpRevision}
        onSaved={next => template.setData(next)} />}
    </DataState>
  </Space>
}

function DownloadLinkTtlCard({ settings, onSaved }: {
  settings: ExportMailSettings; onSaved: (next: ExportMailSettings) => void
}) {
  const { message } = App.useApp()
  const initial = splitTtlMinutes(settings.downloadTtlMinutes)
  const [value, setValue] = useState<number>(initial.value)
  const [unit, setUnit] = useState<TtlUnit>(initial.unit)
  const [saving, setSaving] = useState(false)

  const totalMinutes = toTtlMinutes(value || 0, unit)
  const dirty = totalMinutes !== settings.downloadTtlMinutes
  const outOfRange = !Number.isFinite(totalMinutes)
    || totalMinutes < settings.minTtlMinutes
    || totalMinutes > settings.maxTtlMinutes

  const applyPreset = (minutes: number) => {
    const next = splitTtlMinutes(minutes)
    setValue(next.value)
    setUnit(next.unit)
  }

  const save = async () => {
    if (outOfRange) return
    setSaving(true)
    try {
      const next = await api<ExportMailSettings>({
        method: 'PUT',
        url: '/statistics-export-mails/settings',
        data: { downloadTtlMinutes: totalMinutes },
      })
      message.success(`Excel 下载链接有效期已更新为 ${formatTtlMinutes(next.downloadTtlMinutes)}`)
      onSaved(next)
    } catch (error) {
      message.error((error as Error).message)
    } finally {
      setSaving(false)
    }
  }

  return <Card size="small" title={<Space><ClockCircleOutlined />Excel 下载链接有效期</Space>} extra={<Space size={6} wrap>
    {settings.cdnEnabled
      ? <Tag color="green">CDN 鉴权链接{settings.cdnDomain ? ` · ${settings.cdnDomain}` : ''}</Tag>
      : <Tag>对象存储签名链接</Tag>}
    {settings.updatedByName && settings.updatedAt && <Typography.Text type="secondary" style={{ fontSize: 12 }}>
      {settings.updatedByName} 于 {dayjs(settings.updatedAt).format('MM-DD HH:mm')} 修改
    </Typography.Text>}
  </Space>}>
    <Space orientation="vertical" size={10} style={{ width: '100%' }}>
      <Space wrap align="center">
        <span>下发给用户的链接有效时长</span>
        <Space.Compact>
          <InputNumber min={1} precision={0} style={{ width: 100 }} aria-label="链接有效期数值"
            value={value} onChange={next => setValue(next ?? 1)} />
          <Select<TtlUnit> style={{ width: 84 }} aria-label="链接有效期单位" value={unit} onChange={setUnit} options={[
            { value: 'minute', label: '分钟' },
            { value: 'hour', label: '小时' },
            { value: 'day', label: '天' },
          ]} />
        </Space.Compact>
        <Button type="primary" icon={<SaveOutlined />} loading={saving} disabled={!dirty || outOfRange}
          onClick={() => void save()}>
          保存有效期
        </Button>
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          当前生效：{formatTtlMinutes(settings.downloadTtlMinutes)}（允许范围：{formatTtlMinutes(settings.minTtlMinutes)} ～ {formatTtlMinutes(settings.maxTtlMinutes)}）
        </Typography.Text>
      </Space>
      <Space wrap size={6}>
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>快捷设置：</Typography.Text>
        {TTL_PRESETS.filter(p => p.minutes >= settings.minTtlMinutes && p.minutes <= settings.maxTtlMinutes)
          .map(preset => <Button key={preset.minutes} size="small"
            type={totalMinutes === preset.minutes ? 'primary' : 'default'}
            ghost={totalMinutes === preset.minutes}
            onClick={() => applyPreset(preset.minutes)}>
            {preset.label}
          </Button>)}
      </Space>
      {outOfRange && <Alert type="warning" showIcon
        title={`有效期必须在 ${formatTtlMinutes(settings.minTtlMinutes)} 至 ${formatTtlMinutes(settings.maxTtlMinutes)} 之间`} />}
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
        邮件中的 Excel 表格下载链接将按此处设置的有效期签发（启用阿里云 CDN 时自动签发带到期时间的 CDN 鉴权链接）；到期后链接自动失效，用户仍可登录系统在「数据统计 → 发送导出信息 → 发送记录」重新下载。
      </Typography.Text>
    </Space>
  </Card>
}

function TemplateEditor({ view, layoutRevision, smtpRevision, onSaved }: {
  view: MailTemplateView; layoutRevision: number; smtpRevision: number; onSaved: (next: MailTemplateView) => void
}) {
  const { message } = App.useApp()
  const [subject, setSubject] = useState(view.template.subject)
  const [html, setHtml] = useState(view.template.html)
  const [saving, setSaving] = useState(false)
  const [testing, setTesting] = useState(false)
  const [range, setRange] = useState<[string, string]>(lastMonth)
  const [sampleUserIds, setSampleUserIds] = useState<string[]>([])
  const [preview, setPreview] = useState<ExportMailPreview | null>(null)
  const [previewError, setPreviewError] = useState('')
  const editor = useRef<TextAreaRef>(null)
  const dirty = subject !== view.template.subject || html !== view.template.html

  const status = useLoad(() => api<ExportMailStatus>({ url: '/statistics-export-mails/status' }),
    null as ExportMailStatus | null, [smtpRevision])
  const candidates = useLoad(
    () => api<ExportMailCandidatesPayload>({
      url: '/statistics-export-mails/candidates',
      params: { from: range[0], to: range[1] },
    }),
    { candidates: [], permissions: [] } as ExportMailCandidatesPayload,
    [range[0], range[1]],
  )
  const unknown = useMemo(() => unknownVariables(`${subject}\n${html}`, view.variables), [subject, html, view.variables])

  useEffect(() => {
    if (!subject.trim() || !html.trim()) return
    const controller = new AbortController()
    const timer = window.setTimeout(async () => {
      try {
        const next = await api<ExportMailPreview>({
          method: 'POST',
          url: '/statistics-export-mails/preview',
          signal: controller.signal,
          data: {
            from: range[0],
            to: range[1],
            userIds: sampleUserIds.length ? sampleUserIds : undefined,
            subject,
            html,
          },
        })
        if (!controller.signal.aborted) { setPreview(next); setPreviewError('') }
      } catch (error) {
        if (!controller.signal.aborted) setPreviewError((error as Error).message)
      }
    }, 600)
    return () => { controller.abort(); window.clearTimeout(timer) }
  }, [range, sampleUserIds, subject, html, layoutRevision])

  const insert = (name: string) => {
    const area = editor.current?.resizableTextArea?.textArea
    const start = area?.selectionStart ?? html.length
    const end = area?.selectionEnd ?? html.length
    const next = insertVariable(html, start, end, name)
    setHtml(next.text)
    window.requestAnimationFrame(() => {
      area?.focus()
      area?.setSelectionRange(next.cursor, next.cursor)
    })
  }

  const save = async () => {
    setSaving(true)
    try {
      const next = await api<MailTemplateView>({
        method: 'PUT',
        url: '/statistics-export-mails/template',
        data: { subject, html, version: view.template.customized ? view.template.version : 0 },
      })
      message.success('统计导出邮件模板已保存，之后发送的统计导出邮件将使用新版')
      onSaved(next)
    } catch (error) { message.error((error as Error).message) }
    finally { setSaving(false) }
  }

  const reset = async () => {
    try {
      const next = await api<MailTemplateView>({ method: 'DELETE', url: '/statistics-export-mails/template' })
      message.success('已恢复内置模板')
      onSaved(next)
    } catch (error) { message.error((error as Error).message) }
  }

  const sendTest = async () => {
    setTesting(true)
    try {
      const result = await api<{ email: string }>({
        method: 'POST',
        url: '/statistics-export-mails/template/test',
        data: {
          from: range[0],
          to: range[1],
          userIds: sampleUserIds.length ? sampleUserIds : undefined,
          subject,
          html,
        },
      })
      message.success(`测试邮件（含可下载 Excel 链接）已发到 ${result.email}`)
    } catch (error) { message.error((error as Error).message) }
    finally { setTesting(false) }
  }

  return <div className="mail-template-page">
    {status.data && !status.data.configured && <Alert type="warning" showIcon className="settlement-mail-alert"
      title="邮件服务还没有配置"
      description="请在「发信邮箱」标签页添加 SMTP 邮箱（支持多邮箱自动顺延，保存即生效），或在服务器 .env 中配置 SMTP。模板可以先编辑、预览。" />}
    <Row gutter={[16, 16]}>
      <Col xs={24} xl={11}>
        <Card title={<Space><FileExcelOutlined />统计导出邮件</Space>} extra={view.template.customized
          ? <Tag color="blue">自定义{view.template.updatedByName ? ` · ${view.template.updatedByName}` : ''}
            {view.template.updatedAt ? ` · ${dayjs(view.template.updatedAt).format('MM-DD HH:mm')}` : ''}</Tag>
          : <Tag>内置模板</Tag>}>
          <div className="mail-template-field">
            <Typography.Text strong>邮件主题</Typography.Text>
            <Input value={subject} maxLength={200} showCount onChange={event => setSubject(event.target.value)} />
          </div>
          <div className="mail-template-field">
            <div className="mail-template-field-head">
              <Typography.Text strong>HTML 正文</Typography.Text>
              <Button size="small" icon={<SnippetsOutlined />} onClick={() => { setSubject(view.defaultSubject); setHtml(view.defaultHtml) }}>
                载入内置模板
              </Button>
            </div>
            <Input.TextArea ref={editor} className="mail-template-code" value={html} spellCheck={false}
              autoSize={{ minRows: 18, maxRows: 34 }} onChange={event => setHtml(event.target.value)} />
            <Typography.Text type="secondary" className="mail-template-tip">
              正文使用表格行（&lt;tr&gt;）和行内样式，会自动套用「公共模板」的页眉与页脚；填写完整 HTML 文档则保留原版式。
              点击下方变量按钮可插入光标处；<code>{'{{#siteUrl}}…{{/siteUrl}}'}</code> 包住的内容只在配置站点地址时显示。
            </Typography.Text>
          </div>
          {unknown.length > 0 && <Alert type="warning" showIcon style={{ marginBottom: 12 }}
            title={`模板里有系统不认识的变量：${unknown.map(name => `{{${name}}}`).join('、')}`}
            description="它们会原样出现在邮件里，请检查是否拼写有误。" />}
          <div className="mail-template-variables">
            {Object.entries(view.variables).map(([name, label]) => <Tooltip key={name} title={label}>
              <Button size="small" className="mail-template-variable" onClick={() => insert(name)}>{`{{${name}}}`}</Button>
            </Tooltip>)}
          </div>
          <div className="mail-template-actions">
            <Button type="primary" icon={<SaveOutlined />} loading={saving}
              disabled={!dirty || !subject.trim() || !html.trim()} onClick={() => void save()}>
              保存模板
            </Button>
            <Button disabled={!dirty} onClick={() => { setSubject(view.template.subject); setHtml(view.template.html) }}>
              撤销修改
            </Button>
            <Popconfirm title="恢复内置模板？" description="会删除当前的自定义模板，无法撤销。"
              okText="恢复" okButtonProps={{ danger: true }} onConfirm={() => void reset()} disabled={!view.template.customized}>
              <Button icon={<RollbackOutlined />} disabled={!view.template.customized}>恢复默认</Button>
            </Popconfirm>
            <Tooltip title={!status.data?.configured ? '邮件服务未配置' : '用当前编辑中的模板和右侧样本范围，发一封测试邮件到你自己的邮箱'}>
              <Button icon={<SendOutlined />} loading={testing} disabled={!status.data?.configured || !subject.trim() || !html.trim()}
                onClick={() => void sendTest()}>
                发测试邮件给自己
              </Button>
            </Tooltip>
          </div>
        </Card>
      </Col>
      <Col xs={24} xl={13}>
        <Card title="实时预览" className="mail-template-preview-card" extra={<Space wrap>
          <DatePicker.RangePicker size="small" allowClear={false} value={[dayjs(range[0]), dayjs(range[1])]}
            onChange={values => values?.[0] && values[1]
              && setRange([values[0].format('YYYY-MM-DD'), values[1].format('YYYY-MM-DD')])} />
          <Select size="small" mode="multiple" allowClear maxTagCount="responsive" style={{ minWidth: 180, maxWidth: 260 }}
            placeholder="默认全部成员" value={sampleUserIds} loading={candidates.loading}
            onChange={setSampleUserIds} optionFilterProp="label"
            options={candidates.data.candidates.map(c => ({
              value: userKey(c.userId),
              label: hasCandidateRecords(c) ? `${c.displayName}（有记录）` : c.displayName,
            }))} />
        </Space>}>
          {previewError && <Alert type="error" showIcon title="预览失败" description={previewError} />}
          {preview && <MailPreviewFrame subject={preview.subject} html={preview.html} height={760} />}
        </Card>
      </Col>
    </Row>
  </div>
}
