import {
  Alert, App, Button, Card, Col, Input, Modal, Row, Segmented, Select, Space, Statistic, Tag, Tooltip, Typography,
} from 'antd'
import { CheckSquareOutlined, EditOutlined, IdcardOutlined, RedoOutlined } from '@ant-design/icons'
import { useEffect, useState } from 'react'
import { api, emptyPage } from '../../api'
import { ContentFitTable } from '../../ContentFitTable'
import { DataState, formatBytes } from '../../components'
import { useLoad } from '../../hooks'
import {
  LEGACY_STUDENT_ID_PREFIX, MAX_NAME_LENGTH, MAX_STUDENT_ID_LENGTH, chunk, contactByStudentId, contactOptions,
  suggestContact, validateName, validateStudentId,
} from '../../legacyStudentId'
import { serverTablePagination } from '../../pagination'
import PreviewPhoto from '../../PreviewPhoto'
import { refreshPhotoPreviewUrl } from '../../previewRefresh'
import type {
  DedupedMember, EntityId, LegacyStudentIdPhoto, LegacyStudentIdReassignment, LegacyStudentIdSummary, PageData,
} from '../../types'

const formatTime = (value?: string | null) => value ? value.replace('T', ' ').slice(0, 16) : '—'

const emptySummary: LegacyStudentIdSummary = { photoCount: 0, photographerCount: 0, adoptionCount: 0, photographers: [] }

/** 选中的图片：id → 拍摄者姓名。「选中全部筛选结果」时不知道每张的姓名，记 undefined。 */
type Selection = Map<EntityId, string | null | undefined>

interface Filter { keyword: string; photographerName?: string; page: number; pageSize: number }

/**
 * 管理员面板 → OSS 文件核对 → 迁移学号修正。
 *
 * 旧系统迁移来的图片里，找不到上传人的那些学号是 `legacy-photo-<旧 id>`。工资计算按学号归并成员，
 * 这些图每张都被算成一个单独的人。这里带缩略图列出来，管理员手填学号或从通讯录选人改回去；
 * 后端（`LegacyStudentIdService`）同时改掉这些图未撤销的被引记录。
 */
