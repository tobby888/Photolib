import { useDialogCommand } from '../useDialogCommand'
import {
  App, Button, Card, DatePicker, Descriptions, Drawer, Form, Grid, Input, Modal,
  Radio, Select, Space, Tag, Typography,
} from 'antd'
import {
  CheckOutlined, DeleteOutlined, EyeOutlined, PlusOutlined, RollbackOutlined, ReloadOutlined,
} from '@ant-design/icons'
import { useEffect, useMemo, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import dayjs from 'dayjs'
import { api, emptyPage, qs } from '../api'
import { useAuth } from '../auth'
import type { BatchPublishResult, Campus, EntityId, PageData, PhotoRequest, Project } from '../types'
import { groupPhotoRequests, selectedRequestFor } from '../requestBatch'
import type { RequestBatchRow } from '../requestBatch'
import { RequestBatchCampusCell, RequestBatchStatusCell } from '../RequestBatchCells'
import { DataState, PageTitle, StatusTag } from '../components'
import { ContentFitTable } from '../ContentFitTable'
import { useLoad } from '../hooks'
import MarkdownEditor from '../MarkdownEditor'
import MarkdownRenderer from '../MarkdownRenderer'
import RequestAssigneeSelect from '../RequestAssigneeSelect'
import { canViewProjects, hasPermission } from '../permissions'
import { REQUEST_ACTION_MIN_WIDTH } from '../tableActionWidths'
import ListPagination from '../ListPagination'
import { TABLE_PAGE_SIZES } from '../pagination'
import { usePagedQuery } from '../usePagedQuery'
import useRowActions from '../useRowActions'
import ReasonDialog, { type ReasonPrompt } from '../ReasonDialog'

const statuses = [
  ['DRAFT', '草稿'], ['PUBLISHED', '待接单'], ['ACCEPTED', '执行中'],
  ['SUBMITTED', '待确认'], ['COMPLETED', '已完成'], ['CANCELLED', '已取消'],
].map(([value, label]) => ({ value, label }))

export default function RequestsPage() {
  const { user } = useAuth()
  const { message, modal } = App.useApp()
  const navigate = useNavigate()
  const { params: searchParams, pagination, filterBy, paginate } = usePagedQuery(TABLE_PAGE_SIZES, 20)
  const [form] = Form.useForm()
  const publishMode = Form.useWatch('publishMode', form) || 'publish'
  const requestCampusIds = Form.useWatch('campusIds', form)
  const mobile = !Grid.useBreakpoint().md
  const campusScoped = user?.dataScope === 'CAMPUS'
  const canCreate = hasPermission(user, 'REQUEST_CREATE')
  const canConfirm = hasPermission(user, 'REQUEST_CONFIRM')
  const canClose = hasPermission(user, 'REQUEST_CLOSE')
  const canDelete = hasPermission(user, 'REQUEST_DELETE')
  const [open, setOpen] = useDialogCommand('createRequest', canCreate)
  const [detail, setDetail] = useState<PhotoRequest | null>(null)
  const [selectedRequestByBatch, setSelectedRequestByBatch] = useState<Record<string, EntityId>>({})
  // 部分校区发布失败时记下已成功的那一批；重试时带回这个批次号，重试成功的校区才会并进同一行。
  const [retryBatch, setRetryBatch] = useState<{ projectId: EntityId; batchId: string } | null>(null)
  const [saving, setSaving] = useState(false)
  const [reasonPrompt, setReasonPrompt] = useState<ReasonPrompt | null>(null)
  const { run, buttonProps, pending } = useRowActions()
  const filters = {
    ...pagination,
    status: statuses.find(item => item.value === searchParams.get('status'))?.value ?? '',
    projectId: searchParams.get('projectId') || undefined,
  }
  const { data, loading, error, reload } = useLoad(
    () => api<PageData<PhotoRequest>>({ url: '/requests', params: qs({ ...filters }) }),
    emptyPage<PhotoRequest>(), [filters.page, filters.pageSize, filters.status, filters.projectId],
  )
  const batches = useMemo(() => groupPhotoRequests(data.items), [data.items])
  const { data: options } = useLoad(async () => {
    const [projects, campuses] = await Promise.all([
      canViewProjects(user)
        ? api<PageData<Project>>({ url: '/projects', params: { page: 1, pageSize: 100 } })
        : Promise.resolve(emptyPage<Project>()),
      // 列表要给所有能看需求的人显示校区名（含已停用校区），所以不按创建权限或 enabled 过滤；
      // 发布表单里的可选校区另从这里筛出启用的。
      api<Campus[]>({ url: '/campuses' }),
    ])
    return { projects: projects.items, campuses }
  }, { projects: [] as Project[], campuses: [] as Campus[] }, [canCreate, user?.permissionGroupId])
  useEffect(() => {
    const requestId = searchParams.get('requestId')
    if (requestId) setDetail(data.items.find(item => item.id === requestId) || null)
  }, [data.items, searchParams])

  const campusName = (campusId: EntityId) =>
    options.campuses.find(campus => campus.id === campusId)?.name || `校区 #${campusId}`
  const selectedRequest = (batch: RequestBatchRow) =>
    selectedRequestFor(batch, selectedRequestByBatch)
  const selectRequest = (batch: RequestBatchRow, requestId: EntityId) => {
    setSelectedRequestByBatch(current => ({ ...current, [batch.key]: requestId }))
  }

  const create = async () => {
    const values = await form.validateFields().catch(() => null)
    if (!values || saving) return
    if (values.publishMode === 'draft' && values.campusIds.length !== 1) {
      message.warning('保存草稿时只能选择一个校区')
      return
    }
    setSaving(true)
    try {
      const { projectId, deadline, title, description, campusIds, assigneeId } = values
      if (values.publishMode === 'draft') {
        await api({
          method: 'POST', url: `/projects/${projectId}/requests`,
          data: { title, description, campusId: campusIds[0], assigneeId, deadline: deadline.format('YYYY-MM-DDTHH:mm:ss') },
        })
        message.success('需求草稿已创建')
        setRetryBatch(null)
        setOpen(false)
        form.resetFields()
        await reload()
        return
      }
      const batchId = retryBatch && retryBatch.projectId === projectId ? retryBatch.batchId : undefined
      const results = await api<BatchPublishResult[]>({
        method: 'POST', url: `/projects/${projectId}/requests/batch-publish`,
        data: { title, description, campusIds, assigneeId, batchId, deadline: deadline.format('YYYY-MM-DDTHH:mm:ss') },
      })
      const succeeded = results.filter(item => item.success)
      const failed = results.filter(item => !item.success)
      if (failed.length) {
        const nextBatchId = succeeded.find(item => item.request?.batchId)?.request?.batchId || batchId
        setRetryBatch(nextBatchId ? { projectId, batchId: nextBatchId } : null)
        form.setFieldValue('campusIds', failed.map(item => item.campusId))
        const details = failed.map(item => `${campusName(item.campusId)}：${item.message || '发布失败'}`).join('；')
        message.warning({ content: `已成功发布 ${succeeded.length} 个，失败 ${failed.length} 个。${details}`, duration: 8 })
      } else {
        message.success(`已向 ${succeeded.length} 个校区分别发布需求`)
        setRetryBatch(null)
        setOpen(false)
        form.resetFields()
      }
      await reload()
    } catch (e) { message.error((e as Error).message) } finally { setSaving(false) }
  }
  const finishAction = async (item: PhotoRequest, notice: string) => {
    setDetail(current => current?.id === item.id ? null : current)
    message.success(notice)
    await reload()
  }
  const action = (item: PhotoRequest, type: 'accept' | 'publish' | 'submit' | 'complete') =>
    run([item.id], type, async () => {
      try {
        await api({ method: 'POST', url: `/requests/${item.id}/${type}`, data: type === 'accept' ? undefined : { version: item.version } })
        await finishAction(item, type === 'accept' ? '已接下这项拍摄任务' : type === 'publish' ? '需求已发布' : type === 'submit' ? '需求已提交' : '需求已完成')
      } catch (e) { message.error((e as Error).message) }
    })
  const deleteRequest = (item: PhotoRequest) => {
    modal.confirm({
      title: '删除图片需求',
      content: <>确定删除需求“<strong>{item.title}</strong>”吗？需求会从项目和需求列表中移除，已有图片及工时历史仍会保留。</>,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: () => run([item.id], 'delete', async () => {
        try {
          await api({ method: 'DELETE', url: `/requests/${item.id}` })
          await finishAction(item, '需求已删除')
        } catch (e) {
          message.error((e as Error).message)
          throw e
        }
      }),
    })
  }
  const requestReason = (item: PhotoRequest, type: 'return' | 'cancel') => {
    const closing = type === 'cancel'
    setReasonPrompt({
      title: closing ? '关闭图片需求' : '退回图片需求',
      label: closing ? '关闭原因' : '退回原因',
      placeholder: closing ? '请填写关闭原因' : '请说明需要负责人修改或补充的内容',
      okText: closing ? '确认关闭' : '确认退回',
      danger: closing,
      onSubmit: reason => run([item.id], type, async () => {
        await api({ method: 'POST', url: `/requests/${item.id}/${type}`, data: { reason, version: item.version } })
        await finishAction(item, closing ? '需求已关闭' : '需求已退回，参与负责人将收到通知')
      }),
    })
  }
  const projectName = (item: PhotoRequest) =>
    options.projects.find(project => project.id === item.projectId)?.title || `项目 #${item.projectId}`
  const actions = (item: PhotoRequest) => <Space wrap={mobile}>
    {(!campusScoped || item.status !== 'PUBLISHED') && <Button type="text" icon={<EyeOutlined />}
      disabled={pending.has(item.id)} onClick={() => navigate(`/requests/${item.id}`)}>
      {campusScoped ? '交付图片' : '详情'}
    </Button>}
    {campusScoped && item.status === 'PUBLISHED' &&
      <Button type="primary" className="row-action-plain" {...buttonProps(item.id, 'accept')}
        onClick={() => void action(item, 'accept')}>接受任务</Button>}
    {canCreate && item.status === 'DRAFT' &&
      <Button className="row-action-plain" {...buttonProps(item.id, 'publish')}
        onClick={() => void action(item, 'publish')}>发布</Button>}
    {campusScoped && item.status === 'ACCEPTED' &&
      <Button className="row-action-plain" {...buttonProps(item.id, 'submit')}
        onClick={() => void action(item, 'submit')}>提交</Button>}
    {canConfirm && item.status === 'SUBMITTED' &&
      <Button icon={<RollbackOutlined />} {...buttonProps(item.id, 'return')}
        onClick={() => requestReason(item, 'return')}>退回</Button>}
    {canConfirm && item.status === 'SUBMITTED' &&
      <Button type="primary" className="row-action-plain" {...buttonProps(item.id, 'complete')}
        onClick={() => void action(item, 'complete')}>确认完成</Button>}
    {canClose && !['COMPLETED', 'CANCELLED'].includes(item.status) &&
      <Button type="text" danger className="row-action-plain" {...buttonProps(item.id, 'cancel')}
        onClick={() => requestReason(item, 'cancel')}>关闭</Button>}
    {canDelete && <Button type="text" danger icon={<DeleteOutlined />} {...buttonProps(item.id, 'delete')}
      onClick={() => deleteRequest(item)}>删除</Button>}
  </Space>
  return <>
    {reasonPrompt && <ReasonDialog prompt={reasonPrompt} onClose={() => setReasonPrompt(null)} />}
    <PageTitle title="图片需求" description={campusScoped ? '接单后可查看详情并交付图片。' : undefined}
      extra={canCreate && <Button type="primary" size="large" icon={<PlusOutlined />} onClick={() => setOpen(true)}>新建需求</Button>} />
    <Card className="filter-card">
      <Space wrap>
        <Select allowClear placeholder="全部项目" showSearch optionFilterProp="label" style={{ width: 220 }}
          value={filters.projectId}
          options={options.projects.map(p => ({ value: p.id, label: p.title }))}
          onChange={projectId => filterBy('projectId', projectId)} />
        <Select allowClear placeholder="全部状态" style={{ width: 160 }} options={statuses} value={filters.status || undefined}
          onChange={status => filterBy('status', status)} />
        <Button icon={<ReloadOutlined />} onClick={reload}>刷新</Button>
      </Space>
    </Card>
    <Card className="request-list">
      <DataState loading={loading} error={error} empty={!data.items.length} onRetry={reload}
        emptyText={filters.projectId || filters.status
          ? '没有符合筛选条件的需求'
          : campusScoped ? '你的授权校区暂时没有需求' : '还没有图片需求'}
        emptyHint={filters.projectId || filters.status
          ? '请调整项目或状态。'
          : campusScoped
            ? '新任务发布后即可接单。'
            : '在项目中创建需求并发布到校区。'}>
        {mobile ? batches.map(batch => {
          const item = selectedRequest(batch)
          return <article key={batch.key} className="request-summary">
            <div>
              <strong>{item.title}</strong>
              <RequestBatchStatusCell batch={batch} selected={item} />
            </div>
            <span>{projectName(item)} · {dayjs(item.deadline).format('MM-DD HH:mm')} 截止</span>
            <div>
              <RequestBatchCampusCell batch={batch} selected={item} campusName={campusName}
                onSelect={requestId => selectRequest(batch, requestId)} />
              {actions(item)}
            </div>
          </article>
        }) : <ContentFitTable<RequestBatchRow> rowKey="key" dataSource={batches} pagination={false} columns={[
          { title: '需求', render: (_, batch) => {
            const item = batch.representative
            return <div className="table-title"><strong>{item.title}</strong><span>{projectName(item)}</span></div>
          } },
          { title: '校区', render: (_, batch) =>
            <RequestBatchCampusCell batch={batch} selected={selectedRequest(batch)} campusName={campusName}
              onSelect={requestId => selectRequest(batch, requestId)} /> },
          { title: '截止时间', render: (_, batch) => {
            const item = selectedRequest(batch)
            const value = item.deadline
            return <span className={!['COMPLETED', 'CANCELLED'].includes(item.status) && dayjs(value).isBefore(dayjs()) ? 'danger-text' : ''}>{dayjs(value).format('MM-DD HH:mm')}</span>
          } },
          { title: '状态', render: (_, batch) => <RequestBatchStatusCell batch={batch} selected={selectedRequest(batch)} /> },
          { title: '操作', key: 'action', fixed: 'right', minWidth: REQUEST_ACTION_MIN_WIDTH,
            className: 'table-action-cell', render: (_, batch) => actions(selectedRequest(batch)) },
        ]} />}
        {/* 分页按需求条数算，一批多校区发布会在表格里并成一行（src/requestBatch.ts），
            所以「共 N 条」说的是需求数，不是表格行数。 */}
        <ListPagination page={filters.page} pageSize={filters.pageSize} total={data.total}
          sizes={TABLE_PAGE_SIZES} showTotal={total => `共 ${total} 条需求`}
          onChange={(page, pageSize) => paginate(page, pageSize)} />
      </DataState>
    </Card>
    <Modal title="新建图片需求" width={780} open={open} onCancel={() => setOpen(false)} onOk={create}
      okText={publishMode === 'publish' ? '创建并发布' : '保存草稿'} confirmLoading={saving}>
      <Form layout="vertical" form={form} initialValues={{ publishMode: 'publish' }} requiredMark={false}>
        <Form.Item label="建立方式" name="publishMode">
          <Radio.Group optionType="button" buttonStyle="solid" options={[
            { value: 'publish', label: '立即向多校区发布' },
            { value: 'draft', label: '保存单校区草稿' },
          ]} />
        </Form.Item>
        <Form.Item label="所属项目" name="projectId" rules={[{ required: true, message: '请选择项目' }]}>
          <Select showSearch optionFilterProp="label" options={options.projects.filter(p => p.status === 'ACTIVE').map(p => ({ value: p.id, label: p.title }))} placeholder="选择进行中的项目" />
        </Form.Item>
        <Form.Item label="需求标题" name="title" rules={[{ required: true, message: '请输入标题' }, { max: 200 }]}><Input placeholder="例如：毕业典礼现场图" /></Form.Item>
        <Form.Item label="拍摄说明" name="description">
          <MarkdownEditor placeholder="使用 Markdown 说明场景、人物、构图和交付标准；可上传说明图片" />
        </Form.Item>
        <Form.Item label={publishMode === 'publish' ? '发布校区' : '草稿校区'} name="campusIds"
          extra={publishMode === 'publish' ? '每个校区会建立一条独立需求；个别校区失败不会影响其他校区' : '草稿仍按原流程保存，检查后可单独发布'}
          rules={[{ required: true, message: '请至少选择一个校区' }]}>
          <Select mode="multiple" maxCount={publishMode === 'draft' ? 1 : undefined}
            showSearch optionFilterProp="label" maxTagCount="responsive"
            options={options.campuses.filter(c => c.enabled).map(c => ({ value: c.id, label: c.name }))}
            placeholder={publishMode === 'publish' ? '可同时选择多个校区' : '选择一个校区'} />
        </Form.Item>
        <Form.Item label="指派给" name="assigneeId"
          extra="可选。被指派人需有「需求访问、接受和提交」权限并能访问所选校区；发布后直接成为参与人">
          <RequestAssigneeSelect campusIds={requestCampusIds} />
        </Form.Item>
        <Form.Item label="截止时间" name="deadline" rules={[{ required: true, message: '请选择截止时间' }]}>
          <DatePicker showTime format="YYYY-MM-DD HH:mm" disabledDate={date => date.isBefore(dayjs(), 'day')} style={{ width: '100%' }} />
        </Form.Item>
      </Form>
    </Modal>
    <Drawer title="需求详情" size={480} open={!!detail} onClose={() => setDetail(null)}
      extra={detail && actions(detail)}>
      {detail && <>
        <div className="detail-hero"><Tag variant="filled">REQ-{detail.id}</Tag><Typography.Title level={3}>{detail.title}</Typography.Title>
          {detail.description ? <MarkdownRenderer value={detail.description} /> : <Typography.Paragraph>暂无拍摄说明</Typography.Paragraph>}
        </div>
        <Descriptions column={1} bordered size="small" items={[
          { key: 'status', label: '状态', children: <StatusTag value={detail.status} /> },
          { key: 'project', label: '所属项目', children: `#${detail.projectId}` },
          { key: 'campus', label: '拍摄校区', children: campusName(detail.campusId) },
          { key: 'deadline', label: '截止时间', children: dayjs(detail.deadline).format('YYYY 年 M 月 D 日 HH:mm') },
          ...(detail.status === 'ACCEPTED' && detail.returnReason ? [{
            key: 'returnReason', label: '最近退回原因',
            children: <Space direction="vertical" size={0}>
              <span>{detail.returnReason}</span>
              {detail.returnedAt && <Typography.Text type="secondary">
                {dayjs(detail.returnedAt).format('YYYY-MM-DD HH:mm')}
              </Typography.Text>}
            </Space>,
          }] : []),
        ]} />
        <div className="workflow-steps">
          {['需求发布', '负责人接单', '图片提交', '确认完成'].map((text, index) => <div className={index <= ['DRAFT','PUBLISHED','ACCEPTED','SUBMITTED','COMPLETED'].indexOf(detail.status) - 1 ? 'done' : ''} key={text}><i>{index < 3 ? index + 1 : <CheckOutlined />}</i><span>{text}</span></div>)}
        </div>
      </>}
    </Drawer>
  </>
}
