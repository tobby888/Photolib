import {
  ClockCircleOutlined, EnvironmentOutlined, MailOutlined, PhoneOutlined, SafetyCertificateOutlined, UserOutlined,
} from '@ant-design/icons'
import { Card, Tag, Typography } from 'antd'
import type { ReactNode } from 'react'
import { creatorDetailItems, creatorHeading, type CreatorDetailKey } from './creatorProfile'
import type { CreatorProfile } from './types'
import UserAvatar from './UserAvatar'

const FIELD_ICONS: Record<CreatorDetailKey, ReactNode> = {
  username: <UserOutlined />,
  group: <SafetyCertificateOutlined />,
  campuses: <EnvironmentOutlined />,
  phone: <PhoneOutlined />,
  email: <MailOutlined />,
  createdAt: <ClockCircleOutlined />,
}

/**
 * 选题详情、需求详情上的「创建人」卡片。资料由后端 {@code CreatorProfileService} 给出，
 * 对所有能打开详情的人都一样。旧后端没有 `creator` 字段时整块不渲染。
 *
 * 布局用独立卡片头部 + 自适应 CSS Grid `<dl>`，不用 `<Space wrap>` 包 `<Descriptions>`：
 * `Space` 是 `inline-flex`，里面的 `Descriptions` 表格没有占满宽度，叠加 `word-break: break-all`
 * 会把每列压成极窄的竖条或挤到头像下方，无法阅读。
 */
export default function CreatorCard({ creator, createdAt, title = '创建人' }: {
  creator?: CreatorProfile | null
  createdAt?: string | null
  title?: string
}) {
  if (!creator) return null
  const heading = creatorHeading(creator)
  const items = creatorDetailItems(creator, createdAt)
  const roleName = !creator.deleted ? creator.permissionGroupName?.trim() : ''

  return <Card className={`creator-card${creator.deleted ? ' is-deleted' : ''}`}>
    <div className="creator-card-layout">
      <div className="creator-card-header">
        <UserAvatar
          size={52}
          className="creator-card-avatar"
          avatarUrl={creator.deleted ? null : creator.avatarUrl}
          label={heading}
        />
        <div className="creator-card-identity">
          <span className="creator-card-eyebrow">{title}</span>
          <div className="creator-card-title-row">
            <Typography.Title level={5} className="creator-card-name" type={creator.deleted ? 'secondary' : undefined}>
              {heading}
            </Typography.Title>
            {creator.deleted
              ? <Tag variant="filled" className="creator-card-role-tag">账号已删除</Tag>
              : roleName && <Tag color="blue" variant="filled" className="creator-card-role-tag">{roleName}</Tag>}
          </div>
        </div>
      </div>

      {!!items.length && (
        <dl className={`creator-card-grid${items.length === 1 ? ' is-single' : ''}`}>
          {items.map(item => (
            <div
              key={item.key}
              className={`creator-card-field creator-card-field-${item.key}${item.empty ? ' is-empty' : ''}`}
            >
              <dt className="creator-card-label">
                {FIELD_ICONS[item.key]}
                <span>{item.label}</span>
              </dt>
              <dd className="creator-card-value" title={item.empty ? undefined : item.value}>
                {item.href
                  ? <Typography.Link className="creator-card-link" href={item.href}>{item.value}</Typography.Link>
                  : item.value}
              </dd>
            </div>
          ))}
        </dl>
      )}
    </div>
  </Card>
}
