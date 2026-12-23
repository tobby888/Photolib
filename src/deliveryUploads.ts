import type { Photo } from './types'

export interface DeliveryFile {
  uid: string
  name: string
  originFileObj?: File
}

export interface DeliveryProgress {
  index: number
  stage: 'checking' | 'preparing' | 'uploading' | 'confirming'
  percent?: number
}

export interface DeliveryFailure {
  uid: string
  reason: string
  /** 只在 PUT 已成功后记录。complete 响应丢失不代表后端没有接收。 */
  pendingPhotoId?: string
}

interface DeliveryOperations {
  signal: AbortSignal
  transfer: (file: File, update: (percent: number) => void) => Promise<string>
  lookup: (id: string) => Promise<Pick<Photo, 'status' | 'failureReason'>>
  complete: (id: string, file: File) => Promise<void>
  progress: (current: DeliveryProgress) => void
}

/**
 * 逐张交付，网络失败时暂停，避免弱网下让剩余几十张都失败。调用方只保留从失败项
 * 开始的文件。确认结果未知时先查本人这张票据，绝不因为超时就重新 PUT。
 */
export async function sendDeliveryFiles(
  files: DeliveryFile[], previous: DeliveryFailure | undefined,
  { signal, transfer, lookup, complete, progress }: DeliveryOperations,
): Promise<{ completed: number; failure?: DeliveryFailure }> {
  for (const [index, item] of files.entries()) {
    signal.throwIfAborted()
    let pendingPhotoId = item.uid === previous?.uid ? previous.pendingPhotoId : undefined
    try {
      const file = item.originFileObj
      if (!file) throw new Error('本地文件已不可用，请重新选择')
      if (pendingPhotoId) {
        progress({ index, stage: 'checking' })
        const current = await lookup(pendingPhotoId)
        signal.throwIfAborted()
        if (['PROCESSING', 'AVAILABLE', 'ARCHIVED'].includes(current.status)) continue
        if (current.status !== 'UPLOADING' || current.failureReason) {
          throw new Error(current.failureReason || '图片已不可用，请先核对交付列表')
        }
      } else {
        progress({ index, stage: 'preparing' })
        pendingPhotoId = await transfer(file, percent => {
          if (!signal.aborted) progress({ index, stage: 'uploading', percent })
        })
        signal.throwIfAborted()
      }
      progress({ index, stage: 'confirming' })
      await complete(pendingPhotoId, file)
      signal.throwIfAborted()
    } catch (error) {
      signal.throwIfAborted()
      return {
        completed: index,
        failure: { uid: item.uid, pendingPhotoId, reason: (error as Error).message },
      }
    }
  }
  return { completed: files.length }
}
