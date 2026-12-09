export type LiquidGlassPresetName =
  | 'topbar'
  | 'sidebar'
  | 'adminSidebar'
  | 'darkHeader'
  | 'floatingDock'
  | 'heroBadge'

/**
 * 液态玻璃实际渲染引擎：
 * - `svg-backdrop`（方案 A，优先）：纯 CSS `backdrop-filter: url(#svg)` + SDF 位移贴图，
 *   由浏览器原生合成器执行真实边缘透镜折射，0 DOM 光栅化、0 WebGL 显存、0 rAF 空转，
 *   且天然支持实时折射生产环境的跨域 no-cors 照片缩略图。
 * - `liquid-gl`（方案 C，自动回退）：不支持 SVG backdrop-filter 的桌面浏览器（如 Safari / Firefox）
 *   自动切到经过性能调优的 WebGPU/WebGL 折射，保证同等视觉体验。
 * - `css`：移动端、弱设备、省流模式或减少动态偏好下的轻量 CSS `backdrop-filter` 兜底。
 */
export type LiquidGlassEngine = 'svg-backdrop' | 'liquid-gl' | 'css'

export type LiquidGlassModeOverride = 'auto' | LiquidGlassEngine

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
 * 方案 C（liquidGL 自动回退路径）的调优预设：
 * - 全部关闭 `specular` 与 `interaction: 'fluid'`：
 *   彻底杜绝 `specular` 定时动画以及 `fluid` 监听全局 `pointermove` 导致的跨 Renderer 连锁 60~120fps GPU 重绘，
 *   真正实现静止与鼠标自由移动时的 0 GPU 绘制。
 * - 全部关闭 `shadow`：阴影由宿主容器 CSS 统一绘制。
 * - 强磨砂预设（topbar / sidebar / adminSidebar / darkHeader）关闭 `aberration`（0）：
 *   在 `frost >= 2.0` 柔焦下视觉肉眼无差，却可将片元着色器每像素纹理采样从 49~65 次降至 17 次（降耗 ~70%）。
 *   通透焦点预设（floatingDock / heroBadge）保留微色散以维持水晶级边缘质感。
 * - `resolution` 控制在 0.5~0.85：在保证清晰度的前提下大幅压缩整页快照的 CPU 内存与 GPU 显存。
 * - `reveal: 'none'`：初始化前由 CSS `backdrop-filter` 顶上，就绪后无缝接管，避免 1 秒淡入空白闪烁。
 */
export const LIQUID_GLASS_PRESETS: Record<LiquidGlassPresetName, LiquidGlassPresetConfig> = {
  topbar: {
    resolution: 0.75,
    refraction: 0.018,
    aberration: 0,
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
    resolution: 0.5,
    refraction: 0.02,
    aberration: 0,
    bevelDepth: 0.072,
    bevelWidth: 0.14,
    frost: 2.0,
    magnify: 1.02,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'none',
    tint: 'rgba(255, 255, 255, 0.24)',
    zIndex: 1,
  },
  adminSidebar: {
    resolution: 0.5,
    refraction: 0.018,
    aberration: 0,
    bevelDepth: 0.068,
    bevelWidth: 0.14,
    frost: 2.2,
    magnify: 1.02,
    shadow: false,
    specular: false,
    reveal: 'none',
    tilt: false,
    draggable: false,
    interaction: 'none',
    tint: 'rgba(15, 23, 42, 0.56)',
    zIndex: 1,
  },
  darkHeader: {
    resolution: 0.75,
    refraction: 0.016,
    aberration: 0,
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
    resolution: 0.85,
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
    interaction: 'none',
    tint: 'rgba(255, 255, 255, 0.08)',
    zIndex: 1,
  },
  heroBadge: {
    resolution: 0.75,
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
    interaction: 'none',
    tint: 'rgba(255, 255, 255, 0.14)',
    zIndex: 1,
  },
}

export const LIQUID_GLASS_MIN_VIEWPORT_WIDTH = 768
export const LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS = 650
export const LIQUID_GLASS_MAX_SNAPSHOT_HEIGHT_PX = 5200

export interface LiquidGlassEnvironment {
  prefersReducedMotion: boolean
  viewportWidth: number
  saveData?: boolean
  deviceMemory?: number
  hardwareConcurrency?: number
  hasGpuBackend: boolean
  /** 浏览器是否真正支持 `backdrop-filter: url(#svg-filter)`（Chromium / Blink 桌面端）。 */
  supportsSvgBackdropFilter?: boolean
  /** 可选模式覆盖（如通过 `?liquid-glass=svg|liquidgl|css` 进行视觉回归或调试）。 */
  modeOverride?: LiquidGlassModeOverride
}

