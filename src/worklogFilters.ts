import dayjs from 'dayjs'
import type { MyWorklog, MyWorklogResult } from './types'

export function worklogDatePresets(): { label: string; value: [dayjs.Dayjs, dayjs.Dayjs] }[] {
  const today = dayjs()
  const lastMonth = today.subtract(1, 'month')
  return [
    { label: '最近 7 天', value: [today.subtract(6, 'day'), today] },
    { label: '本月', value: [today.startOf('month'), today] },
    { label: '上个月', value: [lastMonth.startOf('month'), lastMonth.endOf('month')] },
    { label: '今年', value: [today.startOf('year'), today] },
  ]
}

export interface MyWorklogFilters {
  scope: 'STUDENT' | 'REVIEWED'
  reviewAction: 'CONFIRMED' | 'REJECTED' | ''
  page: number
  pageSize: number
  dateField: 'SUBMITTED_AT' | 'WORK_DATE' | 'REVIEWED_AT'
  from: string
  to: string
  keyword: string
  project: string
  status: MyWorklog['status'] | ''
}

export const initialWorklogFilters: MyWorklogFilters = {
  scope: 'STUDENT', reviewAction: '',
  page: 1, pageSize: 20, dateField: 'SUBMITTED_AT', from: '', to: '', keyword: '', project: '', status: '',
}

export function worklogViewFilters(scope: MyWorklogFilters['scope'], pageSize: number): MyWorklogFilters {
  return { ...initialWorklogFilters, scope, pageSize, dateField: scope === 'REVIEWED' ? 'REVIEWED_AT' : 'SUBMITTED_AT' }
}

/** 只标记本人的审核操作；日期和动作要命中同一次操作。详情仍保留完整历程。 */
export function myReviews(history: MyWorklog['history'], filters: MyWorklogFilters) {
  return history.filter(event => {
    if (!event.reviewedByMe || event.action === 'SUBMITTED') return false
    if (filters.reviewAction && event.action !== filters.reviewAction) return false
    const day = event.at.slice(0, 10)
    return filters.dateField !== 'REVIEWED_AT' ||
      ((!filters.from || day >= filters.from) && (!filters.to || day <= filters.to))
  })
}

// 自定义选题按名字筛，真实选题按 id 筛。即使名字相同，两类工时也不能合并。
export function worklogProjectOptions(projects: MyWorklogResult['projects']) {
  const counts = new Map<string, number>()
  for (const { title } of projects) counts.set(title, (counts.get(title) ?? 0) + 1)
  return projects.map(({ id, title }) => id == null
    ? { value: 'c:' + title, label: title + '（自定义）' }
    : { value: 'p:' + id, label: counts.get(title) === 1 ? title : title + ' #' + id })
}

export function myWorklogParams({ project, keyword, ...rest }: MyWorklogFilters) {
  return {
    ...rest, keyword: keyword.trim(),
    projectId: project.startsWith('p:') ? project.slice(2) : undefined,
    customProjectTitle: project.startsWith('c:') ? project.slice(2) : undefined,
  }
}
