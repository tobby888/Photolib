import { Card, Descriptions, Space, Typography } from 'antd'
import { creatorDetailItems, creatorHeading } from './creatorProfile'
import type { CreatorProfile } from './types'
import UserAvatar from './UserAvatar'

/**
 * 选题详情、需求详情上的「创建人」卡片。资料由后端 {@code CreatorProfileService} 给出，
 * 对所有能打开详情的人都一样。旧后端没有 `creator` 字段时整块不渲染。
 */
export default function CreatorCard({ creator, createdAt, title = '创建人' }: {
  creator?: CreatorProfile | null
  createdAt?: string | null
  title?: string
}) {
  if (!creator) return null
  const heading = creatorHeading(creator)
  return <Card className="creator-card" title={title}>
    <Space align="start" size={16} wrap>
      <UserAvatar size={48} avatarUrl={creator.deleted ? null : creator.avatarUrl} label={heading} />
      <div>
        <Typography.Title level={5} style={{ marginTop: 0 }} type={creator.deleted ? 'secondary' : undefined}>
          {heading}
        </Typography.Title>
        <Descriptions size="small" column={{ xs: 1, sm: 2, lg: 3 }} items={creatorDetailItems(creator, createdAt)
          .map(item => ({
            key: item.key,
            label: item.label,
            children: item.href ? <Typography.Link href={item.href}>{item.value}</Typography.Link> : item.value,
          }))} />
      </div>
    </Space>
  </Card>
}
