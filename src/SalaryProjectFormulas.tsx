import { App, Button, Card, Input, Modal, Space, Tag, Tooltip, Typography } from 'antd'
import { EditOutlined, RollbackOutlined, SearchOutlined, ThunderboltOutlined } from '@ant-design/icons'
import { useMemo, useState } from 'react'
import type { SalaryFormulaReference, SalaryProjectOption } from './types'
import { DataState } from './components'
import { ContentFitTable, TableEllipsisText } from './ContentFitTable'
import { clientTablePagination } from './pagination'
import {
  DEFAULT_SALARY_FORMULA, clearProjectFormulas, countOwnFormulas, effectiveFormula, filterProjectOptions,
  minutesToHours, ownFormula, projectDate, sameFormula, setProjectFormulas, toggleKeys,
} from './salary'
import type { ProjectFormulaMap } from './salary'
import SalaryFormulaEditor from './SalaryFormulaEditor'
import type { FormulaStatus } from './SalaryFormulaEditor'

/** 正在编辑哪些选题的公式：全部（一键应用）、勾选的几个（批量）、某一个。 */
type Editing =
  | { mode: 'all' }
  | { mode: 'batch'; keys: string[] }
  | { mode: 'single'; key: string }

/**
 * 「工资计算」里按选题设置公式：列出这一期会结算的选题，可以搜索、勾选，
 * 一键把一条公式应用到全部选题、批量修改勾选的选题，或者单独修改某一个。
 *
 * 只改页面上的对照表（选题分组键 → 公式），点「开始计算」时才随请求提交；没有单独设置的选题沿用统一公式。
 * 勾选跨搜索保留（表格开着 `preserveSelectedRowKeys`）：搜别的关键词时，前面勾的选题不会丢，
 * 批量修改只改勾选的那些，筛选结果里没勾的、被筛掉的都不动。
 */
