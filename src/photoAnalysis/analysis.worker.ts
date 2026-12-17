import type Vips from 'wasm-vips'
import { vipsDetails } from './vips.ts'
import { analyze, details, type WorkRequest, type WorkResult, type VipsOutput } from './analysis.ts'
import { measureBitmap, type Sample } from './measure.ts'

function post(result: WorkResult) {
  self.postMessage(result)
}

async function withVips(loader: string, sample: Sample, tones: Uint8Array): Promise<VipsOutput | undefined> {
  if (!self.crossOriginIsolated || typeof SharedArrayBuffer === 'undefined') return
  // 已经由浏览器完成了解码、EXIF 方向处理和 sRGB 转换。只加载核心，不重复下载预览，
  // 也不在小图上初始化 AVIF / JXL / SVG 编解码器。
  const module: { default: typeof Vips } = await import(/* @vite-ignore */ loader)
  const vips = await module.default({ dynamicLibraries: [] })
  return vipsDetails(vips, sample, tones)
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
        const output = await withVips(loader, sample, tones).catch(() => undefined)
        post({ type: 'details', result: details(sample, tones, output) })
        break
      }
      case 'measure':
        try {
          post({ type: 'measure', result: measureBitmap(request.bitmap) })
        } finally {
          request.bitmap.close()
        }
    }
  } catch (error) {
    post({ type: 'error', task: request.type, message: (error as Error).message || '无法分析图片' })
  }
}
