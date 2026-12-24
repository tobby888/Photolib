import { Checkbox } from 'antd'
import type { ReactNode } from 'react'
import { formatMinutes, StatusTag } from './components'
import type { EntityId, Worklog } from './types'

interface ReviewListProps {
  items: Worklog[]
  selectedIds: EntityId[]
  onSelect?: (ids: EntityId[]) => void
  pending: ReadonlyMap<EntityId, string>
  renderSource: (item: Worklog) => ReactNode
  renderActions: (item: Worklog) => ReactNode
}

function WorklogNotes({ item }: { item: Worklog }) {
  // 重提后的记录可能仍带有上次的退回原因。
  const reason = item.status === 'REJECTED' && item.rejectReason
  if (!item.remark && !reason) return null
  return <details>
    <summary>{reason ? '说明与退回原因' : '查看说明'}</summary>
    {item.remark && <div>{item.remark}</div>}
    {reason && <div>退回原因：{reason}</div>}
  </details>
}

export default function WorklogReviewList({
  items, selectedIds, onSelect, pending, renderSource, renderActions,
}: ReviewListProps) {
  const selected = new Set(selectedIds)
  const available = items.filter(item => !pending.has(item.id))
  const picked = available.filter(item => selected.has(item.id)).length
  const toggle = (rows: Worklog[], checked: boolean) => {
    const next = new Set(selected)
    for (const { id } of rows) {
      if (checked) next.add(id)
      else next.delete(id)
    }
    onSelect?.([...next])
  }
  return <div className="worklog-review-list">
    {onSelect && <Checkbox checked={picked > 0 && picked === available.length}
      indeterminate={picked > 0 && picked < available.length} disabled={!available.length}
      onChange={event => toggle(available, event.target.checked)}>全选本页</Checkbox>}
    {items.map(item => <article key={item.id} className="worklog-review-item">
      <header>
        {onSelect && <Checkbox checked={selected.has(item.id)} disabled={pending.has(item.id)}
          aria-label={`选择${item.memberName} ${item.workDate} 的工时`}
          onChange={event => toggle([item], event.target.checked)} />}
        <div>
          <strong>{item.memberName || '—'}</strong>
          <span>{item.memberStudentId || '—'}</span>
        </div>
        <StatusTag value={item.status} />
      </header>
      {renderSource(item)}
      <div className="worklog-review-time">
        <time>{item.workDate}</time>
        <span>拍摄 <strong>{formatMinutes(item.shootingMinutes)}</strong></span>
        <span>修图 <strong>{formatMinutes(item.retouchingMinutes)}</strong></span>
      </div>
      <WorklogNotes item={item} />
      {renderActions(item)}
    </article>)}
  </div>
}
