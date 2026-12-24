// 在页面已经渲染、权限和业务状态均允许时，才提供当前实例的回调。
// 仅为打开面板、切换视图类按钮接入。不会持久化回调、调用 DOM click 或模拟提交。
const handlers = new WeakMap<HTMLElement, () => void>()
export function quickButton(open: () => void) {
  return {
    ref: (button: HTMLElement | null) => {
      if (!button) return
      handlers.set(button, open)
      return () => { handlers.delete(button) }
    },
    onClick: open,
  }
}

export type PageCommand = {
  label: string
  open?: () => void
  reveal?: () => void
}

// 菜单未展开时也能按原按钮名称查找。只登记当前页面实际渲染、可用的指令。
const menus = new WeakMap<HTMLElement, PageCommand[]>()
type MenuCommand = {
  label: string
  disabled?: boolean
  danger?: boolean
  quick?: boolean
  onClick: () => void
}
export function registerMenu(button: HTMLElement, actions: MenuCommand[], reveal: (label: string) => void) {
  const commands = actions.filter(action => !action.disabled).map(action => ({
    label: action.label,
    open: action.quick && !action.danger ? action.onClick : undefined,
    reveal: () => reveal(action.label),
  }))
  menus.set(button, commands)
  return () => { menus.delete(button) }
}

export function buttonCommands(button: HTMLButtonElement, registeredOnly = false): PageCommand[] {
  const commands = menus.get(button)
  if (commands) return registeredOnly ? commands.filter(command => command.open) : commands
  const open = handlers.get(button)
  if (registeredOnly && !open) return []
  return [{ label: button.ariaLabel || button.innerText || button.title, open }]
}
