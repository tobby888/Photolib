// 开放项目上传页的纯函数：学号格式、身份状态、工时申报的前置条件。
// 不引任何运行时模块，node --test 可以直接测。
/**
 * 学号的规范形式，与后端 `RecruitmentStudentId.normalize(...).value()` 和统一认证中心
 * （PhotolibIdp `canonicalStudentID`）同一条规则：NFKC（全角转半角）、去掉全部空白、转大写。
 */
export function normalizeStudentId(input: string): string {
  return input.normalize('NFKC').replace(/[\s\p{Cf}]/gu, '').toUpperCase()
}

const STUDENT_ID_FORMAT = /^[A-Z0-9_-]{2,64}$/

/** 填写学号时的提示；格式没问题返回 `null`。最终仍以统一认证中心的校验为准（含唯一性）。 */
export function studentIdProblem(input: string | null | undefined): string | null {
  const value = normalizeStudentId(input ?? '')
  if (!value) return '请填写学号'
  if (!STUDENT_ID_FORMAT.test(value)) return '学号只能包含字母、数字、下划线或连字符，移除空白后长度须为 2 至 64 位'
  return null
}

/** 页面打开时本人的身份状态，决定显示「学号表单」「错误」还是直接进入上传。 */
export type IdentityState = 'loading' | 'ready' | 'needs-student-id' | 'unavailable'

export function identityState(me: {
  studentId?: string | null; needsStudentId?: boolean; studentIdProblem?: string | null
} | null | undefined): IdentityState {
  if (!me) return 'loading'
  if (me.studentId) return 'ready'
  if (me.needsStudentId) return 'needs-student-id'
  return 'unavailable'
}

/**
 * 申报工时前要先在这个选题交过图：本页刚传完的，或者「我在这个选题传的图」里已经有的。
 * 后端会按同一条规则再判一次（`OpenProjectUploadService.requireHandedInPhotos`）。
 */
export function canDeclareWorklog(handedInThisVisit: number, ownPhotoTotal: number): boolean {
  return handedInThisVisit > 0 || ownPhotoTotal > 0
}

/** 开放项目上传本次是否按公共照片上传：选题仅收公共照片时固定为 true，否则看用户勾选。 */
export function effectiveOpenPublicPhoto(
  projectPublicOnly: boolean | null | undefined,
  asPublicPhoto: boolean,
): boolean {
  return Boolean(projectPublicOnly || asPublicPhoto)
}

/**
 * 开放项目能否申报工时：仅收公共照片的选题不接受申报；普通选题里必须以本人身份交过图
 * （公共照片不计入工时前置条件）。
 */
export function canDeclareOpenWorklog(
  projectPublicOnly: boolean | null | undefined,
  personalHandedInThisVisit: number,
  hasPersonalPhotos: boolean,
): boolean {
  if (projectPublicOnly) return false
  return personalHandedInThisVisit > 0 || hasPersonalPhotos
}
