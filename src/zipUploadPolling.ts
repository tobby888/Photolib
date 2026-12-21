import { useEffect, useRef } from 'react'

/** 在上传开始时取得信号。离开页面后，迟到的解包结果不能再触发标签确认或提交整理。 */
export function useZipUploadSignal() {
  const active = useRef<AbortController | null>(null)
  useEffect(() => () => active.current?.abort(), [])
  return () => {
    active.current?.abort()
    active.current = new AbortController()
    return active.current.signal
  }
}

function wait(ms: number, signal: AbortSignal) {
  return new Promise<void>(resolve => {
    const timer = setTimeout(finish, ms)
    function finish() {
      clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
    signal.addEventListener('abort', finish, { once: true })
  })
}

/**
 * 解包后还得由当前页面提交元数据，排队再久也要等到可以整理或明确失败。
 * 整理已提交后才传入超时时间，沿用两秒一次的进度刷新，超时交回页面提示。
 */
export async function pollZipBatch<T>(
  load: () => Promise<T>, update: (batch: T) => void, signal: AbortSignal,
  done: (batch: T) => boolean, processingTimeoutMs?: number,
) {
  const deadline = processingTimeoutMs === undefined ? Infinity : Date.now() + processingTimeoutMs
  let interval = 2000
  for (let attempt = 1; ; attempt++) {
    signal.throwIfAborted()
    const batch = await load()
    signal.throwIfAborted()
    update(batch)
    if (done(batch) || Date.now() >= deadline) return batch
    await wait(interval, signal)
    if (processingTimeoutMs === undefined && attempt % 5 === 0) interval = Math.min(15000, interval * 2)
  }
}
