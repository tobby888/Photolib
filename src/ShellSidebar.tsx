import { CloseOutlined } from '@ant-design/icons'
import { Button, Drawer, Layout } from 'antd'
import type { ReactNode } from 'react'

export default function ShellSidebar({ mobile, collapsed, close, admin, children }: {
  mobile: boolean
  collapsed: boolean
  close: () => void
  admin?: boolean
  children: ReactNode
}) {
  const name = admin ? '管理员导航' : '工作台导航'
  const className = admin ? 'side-nav admin-side-nav' : 'side-nav'
  if (!mobile) return <Layout.Sider className={className} role="navigation" aria-label={name}
    width={220} collapsedWidth={72} collapsed={collapsed} trigger={null} theme="light">
    {children}
  </Layout.Sider>

  return <Drawer placement="left" open={!collapsed} onClose={close} aria-label={name}
    size="min(84vw, 320px)" closable={false} destroyOnHidden
    rootClassName={admin ? 'nav-drawer admin-shell' : 'nav-drawer workspace'}
    styles={{ body: { padding: 0 } }}>
    <nav className={className} aria-label={name}>
      <Button type="text" className="nav-close" icon={<CloseOutlined />} aria-label="关闭菜单" onClick={close} />
      {children}
    </nav>
  </Drawer>
}
