import { colorStats, lab } from './colors.ts'
import { createMeasurement, luma, type Measurement, type Sample } from './measure.ts'

export const PLANE_SIZE = 225
export const SCOPE_WIDTH = 384

export function analyze(sample: Sample) {
  const measure = createMeasurement()
  measure.add(sample)
  const basic = measure.finish()
  const { pixels, width } = sample
  const brightness = luma(pixels)
  const scopes = Array.from({ length: 4 }, () => new Uint32Array(SCOPE_WIDTH * 256))
  const vector = new ColorPlane()
  for (let i = 0; i < brightness.length; i++) {
    const j = i * 4
    if (!pixels[j + 3]) continue
    const r = pixels[j], g = pixels[j + 1], b = pixels[j + 2]
    const x = Math.floor(((i % width) + .5) * SCOPE_WIDTH / width)
    scopes[0][(255 - brightness[i]) * SCOPE_WIDTH + x]++
    scopes[1][(255 - r) * SCOPE_WIDTH + x]++
    scopes[2][(255 - g) * SCOPE_WIDTH + x]++
    scopes[3][(255 - b) * SCOPE_WIDTH + x]++
    // BT.709 色差分量，向右为 +Cb，向上为 +Cr。
    const y = .2126 * r + .7152 * g + .0722 * b
    vector.add((b - y) / 1.8556, (r - y) / 1.5748, r, g, b)
  }
  return { ...basic, colors: colorStats(pixels), brightness, scopes, vector: vector.raster() }
}

export type Analysis = ReturnType<typeof analyze>

class ColorPlane {
  private counts = new Uint32Array(PLANE_SIZE ** 2)
  private sums = new Uint32Array(PLANE_SIZE ** 2 * 3)
  add(x: number, y: number, r: number, g: number, b: number) {
    const center = (PLANE_SIZE - 1) / 2
    const id = Math.round(center - y * center / 128) * PLANE_SIZE + Math.round(center + x * center / 128)
    this.counts[id]++
    this.sums[id * 3] += r
    this.sums[id * 3 + 1] += g
    this.sums[id * 3 + 2] += b
  }
  raster() {
    const out = new Uint8ClampedArray(this.counts.length * 4)
    this.counts.forEach((count, i) => {
      if (!count) return
      for (let k = 0; k < 3; k++) out[i * 4 + k] = 55 + .78 * this.sums[i * 3 + k] / count
      out[i * 4 + 3] = Math.min(255, 68 * Math.log2(count + 1))
    })
    return out
  }
}

export interface VipsOutput {
  labValues: Float32Array
  edges: Uint8Array
}

export function details(sample: Sample, brightness: Uint8Array, native?: VipsOutput) {
  const { width: w, pixels } = sample
  const plane = new ColorPlane()
  const edges = native?.edges ?? new Uint8Array(brightness.length)
  const y = brightness
  let sumL = 0, sumA = 0, sumB = 0, count = 0
  for (let i = 0; i < brightness.length; i++) {
    const j = i * 4
    if (!pixels[j + 3]) { edges[i] = 0; continue }
    const r = pixels[j], g = pixels[j + 1], b = pixels[j + 2]
    const values = native?.labValues
    const [l, a, blueYellow] = values ? [values[3 * i], values[3 * i + 1], values[3 * i + 2]] : lab(r, g, b)
    plane.add(a, blueYellow, r, g, b)
    sumL += l; sumA += a; sumB += blueYellow; count++
    // 排除透明边界，避免 PNG 的轮廓被当成对焦峰。
    if (i < w || i >= y.length - w || i % w === 0 || i % w === w - 1
      || !pixels[j - 4 + 3] || !pixels[j + 4 + 3] || !pixels[j - 4 * w + 3] || !pixels[j + 4 * w + 3]
      || !pixels[j - 4 * w - 1] || !pixels[j - 4 * w + 7] || !pixels[j + 4 * w - 1] || !pixels[j + 4 * w + 7]) {
      edges[i] = 0
      continue
    }
    if (!native) {
      const gx = y[i - w + 1] + 2 * y[i + 1] + y[i + w + 1] - y[i - w - 1] - 2 * y[i - 1] - y[i + w - 1]
      const gy = y[i + w - 1] + 2 * y[i + w] + y[i + w + 1] - y[i - w - 1] - 2 * y[i - w] - y[i - w + 1]
      edges[i] = Math.min(255, Math.abs(gx) + Math.abs(gy))
    }
  }
  return {
    edges, plane: plane.raster(), labMean: [sumL / count, sumA / count, sumB / count],
    engine: native ? 'libvips · WASM' : 'JavaScript',
  }
}

export type Details = ReturnType<typeof details>
export type WorkRequest =
  | { type: 'sample'; sample: Sample }
  | { type: 'details'; loader: string; sample: Sample; tones: Uint8Array }
  | { type: 'measure'; bitmap: ImageBitmap }

export type WorkResult =
  | { type: 'sample'; analysis: Analysis }
  | { type: 'details'; result: Details }
  | { type: 'measure'; result: Measurement }
  | { type: 'error'; task: WorkRequest['type']; message: string }
