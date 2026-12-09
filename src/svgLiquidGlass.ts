import type { LiquidGlassPresetName } from './liquidGlassPolicy'

export interface SvgLiquidGlassOpticalConfig {
  /** 边缘折射强度，与 liquidGL 的 refraction 对齐。 */
  refraction: number
  /** 边缘斜面深度，与 liquidGL 的 bevelDepth 对齐。 */
  bevelDepth: number
  /** 边缘斜面宽度（占短边比例），与 liquidGL 的 bevelWidth 对齐。 */
  bevelWidth: number
  /** 光学柔焦（SVG feGaussianBlur stdDeviation，CSS px）。 */
  blurPx: number
  /** 透镜中心微放大倍率。 */
  magnify: number
  /** 色彩饱和度倍率，提升玻璃通透感。 */
  saturate: number
  /** 微色散通道相对偏移比例（0 表示关闭三通道分离以进一步省算力）。 */
  chromaticSpread: number
  /** 位移像素上限（CSS px），避免极端大尺寸容器在边缘产生过度拉扯。 */
  maxDisplacementPx: number
  /** 玻璃底层乘法着色 [r, g, b] (0~255)，与 liquidGL 的 `mix(rgb, rgb * tint, a)` 数学等价。 */
  tintRgb: readonly [number, number, number] | null
  tintAlpha: number
}

/**
 * 方案 A（原生 SVG `<feDisplacementMap>` 实时 `backdrop-filter` 折射）的光学预设。
 * 参数严格对齐 `LIQUID_GLASS_PRESETS` 与 `theme.css` 中的 `::before` / `::after` 视觉规范，
 * 保证在 Chromium 桌面端零 Canvas/零 WebGL/零 DOM 光栅化，同时视觉观感与 liquidGL 高度统一。
 */
export const SVG_LIQUID_GLASS_PRESETS: Record<LiquidGlassPresetName, SvgLiquidGlassOpticalConfig> = {
  topbar: {
    refraction: 0.018,
    bevelDepth: 0.064,
    bevelWidth: 0.16,
    blurPx: 11,
    magnify: 1.02,
    saturate: 1.12,
    chromaticSpread: 0,
    maxDisplacementPx: 14,
    tintRgb: [255, 255, 255],
    tintAlpha: 0.72,
  },
  sidebar: {
    refraction: 0.02,
    bevelDepth: 0.072,
    bevelWidth: 0.14,
    blurPx: 8,
    magnify: 1.02,
    saturate: 1.1,
    chromaticSpread: 0,
    maxDisplacementPx: 16,
    tintRgb: [255, 255, 255],
    tintAlpha: 0.24,
  },
  adminSidebar: {
    refraction: 0.018,
    bevelDepth: 0.068,
    bevelWidth: 0.14,
    blurPx: 9,
    magnify: 1.02,
    saturate: 1.12,
    chromaticSpread: 0,
    maxDisplacementPx: 16,
    tintRgb: [15, 23, 42],
    tintAlpha: 0.56,
  },
  darkHeader: {
    refraction: 0.016,
    bevelDepth: 0.06,
    bevelWidth: 0.16,
    blurPx: 11,
    magnify: 1.02,
    saturate: 1.12,
    chromaticSpread: 0,
    maxDisplacementPx: 14,
    tintRgb: [15, 23, 42],
    tintAlpha: 0.68,
  },
  floatingDock: {
    refraction: 0.032,
    bevelDepth: 0.105,
    bevelWidth: 0.28,
    blurPx: 1.8,
    magnify: 1.06,
    saturate: 1.15,
    chromaticSpread: 0.1,
    maxDisplacementPx: 26,
    tintRgb: [255, 255, 255],
    tintAlpha: 0.08,
  },
  heroBadge: {
    refraction: 0.024,
    bevelDepth: 0.088,
    bevelWidth: 0.22,
    blurPx: 6,
    magnify: 1.04,
    saturate: 1.12,
    chromaticSpread: 0.07,
    maxDisplacementPx: 16,
    tintRgb: [255, 255, 255],
    tintAlpha: 0.14,
  },
}

/**
 * 生成与 `liquidGL` 片元着色器 `mix(rgb, rgb * tint.rgb, tint.a)` 数学等价的
 * SVG `<feColorMatrix type="matrix">` 20 元数组字符串。
 * 返回 null 表示单位矩阵（白色 tint 乘以 1 不改变像素，无需额外滤镜原语）。
 */
export function buildTintColorMatrix(
  tintRgb: readonly [number, number, number] | null,
  tintAlpha: number,
): string | null {
  if (!tintRgb || tintAlpha <= 0) return null
  const a = clamp(tintAlpha, 0, 1)
  const sr = 1 - a + a * (tintRgb[0] / 255)
  const sg = 1 - a + a * (tintRgb[1] / 255)
  const sb = 1 - a + a * (tintRgb[2] / 255)
  if (Math.abs(sr - 1) < 0.002 && Math.abs(sg - 1) < 0.002 && Math.abs(sb - 1) < 0.002) {
    return null
  }
  return `${sr.toFixed(4)} 0 0 0 0  0 ${sg.toFixed(4)} 0 0 0  0 0 ${sb.toFixed(4)} 0 0  0 0 0 1 0`
}

