import { useDialogCommand } from '../useDialogCommand'
import {
  App, Button, Card, Checkbox, Col, Form, Input, Modal, Radio, Row, Select, Space, Tag, Typography,
} from 'antd'
import {
  ArrowRightOutlined, FolderOpenOutlined, PlusOutlined, PushpinFilled, PushpinOutlined, SearchOutlined,
} from '@ant-design/icons'
import { useEffect, useState } from 'react'
import dayjs from 'dayjs'
import { Link } from 'react-router-dom'
import { useAuth } from '../auth'
import { api, emptyPage, qs } from '../api'
import type { EntityId, PageData, Project } from '../types'
import { DataState, PageTitle, StatusTag } from '../components'
import { useLoad } from '../hooks'
import MarkdownEditor from '../LazyMarkdownEditor'
import { markdownExcerpt } from '../markdownExcerpt'
import { hasPermission } from '../permissions'
import { normalizeTags, tagRules } from '../photoTags'
import TagSelect from '../TagSelect'
import ListPagination from '../ListPagination'
import { GRID_PAGE_SIZES } from '../pagination'
import { usePagedQuery } from '../usePagedQuery'

/**
 * 选题类型（issue #94）。建立之后不可更改：类型决定了整条工作流程，
 * 中途切换会让已经打好的标签和已经接下的需求处在两套规则之间。
 */
const typeOptions = [
  { value: 'CREATION', label: '创作选题', hint: '按需求交付，可选片，结束后保留全部图片' },
  { value: 'EVENT', label: '活动选题', hint: '批量上传并选片，结束后清理未选图片' },
] as const

const statusOptions = [
  { value: 'DRAFT', label: '草稿' }, { value: 'ACTIVE', label: '进行中' },
  { value: 'COMPLETED', label: '已完成' }, { value: 'CANCELLED', label: '已取消' },
]

