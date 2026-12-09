import {
  App, Button, Card, Checkbox, Col, Form, Input, Modal, Radio, Row, Select, Space, Tag, Typography,
} from 'antd'
import {
  ArrowRightOutlined, FolderOpenOutlined, PlusOutlined, PushpinFilled, PushpinOutlined, SearchOutlined, TagsOutlined,
} from '@ant-design/icons'
import { useState } from 'react'
import dayjs from 'dayjs'
import { useNavigate } from 'react-router-dom'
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
import { GRID_PAGE_SIZES, turnPage } from '../pagination'

/**
 * 选题类型（issue #94）。建立之后不可更改：类型决定了整条工作流程，
 * 中途切换会让已经打好的标签和已经接下的需求处在两套规则之间。
 */
const typeOptions = [
  { value: 'CREATION', label: '创作选题', hint: '原有流程：拆需求、接单、上传、标记被引；也可以指定选片人打标签，结束时不删图' },
  { value: 'EVENT', label: '活动选题', hint: '整批进库后由指定选片人打标签，结束后清理未选中的图片' },
] as const

const statusOptions = [
  { value: 'DRAFT', label: '草稿' }, { value: 'ACTIVE', label: '进行中' },
  { value: 'COMPLETED', label: '已完成' }, { value: 'CANCELLED', label: '已取消' },
]

export default function ProjectsPage() {
  const { user } = useAuth()
  const { message } = App.useApp()
  const navigate = useNavigate()
  const [form] = Form.useForm()
  const [open, setOpen] = useState(false)
  const [saving, setSaving] = useState(false)
  const [filters, setFilters] = useState({ page: 1, pageSize: GRID_PAGE_SIZES[0], keyword: '', status: '' })
  const [searchText, setSearchText] = useState('')
  const searchKeyword = (keyword: string) => {
    setSearchText(keyword)
    setFilters(current => ({ ...current, page: 1, keyword: keyword.trim() }))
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
    <PageTitle eyebrow="PROJECTS" title="选题项目" description="从一个清晰的选题开始，组织需求、图片和采纳记录。"
      extra={hasPermission(user, 'PROJECT_CREATE') && <Button type="primary" size="large" icon={<PlusOutlined />} onClick={() => setOpen(true)}>新建项目</Button>} />
    <Card className="filter-card">
      <Space wrap>
        <Input allowClear prefix={<SearchOutlined />} placeholder="搜索项目名称、说明或标签" style={{ width: 280 }}
          value={searchText} onChange={(e) => {
            setSearchText(e.target.value)
            if (!e.target.value) searchKeyword('')
          }}
          onPressEnter={(e) => searchKeyword(e.currentTarget.value)} />
        <Select allowClear placeholder="全部状态" options={statusOptions} style={{ width: 150 }}
          onChange={(status = '') => setFilters({ ...filters, page: 1, status })} />
      </Space>
    </Card>
    <DataState loading={loading} error={error} empty={!data.items.length} onRetry={reload}
      emptyText={filters.keyword || filters.status ? '没有符合筛选条件的项目' : '还没有选题项目'}
      emptyHint={filters.keyword || filters.status
        ? '换个关键词或状态再看看。'
        : '新建一个选题，就可以往下拆需求、收图片了。'}>
      <Row gutter={[16, 16]} className="project-grid">
        {data.items.map((item) => <Col xs={24} md={12} xl={8} key={item.id}>
          <Card className={`project-card${item.pinned ? ' project-card-pinned' : ''}`} hoverable>
            <div className="project-card-top"><div className="folder-icon"><FolderOpenOutlined /></div>
              <Space size={4}>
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
            <Typography.Title level={4}>{item.title}</Typography.Title>
            <Typography.Paragraph ellipsis={{ rows: 2 }}>{markdownExcerpt(item.description) || '尚未添加项目说明'}</Typography.Paragraph>
            {!!item.tags?.length && <div className="project-card-tags">
              <TagsOutlined />
              {item.tags.slice(0, 5).map(tag => <Tag key={tag} color="blue" variant="filled"
                className="clickable-tag" onClick={() => searchKeyword(tag)}>{tag}</Tag>)}
              {item.tags.length > 5 && <Tag variant="filled">+{item.tags.length - 5}</Tag>}
            </div>}
            <div className="project-meta"><span>创建于 {dayjs(item.createdAt).format('YYYY.MM.DD')}</span><span>#{item.id}</span></div>
            <Button block onClick={() => navigate(`/projects/${item.id}`)}>打开项目 <ArrowRightOutlined /></Button>
          </Card>
        </Col>)}
      </Row>
      <ListPagination page={filters.page} pageSize={filters.pageSize} total={data.total}
        showTotal={total => `共 ${total} 个项目`}
        onChange={(page, pageSize) => setFilters(turnPage(filters, page, pageSize))} />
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
          <MarkdownEditor placeholder="使用 Markdown 说明选题方向、交付目标等；可直接上传说明图片" />
        </Form.Item>
        <Form.Item label="预设标签" name="tags" rules={tagRules}
          extra="设置后，需求上传图片和在选题里给图片加标签时只能从这些标签中选择（也可以不加）；留空则允许上传者自定义标签。直接上传到图片库不受影响。活动选题的选片人就是从这组标签里挑，可以随时增删。">
          <TagSelect placeholder="输入后回车添加，例如：开幕式、合影、颁奖" />
        </Form.Item>
        <Form.Item name="publicPhotosOnly" valuePropName="checked" extra="打开后，需求交付、选题相册直传、批量上传、上传链接，以及从图库添加 / 复制 / 移动进来的图，拍摄者都必须是「公共照片」。公共照片不属于任何人、不计入被引；上传链接里传公共照片不能申报工时。">
          <Checkbox>本选题仅接收公共照片</Checkbox>
        </Form.Item>
        <Form.Item label="初始状态" name="status"><Select options={statusOptions.slice(0, 2)} /></Form.Item>
      </Form>
    </Modal>
  </>
}
