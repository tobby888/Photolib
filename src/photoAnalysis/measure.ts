import { brightness, calculateExposureHistogram, type ExposureHistogramData } from '../histogramMath.ts'
import { createFocusGrid } from './focus.ts'

export interface Sample {
  width: number
  height: number
  pixels: Uint8ClampedArray
}

export function sampleSize(width: number, height: number, limit: number) {
  if (!(width > 0 && height > 0)) throw new Error('无法读取图片尺寸')
  const scale = Math.min(1, limit / Math.max(width, height))
  return { width: Math.max(1, Math.round(width * scale)), height: Math.max(1, Math.round(height * scale)) }
}

export function toneSummary(histogram: ExposureHistogramData) {
  const { pixelCount: n, luminance, meanLuminance: mean } = histogram
  const zones = [0, 0, 0]
  let sum = 0, variance = 0, entropy = 0, median = 0
  for (let i = 0; i < 256; i++) {
    const count = luminance[i]
    if (!count) continue
    zones[i < 85 ? 0 : i < 170 ? 1 : 2] += count
    if (sum < n / 2 && sum + count >= n / 2) median = i
    sum += count
    variance += count * (i - mean) ** 2
    entropy -= count / n * Math.log2(count / n)
  }
  return { zones, median, deviation: n ? Math.sqrt(variance / n) : 0, entropy }
}

export function luma(pixels: Uint8ClampedArray) {
  const values = new Uint8Array(pixels.length / 4)
  for (let p = 0; p < values.length; p++) {
    values[p] = brightness(pixels[p * 4], pixels[p * 4 + 1], pixels[p * 4 + 2])
  }
  return values
}

function quantile(counts: Uint32Array, rank: number) {
  for (let i = 0; i < counts.length; i++) if ((rank -= counts[i]) <= 0) return i
  return 0
}

// 成品复核分行读入，每块上下各有一行邻域。跨块像素和边界都只统计一次。
export function createMeasurement() {
  const histogram = calculateExposureHistogram(new Uint8ClampedArray())
  const diagonal = new Uint32Array(511)
  let sum = 0, squares = 0, valid = 0, flats = 0
  function add({ width: w, height: h, pixels }: Sample, above = 0, below = 0) {
    const part = calculateExposureHistogram(pixels.subarray(above * w * 4, (h - below) * w * 4))
    histogram.pixelCount += part.pixelCount
    for (const channel of ['red', 'green', 'blue', 'luminance'] as const) {
      for (let i = 0; i < 256; i++) histogram[channel][i] += part[channel][i]
    }
    const y = luma(pixels)
    for (let row = 1; row < h - 1; row++) {
      for (let i = row * w + 1; i < (row + 1) * w - 1; i++) {
        if (!pixels[i * 4 + 3] || !pixels[(i - 1) * 4 + 3] || !pixels[(i + 1) * 4 + 3]
          || !pixels[(i - w) * 4 + 3] || !pixels[(i + w) * 4 + 3]) continue
        const center = y[i], left = y[i - 1], right = y[i + 1], up = y[i - w], down = y[i + w]
        const lap = left + right + up + down - 4 * center
        sum += lap
        squares += lap * lap
        valid++
        // 仅在低梯度且未接近黑白端点的区域估算高频噪声。二维 Haar 对角系数的
        // MAD / 0.67449 约为高斯噪声标准差。纹理和有损编码都可能影响这个值。
        if (center > 5 && center < 250 && Math.abs(left - right) + Math.abs(up - down) < 24
          && pixels[(i + w + 1) * 4 + 3]) {
          diagonal[Math.abs(center + y[i + w + 1] - right - down)]++
          flats++
        }
      }
    }
    return y
  }
  function finish() {
    const n = histogram.pixelCount
    if (!n) throw new Error('图像完全透明，没有可分析的像素')
    const y = histogram.luminance
    histogram.meanLuminance = y.reduce((total, count, value) => total + count * value, 0) / n
    histogram.shadowPercent = y.slice(0, 6).reduce((a, b) => a + b, 0) * 100 / n
    histogram.highlightPercent = y.slice(250).reduce((a, b) => a + b, 0) * 100 / n
    const sharpness = valid ? Math.max(0, squares / valid - (sum / valid) ** 2) : null
    const noise = flats >= 64 ? quantile(diagonal, Math.ceil(flats / 2)) / 1.34898 : null
    return { histogram, ...toneSummary(histogram), sharpness, noise }
  }
  return { add, finish }
}

export type Measurement = ReturnType<ReturnType<typeof createMeasurement>['finish']>

// 单次申请的 RGBA 像素约 4 MiB，避免为整个相机文件另开一份全尺寸画布。
export function measureBitmap(bitmap: ImageBitmap, sobel?: (sample: Sample, tones: Uint8Array) => Uint8Array) {
  const { width, height } = bitmap
  const rows = Math.max(1, Math.floor(1_048_576 / width))
  const canvas = new OffscreenCanvas(width, Math.min(rows + 2, height))
  const ctx = canvas.getContext('2d', { willReadFrequently: true })
  if (!ctx) throw new Error('浏览器不支持离屏画布')
  const meter = createMeasurement()
  const grid = createFocusGrid(width, height)
  for (let start = 0; start < height; start += rows) {
    const end = Math.min(start + rows, height)
    const above = Number(start > 0), below = Number(end < height)
    const h = end - start + above + below
    ctx.clearRect(0, 0, width, h)
    ctx.drawImage(bitmap, 0, start - above, width, h, 0, 0, width, h)
    const sample = { width, height: h, pixels: ctx.getImageData(0, 0, width, h).data }
    const tones = meter.add(sample, above, below)
    let edges: Uint8Array | undefined
    try {
      edges = sobel?.(sample, tones)
    } catch {
      sobel = undefined
    }
    grid.add(sample, tones, start - above, edges)
  }
  const result = meter.finish()
  return { ...result, focus: grid.finish(result.noise), engine: sobel ? 'libvips · WASM' : 'JavaScript' }
}

export type FinishedMeasurement = ReturnType<typeof measureBitmap>
