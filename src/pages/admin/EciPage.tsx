import { Alert, App, Button, Col, Descriptions, Flex, Row, Statistic, Tag, Typography } from 'antd'
import { PauseCircleOutlined, PlayCircleOutlined, ReloadOutlined } from '@ant-design/icons'
import { useCallback, useEffect, useRef, useState } from 'react'
import { api, ApiError, withoutStepUpPrompt } from '../../api'
import { DataState } from '../../components'
import { ECI_STATES, eciControls } from '../../eci'
import type { EciStatus } from '../../types'

const time = (value: string | null) => value
  ? new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false }) : '—'

type Action = 'poll' | 'refresh' | 'pause' | 'resume' | 'release'

export default function EciPage() {
  const { message, modal } = App.useApp()
  const [view, setView] = useState<EciStatus | null>(null)
  const [pending, setPending] = useState<Action | null>(null)
  const [error, setError] = useState('')
  const [expired, setExpired] = useState(false)
  const current = useRef<AbortController | null>(null)

  const request = useCallback(async (action: Action, data?: { instanceId: string }) => {
    // 轮询不能覆盖操作结果。管理员操作时放弃尚未返回的旧快照。
    if (action === 'poll' && current.current) return
    current.current?.abort()
    const controller = new AbortController()
    current.current = controller
    if (action !== 'poll') setPending(action)
    const read = action === 'poll' || action === 'refresh'
    try {
      const next = await api<EciStatus>({
        ...(action === 'poll' ? withoutStepUpPrompt : {}),
        ...(read ? { url: '/admin/eci' } : { url: `/admin/eci/${action}`, method: 'POST', data }),
        signal: controller.signal,
      })
      if (controller.signal.aborted) return
      setView(next)
      setError('')
      setExpired(false)
      if (!read && !next.error) message.success(action === 'release' ? '已暂停调度并提交释放请求'
        : action === 'pause' ? '已暂停调度' : '已恢复调度')
    } catch (reason) {
      if (controller.signal.aborted) return
      const stepUp = reason instanceof ApiError && reason.code === 'STEP_UP_REQUIRED'
      setExpired(stepUp)
      setError(stepUp ? '验证已过期，请刷新并重新验证。' : (reason as Error).message)
    } finally {
      if (current.current === controller) {
        current.current = null
        setPending(null)
      }
    }
  }, [message])

  useEffect(() => {
    if (expired) return
    const poll = () => { if (!document.hidden) void request('poll') }
    poll()
    const timer = window.setInterval(poll, 5000)
    document.addEventListener('visibilitychange', poll)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', poll)
      current.current?.abort()
      current.current = null
    }
  }, [expired, request])

  const refresh = () => void request('refresh')
  if (!view) return <DataState loading={!error || !!pending} error={error} onRetry={refresh}>{null}</DataState>
  const state = ECI_STATES[view.state]
  const { toggle, release } = eciControls(view)
  const blocked = !!pending || !!error
  const confirmRelease = () => {
    if (!release) return
    // 确认期间实例可能已更换，只提交点击时展示的 ID。
    modal.confirm({
      title: '强制释放 ECI 实例？',
      content: `将暂停调度并释放 ${release.instanceId}。尚未回传的照片由主站重新处理。手动恢复调度前不会再申请实例。`,
      okText: '暂停并强制释放', cancelText: '取消', okButtonProps: { danger: true },
      onOk: () => request('release', release),
    })
  }

  return <Flex vertical gap={16}>
    <Flex align="center" justify="space-between" wrap gap={12}>
      <Flex align="center" wrap gap={8}>
        <Tag color={state.color}>{state.text}</Tag>
        <Typography.Text strong>{!view.enabled ? '仅本地处理' : view.paused ? '自动调度已暂停' : '自动调度已开启'}</Typography.Text>
        {!expired && <Typography.Text type="secondary">每 5 秒刷新</Typography.Text>}
      </Flex>
      <Flex wrap gap={8}>
        <Button icon={<ReloadOutlined />} loading={pending === 'refresh'} disabled={!!pending} onClick={refresh}>刷新</Button>
        <Button type="primary" icon={view.paused ? <PlayCircleOutlined /> : <PauseCircleOutlined />}
          loading={!!toggle && pending === toggle} disabled={blocked || !toggle}
          onClick={() => toggle && void request(toggle)}>{view.paused ? '恢复调度' : '暂停调度'}</Button>
        <Button danger loading={pending === 'release'} disabled={blocked || !release} onClick={confirmRelease}>强制释放</Button>
      </Flex>
    </Flex>
    {error && <Alert type="error" showIcon title="请求失败，以下为上次获取的状态" description={error} />}
    {view.error && <Alert type="warning" showIcon title="ECI 调度异常" description={view.error} />}
    {!view.enabled && <Alert type="info" showIcon title="服务器未启用 ECI"
      description="当前无法管理云端实例。如刚关闭 ECI_ENABLED，请在阿里云核对旧实例是否已释放。" />}
    {view.state === 'UNKNOWN' && <Alert type="warning" showIcon title="主站正在核对云端实例，确认前不会重复申请。" />}
    <Row gutter={[12, 12]}>
      <Col span={8}><Statistic title="待领取照片" value={view.waiting ?? '—'} /></Col>
      <Col span={8}><Statistic title="待回传照片" value={view.inFlight} /></Col>
      <Col span={8}><Statistic title="云端并发数" value={view.workers} /></Col>
    </Row>
    <Descriptions size="small" column={{ xs: 1, lg: 2 }} title="实例详情（北京时间）" items={[
      { key: 'id', label: '实例 ID', children: <span style={{ overflowWrap: 'anywhere' }}>{view.instanceId ?? '—'}</span> },
      { key: 'size', label: '申请规格', children: view.workers ? `${view.workers * 2} vCPU / ${view.workers * 4} GiB` : '—' },
      { key: 'start', label: '申请时间', children: time(view.startedAt) },
      { key: 'contact', label: '最近联系', children: time(view.lastContact) },
      { key: 'result', label: '最近有效成品', children: time(view.lastResult) },
      { key: 'retry', label: '下次重试', children: time(view.retryAt) },
    ]} />
    <Typography.Text type="secondary">
      仅统计待领取的 RAW 和超过 {view.targetBytes / 1024 ** 2} MiB 的 JPEG。积压达到 11 张时可申请实例，少于 3 张时等待回传后释放。
      暂停调度会停止申请和领取，等回传结束后释放实例。主站重启后仍保持暂停。
    </Typography.Text>
  </Flex>
}
