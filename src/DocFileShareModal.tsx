import { CopyOutlined, LinkOutlined, PlusOutlined } from '@ant-design/icons'
import { Alert, App, Button, Checkbox, Divider, Input, Modal, Popconfirm, Segmented, Skeleton, Space, Tag, Typography } from 'antd'
import dayjs from 'dayjs'
import { useState } from 'react'
import { api } from './api'
import DocFileShareAccounts from './DocFileShareAccounts'
import { audienceOf, describeAudience, normalizeAudienceOptions } from './docAudience'
import type { ShareSelection } from './docFileShare'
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
  const [saving, setSaving] = useState(false)
  const [created, setCreated] = useState<DocFileShare | null>(null)
  const restricted = members && scope === 'RESTRICTED'
  const names = useLoad(async () => normalizeAudienceOptions(await api({ url: '/doc-audience' })), null, [])
  const original = audienceOf(file)
  const userNames = new Map(names.data?.users.map(user => [user.id, user.displayName]))
  const audience = selection ?? {
    groupIds: original.groupIds.filter(id => names.data?.groups.some(group => group.id === id)),
    userIds: original.userIds.filter(id => userNames.has(id)),
    excludedUserIds: [],
  }
  const invalidPassword = usePassword && (password.trim().length < 6 || new TextEncoder().encode(password.trim()).length > 72)
  const invalid = (!members && !usePassword) || invalidPassword
    || (restricted && (names.loading || !!names.error || (!audience.groupIds.length && !audience.userIds.length)))

  const create = async () => {
    if (saving || invalid) return
    setSaving(true)
    try {
      const share = await api<DocFileShare>({ method: 'POST', url: path, data: {
        memberVisibility: members ? scope : null,
        ...(restricted ? audience : {}),
        password: usePassword ? password.trim() : null, allowDownload: !file.previewType || download,
      } })
      setCreated(share)
      setPassword('')
    } catch (reason) {
      message.error((reason as Error).message)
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

  const linkRow = (share: DocFileShare) => {
    const url = `${window.location.origin}/#/docs/files/share/${share.token}`
    return <div key={share.id}>
      <Space wrap size={6} style={{ marginBottom: 6 }}>
        <Typography.Text type="secondary">{dayjs(share.createdAt).format('YYYY-MM-DD HH:mm')}</Typography.Text>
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
      <div style={{ display: 'flex', gap: 8 }}>
        <Input readOnly aria-label="分享链接" value={url} onFocus={event => event.target.select()} />
        <Button icon={<CopyOutlined />} onClick={async () => {
          try {
            await navigator.clipboard.writeText(url)
            message.success('链接已复制')
          } catch { message.info('请选中链接手动复制') }
        }}>复制</Button>
        {!created && <Popconfirm title="撤销后，这条链接将无法再使用" okText="撤销" cancelText="取消"
          onConfirm={() => revoke(share)}>
          <Button danger type="text">撤销</Button>
        </Popconfirm>}
      </div>
    </div>
  }

  return <Modal open title={<Space><LinkOutlined />{`分享「${file.title}」`}</Space>} width={680} centered
    onCancel={onClose} footer={null} maskClosable={false} closable={!saving}>
    {created ? <Space orientation="vertical" size={16} style={{ width: '100%' }}>
      <Alert type="success" showIcon title="分享链接已创建"
        description={created.hasPassword ? '链接中不含密码，请将密码单独告知收件人。' : undefined} />
      {linkRow(created)}
      <Button block type="primary" onClick={onClose}>完成</Button>
    </Space> : <>
      <Space orientation="vertical" size={14} style={{ width: '100%' }}>
        <Typography.Text type="secondary">通过任一方式即可查看。链接设置不改变原文件在文件库中的权限。</Typography.Text>
        <Space wrap>
          <Checkbox checked={members} disabled={saving} onChange={event => setMembers(event.target.checked)}>允许系统成员查看</Checkbox>
          {members && <Segmented value={scope} disabled={saving} onChange={setScope} options={[
            { value: 'RESTRICTED', label: '指定成员' }, { value: 'MEMBERS', label: '所有登录成员' },
          ]} />}
        </Space>
        {members && !restricted && <Typography.Text type="secondary">所有账号登录后均可查看，包括以后新增的账号。</Typography.Text>}
        {restricted && (names.error ? <Alert type="warning" showIcon title="名单加载失败" description={names.error}
          action={<Button size="small" onClick={() => void names.reload()}>重试</Button>} />
          : names.loading || !names.data ? <Skeleton active paragraph={{ rows: 3 }} />
            : <DocFileShareAccounts options={names.data} value={audience} onChange={setSelection} disabled={saving} />)}
        <Checkbox checked={usePassword} onChange={event => setUsePassword(event.target.checked)}>允许凭密码查看</Checkbox>
        {usePassword && <div>
          <Input.Password autoComplete="new-password" aria-label="设置分享密码" value={password} maxLength={64}
            placeholder="设置分享密码（6 至 64 个字符）" onChange={event => setPassword(event.target.value)} />
          <Typography.Text type={invalidPassword && password ? 'danger' : 'secondary'}>
            {invalidPassword && password ? '密码需为 6 至 64 个字符，最多 72 字节' : '知道密码即可查看，包括未勾选的账号。验证后在此浏览器记住 2 小时。'}
          </Typography.Text>
        </div>}
        {!members && !usePassword && <Typography.Text type="danger">请至少选择一种验证方式</Typography.Text>}
        <div>
          <Checkbox checked={download} disabled={!file.previewType} onChange={event => setDownload(event.target.checked)}>允许下载</Checkbox>
          {!file.previewType && <Typography.Text type="secondary">此格式不支持预览，必须允许下载。</Typography.Text>}
          {file.previewType && !download && <Typography.Text type="secondary">仅提供在线预览，无法阻止录屏或保存已加载的内容。</Typography.Text>}
        </div>
        <Button type="primary" block icon={<PlusOutlined />} disabled={invalid} loading={saving}
          onClick={() => void create()}>创建分享链接</Button>
        {links.error && <Alert type="warning" title={links.error}
          action={<Button size="small" onClick={() => void links.reload()}>重试</Button>} />}
      </Space>
      {!!links.data.length && <>
        <Divider>已创建的链接</Divider>
        <div style={{ display: 'grid', gap: 16, maxHeight: 220, overflow: 'auto' }}>
          {links.data.map(linkRow)}
        </div>
      </>}
    </>}
  </Modal>
}
