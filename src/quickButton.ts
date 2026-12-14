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
export const buttonHandler = (button: HTMLElement) => handlers.get(button)
