import { ADMIN_PAGES, adminPath } from './adminNav.ts'
import { hasAnyPermission, hasPermission } from './permissions.ts'
import type { User } from './types'

export type SearchMode = 'all' | 'commands' | 'pages'
export type DialogCommand = 'upload' | 'createProject' | 'createRequest' | 'submitWorklog' | 'createCampus'
  | 'photoFilters' | 'avatarSettings' | 'photoKeys' | 'createFeedback' | 'sendMessage' | 'exportWorklog'
  | 'createSurvey' | 'publishFeatured' | 'createRecruitment' | 'editDocs' | 'uploadTeaching' | 'renameCategory'
  | 'createGroup' | 'createSmtp' | 'editDashboard' | 'refreshDashboard' | 'theme' | 'quickAccess'
  | 'settlementMail' | 'exportMail'
export interface Destination {
  label: string
  key: string
  group: string
  aliases?: string
  dialog?: DialogCommand
  button?: string
  openButton?: boolean
}

const synonyms: Record<string, string> = {
  '/': '首页 工作区 home', '/photos': '图库 相册 照片 gallery', '/favorites': '星标 喜欢 收藏夹',
  '/notifications': '通知 站内信', '/directory': '联系人', '/worklogs': '工作量',
  '/my-worklogs': '我的申报 我的学号 工时查询 工时明细 外部上传链接 申报记录 审核状态 我审核的 我批准过 我退回过',
  '/admin': '后台 管理员面板 概览 仪表盘 运行状态', '/admin/users': '用户 成员 帐号 账号 账号管理 同步',
  '/admin/audit-logs': '审计 记录', '/admin/permissions': '角色 权限组',
  '/admin/two-factor': '双重认证 MFA 2FA', '/admin/backups': '数据库 恢复',
  '/admin/branding': '图标 logo', '/admin/site': '登录页 页脚 占位图',
  '/admin/oss-consistency': '存储 对账', '/admin/performance': '耗时 监控',
}