export default function ProjectsPage() {
  const { user } = useAuth()
  const { message } = App.useApp()
  const [form] = Form.useForm()
  const [open, setOpen] = useDialogCommand('createProject', hasPermission(user, 'PROJECT_CREATE'))
  const [saving, setSaving] = useState(false)
  const { params, pagination, filterBy, paginate } = usePagedQuery(GRID_PAGE_SIZES)
  const filters = { ...pagination, keyword: params.get('keyword') ?? '',
    status: statusOptions.find(item => item.value === params.get('status'))?.value ?? '' }
  const [searchText, setSearchText] = useState(filters.keyword)
  useEffect(() => { setSearchText(filters.keyword) }, [filters.keyword])
  const searchKeyword = (keyword: string) => {
    setSearchText(keyword)
    filterBy('keyword', keyword.trim())
  }
  const { data, loading, error, reload } = useLoad(
    () => api<PageData<Project>>({ url: '/projects', params: qs({ ...filters }) }),
    emptyPage<Project>(), [filters.page, filters.pageSize, filters.keyword, filters.status],
  )
  const [pinningId, setPinningId] = useState<EntityId | null>(null)
  // 置顶是每个账号自己的书签：置顶的选题排在最前（后端排序），改完重取当前页让顺序跟上。
  const togglePin = async (project: Project) => {
    setPinningId(project.id)
    try {
      await api({ method: project.pinned ? 'DELETE' : 'PUT', url: `/projects/${project.id}/pin` })
      message.success(project.pinned ? '已取消置顶' : '已置顶')
      await reload()
    } catch (e) { message.error((e as Error).message) } finally { setPinningId(null) }
  }
  const create = async () => {
    const values = await form.validateFields()
    setSaving(true)
    try {
      await api({ method: 'POST', url: '/projects', data: { ...values, tags: normalizeTags(values.tags) } })
      message.success('项目已创建')
      setOpen(false); form.resetFields(); await reload()
    } catch (e) { message.error((e as Error).message) } finally { setSaving(false) }
  }
  return <>
    <PageTitle title="选题项目"
      extra={hasPermission(user, 'PROJECT_CREATE') && <Button type="primary" size="large" icon={<PlusOutlined />} onClick={() => setOpen(true)}>新建项目</Button>} />
    <Card className="filter-card">
      <Space wrap>
        <Input allowClear prefix={<SearchOutlined />} placeholder="搜索项目名称、说明或标签" style={{ width: 280 }}
          value={searchText} onChange={(e) => {
            setSearchText(e.target.value)
            if (!e.target.value) searchKeyword('')
          }}
          onPressEnter={(e) => searchKeyword(e.currentTarget.value)} />
        <Select allowClear placeholder="全部状态" options={statusOptions} value={filters.status || undefined} style={{ width: 150 }}
          onChange={status => filterBy('status', status)} />
      </Space>
    </Card>
    <DataState loading={loading} error={error} empty={!data.items.length} onRetry={reload}
      emptyText={filters.keyword || filters.status ? '没有符合筛选条件的项目' : '还没有选题项目'}
      emptyHint={filters.keyword || filters.status
        ? '请调整关键词或状态。'
        : '新建项目后即可发布需求。'}>
      <Row gutter={[16, 16]} className="project-grid">
        {data.items.map((item) => <Col xs={24} md={12} xl={8} key={item.id}>
          <Card className={`project-card${item.pinned ? ' project-card-pinned' : ''}`} hoverable>
            <div className="project-card-top"><div className="folder-icon"><FolderOpenOutlined /></div>
              <Space size={4} wrap>
                {item.pinned && <Tag color="gold" variant="filled">已置顶</Tag>}
                {item.type === 'EVENT' && <Tag color="purple" variant="filled">活动选题</Tag>}
                {item.publicPhotosOnly && <Tag color="cyan" variant="filled">仅收公共照片</Tag>}
                <StatusTag value={item.status} />
                <Button type="text" size="small" loading={pinningId === item.id}
                  icon={item.pinned ? <PushpinFilled /> : <PushpinOutlined />}
                  aria-pressed={!!item.pinned}
                  aria-label={item.pinned ? `取消置顶 ${item.title}` : `置顶 ${item.title}`}
                  title={item.pinned ? '取消置顶' : '置顶到列表最前面（只影响你自己的列表）'}
                  onClick={() => void togglePin(item)} />
              </Space>
            </div>
            <Typography.Title level={4}>
              <Link className="project-open" to={`/projects/${item.id}`}>{item.title}<ArrowRightOutlined /></Link>
            </Typography.Title>
            {item.description && <Typography.Paragraph ellipsis={{ rows: 2 }}>{markdownExcerpt(item.description)}</Typography.Paragraph>}
            {!!item.tags?.length && <div className="project-card-tags">
              {item.tags.slice(0, 5).map(tag => <button key={tag} className="project-tag"
                onClick={() => searchKeyword(tag)}>{tag}</button>)}
              {item.tags.length > 5 && <Tag variant="filled">+{item.tags.length - 5}</Tag>}
            </div>}
            <div className="project-meta">
              <span>{item.photoCount ?? 0} 张图片 · {item.requestCount ?? 0} 项需求</span>
              <span>{dayjs(item.createdAt).format('YYYY.MM.DD')}</span>
            </div>
          </Card>
        </Col>)}
      </Row>
      <ListPagination page={filters.page} pageSize={filters.pageSize} total={data.total}
        showTotal={total => `共 ${total} 个项目`}
        onChange={(page, pageSize) => paginate(page, pageSize)} />
    </DataState>
    <Modal title="新建选题项目" width={760} open={open} onCancel={() => setOpen(false)} onOk={create} confirmLoading={saving}
      okText="创建项目" cancelText="取消">
      <Form form={form} layout="vertical" initialValues={{ status: 'DRAFT', type: 'CREATION', publicPhotosOnly: false }}
        requiredMark={false}>
        <Form.Item label="选题类型" name="type" extra={typeOptions.map(option =>
          `${option.label}——${option.hint}`).join('；')}>
          <Radio.Group optionType="button" buttonStyle="solid"
            options={typeOptions.map(option => ({ value: option.value, label: option.label }))} />
        </Form.Item>
        <Form.Item label="项目名称" name="title" rules={[{ required: true, message: '请输入项目名称' }, { max: 200 }]}>
          <Input placeholder="例如：2026 毕业季" />
        </Form.Item>
        <Form.Item label="项目说明" name="description">
          <MarkdownEditor placeholder="选题方向和交付要求，可插入图片" />
        </Form.Item>
        <Form.Item label="预设标签" name="tags" rules={tagRules}
          extra="设置后，上传和选片只能使用预设标签。留空可自定义。">
          <TagSelect placeholder="输入后按回车添加" />
        </Form.Item>
        <Form.Item name="publicPhotosOnly" valuePropName="checked" extra="所有来源的图片都必须为公共照片，不署名、不计被引，通过链接上传时不可申报工时。">
          <Checkbox>本选题仅接收公共照片</Checkbox>
        </Form.Item>
        <Form.Item label="初始状态" name="status"><Select options={statusOptions.slice(0, 2)} /></Form.Item>
      </Form>
    </Modal>
  </>
}
