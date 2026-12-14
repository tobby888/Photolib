import { createContext, type ReactElement } from 'react'

type Section = {
  key: string
  label: string
  type: 'group'
  children: { key: string; label: string; icon: ReactElement }[]
}

export const WorkspaceNav = createContext<Section[]>([])
