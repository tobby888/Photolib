import { useEffect, useRef, useState } from 'react'
import { useLocation, useNavigate, useSearchParams } from 'react-router-dom'
import type { DialogCommand } from './searchCatalog'

// 只派发给当前页面注册的处理函数。异步页面可等到数据就绪，再消费一次导航标记。
export function usePageCommand(command: DialogCommand, allowed: boolean, action: () => void, ready = true) {
  const location = useLocation()
  const navigate = useNavigate()
  const consumed = useRef<string | null>(null)
  useEffect(() => {
    if (location.state?.[command] !== true || !ready || consumed.current === location.key) return
    consumed.current = location.key
    const state = { ...location.state }
    delete state[command]
    navigate(location.pathname + location.search + location.hash, { replace: true, state })
    if (allowed) action()
  }, [action, allowed, command, location, navigate, ready])
}

export function useDialogCommand(command: DialogCommand, allowed: boolean) {
  const [open, setOpen] = useState(false)
  usePageCommand(command, allowed, () => setOpen(true))
  return [open && allowed, setOpen] as const
}

// 可寻址的页签也能直接作为快捷页面，浏览器的前进/后退会同步选中项。
export function useRouteTab(tabs: string[]) {
  const [params, setParams] = useSearchParams()
  const requested = params.get('tab') ?? ''
  return [tabs.includes(requested) ? requested : tabs[0], (tab: string) => {
    const next = new URLSearchParams(params)
    next.set('tab', tab)
    setParams(next)
  }] as const
}
