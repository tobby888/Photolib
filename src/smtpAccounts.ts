/**
 * 后台动态多 SMTP 发信邮箱的类型与纯函数。
 * 不依赖 React 和请求层，node 单测直接测（tests/smtpAccounts.test.ts）。
 */

export const MAX_CC_ADDRESSES = 20

export type SmtpSecurity = 'SSL' | 'STARTTLS' | 'NONE'

export interface SmtpAccount {
  id: number
  name: string
  host: string
  port: number
  username: string
  /** 单独填写的发件地址；为空时使用 username。 */
  fromAddress?: string | null
  /** 实际写入 From 头和 SMTP MAIL FROM 的发件地址。 */
  sender: string
  fromName?: string | null
  /** 回信地址（Reply-To）；为空时不额外设置。 */
  replyTo?: string | null
  /** 默认抄送地址列表（Cc）。 */
  ccAddresses?: string[] | null
  security: SmtpSecurity
  enabled: boolean
  sortOrder: number
  passwordEncrypted: boolean
  lastSuccessAt?: string | null
  lastFailureAt?: string | null
  lastError?: string | null
  updatedAt?: string | null
}

export interface SmtpEnvFallback {
  host: string
  port: number
  username: string
  sender: string
  security: SmtpSecurity
}

export interface SmtpOverview {
  accounts: SmtpAccount[]
  envFallback?: SmtpEnvFallback | null
  encrypting: boolean
}

export interface SmtpAccountPayload {
  name: string
  host: string
  port: number
  username: string
  password?: string
  fromAddress?: string
  fromName?: string
  replyTo?: string
  ccAddresses?: string[]
  security: SmtpSecurity
  enabled: boolean
}

export const SECURITY_LABELS: Record<SmtpSecurity, string> = {
  SSL: 'SSL / TLS（推荐，常用于 465）',
  STARTTLS: 'STARTTLS（常用于 587）',
  NONE: '明文（不推荐，仅限内网中继）',
}

export const SECURITY_SHORT_LABELS: Record<SmtpSecurity, string> = {
  SSL: 'SSL',
  STARTTLS: 'STARTTLS',
  NONE: '明文',
}

export function defaultPortForSecurity(security: SmtpSecurity): number {
  if (security === 'SSL') return 465
  if (security === 'STARTTLS') return 587
  return 25
}

/** 切换加密方式时，若端口仍是原加密方式的默认端口，则自动切到新的默认端口。 */
export function portAfterSecurityChange(currentPort: number | undefined, prev: SmtpSecurity, next: SmtpSecurity): number {
  if (!currentPort || currentPort === defaultPortForSecurity(prev)) {
    return defaultPortForSecurity(next)
  }
  return currentPort
}

/** 将第 index 项上下移动 delta 位，返回重排后的 ID 列表；越界返回 null。 */
export function moveAccountIds(accounts: Pick<SmtpAccount, 'id'>[], index: number, delta: -1 | 1): number[] | null {
  const target = index + delta
  if (index < 0 || index >= accounts.length || target < 0 || target >= accounts.length) return null
  const ids = accounts.map(item => item.id)
  const [moved] = ids.splice(index, 1)
  ids.splice(target, 0, moved)
  return ids
}

/** 判断值看起来是否像邮箱地址（粗略用于表单提醒，最终校验在服务端）。 */
export function looksLikeEmail(value?: string | null): boolean {
  const text = (value ?? '').trim()
  const at = text.indexOf('@')
  return at > 0 && at < text.length - 1 && !/\s/.test(text)
}

/** 当 SMTP 登录名不是邮箱地址（如 SendGrid 的 apikey、SES 的 IAM 账号）且未填发件地址时提醒填写。 */
export function needsSeparateFromAddress(username?: string | null, fromAddress?: string | null): boolean {
  const user = (username ?? '').trim()
  const from = (fromAddress ?? '').trim()
  return user.length > 0 && !looksLikeEmail(user) && from.length === 0
}

/** 拆分粘贴进来的多邮箱文本、去空白并按大小写不敏感去重，保留首次出现的顺序。 */
export function normalizeCcAddresses(values?: readonly string[] | null): string[] {
  if (!values || values.length === 0) return []
  const result: string[] = []
  const seen = new Set<string>()
  for (const item of values) {
    for (const part of item.split(/[,，;；\s]+/)) {
      const email = part.trim()
      if (!email) continue
      const key = email.toLowerCase()
      if (seen.has(key)) continue
      seen.add(key)
      result.push(email)
    }
  }
  return result
}

/** 校验多个抄送地址；通过返回 null，否则返回提示文案。 */
export function validateCcAddresses(values?: readonly string[] | null): string | null {
  const normalized = normalizeCcAddresses(values)
  const invalid = normalized.find(email => email.length > 255 || !looksLikeEmail(email))
  if (invalid) return `抄送地址格式不正确：${invalid}`
  if (normalized.length > MAX_CC_ADDRESSES) return `最多配置 ${MAX_CC_ADDRESSES} 个抄送地址`
  return null
}

export type SmtpHealthKind = 'disabled' | 'healthy' | 'failed' | 'idle'

/** 根据启用状态与最近成功 / 失败时间计算发信邮箱当前状态。 */
export function accountHealth(account: Pick<SmtpAccount, 'enabled' | 'lastSuccessAt' | 'lastFailureAt'>): SmtpHealthKind {
  if (!account.enabled) return 'disabled'
  if (!account.lastSuccessAt && !account.lastFailureAt) return 'idle'
  if (account.lastFailureAt && (!account.lastSuccessAt || account.lastFailureAt >= account.lastSuccessAt)) {
    return 'failed'
  }
  return 'healthy'
}