export interface QuantizedGlassBox {
  width: number
  height: number
  radius: number
}

export interface DisplacementFieldResult {
  mapWidth: number
  mapHeight: number
  /** 传给 `<feDisplacementMap scale="..." />` 的基准位移幅度（CSS px）。 */
  scalePx: number
  /** 编码后的 RGBA8 位移贴图：R=X 位移，G=Y 位移，128 表示 0 偏移。 */
  rgba: Uint8ClampedArray
}

export interface SvgDisplacementAsset {
  key: string
  dataUrl: string
  width: number
  height: number
  radius: number
  scalePx: number
}

const MAX_MAP_EDGE = 144
const MIN_MAP_EDGE = 24
const CACHE_LIMIT = 40
const displacementCache = new Map<string, SvgDisplacementAsset>()

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value))
}

function smoothstep(edge0: number, edge1: number, x: number): number {
  if (edge1 <= edge0) return x < edge0 ? 0 : 1
  const t = clamp((x - edge0) / (edge1 - edge0), 0, 1)
  return t * t * (3 - 2 * t)
}

/**
 * 与 liquidGL 着色器同源的圆角矩形有向距离函数（SDF）：
 * 内部为负、边界为 0、外部为正。
 */
function udRoundBox(px: number, py: number, bx: number, by: number, r: number): number {
  const qx = Math.abs(px) - bx + r
  const qy = Math.abs(py) - by + r
  const ox = Math.max(qx, 0)
  const oy = Math.max(qy, 0)
  return Math.hypot(ox, oy) + Math.min(Math.max(qx, qy), 0) - r
}

/**
 * 与 liquidGL 片元着色器一致的圆角法线估算：
 * 四角处平滑过渡到圆弧径向法线，直边处垂直于边界向外，确保透镜折射自然连续无折痕。
 */
function cornerNormal(
  px: number,
  py: number,
  bx: number,
  by: number,
  r: number,
): [number, number] {
  const qx = Math.abs(px) - bx + r
  const qy = Math.abs(py) - by + r
  const mx = Math.max(qx, 0)
  const my = Math.max(qy, 0)
  const len = Math.hypot(mx, my)

  // 直边法线按离最近边的距离方向给出，避免长条形（如 topbar、floatingDock）中央拉伸失真。
  const distX = bx - Math.abs(px)
  const distY = by - Math.abs(py)
  let fx = 0
  let fy = 0
  if (distX < distY) {
    fx = px < 0 ? -1 : 1
  } else {
    fy = py < 0 ? -1 : 1
  }

  if (len <= 1e-4) {
    return [fx, fy]
  }
  const sx = px < 0 ? -1 : 1
  const sy = py < 0 ? -1 : 1
  const nx = (sx * mx) / len
  const ny = (sy * my) / len
  const w = smoothstep(0, Math.max(r * 0.5, 1), Math.min(mx, my))
  const rx = fx + (nx - fx) * w
  const ry = fy + (ny - fy) * w
  const rl = Math.hypot(rx, ry) || 1
  return [rx / rl, ry / rl]
}

/**
 * 量化玻璃宿主尺寸与圆角（按 4px 对齐），在窗口微调或动画期间大幅提高贴图缓存命中率。
 */
export function quantizeGlassBox(width: number, height: number, radius: number): QuantizedGlassBox {
  const safeW = Math.max(16, Math.round(width / 4) * 4)
  const safeH = Math.max(16, Math.round(height / 4) * 4)
  const maxR = Math.min(safeW, safeH) * 0.5
  const safeR = clamp(Math.round(radius / 2) * 2, 0, maxR)
  return { width: safeW, height: safeH, radius: safeR }
}

/**
 * 计算圆角矩形液态玻璃的二维位移场，并编码为 SVG `<feDisplacementMap>` 可直接消费的 RGBA8 数据。
 *
 * 相比 liquidGL 每帧在 GPU 上跑 49~65 次片元采样，本函数仅在组件尺寸变化时执行一次（< 0.5ms），
 * 随后全程交给浏览器原生合成器硬件加速，实现 0 WebGL 显存、0 DOM 光栅化、0 常驻 rAF。
 */
