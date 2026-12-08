export type LiquidGlassPresetName =
  | 'topbar'
  | 'sidebar'
  | 'adminSidebar'
  | 'darkHeader'
  | 'floatingDock'
  | 'heroBadge'

export interface LiquidGlassPresetConfig {
  resolution: number
  refraction: number
  aberration: number
  bevelDepth: number
  bevelWidth: number
  frost: number
  magnify: number
  shadow: boolean
  specular: boolean
  reveal: 'none' | 'fade'
  tilt: boolean
  draggable: boolean
  interaction: 'none' | 'fluid'
  interactionStrength?: number
  interactionRadius?: number
  interactionViscosity?: number
  tint: string | null
  zIndex: number
}

/**
 * 面向 PhotoLib 性能与视觉平衡的 liquidGL 预设：
 * - 全部关闭 `specular`：liquidGL 在 `specular: true` 时会因为高光时间动画每帧持续重绘；
 *   关闭后依赖 `_renderSignature` 在静止时 0 GPU 绘制，改由 CSS 内描边提供静态玻璃高光。
 * - 全部关闭 `shadow`：避免 liquidGL 额外挂 DOM 阴影层，阴影由宿主容器 CSS 统一绘制。
 * - `resolution` 控制在 1.0~1.25（低于默认 2.0），在柔焦折射下画质几乎无损，但显存与光栅化耗时降低约 75%。
 * - `reveal: 'none'`：初始化前由 CSS `backdrop-filter` 顶上，就绪后无缝接管，避免 1 秒淡入空白闪烁。
 */
export const LIQUID_GLASS_PRESETS: Record<LiquidGlassPresetName, LiquidGlassPresetConfig> = {
  topbar: {
    resolution: 1.0,
    refraction: 0.018,
    aberration: 0.014,
    bevelDepth: 0.064,
    bevelWidth: 0.14,
    frost: 3.4,
    magnify: 1.02,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'none',
    tint: 'rgba(255, 255, 255, 0.72)',
    zIndex: 1,
  },
  sidebar: {
    resolution: 0.75,
    refraction: 0.02,
    aberration: 0.016,
    bevelDepth: 0.072,
    bevelWidth: 0.14,
    frost: 2.0,
    magnify: 1.02,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'fluid',
    interactionStrength: 0.22,
    interactionRadius: 0.34,
    interactionViscosity: 0.76,
    tint: 'rgba(255, 255, 255, 0.24)',
    zIndex: 1,
  },
  adminSidebar: {
    resolution: 0.75,
    refraction: 0.018,
    aberration: 0.016,
    bevelDepth: 0.068,
    bevelWidth: 0.14,
    frost: 2.2,
    magnify: 1.02,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'fluid',
    interactionStrength: 0.22,
    interactionRadius: 0.34,
    interactionViscosity: 0.76,
    tint: 'rgba(15, 23, 42, 0.56)',
    zIndex: 1,
  },
  darkHeader: {
    resolution: 1.0,
    refraction: 0.016,
    aberration: 0.014,
    bevelDepth: 0.06,
    bevelWidth: 0.14,
    frost: 3.4,
    magnify: 1.02,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'none',
    tint: 'rgba(15, 23, 42, 0.68)',
    zIndex: 1,
  },
  floatingDock: {
    resolution: 1.0,
    refraction: 0.03,
    aberration: 0.024,
    bevelDepth: 0.095,
    bevelWidth: 0.24,
    frost: 0.9,
    magnify: 1.06,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'fluid',
    interactionStrength: 0.3,
    interactionRadius: 0.4,
    interactionViscosity: 0.72,
    tint: 'rgba(255, 255, 255, 0.08)',
    zIndex: 1,
  },
  heroBadge: {
    resolution: 1.25,
    refraction: 0.024,
    aberration: 0.02,
    bevelDepth: 0.088,
    bevelWidth: 0.18,
    frost: 1.8,
    magnify: 1.04,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'fluid',
    interactionStrength: 0.28,
    interactionRadius: 0.42,
    interactionViscosity: 0.72,
    tint: 'rgba(255, 255, 255, 0.14)',
    zIndex: 1,
  },
}

export const LIQUID_GLASS_MIN_VIEWPORT_WIDTH = 768
export const LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS = 450

export interface LiquidGlassEnvironment {
  prefersReducedMotion: boolean
  viewportWidth: number
  saveData?: boolean
  deviceMemory?: number
  hardwareConcurrency?: number
  hasGpuBackend: boolean
}

/**
 * 判定当前设备与偏好下是否启用 WebGPU/WebGL 实时折射。
 * 返回 false 时界面仍保留轻量 CSS `backdrop-filter` 液态玻璃质感，不下载 liquid-gl 分包。
 */
export function shouldEnableLiquidGL(env: LiquidGlassEnvironment): boolean {
  if (!env.hasGpuBackend) return false
  if (env.prefersReducedMotion) return false
  if (env.saveData) return false
  if (env.viewportWidth < LIQUID_GLASS_MIN_VIEWPORT_WIDTH) return false
  if (typeof env.deviceMemory === 'number' && env.deviceMemory <= 2) return false
  if (typeof env.hardwareConcurrency === 'number' && env.hardwareConcurrency <= 2) return false
  return true
}

/**
 * 判定图片地址是否同源或内联（data:/blob:）。
 * PhotoLib 生产环境的签名缩略图一律走 no-cors（见 `src/previewImage.ts`），
 * 跨域且未声明 `crossOrigin` 的 `<img>` 不能让 liquidGL 内部光栅器另起 CORS 请求去抓，
 * 否则会撞上已缓存的无头响应并刷屏报错；同源 / data / blob 图片则直接从 DOM 像素安全绘制。
 */
export function isSameOriginOrInlineImageUrl(src: string | null | undefined, pageOrigin: string): boolean {
  if (!src) return true
  const trimmed = src.trim()
  if (!trimmed) return true
  if (/^(data:|blob:)/i.test(trimmed)) return true
  try {
    return new URL(trimmed, pageOrigin).origin === pageOrigin
  } catch {
    return false
  }
}

/**
 * 限制动态路由切换 / 内容加载触发重拍快照的频率，避免密集 DOM 更新反复光栅化。
 */
export function computeSnapshotDebounceMs(
  elapsedSinceLastMs: number,
  baseDelayMs = 160,
  minIntervalMs = LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS,
): number {
  const safeBase = Math.max(0, baseDelayMs)
  const remaining = Math.max(0, minIntervalMs - Math.max(0, elapsedSinceLastMs))
  return Math.max(safeBase, remaining)
}
