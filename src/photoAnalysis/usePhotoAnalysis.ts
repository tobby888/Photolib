import { useEffect, useRef, useState } from 'react'
import { api } from '../api'
import { useLoad } from '../hooks'
import type { Photo, PhotoTechnicalInfo } from '../types'
import { analyze, details, type Analysis, type Details, type WorkRequest, type WorkResult } from './analysis'
import { sampleSize, type FinishedMeasurement, type Sample } from './measure'
import { boundedImageBlob } from './imageBlob'

// 技术参数面板和相机对焦框共用一次请求。切图或编辑后，旧结果即使仍在 state 里也不复用。
export function useTechnicalInfo(photo: Photo | null) {
  const id = photo && (photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED') ? photo.id : null
  const key = id == null ? '' : id + '/' + photo?.version
  const { data, loading, error, reload } = useLoad(async () => key ? {
    key, info: await api<PhotoTechnicalInfo>({ url: '/photos/' + id + '/technical-info' }),
  } : null, null, [key])
  return { data: data?.key === key ? data.info : null, loading, error, reload }
}

export type TechnicalState = ReturnType<typeof useTechnicalInfo>

// 一次任务拥有整个 Worker（包括 Emscripten pthread 池）。切图、超时或任务完成
// 都销毁 Worker，避免大图、WASM 线性内存和辅助线程滞留在标签页中。
async function run(request: WorkRequest, signal: AbortSignal, timeout: number) {
  signal.throwIfAborted()
  const worker = new Worker(new URL('./analysis.worker.ts', import.meta.url), { type: 'module' })
  let timer: ReturnType<typeof setTimeout> | undefined
  let abort: (() => void) | undefined
  try {
    return await new Promise<WorkResult>((resolve, reject) => {
      abort = () => reject(signal.reason)
      signal.addEventListener('abort', abort, { once: true })
      worker.onmessage = ({ data }: MessageEvent<WorkResult>) => {
        if (data.type === 'error') reject(new Error(data.message))
        else resolve(data)
      }
      worker.onerror = event => {
        event.preventDefault()
        reject(new Error('图片分析线程不可用'))
      }
      timer = setTimeout(() => reject(new Error('图片分析超时')), timeout)
      worker.postMessage(request, request.type === 'measure' ? [request.bitmap] : [])
    })
  } finally {
    if (abort) signal.removeEventListener('abort', abort)
    clearTimeout(timer)
    worker.terminate()
  }
}

async function readSample(url: string, signal: AbortSignal) {
  const image = new Image()
  image.src = url
  await image.decode()
  signal.throwIfAborted()
  const { width, height } = sampleSize(image.naturalWidth, image.naturalHeight, 960)
  const canvas = document.createElement('canvas')
  canvas.width = width
  canvas.height = height
  const ctx = canvas.getContext('2d', { willReadFrequently: true })
  if (!ctx) throw new Error('当前浏览器不支持像素分析')
  ctx.drawImage(image, 0, 0, width, height)
  return { width, height, pixels: ctx.getImageData(0, 0, width, height).data }
}

interface Ready {
  sample: Sample
  analysis: Analysis
}

export function usePhotoAnalysis(url: string, advanced: boolean) {
  const [ready, setReady] = useState<Ready>()
  const [extra, setExtra] = useState<Details>()
  const [error, setError] = useState('')
  const [attempt, retry] = useState(0)
  useEffect(() => {
    const controller = new AbortController()
    const signal = controller.signal
    setReady(undefined)
    setExtra(undefined)
    setError('')
    void readSample(url, signal).then(async sample => {
      let analysis: Analysis
      try {
        const data = await run({ type: 'sample', sample }, signal, 12_000)
        if (data.type !== 'sample') throw new Error('无法生成分析图表')
        analysis = data.analysis
      } catch {
        signal.throwIfAborted()
        analysis = analyze(sample)
      }
      if (!signal.aborted) setReady({ sample, analysis })
    }).catch(reason => {
      if (!signal.aborted) setError(reason.message || '无法读取预览图')
    })
    return () => controller.abort()
  }, [url, attempt])

  useEffect(() => {
    if (!advanced || !ready || extra) return
    const controller = new AbortController()
    const { sample, analysis: { brightness: tones, noise } } = ready
    void run({ type: 'details', loader: __PHOTO_VIPS_URL__, sample, tones, noise }, controller.signal, 15_000)
      .then(data => {
        if (data.type === 'details' && !controller.signal.aborted) setExtra(data.result)
      }).catch(() => {
        if (!controller.signal.aborted) setExtra(details(sample, tones, undefined, noise))
      })
    return () => controller.abort()
  }, [advanced, ready, extra])
  return { ready, extra, error, retry: () => retry(x => x + 1) }
}

export function useFinishedMeasurement(photo: Photo, previewUrl: string) {
  const [result, setResult] = useState<FinishedMeasurement & { url: string }>()
  const [selected, setSelected] = useState(false)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const current = useRef<AbortController | null>(null)
  const objectUrl = useRef<string | null>(null)
  useEffect(() => () => {
    current.current?.abort()
    if (objectUrl.current) URL.revokeObjectURL(objectUrl.current)
  }, [])
  async function measure() {
    if (result) { setSelected(value => !value); return }
    if (current.current) return
    setError('')
    const controller = new AbortController()
    const { signal } = controller
    current.current = controller
    setLoading(true)
    const timer = setTimeout(() => controller.abort(new Error('成品复核超时，请重试')), 60_000)
    try {
      if (typeof OffscreenCanvas === 'undefined' || typeof createImageBitmap !== 'function'
        || typeof Worker === 'undefined') throw new Error('当前设备仅支持预览分析')
      // 浏览器解码器仍须容纳位图本身。拒绝异常尺寸，不把降采样冒充成品逐像素统计。
      const { width, height } = photo
      const maxPixels = 48_000_000
      if (!width || !height || width * height > maxPixels || Math.max(width, height) > 16384) {
        throw new Error('成品复核支持 4800 万像素以内、长边不超过 16384 的图片')
      }
      // 即便预览已经回退为成品，也要经过服务端的权限校验和下载审计。复用已有 Blob 可免去重复下载。
      const ticket = await api<{ downloadUrl: string }>({ method: 'POST', url: '/photos/' + photo.id + '/download-url', signal })
      const url = photo.thumbnailSize ? ticket.downloadUrl : previewUrl
      const response = await fetch(url, { signal, mode: 'cors', cache: 'reload' })
      if (!response.ok) throw new Error('下载成品失败，请重试')
      const blob = await boundedImageBlob(response)
      const bitmap = await createImageBitmap(blob)
      try {
        signal.throwIfAborted()
        if (!(width === bitmap.width && height === bitmap.height || width === bitmap.height && height === bitmap.width)) {
          throw new Error('成品尺寸已变化，请刷新后重试')
        }
        const data = await run({ type: 'measure', loader: __PHOTO_VIPS_URL__, bitmap }, signal, 45_000)
        if (data.type === 'measure' && !signal.aborted) {
          // 允许放大复核已授权的成品。仅保留压缩文件，不保留 ImageBitmap 或全图像素。
          objectUrl.current = URL.createObjectURL(blob)
          setResult({ ...data.result, url: objectUrl.current })
          setSelected(true)
        }
      } finally {
        bitmap.close()
      }
    } catch (reason) {
      const failure = signal.reason || reason
      if (failure.name !== 'AbortError') setError(failure.message || '成品复核失败')
    } finally {
      clearTimeout(timer)
      current.current = null
      setLoading(false)
    }
  }
  return { result: selected ? result : undefined, loading, error, measure }
}
