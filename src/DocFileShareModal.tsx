import { CopyOutlined, EditOutlined, LinkOutlined, PlusOutlined } from '@ant-design/icons'
import { Alert, App, Button, Checkbox, DatePicker, Divider, Input, Modal, Popconfirm, Segmented, Skeleton, Space, Tag, Typography } from 'antd'
import dayjs from 'dayjs'
import { useEffect, useState } from 'react'
import { api, ApiError } from './api'
import DocFileShareAccounts from './DocFileShareAccounts'
import { audienceOf, describeAudience, normalizeAudienceOptions } from './docAudience'
import { onShareExpiry, shareExpiryError, shareExpiryMs, sharePassword, shareSelection, type ShareSelection } from './docFileShare'
import { useLoad } from './hooks'
import type { DocFile, DocFileShare } from './types'

export default function DocFileShareModal({ file, onClose }: { file: DocFile; onClose: () => void }) {
  const { message } = App.useApp()
  const path = `/doc-files/${file.id}/shares`
  const links = useLoad(() => api<DocFileShare[]>({ url: path }), [], [path])
  const [members, setMembers] = useState(true)
  const [scope, setScope] = useState<'RESTRICTED' | 'MEMBERS'>('RESTRICTED')
  const [selection, setSelection] = useState<ShareSelection>()
  const [usePassword, setUsePassword] = useState(false)
  const [password, setPassword] = useState('')
  const [download, setDownload] = useState(!file.previewType)
  // null 表示永久，空串表示已经选择自定义但还没有填时间。
  const [expiresAt, setExpiresAt] = useState<string | null>(null)
  const [now, setNow] = useState(Date.now)
  const [saving, setSaving] = useState(false)
  const [editing, setEditing] = useState<DocFileShare | null>(null)
  const [saved, setSaved] = useState<DocFileShare | null>(null)
  const nextExpiry = [expiresAt, saved?.expiresAt, ...links.data.map(link => link.expiresAt)]
    .reduce((next, value) => {
      const deadline = value ? shareExpiryMs(value) : 0
      return deadline > now ? Math.min(next, deadline) : next
    }, Infinity)
  useEffect(() => {
    if (Number.isFinite(nextExpiry)) return onShareExpiry(nextExpiry, () => setNow(Date.now()))
  }, [nextExpiry])
  const restricted = members && scope === 'RESTRICTED'
  const names = useLoad(async () => normalizeAudienceOptions(await api({ url: '/doc-audience' })), null, [])
  const original = audienceOf(file)
  const userNames = new Map(names.data?.users.map(user => [user.id, user.displayName]))
  const audience = selection ?? {
    groupIds: original.groupIds.filter(id => names.data?.groups.some(group => group.id === id)),
    userIds: original.userIds.filter(id => userNames.has(id)),
    excludedUserIds: [],
  }
  const active = (id: string) => userNames.has(id)
  const missing = restricted && names.data
    ? [...audience.userIds, ...audience.excludedUserIds].filter(id => !active(id)).length : 0
  const passwordChange = sharePassword(usePassword, password, !!editing?.hasPassword)
  const expiryError = shareExpiryError(expiresAt, now)
  const invalid = (!members && !usePassword) || !passwordChange || missing > 0 || !!expiryError
    || (restricted && (names.loading || !!names.error || (!audience.groupIds.length && !audience.userIds.length)))

  const edit = (share: DocFileShare | null) => {
    setSaved(null)
    setEditing(share)
    setMembers(!share || !!share.memberVisibility)
    setScope(share?.memberVisibility ?? 'RESTRICTED')
    setSelection(share ? shareSelection(share) : undefined)
    setUsePassword(!!share?.hasPassword)
    setPassword('')
    setDownload(!file.previewType || !!share?.allowDownload)
    setExpiresAt(share?.expiresAt ?? null)
  }

  const save = async () => {
    if (saving || invalid) return
    setSaving(true)
    try {
      const share = await api<DocFileShare>({
        method: editing ? 'PUT' : 'POST', url: editing ? `${path}/${editing.id}` : path,
        data: {
          version: editing?.version, memberVisibility: members ? scope : null, expiresAt,
          ...(restricted ? audience : {}), ...passwordChange, allowDownload: !file.previewType || download,
        },
      })
      setSaved(share)
      setPassword('')
      void links.reload()
    } catch (reason) {
      message.error((reason as Error).message)
      if (editing && reason instanceof ApiError && (reason.status === 409 || reason.status === 404)) {
        edit(null)
        void links.reload()
      } else if (restricted && reason instanceof ApiError && reason.status === 400) {
        void names.reload()
      }
    } finally {
      setSaving(false)
    }
  }

  const revoke = async (share: DocFileShare) => {
    try {
      await api({ method: 'DELETE', url: `${path}/${share.id}` })
      message.success('分享链接已撤销')
      void links.reload()
    } catch (reason) {
      message.error((reason as Error).message)
    }
  }

  const linkUrl = (share: DocFileShare) => `${window.location.origin}/#/docs/files/share/${share.token}`
  const linkRow = (share: DocFileShare) => {
    const url = linkUrl(share)
    const expired = share.expired || (share.expiresAt && shareExpiryMs(share.expiresAt) <= now)
    return <div key={share.id}>
      <Space wrap size={6} style={{ marginBottom: 6 }}>
        <Typography.Text type="secondary">{dayjs(share.createdAt).format('YYYY-MM-DD HH:mm')}</Typography.Text>
        <Tag color={expired ? 'red' : undefined} style={{ whiteSpace: 'normal' }}>
          {share.expiresAt ? `${expired ? '已过期' : '有效至'} ${dayjs(share.expiresAt).format('YYYY-MM-DD HH:mm:ss')}（北京时间）` : '永久有效'}
        </Tag>
        {share.memberVisibility && <Tag style={{ whiteSpace: 'normal' }}>
          {describeAudience(audienceOf({ ...share, visibility: share.memberVisibility }), names.data)}
        </Tag>}
        {!!share.excludedUserIds?.length && <Tag color="orange" style={{ whiteSpace: 'normal' }}>
          排除 {share.excludedUserIds.slice(0, 3).map(id => userNames.get(String(id)) || `账号 #${id}`).join('、')}
          {share.excludedUserIds.length > 3 && ` 等 ${share.excludedUserIds.length} 人`}
        </Tag>}
        {share.hasPassword && <Tag>密码查看</Tag>}
        <Tag color={share.allowDownload ? 'blue' : 'green'}>{share.allowDownload ? '允许下载' : '仅预览'}</Tag>
      </Space>
      <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
        <Input readOnly aria-label="分享链接" style={{ flex: '1 1 220px' }} value={url} onFocus={event => event.target.select()} />
        <Button icon={<CopyOutlined />} onClick={async () => {
          try {
            await navigator.clipboard.writeText(url)
            message.success('链接已复制')
          } catch { message.info('请选中链接手动复制') }
        }}>复制</Button>
        <Button icon={<EditOutlined />} disabled={saving} onClick={() => edit(share)}>编辑权限</Button>
        {!saved && <Popconfirm title="撤销后，这条链接将无法再使用" okText="撤销" cancelText="取消"
          onConfirm={() => revoke(share)}>
          <Button danger type="text" disabled={saving}>撤销</Button>
        </Popconfirm>}
      </div>
    </div>
  }

  const title = editing && !saved ? '编辑分享权限' : '分享'
  return <Modal open title={<Space><LinkOutlined />{`${title}「${file.title}」`}</Space>} width={680} centered
    onCancel={onClose} footer={null} maskClosable={false} closable={!saving}>
    {saved ? <Space orientation="vertical" size={16} style={{ width: '100%' }}>
      <Alert type="success" showIcon title={editing ? '权限已更新，分享链接保持不变' : '分享链接已创建'}
        description={saved.hasPassword ? '链接中不含密码，请将密码单独告知收件人。' : undefined} />
      {linkRow(saved)}
      <Button block type="primary" onClick={onClose}>完成</Button>
    </Space> : <>
      <Space orientation="vertical" size={14} style={{ width: '100%' }}>
        {editing && <Input readOnly aria-label="正在编辑的分享链接" value={linkUrl(editing)} />}
        <Typography.Text type="secondary">通过任一方式即可查看。链接设置不改变原文件在文件库中的权限。</Typography.Text>
        <Space wrap>
          <Checkbox checked={members} disabled={saving} onChange={event => setMembers(event.target.checked)}>允许系统成员查看</Checkbox>
          {members && <Segmented value={scope} disabled={saving} onChange={setScope} options={[
            { value: 'RESTRICTED', label: '指定成员' }, { value: 'MEMBERS', label: '所有登录成员' },
          ]} />}
        </Space>
        {members && !restricted && <Typography.Text type="secondary">所有账号登录后均可查看，包括以后新增的账号。</Typography.Text>}
        {missing > 0 && <Alert type="warning" showIcon title={`名单中有 ${missing} 个已停用或删除的账号`}
          description="请移除这些账号后再保存。若账号重新启用，将按权限组规则判断。"
          action={<Button size="small" disabled={saving} onClick={() => setSelection({
            ...audience, userIds: audience.userIds.filter(active), excludedUserIds: audience.excludedUserIds.filter(active),
          })}>移除失效账号</Button>} />}
        {restricted && (names.error ? <Alert type="warning" showIcon title="名单加载失败" description={names.error}
          action={<Button size="small" onClick={() => void names.reload()}>重试</Button>} />
          : names.loading || !names.data ? <Skeleton active paragraph={{ rows: 3 }} />
            : <DocFileShareAccounts key={editing?.id ?? 'new'} options={names.data} value={audience}
                onChange={setSelection} disabled={saving} />)}
        <Checkbox checked={usePassword} disabled={saving} onChange={event => {
          setUsePassword(event.target.checked)
          setPassword('')
        }}>允许凭密码查看</Checkbox>
        {usePassword && <div>
          <Input.Password autoComplete="new-password" aria-label="设置分享密码" value={password} maxLength={64} disabled={saving}
            placeholder={editing?.hasPassword ? '留空保留原密码，输入新密码可更换' : '设置分享密码（6 至 64 个字符）'}
            onChange={event => setPassword(event.target.value)} />
          <Typography.Text type={!passwordChange && password ? 'danger' : 'secondary'}>
            {!passwordChange && password ? '密码需为 6 至 64 个字符，最多 72 字节' : '知道密码即可查看，包括未勾选的账号。验证后在此浏览器最多记住 2 小时。'}
          </Typography.Text>
        </div>}
        {editing?.hasPassword && (!usePassword || !!password) && <Typography.Text type="secondary">
          保存后，旧密码和已缓存的密码凭证将立即失效。
        </Typography.Text>}
        {!members && !usePassword && <Typography.Text type="danger">请至少选择一种验证方式</Typography.Text>}
        <div>
          <Space wrap>
            <Typography.Text strong>有效期</Typography.Text>
            <Segmented aria-label="分享有效期" disabled={saving} value={expiresAt === null ? 'permanent' : 'custom'}
              onChange={mode => setExpiresAt(mode === 'permanent' ? null : '')}
              options={[{ value: 'permanent', label: '永久有效' }, { value: 'custom', label: '自定义过期时间' }]} />
            {expiresAt !== null && <>
              <DatePicker showTime showNow={false} format="YYYY-MM-DD HH:mm:ss" aria-label="分享过期时间"
                placeholder="选择日期和时间" disabled={saving} value={expiresAt ? dayjs(expiresAt) : null}
                disabledDate={date => shareExpiryMs(date.format('YYYY-MM-DD') + 'T23:59:59.999') < Date.now()}
                status={expiresAt && expiryError ? 'error' : undefined}
                onChange={date => setExpiresAt(date?.format('YYYY-MM-DDTHH:mm:ss') ?? '')} />
              <Typography.Text type="secondary">北京时间</Typography.Text>
            </>}
          </Space>
          {expiryError && <div><Typography.Text type={expiresAt ? 'danger' : 'secondary'}>
            {editing?.expired && expiresAt === editing.expiresAt ? '链接已过期，请选择新的过期时间或改为永久有效。' : expiryError}
          </Typography.Text></div>}
        </div>
        <div>
          <Checkbox checked={download} disabled={saving || !file.previewType} onChange={event => setDownload(event.target.checked)}>允许下载</Checkbox>
          {!file.previewType && <Typography.Text type="secondary">此格式不支持预览，必须允许下载。</Typography.Text>}
          {file.previewType && !download && <Typography.Text type="secondary">仅提供在线预览，无法阻止录屏或保存已加载的内容。</Typography.Text>}
        </div>
        <div style={{ display: 'flex', gap: 8 }}>
          {editing && <Button disabled={saving} onClick={() => edit(null)}>取消编辑</Button>}
          <Button type="primary" block icon={editing ? undefined : <PlusOutlined />} disabled={invalid} loading={saving}
            onClick={() => void save()}>{editing ? '保存权限' : '创建分享链接'}</Button>
        </div>
        {links.error && <Alert type="warning" title={links.error}
          action={<Button size="small" onClick={() => void links.reload()}>重试</Button>} />}
      </Space>
      {!editing && !!links.data.length && <>
        <Divider>已创建的链接</Divider>
        <div style={{ display: 'grid', gap: 16, maxHeight: 220, overflow: 'auto' }}>
          {links.data.map(linkRow)}
        </div>
      </>}
    </>}
  </Modal>
}
