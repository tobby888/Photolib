import { SearchOutlined } from '@ant-design/icons'
import { Button, Checkbox, Empty, Flex, Input, Select, Space, Tag, Typography } from 'antd'
import { useState } from 'react'
import { filterShareUsers, selectedShareUsers, setShareGroups, setShareUsers, type ShareSelection } from './docFileShare'
import type { DocAudienceOptions } from './types'

export default function DocFileShareAccounts({ options, value, onChange, disabled }: {
  options: DocAudienceOptions
  value: ShareSelection
  onChange: (next: ShareSelection) => void
  disabled: boolean
}) {
  const [keyword, setKeyword] = useState('')
  const [groups, setGroups] = useState<string[]>([])
  const [onlySelected, setOnlySelected] = useState(false)
  const { users } = options
  const groupOptions = options.groups.map(group => ({ value: group.id, label: group.name }))
  const selected = selectedShareUsers(value, users)
  const shown = filterShareUsers(users, keyword, groups).filter(user => !onlySelected || selected.has(user.id))
  const filtering = !!keyword.trim() || !!groups.length || onlySelected
  const selectedInView = shown.filter(user => selected.has(user.id)).length

  return <Space orientation="vertical" size={10} style={{ width: '100%' }}>
    <Flex align="center" gap={10}>
      <Typography.Text strong>整组授权</Typography.Text>
      <Select mode="multiple" allowClear showSearch optionFilterProp="label" maxCount={50} maxTagCount="responsive"
        aria-label="整组授权" placeholder="可选，包含以后加入该组的成员" style={{ flex: 1, minWidth: 0 }}
        value={value.groupIds} options={groupOptions} disabled={disabled}
        onChange={ids => onChange(setShareGroups(value, users, ids))} />
    </Flex>
    <Flex gap={8} wrap align="center">
      <Input allowClear prefix={<SearchOutlined />} placeholder="按姓名或账号搜索" aria-label="按姓名或账号搜索"
        style={{ flex: '1 1 180px' }} value={keyword} onChange={event => setKeyword(event.target.value)} />
      <Select mode="multiple" allowClear showSearch optionFilterProp="label" maxTagCount="responsive"
        style={{ flex: '1 1 160px', minWidth: 0 }} placeholder="按权限组筛选" aria-label="按权限组筛选"
        value={groups} onChange={setGroups} options={[...groupOptions, { value: 'none', label: '未分组' }]} />
      <Checkbox checked={onlySelected} onChange={event => setOnlySelected(event.target.checked)}>只看已选</Checkbox>
    </Flex>
    <Flex gap={8} wrap align="center">
      <Typography.Text strong aria-live="polite">已选 {selected.size} / {users.length} 人</Typography.Text>
      {filtering && <>
        <Button size="small" type="primary" ghost disabled={disabled || selectedInView === shown.length}
          onClick={() => onChange(setShareUsers(value, shown, true))}>全选筛选结果（{shown.length}）</Button>
        <Button size="small" disabled={disabled || !selectedInView}
          onClick={() => onChange(setShareUsers(value, shown, false))}>取消选择筛选结果</Button>
      </>}
      <Button size="small" disabled={disabled || selected.size === users.length}
        onClick={() => onChange(setShareUsers(value, users, true))}>全选所有账号</Button>
      <Button size="small" disabled={disabled || (!value.groupIds.length && !value.userIds.length)}
        onClick={() => onChange({ groupIds: [], userIds: [], excludedUserIds: [] })}>清空</Button>
    </Flex>
    <div className="audience-picker-list" style={{ maxHeight: 230 }} role="group" aria-label="可查看分享的账号">
      {shown.length ? shown.map(user => <Checkbox key={user.id} className="audience-picker-row doc-share-account"
        checked={selected.has(user.id)} disabled={disabled} aria-label={`${user.displayName} · ${user.username}`}
        onChange={event => onChange(setShareUsers(value, [user], event.target.checked))}>
        <span style={{ overflowWrap: 'anywhere', flex: 1 }}>
          {user.displayName}<span className="audience-picker-meta"> · {user.username}</span>
        </span>
        {value.excludedUserIds.includes(user.id) && <Tag color="orange">已排除</Tag>}
        <Tag>{user.permissionGroupName || '未分组'}</Tag>
      </Checkbox>) : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="没有符合条件的账号" />}
    </div>
    <Typography.Text type="secondary">
      {value.groupIds.length ? '取消勾选可排除组内的个别账号。' : '可逐个勾选，或筛选后批量勾选。'}
      筛选不会改变已选账号。
    </Typography.Text>
  </Space>
}