export default function LegacyStudentIdPanel() {
  const { message } = App.useApp()
  const [filter, setFilter] = useState<Filter>({ keyword: '', page: 1, pageSize: 20 })
  const [keywordDraft, setKeywordDraft] = useState('')
  const [selection, setSelection] = useState<Selection>(() => new Map())
  const [editing, setEditing] = useState<{ id: EntityId; name?: string | null }[] | null>(null)
  const [selectingAll, setSelectingAll] = useState(false)

  const { data: summary, loading: summaryLoading, error: summaryError, reload: reloadSummary } = useLoad(
    () => api<LegacyStudentIdSummary>({ url: '/oss-consistency/legacy-student-ids/summary' }), emptySummary, [],
  )
  const query = { keyword: filter.keyword || undefined, photographerName: filter.photographerName }
  const { data: photos, loading, error, reload } = useLoad(
    () => api<PageData<LegacyStudentIdPhoto>>({
      url: '/oss-consistency/legacy-student-ids',
      params: { ...query, page: filter.page, pageSize: filter.pageSize },
    }),
    emptyPage<LegacyStudentIdPhoto>(), [filter.keyword, filter.photographerName, filter.page, filter.pageSize],
  )
  const { data: contacts, loading: contactsLoading } = useLoad(
    () => api<DedupedMember[]>({ url: '/campus-members/deduped' }), [] as DedupedMember[], [],
  )

  // 按姓名筛选的那一组全改完了（汇总里没有这个名字了），筛选自动撤掉，免得停在一张空表上。
  const staleName = filter.photographerName !== undefined && !summaryLoading
    && !summary.photographers.some(item => item.name === filter.photographerName)
  useEffect(() => {
    if (staleName) setFilter(current => ({ ...current, photographerName: undefined, page: 1 }))
  }, [staleName])

  const refreshAll = () => {
    void reloadSummary()
    void reload()
  }

  const selectAllFiltered = async () => {
    setSelectingAll(true)
    try {
      const ids = await api<EntityId[]>({ url: '/oss-consistency/legacy-student-ids/ids', params: query })
      const next: Selection = new Map()
      for (const id of ids) next.set(id, filter.photographerName ?? selection.get(id))
      setSelection(next)
      message.success(`已选中 ${ids.length} 张`)
    } catch (reason) {
      message.error((reason as Error).message)
    } finally {
      setSelectingAll(false)
    }
  }

  const photographerFilterOptions = summary.photographers.map(item => ({
    value: item.name,
    label: `${item.name || '（无姓名）'} · ${item.count} 张`,
  }))

  return <Space orientation="vertical" size={16} style={{ width: '100%' }}>
    <div className="tab-toolbar">
      <div>
        <Typography.Title level={4}><IdcardOutlined /> 迁移学号修正</Typography.Title>
        <Typography.Text type="secondary">
          从旧系统迁移来的图片中，找不到上传人的拍摄者学号被写成了 <Typography.Text code>{LEGACY_STUDENT_ID_PREFIX}-…</Typography.Text>。
          工资计算按学号归并成员，这些图片每张都会被算成一个单独的人，被引和上传张数算不到本人头上。
          在这里核对缩略图后，手动填写学号或从通讯录选择拍摄者即可改正。
        </Typography.Text>
      </div>
      <Button icon={<RedoOutlined />} onClick={refreshAll}>刷新</Button>
    </div>
    <DataState loading={summaryLoading} error={summaryError} onRetry={() => void reloadSummary()}>
      <Card size="small" title="待修正概况">
        <Row gutter={[16, 16]}>
          <Col xs={8}>
            <Statistic title="占位学号图片" value={summary.photoCount}
              styles={{ content: summary.photoCount ? { color: 'var(--ant-color-warning)' } : undefined }} />
          </Col>
          <Col xs={8}><Statistic title="涉及拍摄者姓名" value={summary.photographerCount} /></Col>
          <Col xs={8}><Statistic title="关联被引记录" value={summary.adoptionCount} /></Col>
        </Row>
        <Typography.Paragraph type="secondary" style={{ margin: '12px 0 0' }}>
          修改学号时会同步改掉这些图片未撤销的被引记录。已经生成的工资计算是快照，不会自动变化，改完后请重新计算一次。
        </Typography.Paragraph>
      </Card>
    </DataState>
    {!summaryLoading && !summaryError && summary.photoCount === 0
      ? <Alert showIcon type="success" title="没有需要修正的图片"
        description={`图库里已经没有以 ${LEGACY_STUDENT_ID_PREFIX} 开头的拍摄者学号。`} />
      : <Card size="small" title="待修正的图片" extra={<Space wrap>
        <Input.Search allowClear placeholder="标题、姓名、占位学号或图片编号" style={{ width: 260 }}
          value={keywordDraft} onChange={event => setKeywordDraft(event.target.value)}
          onSearch={value => setFilter(current => ({ ...current, keyword: value.trim(), page: 1 }))} />
        <Select allowClear showSearch optionFilterProp="label" placeholder="按拍摄者姓名筛选" style={{ width: 220 }}
          aria-label="按拍摄者姓名筛选" value={filter.photographerName} options={photographerFilterOptions}
          onChange={(value?: string) => setFilter(current => ({ ...current, photographerName: value, page: 1 }))} />
      </Space>}>
        <Space wrap style={{ marginBottom: 12 }}>
          <Typography.Text>已选 {selection.size} 张</Typography.Text>
          <Tooltip title="按当前的搜索和筛选，选中所有页的图片">
            <Button size="small" icon={<CheckSquareOutlined />} loading={selectingAll}
              disabled={!photos.total} onClick={() => void selectAllFiltered()}>
              选中全部筛选结果（{photos.total} 张）
            </Button>
          </Tooltip>
          <Button size="small" disabled={!selection.size} onClick={() => setSelection(new Map())}>清空选择</Button>
          <Button size="small" type="primary" icon={<EditOutlined />} disabled={!selection.size}
            onClick={() => setEditing([...selection].map(([id, name]) => ({ id, name })))}>
            批量修改学号
          </Button>
        </Space>
        <DataState loading={loading} error={error} onRetry={() => void reload()} empty={!photos.items.length}
          emptyText="没有符合条件的图片">
          <ContentFitTable<LegacyStudentIdPhoto> rowKey="id" dataSource={photos.items}
            rowSelection={{
              selectedRowKeys: [...selection.keys()],
              preserveSelectedRowKeys: true,
              onChange: (_, rows) => {
                // 只调整当前页：别的页已经选中的保持不动。
                setSelection(current => {
                  const next: Selection = new Map(current)
                  for (const item of photos.items) next.delete(item.id)
                  for (const row of rows) if (row) next.set(row.id, row.photographerName)
                  return next
                })
              },
            }}
            pagination={serverTablePagination(filter, photos.total,
              (page, pageSize) => setFilter(current => ({
                ...current, pageSize, page: pageSize === current.pageSize ? page : 1,
              })),
              { showTotal: total => `共 ${total} 张` })}
            columns={[
              {
                title: '缩略图', render: (_, item) => item.thumbnailUrl
                  ? <PreviewPhoto width={96} height={72} style={{ objectFit: 'cover', borderRadius: 4 }}
                    src={item.thumbnailUrl} alt={item.title || `图片 #${item.id}`}
                    refresh={() => refreshPhotoPreviewUrl(item.id)} />
                  : <Typography.Text type="secondary">无缩略图</Typography.Text>,
              },
              {
                title: '图片', render: (_, item) => <div className="table-title">
                  <a href={`#/photos/${item.id}`} target="_blank" rel="noreferrer">
                    {item.title || `图片 #${item.id}`}
                  </a>
                  <Typography.Text type="secondary" style={{ display: 'block', fontSize: 12 }}>
                    #{item.id}
                    {item.width && item.height ? ` · ${item.width}×${item.height}` : ''}
                    {item.size ? ` · ${formatBytes(item.size)}` : ''}
                  </Typography.Text>
                </div>,
              },
              { title: '拍摄者', render: (_, item) => item.photographerName || <Typography.Text type="secondary">无姓名</Typography.Text> },
              {
                title: '当前学号', render: (_, item) => <Tag color="orange" style={{ fontFamily: 'monospace' }}>
                  {item.photographerStudentId}
                </Tag>,
              },
              { title: '拍摄时间', render: (_, item) => formatTime(item.takenAt) },
              { title: '选题', render: (_, item) => item.projectTitle ?? '—' },
              { title: '上传账号', render: (_, item) => item.uploaderName ?? '—' },
              { title: '被引', render: (_, item) => item.adoptionCount },
              {
                title: '操作', render: (_, item) => <Button size="small" icon={<EditOutlined />}
                  onClick={() => setEditing([{ id: item.id, name: item.photographerName }])}>修改学号</Button>,
              },
            ]} />
        </DataState>
      </Card>}
    <ReassignModal photos={editing} contacts={contacts} contactsLoading={contactsLoading}
      onClose={() => setEditing(null)}
      onDone={ids => {
        setEditing(null)
        setFilter(current => ({ ...current, page: 1 }))
        setSelection(current => {
          const next: Selection = new Map(current)
          for (const id of ids) next.delete(id)
          return next
        })
        refreshAll()
      }} />
  </Space>
}

