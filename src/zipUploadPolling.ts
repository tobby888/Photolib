import { useLayoutEffect, useRef } from 'react'
import type { BatchUploadView } from './types'

/** 在上传开始时取得信号。离开页面后，迟到的解包结果不能再触发标签确认或提交整理。 */
export function useZipUploadSignal() {
  const active = useRef<AbortController | null>(null)
  useLayoutEffect(() => () => active.current?.abort(), [])
  return () => {
    active.current?.abort()
    active.current = new AbortController()
    return active.current.signal
  }
}

export function zipFinished(view: BatchUploadView) {
  return ['SUCCEEDED', 'PARTIALLY_SUCCEEDED', 'FAILED'].includes(view.batch.status)
}

/**
 * 只在文件已传完后调用。complete 与 metadata 两次写入的响应都可能在网络中丢失，
 * 重试必须先看批次。两次后台工作共用 PROCESSING，只有已经提交过整理才可跳过解压等待。
 */
export async function prepareZipMetadata(
  resume: 'new' | 'extracting' | 'organizing', signal: AbortSignal,
  load: () => Promise<BatchUploadView>, complete: () => Promise<unknown>,
) {
  signal.throwIfAborted()
  const current = resume === 'new' ? undefined : await load()
  signal.throwIfAborted()
  if (current && (current.batch.status === 'WAITING_METADATA' || zipFinished(current))) return current
  if (resume === 'organizing') {
    if (current?.batch.status === 'PROCESSING') return current
    throw new Error('整理进度与批次状态不一致，请核对批次')
  }
  if (!current || current.batch.status === 'UPLOADING') await complete()
  return pollZipBatch(load, () => {}, signal,
    view => view.batch.status === 'WAITING_METADATA' || zipFinished(view))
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
