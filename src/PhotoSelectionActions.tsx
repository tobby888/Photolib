import { MoreOutlined } from '@ant-design/icons'
import { Button, Dropdown, Grid } from 'antd'
import type { ReactNode } from 'react'

interface SelectionAction {
  key: string
  label: string
  icon: ReactNode
  onClick: () => void
  disabled?: boolean
  loading?: boolean
  danger?: boolean
}

/** 窄屏给下载和清空留出位置，其他操作与桌面共用权限和回调。 */
export default function PhotoSelectionActions({ actions }: { actions: SelectionAction[] }) {
  const compact = !Grid.useBreakpoint().lg
  if (!actions.length) return null
  if (compact && actions.length > 1) {
    const items = actions.map(({ loading, ...item }) => ({ ...item, disabled: item.disabled || loading }))
    return <Dropdown trigger={['click']} placement="top" menu={{ items }}>
      <Button size="small" icon={<MoreOutlined />}>更多</Button>
    </Dropdown>
  }
  return <div className="photo-selection-actions">
    {actions.map(({ key, label, ...props }) => <Button key={key} size="small" {...props}>{label}</Button>)}
  </div>
}
