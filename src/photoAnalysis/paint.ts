import { PLANE_SIZE, SCOPE_WIDTH, type Analysis, type Details } from './analysis.ts'
import type { Measurement } from './measure.ts'

export const views = {
  luminance: '亮度', rgb: 'RGB 叠加', channels: '分通道', red: '红', green: '绿', blue: '蓝',
  hue: '色相环', saturation: '饱和度', lab: 'Lab',
  wave: '亮度波形', parade: 'RGB Parade', vector: '矢量',
}
export type View = keyof typeof views
const rgb = ['#ff7281', '#5cdda1', '#6cadff']
export const channels = ['red', 'green', 'blue'] as const

type CTX = CanvasRenderingContext2D
function line(c: CTX, x: number, y: number, toX: number, toY: number, color = '#ffffff22') {
  c.beginPath()
  c.strokeStyle = color
  c.moveTo(x, y)
  c.lineTo(toX, toY)
  c.stroke()
}

function bars(c: CTX, bins: ArrayLike<number>, x: number, w: number, top: number, bottom: number,
              scale: number, color: string, log: boolean) {
  const gradient = c.createLinearGradient(0, top, 0, bottom)
  gradient.addColorStop(0, color)
  gradient.addColorStop(1, color + '90')
  c.fillStyle = gradient
  c.beginPath()
  c.moveTo(x, bottom)
  for (let i = 0; i < bins.length; i++) {
    const ratio = log ? Math.log1p(bins[i]) / Math.log1p(scale) : bins[i] / scale
    const y = bottom - ratio * (bottom - top)
    c.lineTo(x + i * w / bins.length, y)
    c.lineTo(x + (i + 1) * w / bins.length, y)
  }
  c.lineTo(x + w, bottom)
  c.fill()
}

function raster(c: CTX, array: Uint8ClampedArray, width: number, height: number,
                x: number, y: number, w: number, h: number) {
  const canvas = document.createElement('canvas')
  canvas.width = width; canvas.height = height
  const ctx = canvas.getContext('2d')
  if (!ctx) return
  const pixels = ctx.createImageData(width, height)
  pixels.data.set(array)
  ctx.putImageData(pixels, 0, 0)
  c.imageSmoothingQuality = 'high'
  c.drawImage(canvas, x, y, w, h)
}

function wave(c: CTX, count: Uint32Array, color: number[], x: number, width: number, height: number) {
  const data = new Uint8ClampedArray(count.length * 4)
  for (let i = 0; i < count.length; i++) {
    if (!count[i]) continue
    data[i * 4] = color[0]
    data[i * 4 + 1] = color[1]
    data[i * 4 + 2] = color[2]
    data[i * 4 + 3] = Math.min(255, Math.log2(1 + count[i]) * 94)
  }
  raster(c, data, SCOPE_WIDTH, 256, x, 5, width, height - 10)
}

function circle(c: CTX, x: number, y: number, radius: number, color: string) {
  c.beginPath()
  c.arc(x, y, radius, 0, Math.PI * 2)
  c.strokeStyle = color
  c.stroke()
}

