/**
 * 管理员面板的页面清单。
 *
 * 以前这些功能是「系统管理」里的一排页签（`/admin?tab=users`），现在每项各占一页
 * （`/admin/users`），数据面板在 `/admin`。清单放在这里而不是外壳组件里，是为了
 * 让 node 单测能直接核对：侧栏、路由和旧链接的改写用的是同一份 key。
 *
 * 不依赖 React 和请求层；图标由 `AdminShell` 按 key 配。
 */

export interface AdminSection {
  /** 地址里的那一段：`/admin/<key>`。数据面板的 key 为空串，地址就是 `/admin`。 */
  key: string
  label: string
  /** 侧栏分组。 */
  group: AdminSectionGroup
  description: string
}

export type AdminSectionGroup = '概览' | '站点外观' | '成员与权限' | '安全与运维'

export const ADMIN_SECTIONS: readonly AdminSection[] = [
  { key: '', label: '数据面板', group: '概览', description: '注册用户、系统流量、QPS 与运行状态，可自行增减小面板。' },
  { key: 'branding', label: '面板品牌', group: '站点外观', description: '品牌名称、Slogan、图标与定时图标。' },
  { key: 'site', label: '页面定制', group: '站点外观', description: '登录页文案、全站页脚与缺图占位图。' },
  { key: 'mail-template', label: '邮件模板', group: '站点外观', description: '管理发信邮箱（支持多邮箱按顺序故障顺延）、公共邮件版式，以及工时通知与清算单的主题和正文。' },
  { key: 'users', label: '成员列表', group: '成员与权限', description: '查看统一认证中心同步的成员。' },
  { key: 'registration-codes', label: '注册码', group: '成员与权限', description: '注册码已迁至统一认证中心。' },
  { key: 'registration-review', label: '注册审核', group: '成员与权限', description: '注册审核已迁至统一认证中心。' },
  { key: 'permissions', label: '权限管理', group: '成员与权限', description: '权限组、数据范围与图库可见范围。' },
  { key: 'campuses', label: '校区管理', group: '成员与权限', description: '校区资源与启用状态。' },
  { key: 'two-factor', label: '两步验证', group: '安全与运维', description: '全站两步验证开关与各组策略。' },
  { key: 'audit-logs', label: '操作日志', group: '安全与运维', description: '查询与导出写操作审计记录。' },
  { key: 'backups', label: '数据备份', group: '安全与运维', description: '数据库备份、导入与回滚。' },
  { key: 'performance', label: '性能分析', group: '安全与运维', description: '各功能调用耗时、一周 P50～P99、缩略图处理耗时，以及可导出 CSV 的性能快照。' },
  { key: 'upload-limits', label: '上传限额', group: '安全与运维', description: '各类上传的大小与数量上限。' },
  { key: 'eci', label: 'ECI 调度', group: '安全与运维', description: '查看图片处理积压和云端实例，暂停或恢复调度，手动释放实例。' },
  { key: 'oss-consistency', label: 'OSS 文件核对', group: '安全与运维', description: '核对图库记录与对象存储中的实际文件；核对结果持久缓存，复查间隔内不重复发起计费的 HEAD 请求。另可修正迁移图片的占位学号（legacy-photo）。' },
]

// 旧通知与书签仍能打开迁移说明，站内菜单、搜索和快捷入口只列出本地页面。
export const ADMIN_PAGES = ADMIN_SECTIONS.filter(item => !['registration-codes', 'registration-review'].includes(item.key))

export const ADMIN_GROUPS: readonly AdminSectionGroup[] = ['概览', '站点外观', '成员与权限', '安全与运维']

export const adminPath = (key: string) => key ? `/admin/${key}` : '/admin'

/** 当前地址对应哪一项；认不出的子路径返回 undefined（交给 404）。 */
export function adminSectionOf(pathname: string): AdminSection | undefined {
  const match = /^\/admin(?:\/([^/]+))?\/?$/.exec(pathname)
  if (!match) return undefined
  return ADMIN_SECTIONS.find(section => section.key === (match[1] ?? ''))
}

/**
 * 旧地址 `/admin?tab=<key>` 改写到新页面。站内信里存着的「有新的注册申请待审核」
 * 还指向 `/admin?tab=registration-review`，已经发出去的那些不能因为改版就失效。
 * 不是旧地址（或 tab 认不出）时返回 null，照常显示数据面板。
 */
export function legacyAdminRedirect(pathname: string, search: string): string | null {
  if (pathname !== '/admin' && pathname !== '/admin/') return null
  const tab = new URLSearchParams(search).get('tab')
  if (!tab) return null
  // 旧面板的默认页签是「面板品牌」，老书签里的 ?tab=branding 也落到那一页。
  const section = ADMIN_SECTIONS.find(item => item.key && item.key === tab)
  return section ? adminPath(section.key) : null
}
