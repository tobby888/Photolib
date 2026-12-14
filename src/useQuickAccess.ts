import { createContext, useContext } from 'react'
import type { Destination } from './searchCatalog'
import type { Catalog, Shortcut } from './quickAccess'

export interface Access {
  catalog: Catalog
  pins: Shortcut[]
  toggle: (item: Shortcut) => void
  run: (destination: Destination) => void
  pageActions: (registeredOnly?: boolean) => Destination[]
  settings: (tab: 'shortcuts' | 'theme') => void
}
export const AccessContext = createContext<Access | null>(null)
export function useQuickAccess() {
  const value = useContext(AccessContext)
  if (!value) throw new Error('缺少快捷入口上下文')
  return value
}
