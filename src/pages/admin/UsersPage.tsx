import { App, Button, Input, Space, Tag, Typography } from 'antd'
import { ExportOutlined, SyncOutlined } from '@ant-design/icons'
import { useEffect, useState } from 'react'
import { api, emptyPage } from '../../api'
import type { Campus, PageData, User } from '../../types'
import { DataState } from '../../components'
import { ContentFitTable } from '../../ContentFitTable'
import { useLoad } from '../../hooks'
import UserAvatar from '../../UserAvatar'
import { serverTablePagination, TABLE_PAGE_SIZES, turnPage } from '../../pagination'
import { EMPTY_IDP_SYNC, idpSyncSummary, studentIdOf, type IdpSyncStatus } from '../../idpAccountSync'

const IDP_SYNC_POLL_MS = 5 * 60 * 1000

/** 身份资料只从统一认证中心同步，PhotoLib 仅管理业务授权。 */
export default function UsersPage() {
  const { message } = App.useApp()
  const [filters, setFilters] = useState({ page: 1, pageSize: TABLE_PAGE_SIZES[0], keyword: '' })
  const { data: users, loading, error, reload, refresh } = useLoad(
    () => api<PageData<User>>({ url: '/users', params: { ...filters, keyword: filters.keyword || undefined } }),
    emptyPage<User>(), [filters.page, filters.pageSize, filters.keyword],
  )
  const { data: campuses } = useLoad(
    () => api<Campus[]>({ url: '/campuses' }), [] as Campus[], [],
  )
  const { data: idpConfig } = useLoad(
    () => api<{ enabled: boolean; usersUrl: string }>({ url: '/auth/idp/config' }),
    { enabled: false, usersUrl: '' },
    [],
  )
  const [syncingIdp, setSyncingIdp] = useState(false)
  const [idpSync, setIdpSync] = useState<IdpSyncStatus>(EMPTY_IDP_SYNC)
  // 账号资料由后端自动从认证中心拉取；打开本页时请后端补拉一次（一分钟内拉过就不再拉），
  // 页面开着时定期取最新结果，拿到后悄悄刷新列表，不闪骨架屏。
  useEffect(() => {
    if (!idpConfig.enabled) return
    let cancelled = false
    const pull = () => api<IdpSyncStatus>({ method: 'POST', url: '/auth/idp/sync/refresh' })
      .then(status => {
        if (cancelled) return
        setIdpSync(status)
        void refresh()
      })
      // 状态拿不到不打扰管理员：列表照常可用，只是不显示同步状态。
      .catch(() => undefined)
    void pull()
    const timer = window.setInterval(() => void pull(), IDP_SYNC_POLL_MS)
    return () => { cancelled = true; window.clearInterval(timer) }
  }, [idpConfig.enabled, refresh])
  const syncSummary = idpSyncSummary(idpSync)
  const syncFromIdp = async () => {
    setSyncingIdp(true)
    try {
      const res = await api<IdpSyncStatus>({ method: 'POST', url: '/auth/idp/sync' })
      setIdpSync(res)
      if (res.skipped > 0) message.warning(`已同步 ${res.synced} 个账号，${res.skipped} 个未能同步`)
      else message.success(`已从统一认证中心同步 ${res.synced} 个账号`)
      await refresh()
    } catch (e) {
      message.error((e as Error).message)
    } finally {
      setSyncingIdp(false)
    }
  }
  const search = (keyword: string) => setFilters(current => ({ ...current, page: 1, keyword: keyword.trim() }))
  return <>
    <div className="member-toolbar">
      <Input.Search allowClear aria-label="搜索成员" placeholder="搜索姓名、账号或邮箱"
        onSearch={search} />
      <Space wrap>
        {idpConfig.enabled && <Button icon={<SyncOutlined />} loading={syncingIdp} onClick={() => void syncFromIdp()}>立即同步</Button>}
        {idpConfig.enabled && idpConfig.usersUrl && <Button href={idpConfig.usersUrl} target="_blank" rel="noreferrer"
          icon={<ExportOutlined />}>统一认证中心</Button>}
      </Space>
    </div>
    {syncSummary && <Typography.Paragraph className="member-sync" type={syncSummary.tone}>{syncSummary.text}</Typography.Paragraph>}
    <DataState loading={loading} error={error} empty={!users.items.length} onRetry={reload}
      emptyText={filters.keyword ? '没有匹配的成员' : '暂无成员'}
      emptyHint={filters.keyword ? '试试姓名、账号或邮箱' : '成员资料由统一认证中心同步'}>
      <ContentFitTable rowKey="id" dataSource={users.items}
        pagination={serverTablePagination(filters, users.total,
          (page, size) => setFilters(current => turnPage(current, page, size)),
          { showTotal: total => `共 ${total} 人` })} columns={[
        { title: '成员', render: (_, item) => <Space>
          <UserAvatar size={38} avatarUrl={item.avatarUrl} label={item.displayName}
            style={{ background: '#edf3f0', color: '#28594f' }} />
          <div className="table-title"><strong>{item.displayName}</strong><span>@{item.username}</span></div>
        </Space> },
        { title: '权限组', dataIndex: 'permissionGroupName', render: value => <Tag variant="filled">{value || '待分配'}</Tag> },
        { title: '授权校区', dataIndex: 'campusIds', render: (values: string[] = []) => values.length
          ? values.map(value => campuses.find(c => c.id === value)?.name || `#${value}`).join('、') : '-' },
        ...(studentIdOf(idpSync, '') === null ? [] : [{
          title: '学号', key: 'studentId',
          render: (_: unknown, item: User) => studentIdOf(idpSync, item.id)
            || <Typography.Text type="secondary">未登记</Typography.Text>,
        }]),
        { title: '联系方式', render: (_, item) => item.email || item.phone || '-' },
        // 没绑企微 = 收不到任何外发通知，这一列让管理员一眼看出还差谁。
        { title: '通知', render: (_, item) => item.wecomUserid
          ? <Tag color="green" variant="filled">企微 {item.wecomUserid}</Tag>
          : <Tag variant="filled">仅站内信</Tag> },
        { title: '状态', dataIndex: 'enabled', render: value => <Tag color={value ? 'green' : 'default'} variant="filled">{value ? '正常' : '已停用'}</Tag> },
      ]} />
    </DataState>
  </>
}
