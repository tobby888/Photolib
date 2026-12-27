import { AppstoreAddOutlined, CheckOutlined, CloseOutlined, EditOutlined, LayoutOutlined,
  PlusOutlined, PushpinFilled, ThunderboltOutlined } from '@ant-design/icons'
import { App, Button, ConfigProvider, Input, Modal, Select, Tabs, Tooltip } from 'antd'
import { useContext, useEffect, useLayoutEffect, useMemo, useState, type ReactNode } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { useAuth } from './auth'
import { detailTabBlocked, isDetailPath, openDetailTab } from './detailTab'
import { useBranding } from './branding'
import { WorkspaceNav } from './workspaceNav'
import { searchCatalog, type Destination } from './searchCatalog'
import { applyShortcuts, defaultColor, isColor, makeShortcut, palette, resolveShortcut,
  shortcutId, shortcutPage, type Catalog, type Shortcut } from './quickAccess'
import { AccessContext, useQuickAccess } from './useQuickAccess'
import { buttonCommands, type PageCommand } from './quickButton'
import './personalization.css'

type Settings = 'shortcuts' | 'theme'
type Preferences = { color: string; pins: Shortcut[] }

function loadPreferences(key: string): Preferences {
  try {
    const data = JSON.parse(localStorage.getItem(key) ?? '{}')
    return { color: isColor(data.color) ? data.color : defaultColor,
      pins: Array.isArray(data.pins) ? data.pins.filter((p: Shortcut) => p && typeof p.key === 'string' && typeof p.label === 'string') : [] }
  } catch {
    return { color: defaultColor, pins: [] }
  }
}

// 只提取当前业务页中可见、命名唯一的按钮。列表行、弹窗和搜索建议里的操作依赖临时上下文。
function pageButtons(registeredOnly = false) {
  const buttons = new Map<string, PageCommand & { node: HTMLButtonElement }>()
  const duplicates = new Set<string>()
  for (const node of document.querySelectorAll<HTMLButtonElement>('.route-stage button')) {
    if (node.disabled || node.closest('tr, [role="dialog"], [hidden], .ant-tabs-tabpane-hidden, .library-search, .ant-pagination, .ant-list-item, .worklog-review-item, .message-list-item, .photo-card, .photo-selection-dock, .desk-strip, .project-card')
      || !node.getClientRects().length || getComputedStyle(node).visibility !== 'visible') continue
    for (const command of buttonCommands(node, registeredOnly)) {
      const label = command.label.replace(/\s+/g, ' ').trim()
      if (!label || label.length > 64) continue
      if (buttons.has(label)) duplicates.add(label)
      buttons.set(label, { ...command, node })
    }
  }
  for (const name of duplicates) buttons.delete(name)
  return buttons
}

function useLocateButton() {
  const { message } = App.useApp()
  const location = useLocation()
  const [target, setTarget] = useState<{ key: string; label: string; open?: boolean; from: string }>()
  useEffect(() => {
    if (!target) return
    if (target.key !== location.pathname + location.search) {
      // 导航提交前仍处于起点。若已转向其他页面则取消，之后返回时不再执行。
      if (target.from !== location.key) setTarget(undefined)
      return
    }
    let finished = false
    const stop = () => {
      finished = true
      observer.disconnect()
      window.clearTimeout(timeout)
    }
    const locate = () => {
      if (finished) return
      const command = pageButtons().get(target.label)
      if (!command) return
      stop()
      setTarget(undefined)
      const { open, reveal, node: button } = command
      if (target.open && open) return open()
      button.focus({ preventScroll: true })
      button.scrollIntoView({ block: 'center', inline: 'nearest' })
      if (reveal) reveal()
      else {
        button.classList.add('quick-located')
        button.addEventListener('animationend', () => button.classList.remove('quick-located'), { once: true })
      }
      message.info('已定位「' + target.label + '」，请手动操作')
    }
    const observer = new MutationObserver(locate)
    const timeout = window.setTimeout(() => {
      stop()
      message.info('当前页面找不到该按钮，请检查权限或更新快捷指令')
      setTarget(undefined)
    }, 6000)
    observer.observe(document.querySelector('.app-shell-main') ?? document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['disabled', 'hidden', 'aria-hidden'] })
    const frame = requestAnimationFrame(locate)
    return () => {
      cancelAnimationFrame(frame)
      stop()
    }
  }, [target, location.key, location.pathname, location.search, message])
  return setTarget
}