export default function SalaryProjectFormulas({
  projects, loading, error, onRetry, reference, unified, overrides, onOverridesChange, onApplyToAll,
}: {
  projects: SalaryProjectOption[]
  loading: boolean
  error: string
  onRetry: () => void
  reference: SalaryFormulaReference | null
  /** 统一公式（留空时已换成默认公式）。 */
  unified: string
  overrides: ProjectFormulaMap
  onOverridesChange: (next: ProjectFormulaMap) => void
  /** 一键应用到全部选题：统一公式改成 `formula`，并清除所有单独设置。 */
  onApplyToAll: (formula: string) => void
}) {
  const { message } = App.useApp()
  const [keyword, setKeyword] = useState('')
  const [selected, setSelected] = useState<string[]>([])
  const [editing, setEditing] = useState<Editing | null>(null)

  const filtered = useMemo(() => filterProjectOptions(projects, keyword, overrides, unified),
    [projects, keyword, overrides, unified])
  const byKey = useMemo(() => new Map(projects.map(project => [project.key, project])), [projects])
  // 换了时间范围后，不在新清单里的勾选不再算数，也不计入「已选」。
  const selectedKeys = useMemo(() => selected.filter(key => byKey.has(key)), [selected, byKey])
  const selectedSet = useMemo(() => new Set(selectedKeys), [selectedKeys])
  const filteredKeys = filtered.map(project => project.key)
  const allFilteredSelected = filteredKeys.length > 0 && filteredKeys.every(key => selectedSet.has(key))
  const ownCount = countOwnFormulas(projects, overrides, unified)
  const selectedOwnKeys = selectedKeys.filter(key => ownFormula(key, overrides, unified) !== null)
  const titleOf = (key: string) => byKey.get(key)?.projectTitle ?? key

  const restore = (keys: string[]) => {
    onOverridesChange(clearProjectFormulas(overrides, keys))
    message.success(keys.length === 1
      ? `「${titleOf(keys[0])}」已恢复使用统一公式`
      : `已让 ${keys.length} 个选题恢复使用统一公式`)
  }

  const apply = (formula: string) => {
    if (!editing) return
    if (editing.mode === 'all') {
      onApplyToAll(formula)
      message.success(projects.length
        ? `已将公式应用到全部 ${projects.length} 个选题`
        : '已更新统一公式')
    } else {
      const keys = editing.mode === 'batch' ? editing.keys : [editing.key]
      onOverridesChange(setProjectFormulas(overrides, keys, formula, unified))
      const restored = !formula.trim() || sameFormula(formula, unified)
      if (editing.mode === 'single') {
        message.success(restored ? `「${titleOf(editing.key)}」已恢复使用统一公式` : `已修改「${titleOf(editing.key)}」的公式`)
      } else {
        message.success(restored ? `已让所选的 ${keys.length} 个选题恢复使用统一公式` : `已为所选的 ${keys.length} 个选题设置公式`)
      }
    }
    setEditing(null)
  }

  return <Card className="member-table-card salary-project-formulas" title="各选题的工资公式"
    extra={<Tooltip title="把一条公式同时应用到本期全部选题，并清除各选题单独设置的公式">
      <Button icon={<ThunderboltOutlined />} onClick={() => setEditing({ mode: 'all' })}>一键应用到全部选题</Button>
    </Tooltip>}>
    <Typography.Paragraph type="secondary" style={{ marginTop: 0 }}>
      默认所有选题都按上方的统一公式计算。可以单独修改某个选题的公式，也可以勾选多个选题批量修改；
      搜索不会清除已勾选的选题，批量修改只影响勾选的选题。
    </Typography.Paragraph>
    <div className="salary-project-toolbar">
      <Space wrap>
        <Input allowClear prefix={<SearchOutlined />} value={keyword} style={{ width: 260 }}
          placeholder="搜索选题名称或结束日期" aria-label="搜索选题"
          onChange={event => setKeyword(event.target.value)} />
        <Button disabled={!filteredKeys.length}
          onClick={() => setSelected(toggleKeys(selectedKeys, filteredKeys, !allFilteredSelected))}>
          {allFilteredSelected
            ? keyword.trim() ? '取消勾选筛选结果' : '取消全选'
            : keyword.trim() ? `勾选全部筛选结果（${filteredKeys.length}）` : `全选（${filteredKeys.length}）`}
        </Button>
      </Space>
      <Space wrap>
        <Typography.Text type="secondary">已选 {selectedKeys.length} 个选题</Typography.Text>
        {selectedKeys.length > 0 && <Button type="link" size="small" onClick={() => setSelected([])}>清空勾选</Button>}
        <Button type="primary" icon={<EditOutlined />} disabled={!selectedKeys.length}
          onClick={() => setEditing({ mode: 'batch', keys: selectedKeys })}>批量修改所选选题</Button>
        <Tooltip title={selectedKeys.length && !selectedOwnKeys.length ? '所选选题都在使用统一公式' : undefined}>
          <Button icon={<RollbackOutlined />} disabled={!selectedOwnKeys.length}
            onClick={() => restore(selectedOwnKeys)}>所选恢复统一公式</Button>
        </Tooltip>
      </Space>
    </div>
    <Typography.Paragraph type="secondary" className="salary-project-count" aria-live="polite">
      本期共 {projects.length} 个选题{ownCount > 0 && `，其中 ${ownCount} 个单独设置了公式`}
      {keyword.trim() && `；当前筛选出 ${filtered.length} 个`}
    </Typography.Paragraph>
    <DataState loading={loading} error={error} onRetry={onRetry} empty={!projects.length}
      emptyText="这个时间范围内没有需要结算的选题"
      emptyHint="可以换一个选题结束时间范围；直接计算也会保存一份空的计算记录。">
      <ContentFitTable<SalaryProjectOption> size="small" rowKey={project => project.key} dataSource={[...filtered]}
        pagination={clientTablePagination(filtered.length, { size: 'small' })}
        locale={{ emptyText: `没有找到与「${keyword.trim()}」相关的选题` }}
        rowSelection={{
          selectedRowKeys: selectedKeys,
          // 搜索时被筛掉的勾选要留着（见 src/rowSelection.ts）。
          preserveSelectedRowKeys: true,
          onChange: keys => setSelected(keys.map(String)),
        }}
        columns={[
          { title: '选题', dataIndex: 'projectTitle', render: (value, project) => project.projectId
            ? <a href={`#/projects/${project.projectId}`} target="_blank" rel="noreferrer">
              <TableEllipsisText value={value} maxWidth={240} /></a>
            : <Space size={4}><Tag color="gold">自定义</Tag><TableEllipsisText value={value} maxWidth={200} /></Space> },
          { title: '结束时间', key: 'completedAt', render: (_, project) => project.projectId
            ? <span className="nowrap">{projectDate(project)}</span>
            : <Tooltip title="自定义选题没有结束时间，按工时的工作日期计入本期">
              <Typography.Text type="secondary" className="nowrap">按工作日期</Typography.Text></Tooltip> },
          { title: '人数', dataIndex: 'memberCount', render: value => `${value} 人` },
          { title: '已确认工时', dataIndex: 'confirmedMinutes', render: value => `${minutesToHours(value)} 小时` },
          { title: '被引张数', dataIndex: 'adoptedPhotos', render: value => `${value} 张` },
          { title: '待审核', dataIndex: 'pendingWorklogCount', render: value => value
            ? <Tooltip title="这些工时还没审核，默认公式不会计入"><Tag color="orange">{value} 条</Tag></Tooltip>
            : '—' },
          { title: '工资公式', key: 'formula', render: (_, project) => {
            const own = ownFormula(project.key, overrides, unified)
            return own
              ? <Space size={4}><Tag color="gold">单独设置</Tag><TableEllipsisText value={own} maxWidth={260} /></Space>
              : <Space size={4}><Tag>统一公式</Tag>
                <Typography.Text type="secondary"><TableEllipsisText value={unified} maxWidth={260} /></Typography.Text>
              </Space>
          } },
          { title: '操作', key: 'actions', fixed: 'right', render: (_, project) => <Space size={0} wrap={false}>
            <Button type="link" size="small" icon={<EditOutlined />}
              onClick={() => setEditing({ mode: 'single', key: project.key })}>修改公式</Button>
            {ownFormula(project.key, overrides, unified) !== null && <Button type="link" size="small"
              icon={<RollbackOutlined />} onClick={() => restore([project.key])}>恢复统一公式</Button>}
          </Space> },
        ]} />
    </DataState>
    {editing && <FormulaModal editing={editing} reference={reference} unified={unified} overrides={overrides}
      projectCount={projects.length} ownCount={ownCount} titleOf={titleOf}
      onCancel={() => setEditing(null)} onApply={apply} />}
  </Card>
}

