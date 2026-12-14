import { useSearchParams } from 'react-router-dom'
import { normalizePageSize, turnPage } from './pagination'

// 列表条件随地址变动，切换同一路由的快捷页面也能回到正确页码。
export function usePagedQuery(sizes: number[], initialSize = sizes[0]) {
  const [params, setParams] = useSearchParams()
  const page = Number(params.get('page'))
  const pagination = {
    page: Number.isSafeInteger(page) && page > 0 ? page : 1,
    pageSize: normalizePageSize(params.get('pageSize'), sizes, initialSize),
  }
  function update(next: URLSearchParams, to: typeof pagination) {
    next.delete('requestId')
    if (to.page > 1) next.set('page', String(to.page))
    else next.delete('page')
    if (to.pageSize !== initialSize) next.set('pageSize', String(to.pageSize))
    else next.delete('pageSize')
    setParams(next, { replace: true })
  }
  function filterBy(key: string, value?: string) {
    const next = new URLSearchParams(params)
    if (value) next.set(key, value)
    else next.delete(key)
    update(next, { ...pagination, page: 1 })
  }
  function paginate(page: number, pageSize: number) {
    update(new URLSearchParams(params), turnPage(pagination, page, pageSize))
  }
  return { params, pagination, filterBy, paginate }
}
