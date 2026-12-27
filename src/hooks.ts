import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { createResumeRefresh } from './previewFreshness'
import { createLoadRunner } from './loadRunner'

export function useLoad<T>(loader: () => Promise<T>, initial: T, deps: unknown[] = []) {
  const [data, setData] = useState(initial)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const loaderRef = useRef(loader)
  loaderRef.current = loader
  const [runner] = useState(() => createLoadRunner(() => loaderRef.current(), {
    data: setData, loading: setLoading, error: setError,
  }))
  useEffect(() => {
    void runner.reload()
    return runner.invalidate
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps)
  return { data, setData, loading, error, reload: runner.reload, refresh: runner.refresh }
}

/**
 * 页面回到前台时重取一次数据，把过期的签名预览地址换掉。
 *
 * 每个会渲染 `thumbnailUrl` 的页面都要挂上，理由见 `src/previewFreshness.ts`：
 * 预签名地址只活 10 分钟，而 iOS Safari 恢复挂起的标签页时不重跑 effect，页面
 * 会拿着一批过期地址去请求图片，整屏变成占位图。
 *
 * 传进来的 `refresh` 应当是 `useLoad` 的 `refresh`（后台刷新）而不是 `reload`：
 * 用户切回来看到的应该是原来那一屏被悄悄换新，而不是先闪一下骨架屏。
 */
export function useRefreshOnResume(refresh: () => void, minHiddenMs?: number) {
  useEffect(() => {
    const resume = createResumeRefresh(refresh, {
      initiallyHidden: document.visibilityState === 'hidden',
      minHiddenMs,
    })
    const onVisibilityChange = () => resume.visibilityChanged(
      document.visibilityState === 'hidden' ? 'hidden' : 'visible')
    const onPageShow = (event: PageTransitionEvent) => resume.pageShown(event.persisted)
    document.addEventListener('visibilitychange', onVisibilityChange)
    window.addEventListener('pageshow', onPageShow)
    return () => {
      document.removeEventListener('visibilitychange', onVisibilityChange)
      window.removeEventListener('pageshow', onPageShow)
    }
  }, [refresh, minHiddenMs])
}

/**
 * 引用恒定、但每次调用都执行最新实现的回调。传给 `memo` 过的子组件（例如选题相册里
 * 的图片卡片）时用它：普通闭包每次渲染都是新函数，会让 memo 形同虚设，而 `useCallback`
 * 又得把读到的状态全列进依赖，照样每次都变。只能在事件处理里调用，不要在渲染期间调用。
 */
export function useStableCallback<Args extends unknown[], Result>(
  callback: (...args: Args) => Result,
): (...args: Args) => Result {
  const latest = useRef(callback)
  useLayoutEffect(() => {
    latest.current = callback
  })
  return useCallback((...args: Args) => latest.current(...args), [])
}
