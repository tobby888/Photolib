import dayjs from 'dayjs'
import type { ReactNode } from 'react'
import { RequestBatchCampusCell, RequestBatchStatusCell } from './RequestBatchCells'
import type { RequestBatchRow } from './requestBatch'
import type { EntityId, PhotoRequest } from './types'
import './requestSummary.css'

/** 两处需求列表的手机视图都按选中校区显示截止时间、状态和操作。 */
export default function RequestSummary({ batch, selected, campusName, onSelect, projectName, description, children }: {
  batch: RequestBatchRow
  selected: PhotoRequest
  campusName: (id: EntityId) => string
  onSelect: (id: EntityId) => void
  projectName?: string
  description?: string
  children: ReactNode
}) {
  return <article className="request-summary">
    <div>
      <strong>{selected.title || '未命名需求'}</strong>
      <RequestBatchStatusCell batch={batch} selected={selected} />
    </div>
    {description && <span className="request-summary-description">{description}</span>}
    <span>{projectName && `${projectName} · `}<time dateTime={selected.deadline}>
      {dayjs(selected.deadline).format(projectName ? 'MM-DD HH:mm' : 'YYYY-MM-DD HH:mm')} 截止
    </time></span>
    <div>
      <RequestBatchCampusCell batch={batch} selected={selected} campusName={campusName} onSelect={onSelect} />
      {children}
    </div>
  </article>
}
