import { Alert, Button, Divider, Empty, List, Typography } from 'antd'
import dayjs from 'dayjs'
import type { Notification } from './types'

interface NotificationPanelProps {
  notifications: Notification[] | null
  listFailed: boolean
  marking: boolean
  markFailed: boolean
  onRetry: () => void
  unreadCount: number
  onOpen: (item: Notification) => void
  onMarkAllRead: () => void
  onViewAll: () => void
}

/**
 * Content of the bell popover. Kept in its own lazily loaded module: `List` drags in Pagination,
 * Select and Input, which is a sizeable part of the UI kit for a panel most sessions never open.
 */
export default function NotificationPanel({
  notifications, unreadCount, onOpen, onMarkAllRead, onViewAll,
  listFailed, onRetry, marking, markFailed,
}: NotificationPanelProps) {
  return <div className="notification-panel">
    <div className="notification-head">
      <Typography.Text strong>消息通知</Typography.Text>
      <Button type="link" size="small" loading={marking}
        disabled={!notifications || (!unreadCount && !notifications.some(item => !item.readAt))} onClick={onMarkAllRead}>
        全部已读
      </Button>
    </div>
    <Divider />
    {listFailed && <Alert type="warning" showIcon
      title={notifications?.length ? '未能刷新，以下为上次加载的消息' : '消息暂时无法加载'}
      action={<Button size="small" onClick={onRetry}>重新加载</Button>} />}
    {markFailed && <Alert type="error" showIcon title="未能标为全部已读，请重试" />}
    {!listFailed && notifications?.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无消息" />}
    {!!notifications?.length &&
      <List dataSource={notifications} renderItem={(item) =>
        <List.Item className={`notification-item ${item.readAt ? '' : 'unread'}`}
          role="button" tabIndex={0} onKeyDown={event => {
            if (event.key === 'Enter' || event.key === ' ') {
              event.preventDefault()
              onOpen(item)
            }
          }}
          onClick={() => onOpen(item)}>
          <div className="notification-dot" />
          <div>
            <Typography.Text strong={!item.readAt}>{item.title}</Typography.Text>
            {item.content && <Typography.Paragraph ellipsis={{ rows: 2 }}>{item.content}</Typography.Paragraph>}
            <Typography.Text type="secondary">{dayjs(item.createdAt).format('MM-DD HH:mm')}</Typography.Text>
          </div>
        </List.Item>} />}
    <Button block type="link" onClick={onViewAll}>
      查看全部消息
    </Button>
  </div>
}
