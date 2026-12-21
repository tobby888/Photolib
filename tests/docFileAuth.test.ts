import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { AxiosError, type InternalAxiosRequestConfig } from 'axios'
import { createServer } from 'vite'
import { fileSessionHeaders } from '../src/docFileShare.ts'

// 通过 Vite 加载读取 import.meta.env 的实际客户端。只替换网络层，保留鉴权、续期及错误转换。
const vite = await createServer({
  configFile: false, envFile: false, server: { middlewareMode: true, watch: null, hmr: false },
  optimizeDeps: { noDiscovery: true },
})
const { http, fileReaderApi } = await vite.ssrLoadModule('/src/api.ts') as typeof import('../src/api.ts')
after(() => vite.close())

const library = '/public/doc-files/item/preview'
const share = '/public/doc-file-shares/link'
const preview = { method: 'POST', url: library }
const ticket = { token: 'preview-only', expiresAtMs: 12345 }
const proof = fileSessionHeaders({ token: 'password-proof', expiresAtMs: 12345 })

function backend(token: string | null, respond: (request: InternalAxiosRequestConfig) => unknown) {
  const storage = new Map<string, string>()
  if (token) storage.set('photolib_access_token', token)
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: (key: string) => storage.get(key) ?? null,
    setItem: (key: string, value: string) => storage.set(key, value),
    removeItem: (key: string) => storage.delete(key),
  } })
  Object.assign(globalThis, { window: new EventTarget() })
  const calls: InternalAxiosRequestConfig[] = []
  http.defaults.adapter = async config => {
    calls.push(config)
    const result = respond(config)
    const status = typeof result === 'number' ? result : 200
    const code = status === 403 ? 'FORBIDDEN' : status === 401 ? 'UNAUTHORIZED' : 'REQUEST_FAILED'
    const data = status === 200 ? { code: 'OK', data: result } : { code, message: '拒绝访问' }
    const response = { config, status, statusText: '', headers: {}, data }
    if (status !== 200) throw new AxiosError('拒绝访问', undefined, config, undefined, response)
    return response
  }
  return calls
}

function expiredSession(before: unknown = 403, after: unknown = ticket) {
  return backend('old', request => {
    if (request.url === '/auth/refresh') return { accessToken: 'new' }
    const valid = request.headers.Authorization === 'Bearer new'
    if (request.url === '/auth/me') return valid ? { id: '1' } : 401
    return valid ? after : before
  })
}

test('文件库和分享预览遇到过期令牌，沿用 401 续期并用新令牌重新签票', async () => {
  for (const url of [library, `${share}/preview`]) {
    const calls = expiredSession()
    const headers = url === library ? undefined : proof
    assert.deepEqual(await fileReaderApi({ method: 'POST', url, headers }), ticket)
    assert.deepEqual(calls.map(c => c.url), [url, '/auth/me', '/auth/refresh', '/auth/me', url])
    assert.deepEqual(calls.filter(c => c.url === url).map(c => c.headers.Authorization), ['Bearer old', 'Bearer new'])
    assert.ok(calls.every(c => c.headers['X-File-Session'] === (c.url === url ? headers?.['X-File-Session'] : undefined)))
  }
})

test('成员分享返回 200 但隐藏文件时，恢复身份后重新读取', async () => {
  const file = { title: '内部资料' }
  const calls = expiredSession({ membersEnabled: true, file: null }, { membersEnabled: true, file })
  const result = await fileReaderApi<{ membersEnabled: boolean, file: typeof file | null }>(
    { url: share }, access => access.membersEnabled && !access.file)
  assert.deepEqual(result.file, file)
  assert.equal(calls.filter(c => c.url === share).length, 2)
})

test('文件列表只剩公开文件或空页时能恢复成员内容，续期失败仍能看公开文件', async () => {
  const url = '/public/doc-files'
  const guest = { items: [{ visibility: 'PUBLIC', canManage: false }] }
  const member = { items: [...guest.items, { visibility: 'MEMBERS', canManage: false }] }
  const list = () => fileReaderApi<typeof member>({ url },
    page => page.items.every(file => file.visibility === 'PUBLIC' && !file.canManage))
  for (const page of [guest, { items: [] }]) {
    expiredSession(page, member)
    assert.deepEqual(await list(), member)
  }
  const calls = backend('old', request => request.url === url ? guest : 401)
  assert.deepEqual(await list(), guest)
  assert.equal(calls.filter(c => c.url === url).length, 1)
  const own = backend('member', () => ({ items: [{ visibility: 'PUBLIC', canManage: true }] }))
  await list()
  assert.deepEqual(own.map(c => c.url), [url])
})

test('匿名公开文件、有效账号和密码会话成功后不再签票，也不尝试刷新', async () => {
  for (const token of [null, 'member']) {
    const calls = backend(token, () => ticket)
    await fileReaderApi(preview)
    await fileReaderApi({ method: 'POST', url: `${share}/preview`, headers: proof })
    assert.deepEqual(calls.map(c => c.url), [library, `${share}/preview`])
    assert.equal(calls[0].headers.Authorization, token ? 'Bearer member' : undefined)
    assert.equal(calls[1].headers['X-File-Session'], 'password-proof')
  }
})

test('名单外账号和未登录访客仍被拒绝，不重发签票请求', async () => {
  for (const token of [null, 'other']) {
    const calls = backend(token, request => request.url === '/auth/me' ? { id: '2' } : 403)
    await assert.rejects(fileReaderApi(preview), { code: 'FORBIDDEN', status: 403 })
    assert.deepEqual(calls.map(c => c.url), token ? [library, '/auth/me'] : [library])
  }
})

test('链接失效、限流或服务故障不触发续期或重复签票', async () => {
  for (const status of [404, 429, 500]) {
    const calls = backend('member', () => status)
    await assert.rejects(fileReaderApi(preview), { status })
    assert.deepEqual(calls.map(c => c.url), [library])
  }
})

test('续期失败不重复申请票据，续期后仍无权也只重试一次', async () => {
  for (const success of [false, true]) {
    const calls = backend('old', request => {
      if (request.url === '/auth/refresh') return success ? { accessToken: 'new' } : 401
      if (request.url === '/auth/me') return request.headers.Authorization === 'Bearer new' ? { id: '2' } : 401
      return 403
    })
    await assert.rejects(fileReaderApi(preview), { code: 'FORBIDDEN', status: 403 })
    assert.equal(calls.filter(c => c.url === library).length, success ? 2 : 1)
    assert.equal(calls.filter(c => c.url === '/auth/refresh').length, 1)
  }
})

test('续期期间关掉预览，不再签发票据', async () => {
  const controller = new AbortController()
  const calls = backend('old', request => {
    if (request.url === '/auth/refresh') {
      controller.abort()
      return { accessToken: 'new' }
    }
    return request.url === '/auth/me' ? 401 : 403
  })
  await assert.rejects(fileReaderApi({ ...preview, signal: controller.signal }), { code: 'FORBIDDEN' })
  assert.ok(controller.signal.aborted)
  assert.equal(calls.filter(c => c.url === library).length, 1)
})

test('文件库和分享同时发现过期令牌时只续期一次', async () => {
  const calls = expiredSession()
  const tickets = await Promise.all([
    fileReaderApi(preview),
    fileReaderApi({ method: 'POST', url: `${share}/preview` }),
  ])
  assert.deepEqual(tickets, [ticket, ticket])
  assert.equal(calls.filter(c => c.url === '/auth/refresh').length, 1)
})