/**
 * 判定当前浏览器是否真正支持 `backdrop-filter: url(#svg-filter)`：
 * Firefox 与 Safari 虽然对 `CSS.supports('backdrop-filter', 'url(#x)')` 返回 true，
 * 但不会将 SVG 滤镜真正作用在 backdrop 帧缓冲上；目前只有 Blink/Chromium 引擎原生支持。
 * 识别为非 Blink 引擎时必须返回 false，让其自动平滑切换到方案 C（liquidGL）。
 */
export function detectSvgBackdropFilterSupport(
  userAgent: string,
  cssSupportsBackdropUrl: boolean,
): boolean {
  if (!cssSupportsBackdropUrl) return false
  const ua = userAgent || ''
  // 排除 Firefox 与 iOS WebKit（CriOS / FxiOS / EdgiOS 底层仍是 WebKit，不支持 SVG backdrop-filter）
  if (/(Firefox|FxiOS|CriOS|EdgiOS|OPiOS)\//i.test(ua)) return false
  // 必须匹配桌面端 Blink/Chromium 家族（Chrome / Chromium / Edge / Opera / Brave 等）
  return /(Chrome|Chromium|Edg|OPR)\/\d+/i.test(ua)
}

/**
 * 解析 URL 查询参数中的液态玻璃模式覆盖（兼容 HashRouter 的 search 与 hash 内查询串）。
 * 支持：`?liquid-glass=svg`（强制方案 A）、`?liquid-glass=liquidgl`（强制方案 C）、`?liquid-glass=css`。
 */
export function parseLiquidGlassModeOverride(
  locationSearch: string,
  locationHash = '',
): LiquidGlassModeOverride {
  const candidates = [locationSearch]
  const hashQueryIndex = locationHash.indexOf('?')
  if (hashQueryIndex >= 0) {
    candidates.push(locationHash.slice(hashQueryIndex))
  }
  for (const raw of candidates) {
    if (!raw) continue
    const value = new URLSearchParams(raw).get('liquid-glass')?.trim().toLowerCase()
    if (value === 'svg' || value === 'svg-backdrop' || value === 'a') return 'svg-backdrop'
    if (value === 'liquidgl' || value === 'liquid-gl' || value === 'webgl' || value === 'c') return 'liquid-gl'
    if (value === 'css' || value === 'off') return 'css'
  }
  return 'auto'
}

/**
 * 判定当前设备与偏好下是否满足启用增强液态玻璃折射的基础条件。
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
 * 双引擎决策器（方案 A 优先 → 方案 C 自动回退 → CSS 兜底）：
 * 1. 基础偏好/设备门槛不通过时一律回退 `'css'`，零额外分包与算力消耗；
 * 2. 优先选用 `'svg-backdrop'`（方案 A），无需下载 `liquid-gl` 分包；
 * 3. 若浏览器不支持 SVG backdrop-filter，自动切换到调优后的 `'liquid-gl'`（方案 C）。
 */
export function selectLiquidGlassEngine(env: LiquidGlassEnvironment): LiquidGlassEngine {
  const override = env.modeOverride ?? 'auto'
  if (override === 'css') return 'css'

  // 设备/偏好门槛（窄屏、省流、弱设备、减少动态偏好）始终优先保护用户体验。
  if (env.prefersReducedMotion) return 'css'
  if (env.saveData) return 'css'
  if (env.viewportWidth < LIQUID_GLASS_MIN_VIEWPORT_WIDTH) return 'css'
  if (typeof env.deviceMemory === 'number' && env.deviceMemory <= 2) return 'css'
  if (typeof env.hardwareConcurrency === 'number' && env.hardwareConcurrency <= 2) return 'css'

  if (override === 'svg-backdrop') {
    return env.supportsSvgBackdropFilter ? 'svg-backdrop' : (env.hasGpuBackend ? 'liquid-gl' : 'css')
  }
  if (override === 'liquid-gl') {
    return env.hasGpuBackend ? 'liquid-gl' : 'css'
  }

  if (env.supportsSvgBackdropFilter) return 'svg-backdrop'
  if (env.hasGpuBackend) return 'liquid-gl'
  return 'css'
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
  baseDelayMs = 180,
  minIntervalMs = LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS,
): number {
  const safeBase = Math.max(0, baseDelayMs)
  const remaining = Math.max(0, minIntervalMs - Math.max(0, elapsedSinceLastMs))
  return Math.max(safeBase, remaining)
}
