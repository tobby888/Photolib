import { useLayoutEffect } from 'react'

const navigation = typeof window === 'undefined' ? undefined : (window as Window & { navigation?: EventTarget }).navigation
let activePopGuard: ((event: PopStateEvent) => void) | undefined
// window 本身就是 popstate 的目标，部分浏览器按注册顺序调用。main.tsx 在
// HashRouter 挂载前引入本模块；只有上传页要求留页时才有 activePopGuard。
if (typeof window !== 'undefined' && !navigation) {
  const intercept = (event: PopStateEvent) => activePopGuard?.(event)
  window.addEventListener('popstate', intercept, true)
  import.meta.hot?.dispose(() => window.removeEventListener('popstate', intercept, true))
}

function routerIndex(state: unknown) {
  if (!state || typeof state !== 'object' || !('idx' in state)) return
  const { idx } = state
  if (typeof idx !== 'number' || !Number.isSafeInteger(idx) || idx < 0) return
  // HashRouter 初始化时只有 idx: 0，后续 push/replace 同时写入 key、usr。
  if (idx === 0 && Object.keys(state).length === 1) return idx
  if ('usr' in state && 'key' in state && typeof state.key === 'string' && state.key) return idx
}

/** 只在同一文档、路由器可识别的两个历史条目之间计算回退距离。 */
export function uploadReturnDelta(
  from: URL, fromState: unknown, to: URL, toState: unknown, length: number,
) {
  if (from.origin !== to.origin || from.pathname !== to.pathname || from.search !== to.search ||
      !from.hash.startsWith('#/') || (to.hash && !to.hash.startsWith('#/')) || from.hash === to.hash) return
  const previous = routerIndex(fromState)
  const next = routerIndex(toState)
  if (previous === undefined || next === undefined) return
  const delta = previous - next
  if (delta && Math.abs(delta) < length) return delta
}

// HashRouter 使用普通浏览器历史，不能直接使用数据路由器的 useBlocker。
// 支持 Navigation API 的浏览器在跳转前拦截，不接管 history。
export function useUploadLeaveGuard(active: boolean, warning: string) {
  useLayoutEffect(() => {
    if (!active) return
    const beforeUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault()
      event.returnValue = true
    }
    const onNavigate = (event: Event) => {
      const dest = (event as Event & { destination?: { sameDocument: boolean; url: string } }).destination
      if (event.cancelable && dest?.sameDocument && dest.url !== location.href && !window.confirm(warning)) {
        event.preventDefault()
      }
    }
    const onShellClick = (event: MouseEvent | KeyboardEvent) => {
      if (event.defaultPrevented || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return
      const target = event.target
      if (!(target instanceof Element) ||
          !target.closest('.side-nav .ant-menu-item, .side-nav .brand, .admin-entry-button, a[href^="#/"]')) return
      // 原生按钮和链接按 Enter 时还会触发 click，不能重复询问。
      if (event instanceof KeyboardEvent && (event.key !== 'Enter' || target.closest('button, a'))) return
      if (!window.confirm(warning)) {
        event.preventDefault()
        event.stopPropagation()
      }
    }
    const uploadUrl = new URL(window.location.href)
    let uploadState = window.history.state
    let restoring = false
    const onPop = (event: PopStateEvent) => {
      if (!event.isTrusted) return
      const destination = new URL(window.location.href)
      if (destination.href === uploadUrl.href) uploadState = event.state
      if (restoring) {
        restoring = false
        return
      }
      const delta = uploadReturnDelta(uploadUrl, uploadState, destination, event.state, window.history.length)
      if (!delta || window.confirm(warning)) return
      // popstate 发生时地址已经变了。取消离页才退回原条目，在捕获阶段挡住本次
      // 路由更新，避免提前卸载表单。恢复产生的事件正常放行，不增删历史条目。
      try { window.history.go(delta) } catch { return }
      restoring = true
      event.stopImmediatePropagation()
    }
    window.addEventListener('beforeunload', beforeUnload)
    if (navigation) navigation.addEventListener('navigate', onNavigate)
    else {
      activePopGuard = onPop
      document.addEventListener('click', onShellClick, true)
      document.addEventListener('keydown', onShellClick, true)
    }
    return () => {
      window.removeEventListener('beforeunload', beforeUnload)
      if (activePopGuard === onPop) activePopGuard = undefined
      navigation?.removeEventListener('navigate', onNavigate)
      document.removeEventListener('click', onShellClick, true)
      document.removeEventListener('keydown', onShellClick, true)
    }
  }, [active, warning])
}