type Mode = 'contact' | 'manual'

function ReassignModal({ photos, contacts, contactsLoading, onClose, onDone }: {
  photos: { id: EntityId; name?: string | null }[] | null
  contacts: DedupedMember[]
  contactsLoading: boolean
  onClose: () => void
  onDone: (ids: EntityId[]) => void
}) {
  const open = !!photos
  // 每次打开都是新的一份表单：key 跟着这批图片变。
  const key = photos ? photos.map(photo => photo.id).join(',') : 'closed'
  return <Modal title="修改拍摄者学号" open={open} footer={null} onCancel={onClose} destroyOnHidden width={620}>
    {photos && <ReassignForm key={key} photos={photos} contacts={contacts} contactsLoading={contactsLoading}
      onClose={onClose} onDone={onDone} />}
  </Modal>
}

function ReassignForm({ photos, contacts, contactsLoading, onClose, onDone }: {
  photos: { id: EntityId; name?: string | null }[]
  contacts: DedupedMember[]
  contactsLoading: boolean
  onClose: () => void
  onDone: (ids: EntityId[]) => void
}) {
  const { message } = App.useApp()
  const names = photos.map(photo => photo.name)
  const namesKnown = names.every(name => name !== undefined)
  const suggestion = namesKnown ? suggestContact(names, contacts) : undefined
  const [mode, setMode] = useState<Mode>(() => contacts.length || contactsLoading ? 'contact' : 'manual')
  const [contactId, setContactId] = useState<EntityId | undefined>()
  const [studentId, setStudentId] = useState('')
  const [name, setName] = useState('')
  const [saving, setSaving] = useState(false)
  const [touched, setTouched] = useState(false)

  const chosenContactId = contactId ?? suggestion?.id
  const chosenContact = contacts.find(contact => contact.id === chosenContactId)
  const studentIdError = mode === 'manual' ? validateStudentId(studentId) : null
  const nameError = mode === 'manual' ? validateName(name) : null
  const matched = mode === 'manual' ? contactByStudentId(studentId, contacts) : undefined
  const distinctNames = [...new Set(names.filter((value): value is string => !!value?.trim()))]
  const missingName = mode === 'manual' && !name.trim() && names.some(value => value !== undefined && !value?.trim())
  const invalid = mode === 'contact' ? !chosenContact : !!studentIdError || !!nameError || missingName

  const submit = async () => {
    setTouched(true)
    if (invalid) return
    setSaving(true)
    const ids = photos.map(photo => photo.id)
    let changed = 0
    let adoptions = 0
    const done: EntityId[] = []
    try {
      for (const batch of chunk(ids)) {
        const result = await api<LegacyStudentIdReassignment>({
          method: 'POST', url: '/oss-consistency/legacy-student-ids/reassign',
          data: mode === 'contact'
            ? { photoIds: batch, contactId: chosenContact!.id }
            : { photoIds: batch, studentId: studentId.trim(), photographerName: name.trim() || undefined },
        })
        changed += result.changedCount
        adoptions += result.adoptionsUpdated
        done.push(...batch)
      }
      message.success(`已修改 ${changed} 张图片的学号，同步 ${adoptions} 条被引记录。已生成的工资计算请重新计算。`)
      onDone(done)
    } catch (reason) {
      const prefix = done.length ? `已修改 ${done.length} 张，其余失败：` : ''
      message.error(prefix + (reason as Error).message)
      if (done.length) onDone(done)
    } finally {
      setSaving(false)
    }
  }

  return <Space orientation="vertical" size={16} style={{ width: '100%' }}>
    <Typography.Text>
      将修改 <Typography.Text strong>{photos.length}</Typography.Text> 张图片的拍摄者学号
      {namesKnown && distinctNames.length > 0 && <>（当前拍摄者：{distinctNames.slice(0, 5).join('、')}
        {distinctNames.length > 5 ? ` 等 ${distinctNames.length} 人` : ''}）</>}。
    </Typography.Text>
    <Segmented<Mode> block value={mode} onChange={setMode} options={[
      { value: 'contact', label: '从通讯录选择' },
      { value: 'manual', label: '手动输入' },
    ]} />
    {mode === 'contact' ? <div>
      {suggestion && contactId === undefined && <Alert showIcon type="info" style={{ marginBottom: 12 }}
        title={`已按拍摄者姓名推荐通讯录成员：${suggestion.name} · ${suggestion.studentId}`}
        description="请对照缩略图确认是同一个人；不是的话在下面另选。" />}
      <Select<EntityId> showSearch allowClear optionFilterProp="label" style={{ width: '100%' }}
        aria-label="通讯录成员" loading={contactsLoading} value={chosenContactId}
        placeholder={contacts.length ? '按姓名或学号搜索通讯录' : '通讯录为空，请改用手动输入'}
        notFoundContent={contactsLoading ? '正在加载通讯录…' : '通讯录中没有匹配的成员'}
        options={contactOptions(contacts)}
        onChange={value => setContactId(value ?? '')} />
      <Typography.Paragraph type="secondary" style={{ margin: '8px 0 0' }}>
        学号和姓名都会换成通讯录里的。
      </Typography.Paragraph>
      {touched && !chosenContact && <Typography.Text type="danger">请选择一个通讯录成员</Typography.Text>}
    </div> : <Space orientation="vertical" size={8} style={{ width: '100%' }}>
      <div>
        <Typography.Text strong>学号</Typography.Text>
        <Input aria-label="学号" placeholder="真实学号" value={studentId} maxLength={MAX_STUDENT_ID_LENGTH}
          status={touched && studentIdError ? 'error' : undefined}
          onChange={event => setStudentId(event.target.value)} />
        {touched && studentIdError && <Typography.Text type="danger">{studentIdError}</Typography.Text>}
        {matched && <Alert showIcon type="info" style={{ marginTop: 8 }}
          title={`通讯录中学号 ${matched.studentId} 是「${matched.name}」`}
          action={name.trim() !== matched.name
            ? <Button size="small" onClick={() => setName(matched.name)}>使用这个姓名</Button> : undefined} />}
      </div>
      <div>
        <Typography.Text strong>拍摄者姓名（可选）</Typography.Text>
        <Input aria-label="拍摄者姓名" placeholder="留空则保留每张图原来的拍摄者姓名" value={name}
          maxLength={MAX_NAME_LENGTH} onChange={event => setName(event.target.value)} />
        {touched && nameError && <Typography.Text type="danger">{nameError}</Typography.Text>}
        {missingName && <Typography.Text type="danger">有图片没有拍摄者姓名，请填写姓名</Typography.Text>}
      </div>
    </Space>}
    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
      同时改掉这些图片未撤销的被引记录，操作会记入操作日志。
    </Typography.Text>
    <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
      <Button onClick={onClose} disabled={saving}>取消</Button>
      <Button type="primary" loading={saving} onClick={() => void submit()}
        disabled={touched && invalid}>修改 {photos.length} 张</Button>
    </Space>
  </Space>
}
