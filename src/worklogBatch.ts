import type { EntityId, Worklog } from './types'

export interface WorklogBatchResult {
  action: 'confirm' | 'delete'
  succeeded: number
  failures: { item: Worklog; message: string; retryable: boolean }[]
}

/** 跨页审核可能包含数百条记录。限制同时在途的请求数，并等待每一条的结果。 */
export async function settleWorklogs(
  items: Worklog[],
  action: WorklogBatchResult['action'],
  execute: (item: Worklog) => Promise<void>,
): Promise<WorklogBatchResult> {
  const failures: WorklogBatchResult['failures'] = []
  const limit = 6
  for (let start = 0; start < items.length; start += limit) {
    const batch = items.slice(start, start + limit)
    const results = await Promise.allSettled(batch.map(execute))
    results.forEach((result, index) => {
      if (result.status === 'fulfilled') return
      const { status, message } = result.reason ?? {}
      // 权限、版本冲突、记录已删除等 4xx 需要重新核对，不能原样再提交。
      const retryable = !status || status < 400 || status >= 500 || status === 408 || status === 429
      failures.push({ item: batch[index], message: message || '请求失败', retryable })
    })
  }
  return { action, succeeded: items.length - failures.length, failures }
}

/** 只扣除本次勾选，提交中另选的其他记录不受影响。 */
export function afterWorklogBatch(current: Worklog[], submittedIds: EntityId[], result: WorklogBatchResult) {
  const drop = new Set(submittedIds)
  for (const { item, retryable } of result.failures) {
    if (retryable) drop.delete(item.id)
  }
  return current.filter(item => !drop.has(item.id))
}
