import type { CreatorProfile } from './types'

export type CreatorDetailKey = 'username' | 'group' | 'campuses' | 'phone' | 'email' | 'createdAt'

/** 创建人资料里的一行。`href` 有值时渲染成可点的链接（拨号、发邮件）；`empty` 表示该项未登记。 */
export interface CreatorDetailItem {
  key: CreatorDetailKey
  label: string
  value: string
  href?: string
  empty?: boolean
}

const EMPTY = '未填写'

/** 卡片标题行：姓名，没有姓名时退回账号；账号已删除时给出 id，免得只剩一个「已删除」不知道是谁。 */
export function creatorHeading(creator: CreatorProfile): string {
  if (creator.deleted) return `账号已删除（#${creator.id}）`
  return creator.displayName?.trim() || creator.username || `#${creator.id}`
}

/**
 * 详情行：账号、权限组、授权校区、手机、邮箱、创建时间。资料对所有能打开详情的人都一样（后端不再按通讯录权限裁剪），
 * 空着的字段显示「未填写」而不是整行消失，让人知道是没登记而不是看不到。
 */
export function creatorDetailItems(creator: CreatorProfile, createdAt?: string | null): CreatorDetailItem[] {
  const items: CreatorDetailItem[] = []
  if (!creator.deleted) {
    const username = creator.username?.trim()
    const group = creator.permissionGroupName?.trim()
    const phone = creator.phone?.trim()
    const email = creator.email?.trim()
    items.push(
      { key: 'username', label: '账号', value: username || EMPTY, empty: !username },
      { key: 'group', label: '权限组', value: group || EMPTY, empty: !group },
      { key: 'campuses', label: '授权校区', value: creator.campusNames?.length ? creator.campusNames.join('、') : '不限校区' },
      { key: 'phone', label: '手机', value: phone || EMPTY, href: phone ? `tel:${phone}` : undefined, empty: !phone },
      { key: 'email', label: '邮箱', value: email || EMPTY, href: email ? `mailto:${email}` : undefined, empty: !email },
    )
  }
  if (createdAt) items.push({ key: 'createdAt', label: '创建时间', value: formatCreatedAt(createdAt) })
  return items
}

/** 后端给的是不带时区的本地时间（Asia/Shanghai），只截到分钟，不做时区换算。 */
export function formatCreatedAt(value: string): string {
  const match = /^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})/.exec(value)
  return match ? `${match[1]} ${match[2]}` : value
}
