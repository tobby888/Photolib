import { useEffect, useRef } from 'react'
import { useLoad } from './hooks'

/** 相册元数据可能有几十页，离开或重新取数时停止旧任务继续翻页。 */
export function useAlbumLoader<T>(loader: (signal: AbortSignal) => Promise<T>, initial: T, deps: unknown[]) {
  const controller = useRef<AbortController | null>(null)
  useEffect(() => () => controller.current?.abort(), [])
  return useLoad(() => {
    controller.current?.abort()
    controller.current = new AbortController()
    return loader(controller.current.signal)
  }, initial, deps)
}