export function computeDisplacementField(
  width: number,
  height: number,
  radius: number,
  config: SvgLiquidGlassOpticalConfig,
): DisplacementFieldResult {
  const box = quantizeGlassBox(width, height, radius)
  const longest = Math.max(box.width, box.height)
  const downscale = longest > MAX_MAP_EDGE ? MAX_MAP_EDGE / longest : 1
  const mapWidth = clamp(Math.round(box.width * downscale), MIN_MAP_EDGE, MAX_MAP_EDGE)
  const mapHeight = clamp(Math.round(box.height * downscale), MIN_MAP_EDGE, MAX_MAP_EDGE)

  const bx = box.width * 0.5
  const by = box.height * 0.5
  const minDim = Math.min(box.width, box.height)
  const bevelPx = Math.max(2, config.bevelWidth * minDim)
  const magnifyFactor = 1 / Math.max(0.5, Math.min(2, config.magnify)) - 1

  const pixelCount = mapWidth * mapHeight
  const dxArr = new Float32Array(pixelCount)
  const dyArr = new Float32Array(pixelCount)

  let maxAbsDisp = 0

  for (let row = 0; row < mapHeight; row++) {
    const v = (row + 0.5) / mapHeight
    const py = (v - 0.5) * box.height
    for (let col = 0; col < mapWidth; col++) {
      const u = (col + 0.5) / mapWidth
      const px = (u - 0.5) * box.width

      const sd = udRoundBox(px, py, bx, by, box.radius)
      const depth = Math.max(0, -sd)
      const edge = 1 - smoothstep(0, bevelPx, depth)
      // 玻璃边缘透镜弯折：外缘曲率陡峭，中心平缓，与 liquidGL 的 edge * refraction + pow(edge, 10) * bevelDepth 一致。
      const offsetAmt = edge * config.refraction + Math.pow(edge, 10) * config.bevelDepth
      const [nx, ny] = cornerNormal(px, py, bx, by, box.radius)

      // 物理采样偏移（单位：CSS px）：
      // 1) 边缘斜面折射沿法线向外采样（左缘 dx < 0、右缘 dx > 0），将外侧背景拉入玻璃边形成凸面透镜收束；
      // 2) 中心微放大以短边 minDim 为尺度并在边缘衰减，避免 1200px 宽顶栏两端被水平放大拉偏。
      const refractScale = minDim * 3.1
      const centerWeight = (1 - edge) * (1 - edge)
      const magnifyScale = minDim * magnifyFactor * centerWeight
      let dx = nx * offsetAmt * refractScale + (u - 0.5) * magnifyScale
      let dy = ny * offsetAmt * refractScale + (v - 0.5) * magnifyScale

      // 边界外或极边缘做平滑限幅，避免采样越界产生锯齿。
      const mag = Math.hypot(dx, dy)
      if (mag > config.maxDisplacementPx) {
        const ratio = config.maxDisplacementPx / mag
        dx *= ratio
        dy *= ratio
      }

      const idx = row * mapWidth + col
      dxArr[idx] = dx
      dyArr[idx] = dy
      const peak = Math.max(Math.abs(dx), Math.abs(dy))
      if (peak > maxAbsDisp) maxAbsDisp = peak
    }
  }

  const safeMax = Math.max(0.5, maxAbsDisp)
  const rgba = new Uint8ClampedArray(pixelCount * 4)
  for (let i = 0; i < pixelCount; i++) {
    const o = i * 4
    // feDisplacementMap: offset = scale * (channel/255 - 0.5)
    // 取 scale = safeMax * 2，则 channel = 127.5 + (disp / safeMax) * 127.5
    rgba[o] = clamp(Math.round(127.5 + (dxArr[i] / safeMax) * 127.5), 0, 255)
    rgba[o + 1] = clamp(Math.round(127.5 + (dyArr[i] / safeMax) * 127.5), 0, 255)
    rgba[o + 2] = 128
    rgba[o + 3] = 255
  }

  return {
    mapWidth,
    mapHeight,
    scalePx: Number((safeMax * 2).toFixed(2)),
    rgba,
  }
}

/**
 * 生成并缓存指定尺寸与预设的 SVG 位移贴图 PNG DataURL。
 * 使用 `color-interpolation-filters="sRGB"` 与精确像素宽高配合，确保 128 中点零偏移。
 */
export function getOrCreateSvgDisplacementAsset(
  preset: LiquidGlassPresetName,
  width: number,
  height: number,
  radius: number,
): SvgDisplacementAsset | null {
  if (typeof document === 'undefined') return null
  const box = quantizeGlassBox(width, height, radius)
  const key = `${preset}:${box.width}x${box.height}:${box.radius}`
  const cached = displacementCache.get(key)
  if (cached) {
    // 命中时刷新 LRU 顺序。
    displacementCache.delete(key)
    displacementCache.set(key, cached)
    return cached
  }

  const config = SVG_LIQUID_GLASS_PRESETS[preset]
  const field = computeDisplacementField(box.width, box.height, box.radius, config)
  const canvas = document.createElement('canvas')
  canvas.width = field.mapWidth
  canvas.height = field.mapHeight
  const ctx = canvas.getContext('2d')
  if (!ctx) return null

  const imageData = ctx.createImageData(field.mapWidth, field.mapHeight)
  imageData.data.set(field.rgba)
  ctx.putImageData(imageData, 0, 0)
  const dataUrl = canvas.toDataURL('image/png')
  canvas.width = 0
  canvas.height = 0

  const asset: SvgDisplacementAsset = {
    key,
    dataUrl,
    width: box.width,
    height: box.height,
    radius: box.radius,
    scalePx: field.scalePx,
  }

  if (displacementCache.size >= CACHE_LIMIT) {
    const oldestKey = displacementCache.keys().next().value
    if (oldestKey) displacementCache.delete(oldestKey)
  }
  displacementCache.set(key, asset)
  return asset
}
