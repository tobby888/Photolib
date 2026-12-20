import type { DocFileTicket } from './types'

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
