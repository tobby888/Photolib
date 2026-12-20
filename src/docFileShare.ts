import type { DocAudienceOptions, DocFileShare, DocFileTicket } from './types'

type ShareUser = DocAudienceOptions['users'][number]

export interface ShareSelection {
  groupIds: string[]
  userIds: string[]
  excludedUserIds: string[]
}

export function shareSelection(share: DocFileShare): ShareSelection {
  return {
    groupIds: share.readerGroupIds.map(String),
    userIds: share.readerUserIds.map(String),
    excludedUserIds: share.readerGroupIds.length ? share.excludedUserIds.map(String) : [],
  }
}

// 已有密码不回填。留空保留原密码，只有取消勾选才移除。
export function sharePassword(enabled: boolean, input: string, hasPassword: boolean) {
  if (!enabled) return { password: null, removePassword: hasPassword }
  if (hasPassword && !input) return { password: null, removePassword: false }
  const password = input.trim()
  if (password.length < 6 || password.length > 64 || new TextEncoder().encode(password).length > 72) return null
  return { password, removePassword: false }
}

// 接口时间为北京时间，不随访问者的浏览器时区变化。
export function shareExpiryMs(expiresAt: string) {
  return Date.parse(`${expiresAt}+08:00`)
}

export function shareExpiryError(expiresAt: string | null, now = Date.now()) {
  if (expiresAt === null) return null
  if (!expiresAt) return '请选择过期时间'
  return shareExpiryMs(expiresAt) > now ? null : '过期时间必须晚于当前时间'
}

// 浏览器的单次定时器最长约 24.8 天。长有效期分段等待，标签页恢复时也重新核对。
export function onShareExpiry(deadline: number, expire: () => void) {
  let timer: number
  const check = () => {
    window.clearTimeout(timer)
    const remaining = deadline - Date.now()
    if (remaining <= 0) {
      document.removeEventListener('visibilitychange', check)
      expire()
    } else timer = window.setTimeout(check, Math.min(remaining, 2_147_483_647))
  }
  document.addEventListener('visibilitychange', check)
  check()
  return () => {
    window.clearTimeout(timer)
    document.removeEventListener('visibilitychange', check)
  }
}

export function filterShareUsers(users: ShareUser[], keyword: string, groups: string[]) {
  const needle = keyword.trim().toLowerCase()
  return users.filter(user =>
    (!groups.length || groups.includes(user.permissionGroupId ?? 'none'))
    && (!needle || user.displayName.toLowerCase().includes(needle) || user.username.toLowerCase().includes(needle)))
}

export function selectedShareUsers(value: ShareSelection, users: ShareUser[]) {
  const explicit = new Set(value.userIds)
  const excluded = new Set(value.excludedUserIds)
  return new Set(users.filter(user => !excluded.has(user.id) && (explicit.has(user.id)
    || value.groupIds.includes(user.permissionGroupId ?? ''))).map(user => user.id))
}

// 整组授权跟随组内人员变化。取消组内某人时单独排除，再勾选时恢复为随组授权。
export function setShareUsers(value: ShareSelection, users: ShareUser[], checked: boolean): ShareSelection {
  const explicit = new Set(value.userIds)
  const excluded = new Set(value.excludedUserIds)
  for (const user of users) {
    const inGroup = value.groupIds.includes(user.permissionGroupId ?? '')
    if (checked) {
      excluded.delete(user.id)
      if (!inGroup) explicit.add(user.id)
    } else {
      explicit.delete(user.id)
      if (inGroup) excluded.add(user.id)
    }
  }
  return { groupIds: value.groupIds, userIds: [...explicit], excludedUserIds: [...excluded] }
}

export function setShareGroups(value: ShareSelection, users: ShareUser[], groupIds: string[]): ShareSelection {
  const covered = new Set(users.filter(user => groupIds.includes(user.permissionGroupId ?? '')).map(user => user.id))
  return { ...value, groupIds, excludedUserIds: value.excludedUserIds.filter(id => covered.has(id)) }
}

// 每条链接独立记住凭证。服务端决定绝对过期时间，浏览或刷新页面都不会续期。
const key = (link: string) => `photolib_doc_file_session_${link}`

export function storeFileSession(link: string, session: DocFileTicket | null) {
  try {
    if (session) localStorage.setItem(key(link), JSON.stringify(session))
    else localStorage.removeItem(key(link))
  } catch { /* 禁用存储时仍可在当前页使用 */ }
}

export function readFileSession(link: string): DocFileTicket | null {
  try {
    const raw = localStorage.getItem(key(link))
    if (!raw) return null
    const session = JSON.parse(raw)
    if (typeof session?.token === 'string' && session.token && Number.isFinite(session.expiresAtMs)
      && session.expiresAtMs > Date.now()) return session
  } catch { /* 缓存损坏或不可用，重新验证 */ }
  storeFileSession(link, null)
  return null
}

export function fileSessionHeaders(session?: DocFileTicket | null) {
  return session ? { 'X-File-Session': session.token } : undefined
}

/** 让浏览器直接取签名附件，不把大文件读进页面内存。 */
export function startBrowserDownload(url: string) {
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.rel = 'noopener'
  anchor.style.display = 'none'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
}