// 工作区页面由已过滤的侧栏提供。命令还要检查页面内的操作权限。
export function searchCatalog(user: User | null, workspace: Destination[], inAdmin: boolean) {
  const admin = user?.permissionGroupCode === 'ADMIN'
  const management: Destination[] = admin ? ADMIN_PAGES.map(item => ({
    key: adminPath(item.key), label: item.label, group: '后台 · ' + item.group,
  })) : []
  const visible = new Set(workspace.map(page => page.key))
  const pages: Destination[] = [...workspace]
  const page = (key: string, label: string, group: string, aliases = '') => {
    const destination = { key, label, group, aliases }
    if (key.startsWith('/admin')) management.push(destination)
    else pages.push(destination)
  }
  const actions: Destination[] = []
  if (visible.has('/photos') && hasPermission(user, 'PHOTO_UPLOAD')) {
    actions.push({ key: '/photos', dialog: 'upload', label: '上传图片', group: '图片库', aliases: '单张 上传照片 传图 upload' })
  }
  if (hasPermission(user, 'PHOTO_UPLOAD')) {
    actions.push({ key: '/photos/batch-upload', label: '批量上传', group: '图片库', aliases: '多图 批量传图 batch' })
  }
  if (hasAnyPermission(user, 'PHOTO_UPLOAD', 'REQUEST_PHOTO_MANAGE')) page('/photos/batch-upload', '批量上传', '图片库', '上传队列')
  if (visible.has('/projects') && hasPermission(user, 'PROJECT_CREATE')) {
    actions.push({ key: '/projects', dialog: 'createProject', label: '新建项目', group: '选题项目', aliases: '新建选题 创建项目' })
  }
  if (visible.has('/requests') && hasPermission(user, 'REQUEST_CREATE')) {
    actions.push({ key: '/requests', dialog: 'createRequest', label: '新建需求', group: '图片需求', aliases: '发布需求 创建需求' })
  }
  if (visible.has('/worklogs') && hasPermission(user, 'WORKLOG_SUBMIT')) {
    actions.push({ key: '/worklogs', dialog: 'submitWorklog', label: '填报工时', group: '工时记录', aliases: '登记工时 提交工时 报工时' })
  }
  const adminActions: Destination[] = []
  const command = (key: string, dialog: DialogCommand, label: string, group: string, aliases = '') => {
    const list = key.startsWith('/admin') ? adminActions : actions
    list.push({ key, dialog, label, group, aliases })
  }
  if (visible.has('/photos') && hasPermission(user, 'PHOTO_VIEW')) {
    command('/photos', 'photoFilters', '更多筛选', '图片库', '筛选图片 标签 拍摄者 日期 高级搜索')
    page('/photos?status=ARCHIVED', '已归档图片', '图片库', '归档 照片')
    page('/photos?status=PROCESSING', '处理中的图片', '图片库')
    page('/photos?adopted=yes', '已被引用的图片', '图片库', '采用 被引')
    page('/photos?adopted=no', '未被引用的图片', '图片库', '未采用 未被引')
    page('/photos?inProject=no', '未加入选题的图片', '图片库', '未归类 独立图片')
    page('/photos?inProject=yes', '选题中的图片', '图片库', '已入选题')
  }
  if (visible.has('/notifications')) {
    page('/notifications?tab=feedback', '意见反馈', '消息中心', '问题建议 工单')
    command('/notifications?tab=feedback', 'createFeedback', '我要反馈', '消息中心', '提交反馈 建议 问题 工单')
    if (hasPermission(user, 'MESSAGE_SEND')) command('/notifications', 'sendMessage', '发送消息', '消息中心', '广播 私信 站内信')
  }
  if (visible.has('/projects')) {
    page('/projects?status=ACTIVE', '进行中的选题', '选题项目')
    page('/projects?status=COMPLETED', '已完成的选题', '选题项目')
    if (hasPermission(user, 'PROJECT_CREATE')) page('/projects?status=DRAFT', '选题草稿', '选题项目')
  }
  if (visible.has('/requests')) {
    page('/requests?status=PUBLISHED', '待接单需求', '图片需求')
    page('/requests?status=ACCEPTED', '执行中需求', '图片需求')
    page('/requests?status=SUBMITTED', '待确认需求', '图片需求')
    page('/requests?status=COMPLETED', '已完成需求', '图片需求')
  }
  if (visible.has('/statistics')) {
    page('/statistics?tab=members', '成员核算', '数据统计')
    page('/statistics?tab=adoptions', '被引分析', '数据统计')
    page('/statistics?tab=analysis', '工时分析', '数据统计')
    if (hasPermission(user, 'SALARY_CALCULATE')) page('/statistics?tab=salary', '工资计算', '数据统计')
    if (hasPermission(user, 'SETTLEMENT_MAIL_SEND')) command('/statistics', 'settlementMail', '发送清算单', '数据统计')
    if (hasPermission(user, 'STATISTICS_EXPORT_MAIL_SEND')) command('/statistics', 'exportMail', '发送导出信息', '数据统计')
  }
  if (visible.has('/documents')) {
    page('/documents/files', '共享文件', '文档中心', '文件中心 附件')
    if (hasAnyPermission(user, 'DOC_MANAGE', 'DOC_PUBLISH')) command('/documents', 'editDocs', '编辑文档', '文档中心', '编写')
  }
  if (visible.has('/worklogs') && hasPermission(user, 'WORKLOG_EXPORT')) command('/worklogs', 'exportWorklog', '导出工时', '工时记录')
  if (visible.has('/teaching') && hasPermission(user, 'TEACHING_MANAGE')) {
    command('/teaching', 'uploadTeaching', '上传资料', '教学资料', '上传教学资料')
    command('/teaching', 'renameCategory', '重命名分类', '教学资料')
  }
  if (visible.has('/featured') && hasPermission(user, 'FEATURED_MANAGE')) command('/featured', 'publishFeatured', '发布精选', '好图精选', '发起征集')
  if (visible.has('/recruitments') && (admin || hasPermission(user, 'RECRUITMENT_PUBLISH'))) command('/recruitments', 'createRecruitment', '发起招募', '成员招募', '新建招募')
  if (visible.has('/surveys')) {
    if (hasPermission(user, 'SURVEY_ACCESS')) page('/surveys?tab=mine', '发给我的问卷', '问卷', '填写问卷')
    if (hasAnyPermission(user, 'SURVEY_CREATE', 'SURVEY_RESULT_VIEW')) page('/surveys?tab=manage', '问卷管理', '问卷', '问卷结果')
    if (hasPermission(user, 'SURVEY_CREATE')) command('/surveys', 'createSurvey', '新建问卷', '问卷', '创建问卷')
  }
  if (user) {
    command('/', 'theme', '更换主题色', '个性化', '配色 外观 颜色 设置 主题色')
    command('/', 'quickAccess', '管理快捷入口', '个性化', '自定义 快捷页面 快捷指令 收藏按钮')
    command('/', 'avatarSettings', '更换个人头像', '个人设置', '个人头像')
    command('/', 'photoKeys', '设置图片快捷键', '个人设置', '键盘快捷键')
  }
  if (admin) {
    command('/admin/campuses', 'createCampus', '新建校区', '校区管理', '创建校区 添加校区')
    command('/admin', 'editDashboard', '编辑面板', '数据面板', '自定义 布局 小面板')
    command('/admin', 'refreshDashboard', '刷新数据面板', '数据面板', '刷新')
    command('/admin/permissions', 'createGroup', '新增权限组', '权限管理', '创建权限组 新建权限组')
    command('/admin/mail-template', 'createSmtp', '添加发信邮箱', '邮件模板', 'SMTP 配置邮箱')
    page('/admin/mail-template?tab=smtp', '发信邮箱', '邮件模板', 'SMTP')
    page('/admin/mail-template?tab=layout', '公共模板', '邮件模板', '邮件版式')
    page('/admin/mail-template?tab=content', '邮件内容', '邮件模板', '工时申报 审核 清算单 统计导出')
    page('/admin/performance?tab=live', '实时调用', '性能分析')
    page('/admin/performance?tab=weekly', '一周分位数', '性能分析', 'P50 P95 P99')
    page('/admin/performance?tab=snapshot', '性能快照', '性能分析', '快照记录')
  }
  return {
    commands: inAdmin ? [...adminActions, ...actions] : [...actions, ...adminActions],
    pages: inAdmin ? [...management, ...pages] : [...pages, ...management],
  }
}

export function parseSearch(value: string) {
  const text = value.trim()
  const mode: SearchMode = /^[>＞]/.test(text) ? 'commands' : /^[@＠]/.test(text) ? 'pages' : 'all'
  return { mode, term: mode === 'all' ? text : text.slice(1).trim() }
}

export function matchDestinations(items: Destination[], term: string) {
  const words = term.toLowerCase().split(/\s+/)
  const rank = (item: Destination) => {
    const label = item.label.toLowerCase()
    const other = [item.aliases, synonyms[item.key], item.key, item.group].join(' ').toLowerCase()
    return words.reduce((sum, word) => sum + (label === word ? 0 : label.startsWith(word) ? 1
      : label.includes(word) ? 2 : other.includes(word) ? 3 : Infinity), 0)
  }
  return items.filter(item => Number.isFinite(rank(item))).sort((a, b) => rank(a) - rank(b))
}