/** 一键应用 / 批量修改 / 单个修改共用的公式弹窗，公式写对了才能应用。 */
function FormulaModal({ editing, reference, unified, overrides, projectCount, ownCount, titleOf, onCancel, onApply }: {
  editing: Editing
  reference: SalaryFormulaReference | null
  unified: string
  overrides: ProjectFormulaMap
  projectCount: number
  ownCount: number
  titleOf: (key: string) => string
  onCancel: () => void
  onApply: (formula: string) => void
}) {
  const keys = editing.mode === 'batch' ? editing.keys : editing.mode === 'single' ? [editing.key] : []
  // 批量修改时，所选选题的公式都一样就填它，不一样先填统一公式。
  const current = keys.map(key => effectiveFormula(key, overrides, unified))
  const mixed = new Set(current).size > 1
  const [value, setValue] = useState(editing.mode === 'all' || mixed ? unified : current[0] ?? unified)
  const [status, setStatus] = useState<FormulaStatus>('checking')
  const names = keys.slice(0, 5).map(key => `「${titleOf(key)}」`).join('、') + (keys.length > 5 ? ` 等 ${keys.length} 个选题` : '')

  const title = editing.mode === 'all' ? '一键应用到全部选题'
    : editing.mode === 'batch' ? `批量修改所选的 ${keys.length} 个选题`
      : `修改「${titleOf(editing.key)}」的工资公式`
  const okText = editing.mode === 'all' ? '应用到全部选题'
    : editing.mode === 'batch' ? `应用到 ${keys.length} 个选题` : '保存'

  return <Modal open title={title} width={720} okText={okText} cancelText="取消" onCancel={onCancel}
    onOk={() => onApply(value)}
    okButtonProps={{ disabled: status !== 'valid' }}>
    <Typography.Paragraph type="secondary">
      {editing.mode === 'all'
        ? <>本期全部 {projectCount} 个选题都将按这条公式计算，它同时成为这次计算的统一公式
          {ownCount > 0 && <Typography.Text type="warning">；{ownCount} 个选题单独设置的公式会被清除</Typography.Text>}。</>
        : editing.mode === 'batch'
          ? <>将修改 {names} 的公式，未勾选的选题保持不变。{mixed && '所选选题目前的公式不尽相同，下面先填入统一公式。'}
            留空或与统一公式相同，即恢复使用统一公式。</>
          : <>只对这个选题生效。留空或与统一公式相同，即恢复使用统一公式。</>}
    </Typography.Paragraph>
    {status === 'invalid' && <Typography.Paragraph type="danger" style={{ marginBottom: 8 }}>
      公式有误，修改正确后才能应用。</Typography.Paragraph>}
    <SalaryFormulaEditor reference={reference} value={value} onChange={setValue} onStatusChange={setStatus}
      ariaLabel={editing.mode === 'all' ? '应用到全部选题的工资公式' : '选题的工资公式'}
      blankFormula={editing.mode === 'all' ? reference?.defaultFormula || DEFAULT_SALARY_FORMULA : unified}
      blankLabel={editing.mode === 'all' ? '默认公式' : '统一公式'} />
  </Modal>
}
