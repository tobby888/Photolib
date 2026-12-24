import { EllipsisOutlined } from '@ant-design/icons'
import { Button, Dropdown, type MenuProps } from 'antd'
import { useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { registerMenu } from './quickButton'

export type Action = {
  label: string
  icon?: ReactNode
  disabled?: boolean
  reason?: string
  danger?: boolean
  /** 仅用于打开面板、切换视图。写操作只允许定位。 */
  quick?: boolean
  onClick: () => void
}

export default function PageActionMenu({ items, ariaLabel = '更多操作' }: {
  items: (Action | false | null | undefined)[]
  ariaLabel?: string
}) {
  const [open, setOpen] = useState(false)
  const [highlight, setHighlight] = useState<string>()
  const trigger = useRef<HTMLButtonElement>(null)
  const actions = items.filter((item): item is Action => !!item)
  // Dropdown 会复用触发器。图片加载结束或权限变化时也要刷新指令，不能只在挂载时登记。
  useLayoutEffect(() => {
    if (!trigger.current) return
    return registerMenu(trigger.current, actions, label => { setHighlight(label); setOpen(true) })
  }, [actions])
  if (!actions.length) return null

  const entries: MenuProps['items'] = []
  for (const [index, { label, icon, disabled, danger, reason, onClick }] of actions.entries()) {
    if (danger && index > 0 && !actions[index - 1].danger) entries.push({ type: 'divider' })
    entries.push({
      key: label, icon, disabled, danger, onClick,
      label: disabled && reason ? <>{label}<small className="action-disabled-reason">{reason}</small></> : label,
      className: highlight === label ? 'quick-located' : undefined,
    })
  }

  return <Dropdown trigger={['click']} placement="bottomRight" open={open} autoFocus
    onOpenChange={next => { setOpen(next); setHighlight(undefined) }}
    menu={{ items: entries, onClick: () => { setOpen(false); setHighlight(undefined) } }}>
    <Button ref={trigger} className="page-more" icon={<EllipsisOutlined />}
      aria-label={ariaLabel} aria-haspopup="menu" aria-expanded={open}>更多</Button>
  </Dropdown>
}