function polar(c: CTX, view: View, w: number, h: number, base: Analysis, more?: Details) {
  const x = w / 2, y = h / 2
  const radius = Math.min(w / 2 - 30, h / 2 - 21)
  if (radius < 10) return
  for (let i = 1; i <= 4; i++) circle(c, x, y, radius * i / 4, '#ffffff30')
  line(c, x - radius, y, x + radius, y)
  line(c, x, y - radius, x, y + radius)
  c.textAlign = 'center'
  c.textBaseline = 'middle'
  c.fillStyle = '#d4e3ef'
  if (view === 'hue') {
    const hue = base.colors.hue, max = Math.max(1, ...hue)
    const unit = Math.PI * 2 / hue.length
    hue.forEach((n, index) => {
      const a = index * unit - Math.PI / 2
      const color = 'hsl(' + index * 5 + ' 80% 62%)'
      c.fillStyle = color
      c.beginPath()
      c.moveTo(x, y)
      c.arc(x, y, radius * .92 * Math.sqrt(n / max), a, a + unit)
      c.fill()
      c.beginPath()
      c.arc(x, y, radius, a, a + unit + .004)
      c.lineWidth = 5; c.strokeStyle = color; c.stroke(); c.lineWidth = 1
      if (index % 12 === 0) c.fillText(['红', '黄', '绿', '青', '蓝', '紫'][index / 12],
        x + (radius + 12) * Math.cos(a), y + (radius + 12) * Math.sin(a))
    })
    return
  }
  const plane = view === 'lab' ? more?.plane : base.vector
  if (plane) raster(c, plane, PLANE_SIZE, PLANE_SIZE, x - radius, y - radius, radius * 2, radius * 2)
  if (view === 'lab') {
    c.fillText('−a 绿', x - radius - 14, y)
    c.fillText('+a 红', x + radius + 14, y)
    c.fillText('+b 黄', x, y - radius - 10)
    c.fillText('−b 蓝', x, y + radius + 10)
  } else {
    // 75% BT.709 色条的 Cb/Cr 目标框。
    const targets = [[-.229, 1], [-.771, -.908], [1, -.092], [.229, -1], [.771, .908], [-1, .092]]
    targets.forEach(([cb, cr], i) => {
      const u = x + radius * .75 * cb, v = y - radius * .75 * cr
      line(c, x, y, u, v, '#ffffff18')
      c.fillStyle = c.strokeStyle = [...rgb, '#68dfec', '#ed8cef', '#e7d869'][i]
      c.strokeRect(u - 3, v - 3, 6, 6)
      c.fillText(['R', 'G', 'B', 'C', 'M', 'Y'][i], u + cb * 12, v - cr * 12)
    })
  }
}

export function drawScope(canvas: HTMLCanvasElement, view: View, measurement: Measurement,
                          base: Analysis, log: boolean, more?: Details) {
  const w = canvas.clientWidth, h = canvas.clientHeight
  const c = canvas.getContext('2d')
  if (!w || !h || !c) return
  const ratio = Math.min(3, Math.max(1.5, window.devicePixelRatio || 1))
  canvas.width = Math.round(w * ratio); canvas.height = Math.round(h * ratio)
  c.setTransform(ratio, 0, 0, ratio, 0, 0)
  c.font = '11px system-ui, sans-serif'
  if (view === 'vector' || view === 'lab' || view === 'hue') return polar(c, view, w, h, base, more)
  const { histogram } = measurement
  const splits = view === 'parade' ? 3 : 4
  for (let i = 1; i < splits; i++) line(c, i * w / splits, 0, i * w / splits, h)
  if (view !== 'channels') {
    for (let i = 1; i <= 3; i++) line(c, 0, h * i / 4, w, h * i / 4, '#ffffff14')
  }
  if (view === 'wave') {
    wave(c, base.scopes[0], [146, 255, 212], 0, w, h)
  } else if (view === 'parade') {
    const colors = [[255, 102, 120], [85, 235, 148], [95, 170, 255]]
    colors.forEach((color, i) => wave(c, base.scopes[i + 1], color, i * w / 3, w / 3, h))
  } else if (view === 'channels') {
    channels.forEach((key, i) => {
      const top = i * h / 3, bottom = (i + 1) * h / 3
      bars(c, histogram[key], 0, w, top + 6, bottom - 3, Math.max(1, ...histogram[key]), rgb[i], log)
      if (i) line(c, 0, top, w, top)
      c.fillStyle = rgb[i]; c.fillText('RGB'[i], 7, top + 14)
    })
  } else if (view === 'rgb') {
    const max = Math.max(1, ...histogram.red, ...histogram.green, ...histogram.blue)
    c.globalCompositeOperation = 'screen'
    channels.forEach((key, i) => bars(c, histogram[key], 0, w, 7, h - 4, max, rgb[i], log))
  } else {
    const bins = view === 'saturation' ? base.colors.saturation : histogram[view]
    const color = view === 'luminance' ? '#d5e9fa' : view === 'saturation' ? '#6bddbe' : rgb[channels.indexOf(view)]
    bars(c, bins, 0, w, 8, h - 10, Math.max(1, ...bins), color, log)
    const g = c.createLinearGradient(0, 0, w, 0)
    g.addColorStop(0, view === 'saturation' ? '#939393' : '#000')
    g.addColorStop(1, view === 'luminance' ? '#fff' : color)
    c.fillStyle = g; c.fillRect(0, h - 7, w, 4)
  }
}
