import { calculateActionColumnWidth } from './tableLayout.ts'

export const PERMISSION_GROUP_ACTION_MIN_WIDTH = calculateActionColumnWidth([[
  { label: '查看详情', icon: true },
  { label: '编辑权限', icon: true },
  { label: '删除', icon: true },
]])

export const AUTHORIZATION_ACTION_MIN_WIDTH = calculateActionColumnWidth([[
  { label: '保存授权', icon: true },
]])

export const DIRECTORY_ACTION_MIN_WIDTH = calculateActionColumnWidth([[
  { label: '编辑', icon: true },
  { label: '停用', icon: true },
  { label: '删除', icon: true },
]])

export const REQUEST_ACTION_MIN_WIDTH = calculateActionColumnWidth([
  [
    { label: '交付图片', icon: true },
    { label: '退回', icon: true },
    { label: '确认完成' },
    { label: '关闭' },
    { label: '删除', icon: true },
  ],
  [
    { label: '交付图片', icon: true },
    { label: '提交' },
  ],
])

// 审核表和紧凑列表共用一套按钮。修改和删除共用「更多」入口。
const worklogMore = { fixedWidth: 40 }
export const WORKLOG_OWNER_ACTION_MIN_WIDTH = calculateActionColumnWidth([[
  { label: '提交' },
  worklogMore,
]], { cellInlinePadding: 24 })

export const WORKLOG_REVIEW_ACTION_MIN_WIDTH = calculateActionColumnWidth([[
  { label: '批准', icon: true },
  { label: '退回', icon: true },
  worklogMore,
]], { cellInlinePadding: 24 })

// 列宽和切换阈值来自同一份尺寸。非审核人没有勾选列，操作也更少。
export const WORKLOG_COLUMNS = {
  member: 112, date: 108, source: 176, shooting: 108, retouching: 108, remark: 116, status: 84,
}
export const WORKLOG_CHECKBOX_WIDTH = 52

export function worklogTableMinWidth(reviewer: boolean) {
  const dataWidth = Object.values(WORKLOG_COLUMNS).reduce((sum, width) => sum + width, 0)
  return dataWidth + (reviewer ? WORKLOG_CHECKBOX_WIDTH + WORKLOG_REVIEW_ACTION_MIN_WIDTH : WORKLOG_OWNER_ACTION_MIN_WIDTH)
}
