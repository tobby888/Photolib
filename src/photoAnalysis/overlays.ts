import type { RGB } from './colors.ts'
import type { FocusMap } from './focus.ts'
import type { Sample } from './measure.ts'

export type Overlay = 'none' | 'dark' | 'bright' | 'both' | 'falseColor' | 'zebra' | 'edge' | 'focus' | 'contrast'
  | 'camera' | 'estimate' | 'compare' | 'heat'

export const focusLabels = {
  camera: '相机对焦点', estimate: '推测合焦区', compare: '对焦对照', heat: '清晰度热力图',
} as const

// 成品和预览的清晰区域可能不同。按钮和画面都根据当前数据决定是否显示该层。
export function overlayAvailable(mode: Overlay, map: FocusMap | undefined, hasCamera: boolean) {
  switch (mode) {
    case 'camera': return hasCamera
    case 'estimate': return !!map?.regions.length
    case 'compare': return hasCamera && !!map?.regions.length
    case 'heat': return !!map?.heat.some(Boolean)
    default: return true
  }
}

// 格子值代表窗口中心，双线性插值回预览。成品复核也只生成预览尺寸的蒙版。
export function heatOverlay({ width, height, pixels }: Sample, { columns, rows, heat }: FocusMap) {
  const out = new Uint8ClampedArray(pixels.length)
  for (let y = 0; y < height; y++) {
    const fy = Math.max(0, Math.min(rows - 1, (y + .5) * rows / height - .5))
    const top = Math.floor(fy), bottom = Math.min(rows - 1, top + 1), dy = fy - top
    for (let x = 0; x < width; x++) {
      const pos = (y * width + x) * 4
      if (!pixels[pos + 3]) continue
      const fx = Math.max(0, Math.min(columns - 1, (x + .5) * columns / width - .5))
      const left = Math.floor(fx), right = Math.min(columns - 1, left + 1), dx = fx - left
      const a = heat[top * columns + left] * (1 - dx) + heat[top * columns + right] * dx
      const b = heat[bottom * columns + left] * (1 - dx) + heat[bottom * columns + right] * dx
      const t = (a * (1 - dy) + b * dy) / 255
      out[pos] = 22 + 233 * Math.max(0, Math.min(1, 3 * t - 1))
      out[pos + 1] = 84 + 136 * Math.min(1, 3 * t) - 155 * Math.max(0, 3 * t - 2)
      out[pos + 2] = 250 - 200 * Math.min(1, t * 1.5)
      out[pos + 3] = (.2 + .48 * t) * pixels[pos + 3]
    }
  }
  return out
}
export const falseColors: { max: number; rgb: RGB }[] = [
  { max: 5, rgb: [112, 67, 189] }, { max: 39, rgb: [41, 111, 220] },
  { max: 84, rgb: [34, 185, 199] }, { max: 119, rgb: [72, 169, 102] },
  { max: 169, rgb: [161, 166, 170] }, { max: 209, rgb: [243, 206, 76] },
  { max: 249, rgb: [247, 131, 51] }, { max: 255, rgb: [223, 43, 51] },
]

export function toggleClip(current: Overlay, dark: boolean): Overlay {
  const low = (current === 'dark' || current === 'both') !== dark
  const high = (current === 'bright' || current === 'both') !== !dark
  return low && high ? 'both' : low ? 'dark' : high ? 'bright' : 'none'
}

export function pixelAt(sample: Sample, x: number, y: number) {
  const col = Math.max(0, Math.min(sample.width - 1, Math.floor(x * sample.width)))
  const row = Math.max(0, Math.min(sample.height - 1, Math.floor(y * sample.height)))
  const pos = (row * sample.width + col) * 4
  const p = sample.pixels
  return { col, row, rgb: [p[pos], p[pos + 1], p[pos + 2]] as RGB, alpha: p[pos + 3] }
}

export function overlayData(sample: Sample, y: Uint8Array, edges: Uint8Array | undefined,
                            mode: Overlay, threshold: number) {
  const { width, height, pixels } = sample
  const output = new Uint8ClampedArray(pixels.length)
  for (let i = 0; i < y.length; i++) {
    const pos = i * 4
    if (!pixels[pos + 3]) continue
    const light = y[i]
    let color: RGB | undefined
    if ((mode === 'dark' || mode === 'both') && light <= 5) color = [34, 122, 255]
    if ((mode === 'bright' || mode === 'both') && light >= 250) color = [255, 57, 70]
    if (mode === 'falseColor') color = falseColors.find(zone => light <= zone.max)?.rgb
    if (mode === 'zebra' && light >= threshold) {
      color = ((i % width + Math.floor(i / width)) % 12 < 6) ? [255, 203, 27] : [22, 25, 30]
    }
    if (mode === 'edge' && edges) color = [edges[i], edges[i], edges[i]]
    if (mode === 'focus' && edges && edges[i] >= threshold) color = [255, 46, 88]
    if (mode === 'contrast') {
      // 低/高调区域放大局部差异，中间调减淡，保留原图位置关系。
      const x = i % width, row = Math.floor(i / width)
      let sum = 0, count = 0
      for (let dy = -3; dy <= 3; dy += 3) {
        for (let dx = -3; dx <= 3; dx += 3) {
          const n = i + dx + dy * width
          if (x + dx >= 0 && x + dx < width && row + dy >= 0 && row + dy < height && pixels[n * 4 + 3]) {
            sum += y[n]; count++
          }
        }
      }
      const v = 128 + 4 * (light - sum / count)
      color = light < 85 ? [v * .65, v * .85, v] : light >= 170 ? [v, v * .85, v * .65] : [55, 59, 66]
    }
    if (color) {
      output[pos] = color[0]; output[pos + 1] = color[1]; output[pos + 2] = color[2]
      output[pos + 3] = pixels[pos + 3]
    }
  }
  return output
}
