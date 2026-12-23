import { useDialogCommand, useRouteTab } from '../useDialogCommand'
import { App, Badge, Button, Card, Form, Input, Modal, Radio, Select, Tabs, Typography } from 'antd'
import { NotificationOutlined, SendOutlined } from '@ant-design/icons'
import dayjs from 'dayjs'
import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api } from '../api'
import { applyNotificationRead, markNotificationRead, notificationRead } from '../notificationRead'
import { DataState, PageTitle } from '../components'
import { useAuth } from '../auth'
import { useLoad } from '../hooks'
import type { MessageRecipient, Notification } from '../types'
import RichTextEditor from '../RichTextEditor'
import { hasPermission } from '../permissions'
import { richTextIsEmpty } from '../richText'
import FeedbackPanel from '../FeedbackPanel'
import { feedbackThreadUrl } from '../feedback'
import { statementIdFromActionUrl } from '../settlementMail'

export default function NotificationsPage() {
  const { user } = useAuth()
  const { message } = App.useApp()
  const navigate = useNavigate()
  const canSend = hasPermission(user, 'MESSAGE_SEND')
  const [tab, setTab] = useRouteTab(['messages', 'feedback'])
  const [open, setOpen] = useDialogCommand('sendMessage', canSend)
  const [sending, setSending] = useState(false)
  const [broadcast, setBroadcast] = useState(true)
  const [contentHtml, setContentHtml] = useState('')
  const [imageUploading, setImageUploading] = useState(false)
  const [form] = Form.useForm()
  const { data, setData, loading, error, reload } = useLoad(
    () => api<Notification[]>({ url: '/notifications' }), [] as Notification[], [],
  )
  useEffect(() => {
    const onRead = (event: Event) => {
      if (loading) void reload()
      else setData(items => applyNotificationRead(items, (event as CustomEvent<string | null>).detail))
    }
    window.addEventListener(notificationRead, onRead)
    return () => window.removeEventListener(notificationRead, onRead)
  }, [loading, reload, setData])
  const { data: members } = useLoad(
    () => canSend
      ? api<MessageRecipient[]>({ url: '/users/message-recipients' })
      : Promise.resolve([] as MessageRecipient[]),
    [] as MessageRecipient[], [canSend],
  )
  // 通用详情页打开时自己标已读；反馈通知直接跳进工单线程、清算单直接打开那份清算单，都不经过它，
  // 所以在这里先标。标已读失败不拦跳转：用户要看的是那条内容，红点下次刷新还在而已。
  const openNotification = (item: Notification) => {
    const feedbackUrl = feedbackThreadUrl(item)
      ?? (statementIdFromActionUrl(item.actionUrl) ? item.actionUrl ?? null : null)
    if (!feedbackUrl) {
      navigate(`/notifications/${item.id}`)
      return
    }
    if (!item.readAt) {
      void markNotificationRead(item.id)
    }
    navigate(feedbackUrl)
  }
  const send = async () => {
    try {
      const values = await form.validateFields()
      if (richTextIsEmpty(contentHtml)) throw new Error('请输入消息内容')
      setSending(true)
      const result = await api<{ recipientCount: number }>({
        method: 'POST', url: '/notifications/messages',
        data: { broadcast, targetUserId: broadcast ? null : values.targetUserId, title: values.title, contentHtml },
      })
      message.success(`消息已发送给 ${result.recipientCount} 位成员`)
      setOpen(false); form.resetFields(); setContentHtml(''); setBroadcast(true)
      await reload()
    } catch (error) {
      message.error((error as Error).message)
    } finally {
      setSending(false)
    }
  }
  return <>
    <PageTitle title="消息中心" />
    <Card>
      <Tabs activeKey={tab} onChange={setTab} items={[
        {
          key: 'messages', label: '消息', children: <>
            {canSend && <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 12 }}>
              <Button type="primary" icon={<SendOutlined />} onClick={() => setOpen(true)}>发送消息</Button>
            </div>}
            <DataState loading={loading} error={error} empty={!data.length} onRetry={reload}
              emptyText="暂无消息">
              {data.map(item =>
                <button type="button" className="message-list-item" key={item.id} onClick={() => void openNotification(item)}>
                  <Badge dot={!item.readAt} offset={[-3, 4]}>
                    <span className="message-list-icon"><NotificationOutlined /></span>
                  </Badge>
                  <span className="message-list-main">
                    <span className="message-list-title">
                      <Typography.Text strong={!item.readAt}>{item.title}</Typography.Text>
                      {(item.eventType === 'BROADCAST_MESSAGE' || item.eventType === 'DIRECT_MESSAGE') &&
                        <Typography.Text type="secondary">管理消息</Typography.Text>}
                      <time dateTime={item.createdAt}>{dayjs(item.createdAt).format('YYYY-MM-DD HH:mm')}</time>
                    </span>
                    <Typography.Text type="secondary" ellipsis>{item.content}</Typography.Text>
                  </span>
                </button>)}
            </DataState>
          </>,
        },
        { key: 'feedback', label: '反馈', children: <FeedbackPanel /> },
      ]} />
    </Card>
    <Modal title="发送消息" open={open} width={760} confirmLoading={sending} onOk={() => void send()}
      okButtonProps={{ disabled: imageUploading }} okText="发送" cancelText="取消" onCancel={() => setOpen(false)} destroyOnHidden>
      <Form form={form} layout="vertical">
        <Form.Item label="发送范围">
          <Radio.Group value={broadcast} onChange={(event) => setBroadcast(event.target.value)}>
            <Radio.Button value>广播给全部成员</Radio.Button>
            <Radio.Button value={false}>单独发送</Radio.Button>
          </Radio.Group>
        </Form.Item>
        {!broadcast && <Form.Item name="targetUserId" label="接收成员" rules={[{ required: true, message: '请选择接收成员' }]}>
          <Select showSearch optionFilterProp="label" placeholder="搜索并选择成员"
            options={members.map((member) => ({
              value: member.id, label: `${member.displayName} · ${member.permissionGroupName}`,
            }))} />
        </Form.Item>}
        <Form.Item name="title" label="消息标题" rules={[{ required: true }, { max: 100 }]}>
          <Input placeholder="请输入消息标题" />
        </Form.Item>
        <Form.Item label="消息正文" required
          extra="消息同时推送到收件人的企业微信（未绑定的成员只收站内信）。企业微信不支持图片，正文里的图片会显示成占位，收件人点「查看详情」回站内看完整内容。">
          <RichTextEditor value={contentHtml} onChange={setContentHtml} onUploadingChange={setImageUploading} />
        </Form.Item>
      </Form>
    </Modal>
  </>
}
