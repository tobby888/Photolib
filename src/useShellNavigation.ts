import { Grid } from 'antd'
import { useState } from 'react'

// 手机抽屉和桌面图标栏分开记，调整窗口不会覆盖用户的桌面偏好。
export default function useShellNavigation(key: string) {
  const screens = Grid.useBreakpoint()
  const mobile = screens.md === undefined ? window.innerWidth < 768 : !screens.md
  const [drawerOpen, setDrawerOpen] = useState(false)
  const [folded, setFolded] = useState(() => {
    try { return localStorage.getItem(key) === '1' } catch { return false }
  })
  if (!mobile && drawerOpen) setDrawerOpen(false)
  const collapsed = mobile ? !drawerOpen : folded
  const setCollapsed = (value: boolean) => {
    if (mobile) return setDrawerOpen(!value)
    setFolded(value)
    try { localStorage.setItem(key, value ? '1' : '0') } catch { /* 存储受限时只在当前页面生效 */ }
  }
  return { mobile, collapsed, setCollapsed }
}