export function Personalization({ storageKey, children }: { storageKey: string; children: ReactNode }) {
  const { user } = useAuth()
  const { message } = App.useApp()
  const location = useLocation()
  const navigate = useNavigate()
  const [prefs, setPrefs] = useState(() => loadPreferences(storageKey))
  const [panel, setPanel] = useState<Settings>()
  const [buttons, setButtons] = useState<Destination[]>([])
  const locate = useLocateButton()
  const sections = useContext(WorkspaceNav)
  const inAdmin = location.pathname.startsWith('/admin')
  const base = useMemo(() => searchCatalog(user, sections.flatMap(group => group.children.map(
    ({ key, label }) => ({ key, label, group: group.label }))), inAdmin), [user, sections, inAdmin])
  const catalog = useMemo(() => applyShortcuts(prefs.pins, base, user), [prefs.pins, base, user])
  const color = prefs.color
  const colors = useMemo(() => palette(color), [color])
  const theme = useMemo(() => ({
    token: {
      colorPrimary: colors.accent, colorPrimaryHover: colors.hover, colorPrimaryBg: colors.soft,
      colorPrimaryBgHover: colors.border, colorPrimaryBorder: colors.border, colorInfo: colors.accent,
      colorInfoBg: colors.info, colorInfoBorder: colors.border, colorLink: colors.accent, colorLinkHover: colors.hover,
    },
    components: { Menu: { itemSelectedColor: colors.accent, itemSelectedBg: colors.soft },
      Table: { rowSelectedBg: colors.info, rowSelectedHoverBg: colors.soft } },
  }), [colors])
  useLayoutEffect(() => {
    const root = document.documentElement
    const vars: Record<string, string> = {
      '--v2-accent': colors.accent, '--v2-accent-hover': colors.hover, '--v2-accent-soft': colors.soft,
      '--v2-accent-border': colors.border, '--v2-ring': colors.accent + '29', '--theme-light': color,
      '--v2-info': colors.info,
    }
    if (color !== defaultColor) root.dataset.personalColor = 'true'
    for (const [name, value] of Object.entries(vars)) root.style.setProperty(name, value)
    return () => {
      delete root.dataset.personalColor
      for (const name of Object.keys(vars)) root.style.removeProperty(name)
    }
  }, [color, colors])

  function save(next: Partial<Preferences>) {
    const value = { ...prefs, ...next }
    setPrefs(value)
    try { localStorage.setItem(storageKey, JSON.stringify(value)) }
    catch { message.warning('浏览器无法保存，本次打开期间生效') }
  }
  function toggle(pin: Shortcut) {
    const other = prefs.pins.filter(item => shortcutId(item) !== shortcutId(pin))
    save({ pins: other.length === prefs.pins.length ? [pin, ...other] : other })
  }
  function pageActions(registeredOnly = false) {
    const page = shortcutPage(location.pathname + location.search, base, user)
    if (!page) return []
    return [...pageButtons(registeredOnly)].map(([button, command]) => {
      const action = base.commands.find(item => (item.key.split('?')[0] === location.pathname
        || location.pathname === '/' || (location.pathname === '/photos' && item.key === '/photos/batch-upload'))
        && (item.label === button || (item.dialog === 'refreshDashboard' && button === '刷新')))
      const openButton = !!command.open
      return action ?? { key: page.key, label: button, button, openButton, group: openButton ? '本页指令' : '定位按钮' }
    })
  }
  function settings(tab: Settings) {
    setButtons(pageActions())
    setPanel(tab)
  }
  function run(item: Destination) {
    if (item.dialog === 'theme' || item.dialog === 'quickAccess') {
      settings(item.dialog === 'theme' ? 'theme' : 'shortcuts')
      return
    }
    setPanel(undefined)
    const current = location.pathname + location.search
    const same = current === item.key
    const preserve = (!inAdmin && (item.dialog === 'avatarSettings' || item.dialog === 'photoKeys'))
      || (item.dialog && location.pathname === item.key && !location.search.includes('tab='))
    locate(item.button ? { key: item.key, label: item.button, open: item.openButton, from: location.key } : undefined)
    if (same && !item.dialog) return
    if (!item.button && !item.dialog && isDetailPath(item.key)) {
      if (!openDetailTab(item.key)) message.warning(detailTabBlocked)
      return
    }
    navigate(preserve ? current : item.key, {
      replace: same || !!preserve, state: item.dialog ? { [item.dialog]: true } : null,
    })
  }

  return <ConfigProvider theme={theme}>
    <AccessContext value={{ catalog, pins: prefs.pins, toggle, run, settings, pageActions }}>
      {children}
      {panel && <Modal open centered width={510} className="personal-panel" footer={null}
        title="个性化" onCancel={() => setPanel(undefined)}>
        <Tabs activeKey={panel} onChange={key => setPanel(key as Settings)} items={[
          { key: 'shortcuts', label: '快捷入口', children: <ShortcutEditor base={base} buttons={buttons} save={pins => save({ pins })} /> },
          { key: 'theme', label: '主题色', children: <ThemePicker color={color} change={color => save({ color })} /> },
        ]} />
        <small className="personal-note">仅保存在此浏览器，按账号区分。</small>
      </Modal>}
    </AccessContext>
  </ConfigProvider>
}

export function QuickAccessButton() {
  const { settings } = useQuickAccess()
  return <Tooltip title="快捷入口与主题色">
    <Button type="text" className="quick-trigger" aria-label="快捷入口与主题色"
      icon={<AppstoreAddOutlined />} onClick={() => settings('shortcuts')} />
  </Tooltip>
}

