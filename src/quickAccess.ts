import type { Destination, searchCatalog } from './searchCatalog.ts'
import { hasAnyPermission, hasPermission } from './permissions.ts'
import { readPhotoLibraryFilters, writePhotoLibraryFilters } from './photoLibrarySearch.ts'
import type { User } from './types'

export type Catalog = ReturnType<typeof searchCatalog>
export type Shortcut = Pick<Destination, 'key' | 'label' | 'dialog' | 'button' | 'openButton'> & { kind: 'commands' | 'pages' }
export const defaultColor = '#126b56'
export const isColor = (color: unknown): color is string => typeof color === 'string' && /^#[0-9a-f]{6}$/i.test(color)

export function palette(color: string) {
  const rgb = [1, 3, 5].map(i => parseInt(color.slice(i, i + 2), 16))
  const hex = (channels: number[]) => '#' + channels.map(c => Math.round(c).toString(16).padStart(2, '0')).join('')
  const luminance = (channels: number[]) => channels.reduce((sum, c, i) => {
    const v = c / 255
    return sum + [0.2126, 0.7152, 0.0722][i] * (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)
  }, 0)
  // 亮色保留在环境光里，按钮与白色文字的对比度至少 4.5:1。
  let ink = rgb
  while (luminance(ink) > 1.05 / 4.5 - 0.05) ink = ink.map(c => Math.floor(c * 0.96))
  const mix = (t: number) => hex(ink.map(c => 255 - (255 - c) * t))
  return { accent: hex(ink), hover: hex(ink.map(c => c * 0.77)), soft: mix(0.1), border: mix(0.26), info: mix(0.055) }
}

const details = [
  /^\/(projects|photos|favorites|requests|featured|recruitments|notifications)\/\d+$/,
  /^\/(projects)\/\d+\/select$/, /^\/(notifications)\/feedback\/\d+$/,
  /^\/(documents|teaching)\/[a-zA-Z0-9_-]+$/,
]

// 只允许应用内可见的目的地。地址中的授权参数、分享令牌、临时导航状态都不会写入偏好。
export function shortcutPage(address: string, catalog: Catalog, user: User | null): Destination | undefined {
  if (!user || address.length > 4096) return
  const [path, query] = address.split('?')
  const exact = catalog.pages.find(page => page.key === address)
  if (exact) return exact
  const parent = (key: string) => catalog.pages.find(page => page.key === key)
  let root = parent(path)
  for (const pattern of details) {
    const match = pattern.exec(path)
    if (match) root = parent('/' + match[1])
  }
  if (/^\/recruitment-applications\/\d+$/.test(path)) root = parent('/recruitments')
  if (/^\/settlements\/\d+$/.test(path)) root = parent('/notifications')
  if ((/^\/surveys\/\d+\/fill$/.test(path) && hasPermission(user, 'SURVEY_ACCESS'))
    || (/^\/surveys\/\d+$/.test(path) && hasAnyPermission(user, 'SURVEY_CREATE', 'SURVEY_RESULT_VIEW'))
    || (/^\/survey-responses\/\d+$/.test(path) && hasPermission(user, 'SURVEY_RESULT_VIEW'))) root = parent('/surveys')
  if (!root) return
  const source = new URLSearchParams(query)
  const library = /^\/(photos|favorites)(\/\d+)?$/.test(path)
  const params = library ? writePhotoLibraryFilters(readPhotoLibraryFilters(source)) : new URLSearchParams()
  for (const id of ['projectId', 'requestId', 'project']) {
    const value = source.get(id)
    if (value && /^\d{1,20}$/.test(value) && /^\/(worklogs|requests|photos|favorites|statistics)(\/|$)/.test(path)) params.set(id, value)
  }
  if (path === '/requests' || path === '/projects') {
    const status = source.get('status')
    if (status && /^[A-Z_]{1,20}$/.test(status)) params.set('status', status)
    for (const field of ['page', 'pageSize']) {
      const value = source.get(field)
      if (value && /^\d{1,8}$/.test(value)) params.set(field, value)
    }
    if (path === '/projects' && source.get('keyword')) params.set('keyword', source.get('keyword')!)
  }
  const tab = source.get('tab')
  if (tab && parent(path + '?tab=' + tab)) params.set('tab', tab)
  const key = path + (params.size ? '?' + params : '')
  return parent(key) ?? { key, group: root.label, label: root.key === path
    ? [root.label, params.get('keyword')].filter(Boolean).join(' · ') : root.label + ' · ' + path.split('/').at(-1) }
}

export function shortcutId(item: Pick<Shortcut, 'kind' | 'key' | 'button' | 'dialog'>) {
  return JSON.stringify([item.kind, item.key, item.dialog, item.button])
}

export function makeShortcut(kind: Shortcut['kind'], { key, label, dialog, button, openButton }: Destination): Shortcut {
  return { kind, key, label: label.slice(0, 48), dialog, button, openButton }
}

// 每次按当前权限重新解析。存储只提供名称和标识符，不能指定任意路由或回调。
export function resolveShortcut(pin: Shortcut, catalog: Catalog, user: User | null): Destination | undefined {
  if (!pin || typeof pin.key !== 'string' || typeof pin.label !== 'string' || !pin.label.trim() || pin.label.length > 48) return
  if (pin.kind !== 'commands' && pin.kind !== 'pages') return
  const item = pin.kind === 'commands' && !pin.button
    ? catalog.commands.find(entry => entry.key === pin.key && entry.dialog === pin.dialog)
    : shortcutPage(pin.key, catalog, user)
  if (!item || item.key !== pin.key) return
  if (pin.button && (pin.kind !== 'commands' || typeof pin.button !== 'string' || pin.button.length > 64 || pin.dialog)) return
  return { ...item, label: pin.label, aliases: [item.label, item.aliases, pin.button].join(' '),
    button: pin.button, openButton: pin.openButton === true,
    group: pin.button ? pin.openButton ? '本页指令' : '定位按钮' : item.group }
}

export function applyShortcuts(pins: Shortcut[], catalog: Catalog, user: User | null) {
  function combine(kind: Shortcut['kind']) {
    const seen = new Set<string>()
    const items: Destination[] = []
    for (const pin of pins) {
      if (pin?.kind !== kind) continue
      const resolved = resolveShortcut(pin, catalog, user)
      if (!resolved || seen.has(shortcutId(pin))) continue
      seen.add(shortcutId(pin))
      items.push(resolved)
    }
    return [...items, ...catalog[kind].filter(item => !seen.has(shortcutId(makeShortcut(kind, item))))]
  }
  return { commands: combine('commands'), pages: combine('pages') }
}
