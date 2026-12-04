/**
 * 管理员面板 · OSS 文件核对 · 迁移学号修正的纯函数：学号校验、通讯录匹配、分批。
 *
 * 从旧系统迁移来的图片，找不到上传人时学号被写成 `legacy-photo-<旧 id>`
 * （`scripts/migrate_photowarehouse.py`）。工资计算按学号归并成员，这些图就各算一个「人」。
 * 不依赖 React 和请求层，`tests/legacyStudentId.test.ts` 直接核对；真正的校验仍在服务端
 * （`LegacyStudentIdService`）。
 */
import type { DedupedMember } from './types'

export const LEGACY_STUDENT_ID_PREFIX = 'legacy-photo'
export const MAX_STUDENT_ID_LENGTH = 64
export const MAX_NAME_LENGTH = 100
/** 后端一次最多改多少张；更多时前端分批发。 */
export const REASSIGN_BATCH_SIZE = 200

export const isLegacyStudentId = (value: string | null | undefined) =>
  !!value && value.trim().toLowerCase().startsWith(LEGACY_STUDENT_ID_PREFIX)

/** 手填学号的校验；合法时返回 null。 */
export function validateStudentId(value: string | null | undefined): string | null {
  const studentId = value?.trim() ?? ''
  if (!studentId) return '请填写学号'
  if (studentId.length > MAX_STUDENT_ID_LENGTH) return `学号不能超过 ${MAX_STUDENT_ID_LENGTH} 个字符`
  if (isLegacyStudentId(studentId)) return `新学号不能再以 ${LEGACY_STUDENT_ID_PREFIX} 开头`
  return null
}

/** 手填的姓名（可空）的校验；合法时返回 null。 */
export function validateName(value: string | null | undefined): string | null {
  return (value?.trim().length ?? 0) > MAX_NAME_LENGTH ? `姓名不能超过 ${MAX_NAME_LENGTH} 个字符` : null
}

/** 手填的学号正好是通讯录里某个人：提示一下，方便顺手把姓名也改对。 */
export function contactByStudentId(
  studentId: string | null | undefined, contacts: readonly DedupedMember[],
): DedupedMember | undefined {
  const key = studentId?.trim()
  return key ? contacts.find(contact => contact.studentId.trim() === key) : undefined
}

/**
 * 按姓名推荐通讯录成员：选中的图片拍摄者姓名都一样、通讯录里也恰好只有一个人叫这个名字时才推荐，
 * 同名的有好几个就不猜。
 */
export function suggestContact(
  names: readonly (string | null | undefined)[], contacts: readonly DedupedMember[],
): DedupedMember | undefined {
  const distinct = [...new Set(names.map(name => name?.trim() ?? ''))]
  if (distinct.length !== 1 || !distinct[0]) return undefined
  const matches = contacts.filter(contact => contact.name.trim() === distinct[0])
  return matches.length === 1 ? matches[0] : undefined
}

/** 通讯录下拉框的选项：「姓名 · 学号（校区）」，按姓名或学号都搜得到。 */
export function contactOptions(contacts: readonly DedupedMember[]) {
  return contacts.map(contact => ({
    value: contact.id,
    label: `${contact.name} · ${contact.studentId}`
      + (contact.campusNames.length ? `（${contact.campusNames.join('、')}）` : ''),
  }))
}

export function chunk<T>(items: readonly T[], size = REASSIGN_BATCH_SIZE): T[][] {
  const batches: T[][] = []
  for (let index = 0; index < items.length; index += size) batches.push(items.slice(index, index + size))
  return batches
}

/** 「迁移学号修正」页签在地址栏里的值（`?tab=legacy-student-ids`）。 */
export const LEGACY_TAB = 'legacy-student-ids'
