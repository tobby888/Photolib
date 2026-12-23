import { useState } from 'react'
import type { EntityId } from './types'

type Pending = ReadonlyMap<EntityId, string>

/** 同步取得整批记录的锁。状态更新前的第二次点击、键盘提交也必须被挡住。 */
export function createRowRunner(publish: (pending: Pending) => void) {
  const locks = new Map<EntityId, string>()
  return async (ids: EntityId[], action: string, task: () => Promise<void>) => {
    if (ids.some(id => locks.has(id))) return
    for (const id of ids) locks.set(id, action)
    publish(new Map(locks))
    try {
      await task()
    } finally {
      for (const id of ids) locks.delete(id)
      publish(new Map(locks))
    }
  }
}

export default function useRowActions() {
  const [pending, setPending] = useState<Pending>(() => new Map())
  const [run] = useState(() => createRowRunner(setPending))
  const buttonProps = (id: EntityId, action: string) => ({
    disabled: pending.has(id),
    loading: pending.get(id) === action && { delay: 300 },
    'aria-busy': pending.get(id) === action,
  })
  return { pending, run, buttonProps }
}