function ShortcutEditor({ base, buttons, save }: { base: Catalog; buttons: Destination[]; save: (pins: Shortcut[]) => void }) {
  const { pins, run, toggle } = useQuickAccess()
  const { user } = useAuth()
  const location = useLocation()
  const page = shortcutPage(location.pathname + location.search, base, user)
  const [heading] = useState(() => document.querySelector('.route-stage .page-heading h2')?.textContent?.trim())
  const [editing, setEditing] = useState<Shortcut>()
  const [label, setLabel] = useState('')
  const current = page && makeShortcut('pages', page)
  const isSaved = (item: Shortcut) => pins.some(pin => shortcutId(pin) === shortcutId(item))
  function edit(pin: Shortcut) {
    setEditing(pin)
    setLabel(pin.label)
  }
  function commit() {
    if (!editing || !label.trim()) return
    const updated = { ...editing, label: label.trim() }
    save(isSaved(updated) ? pins.map(pin => shortcutId(pin) === shortcutId(updated) ? updated : pin) : [updated, ...pins])
    setEditing(undefined)
  }
  const choices = buttons.map(action => ({
    value: action.label, label: action.label + (!action.button || action.openButton ? ' · 直接打开' : ' · 定位按钮'),
    item: makeShortcut('commands', action),
  })).filter(choice => !isSaved(choice.item))

  return <div className="quick-editor">
    {editing ? <div className="quick-name">
      <Input autoFocus placeholder="输入快捷名称" aria-label="快捷名称" maxLength={48}
        value={label} onChange={event => setLabel(event.target.value)}
        onPressEnter={event => { if (!event.nativeEvent.isComposing) commit() }} />
      <Button onClick={() => setEditing(undefined)}>取消</Button>
      <Button type="primary" disabled={!label.trim()} onClick={commit}>保存</Button>
    </div> : <>
      {current && <div className="quick-add">
        <Button icon={isSaved(current) ? <PushpinFilled /> : <PlusOutlined />}
          onClick={() => isSaved(current) ? toggle(current) : edit({ ...current,
            label: (!base.pages.some(item => item.key === current.key) && !location.search && heading || current.label).slice(0, 48) })}>
          {isSaved(current) ? '取消固定本页' : '固定当前页面'}
        </Button>
        <Select aria-label="添加本页按钮" placeholder="添加本页按钮" showSearch value={null}
          options={choices} notFoundContent="暂无可添加的独立按钮"
          onChange={value => { const row = choices.find(choice => choice.value === value); if (row) edit(row.item) }} />
      </div>}
      <div className="quick-explain">搜索时点图钉即可固定。定位类指令会高亮原按钮，由你点击执行。</div>
    </>}
    <div className="quick-list">
      {!pins.length && <div className="quick-empty"><PushpinFilled />还没有固定的页面或指令</div>}
      {pins.map(pin => {
        const dest = resolveShortcut(pin, base, user)
        return <div key={shortcutId(pin)} className="quick-row">
          <button type="button" disabled={!dest} onClick={() => dest && run(dest)}>
            {pin.kind === 'commands' ? <ThunderboltOutlined /> : <LayoutOutlined />}
            <strong>{pin.label}</strong><small>{dest?.group ?? '已不可用'}</small>
          </button>
          <Button type="text" aria-label={'重命名' + pin.label} icon={<EditOutlined />} onClick={() => edit(pin)} />
          <Button type="text" aria-label={'取消固定' + pin.label} icon={<CloseOutlined />} onClick={() => { setEditing(undefined); toggle(pin) }} />
        </div>
      })}
    </div>
  </div>
}

const swatches = [
  ['松绿', defaultColor], ['海蓝', '#2464bb'], ['靛青', '#514eb3'], ['紫藤', '#8446a0'],
  ['玫瑰', '#b03964'], ['赤陶', '#ae492a'], ['琥珀', '#956009'], ['石墨', '#485767'],
]
function ThemePicker({ color, change }: { color: string; change: (color: string) => void }) {
  const branding = useBranding()
  const [draft, setDraft] = useState(color)
  function choose(value: string) {
    setDraft(value)
    if (isColor(value)) change(value.toLowerCase())
  }
  return <div className="theme-picker">
    <div className="theme-sample"><span><CheckOutlined /> 当前主题</span><strong>{branding.title}</strong></div>
    <div className="theme-swatches">{swatches.map(([name, value]) =>
      <button type="button" key={value} title={name} aria-label={name} aria-pressed={color === value}
        style={{ backgroundColor: value }} onClick={() => choose(value)}>{color === value && <CheckOutlined />}</button>)}</div>
    <div className="theme-color">
      <label><input aria-label="自定义颜色" type="color" value={color} onChange={event => choose(event.target.value)} />自定义</label>
      <Input aria-label="十六进制颜色" placeholder="#126b56" value={draft} maxLength={7}
        status={isColor(draft) ? undefined : 'error'} onChange={event => choose(event.target.value)}
        onBlur={() => setDraft(color)} />
      <Button type="link" onClick={() => choose(defaultColor)}>恢复默认</Button>
    </div>
    {palette(color).accent !== color && <div className="quick-explain">已加深按钮和文字颜色，方便阅读。</div>}
  </div>
}
