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
  page: number
  pageSize: number
  dateField: 'SUBMITTED_AT' | 'WORK_DATE'
  from: string
  to: string
  keyword: string
  project: string
  status: MyWorklog['status'] | ''
}

export const initialWorklogFilters: MyWorklogFilters = {
  page: 1, pageSize: 20, dateField: 'SUBMITTED_AT', from: '', to: '', keyword: '', project: '', status: '',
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
