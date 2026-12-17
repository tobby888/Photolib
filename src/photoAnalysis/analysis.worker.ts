import type Vips from 'wasm-vips'
import { vipsDetails, vipsEdges } from './vips.ts'
import { analyze, details, type WorkRequest, type WorkResult } from './analysis.ts'
import { measureBitmap } from './measure.ts'

function post(result: WorkResult) {
  self.postMessage(result)
}

async function loadVips(loader: string) {
  if (!self.crossOriginIsolated || typeof SharedArrayBuffer === 'undefined') return
  // 已经由浏览器完成了解码、EXIF 方向处理和 sRGB 转换。只加载核心，不重复下载预览，
  // 也不在小图上初始化 AVIF / JXL / SVG 编解码器。
  const module: { default: typeof Vips } = await import(/* @vite-ignore */ loader)
  const vips = await module.default({ dynamicLibraries: [] })
  vips.Cache.max(0)
  vips.concurrency(1)
  return vips
}

self.onmessage = async (event: MessageEvent<WorkRequest>) => {
  const request = event.data
  try {
    switch (request.type) {
      case 'sample': {
        post({ type: 'sample', analysis: analyze(request.sample) })
        break
      }
      case 'details': {
        const { sample, tones, loader } = request
        const output = await loadVips(loader).then(vips => vips && vipsDetails(vips, sample, tones)).catch(() => undefined)
        post({ type: 'details', result: details(sample, tones, output, request.noise) })
        break
      }
      case 'measure':
        try {
          const vips = await loadVips(request.loader).catch(() => undefined)
          const result = measureBitmap(request.bitmap, vips && ((sample, tones) => vipsEdges(vips, sample, tones)))
          post({ type: 'measure', result })
        } finally {
          request.bitmap.close()
        }
    }
  } catch (error) {
    post({ type: 'error', task: request.type, message: (error as Error).message || '无法分析图片' })
  }
}
