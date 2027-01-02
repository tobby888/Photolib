import type { EciStatus } from './types'

export const ECI_STATES: Record<EciStatus['state'], { text: string; color: string }> = {
  DISABLED: { text: '未启用', color: 'default' },
  IDLE: { text: '待命', color: 'default' },
  PREPARING: { text: '准备申请', color: 'processing' },
  STARTING: { text: '启动中', color: 'processing' },
  RUNNING: { text: '运行中', color: 'success' },
  DRAINING: { text: '等待回传', color: 'warning' },
  RELEASING: { text: '释放中', color: 'processing' },
  UNKNOWN: { text: '申请结果待核实', color: 'warning' },
  COOLDOWN: { text: '冷却中', color: 'warning' },
  PAUSED: { text: '已暂停', color: 'default' },
}

export function eciControls(view: Pick<EciStatus, 'enabled' | 'state' | 'paused' | 'instanceId' | 'error'>) {
  const enabled = view.enabled && view.state !== 'DISABLED'
  const releasing = view.state === 'RELEASING' && !view.error
  return {
    toggle: enabled ? (view.paused ? 'resume' : 'pause') : null,
    release: enabled && !releasing && view.state !== 'UNKNOWN' && view.instanceId
      ? { instanceId: view.instanceId } : null,
  } as const
}
