import { useEffect, useId, useRef, useState } from 'react'
import type { LiquidGLFactory, LiquidGLLens, LiquidGLRendererLike } from 'liquid-gl'
import {
  computeSnapshotDebounceMs,
  detectSvgBackdropFilterSupport,
  isSameOriginOrInlineImageUrl,
  LIQUID_GLASS_MAX_SNAPSHOT_HEIGHT_PX,
  LIQUID_GLASS_PRESETS,
  LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS,
  parseLiquidGlassModeOverride,
  selectLiquidGlassEngine,
  type LiquidGlassEngine,
  type LiquidGlassEnvironment,
  type LiquidGlassPresetName,
} from './liquidGlassPolicy'
import {
  buildTintColorMatrix,
  getOrCreateSvgDisplacementAsset,
  SVG_LIQUID_GLASS_PRESETS,
  type SvgDisplacementAsset,
} from './svgLiquidGlass'

export interface LiquidGlassSurfaceProps {
  /** 视觉与性能预设，统一控制折射率、色散、柔焦与空闲零绘制策略。 */
  preset: LiquidGlassPresetName
  /** 被折射的背景容器选择器（建议限定到内容区域，避免对整个 body 光栅化）。 */
  snapshot: string
  /** 路由或布局变化键；变化后防抖刷新背景快照，确保 SPA 切换后折射内容同步。 */
  refreshKey?: string | number
  /** 覆盖当前元素是否启用增强液态玻璃折射。 */
  disabled?: boolean
  className?: string
}

let cachedLiquidGLModule: Promise<LiquidGLFactory> | null = null
let cachedHasGpu: boolean | null = null
let cachedSvgBackdropSupport: boolean | null = null
const wrappedRenderers = new WeakSet<LiquidGLRendererLike>()
const rendererLastCaptureAt = new WeakMap<LiquidGLRendererLike, number>()
const rendererPendingCaptureTimer = new WeakMap<LiquidGLRendererLike, number>()

interface LiquidGLRendererInternal extends LiquidGLRendererLike {
  _snapshotResolution?: number
}

function loadLiquidGL(): Promise<LiquidGLFactory> {
  if (!cachedLiquidGLModule) {
    cachedLiquidGLModule = import('liquid-gl').then((mod) => mod.default)
  }
  return cachedLiquidGLModule
}

function detectSvgBackdropSupport(): boolean {
  if (cachedSvgBackdropSupport !== null) return cachedSvgBackdropSupport
  if (typeof window === 'undefined' || typeof navigator === 'undefined') {
    cachedSvgBackdropSupport = false
    return false
  }
  const cssSupports =
    typeof CSS !== 'undefined' &&
    typeof CSS.supports === 'function' &&
    CSS.supports('backdrop-filter', 'url(#lg-probe)')
  cachedSvgBackdropSupport = detectSvgBackdropFilterSupport(navigator.userAgent, cssSupports)
  return cachedSvgBackdropSupport
}

function detectGpuBackend(): boolean {
  if (cachedHasGpu !== null) return cachedHasGpu
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    cachedHasGpu = false
    return false
  }
  if (typeof navigator !== 'undefined' && 'gpu' in navigator) {
    cachedHasGpu = true
    return true
  }
  try {
    const canvas = document.createElement('canvas')
    const gl = canvas.getContext('webgl2') || canvas.getContext('webgl')
    if (gl) {
      gl.getExtension('WEBGL_lose_context')?.loseContext()
      cachedHasGpu = true
      return true
    }
  } catch {
    // 浏览器禁用 WebGL 时平滑回退到 CSS 玻璃效果。
  }
  cachedHasGpu = false
  return false
}

function readEnvironment(): LiquidGlassEnvironment {
  const nav = navigator as Navigator & {
    deviceMemory?: number
    connection?: { saveData?: boolean }
  }
  const modeOverride = parseLiquidGlassModeOverride(window.location.search, window.location.hash)
  const supportsSvgBackdropFilter = detectSvgBackdropSupport()
  // 方案 A 可用且未显式强制切到方案 C 时，不必探测 WebGL context，避免额外创建/释放上下文。
  const needGpuProbe = modeOverride === 'liquid-gl' || !supportsSvgBackdropFilter
  return {
    prefersReducedMotion: window.matchMedia?.('(prefers-reduced-motion: reduce)').matches ?? false,
    viewportWidth: window.innerWidth,
    saveData: Boolean(nav.connection?.saveData),
    deviceMemory: nav.deviceMemory,
    hardwareConcurrency: nav.hardwareConcurrency,
    hasGpuBackend: needGpuProbe ? detectGpuBackend() : true,
    supportsSvgBackdropFilter,
    modeOverride,
  }
}

function readBorderRadiusPx(el: HTMLElement, width: number, height: number): number {
  const raw = window.getComputedStyle(el).borderTopLeftRadius.split(' ')[0]?.trim() ?? '0'
  let radius = 0
  if (raw.endsWith('%')) {
    radius = (Math.min(width, height) * (parseFloat(raw) || 0)) / 100
  } else {
    radius = parseFloat(raw) || 0
  }
  return Math.min(radius, Math.min(width, height) * 0.5)
}

/**
 * 在 liquidGL 光栅化之前扫描目标容器内的图片：
 * 同源 / data: / blob: 图片照常参与折射；
 * 跨域且未声明 crossOrigin 的图片标记忽略，避免触发重复 CORS 请求或撞上 no-cors 缓存报错。
 */
function markCrossOriginNoCorsImages(root: ParentNode | null | undefined) {
  if (!root || typeof window === 'undefined') return
  const origin = window.location.origin
  const images = root.querySelectorAll('img')
  for (const img of images) {
    const src = img.currentSrc || img.getAttribute('src')
    if (img.crossOrigin || isSameOriginOrInlineImageUrl(src, origin)) {
      if (img.getAttribute('data-liquid-ignore') === 'cross-origin') {
        img.removeAttribute('data-liquid-ignore')
      }
    } else if (!img.hasAttribute('data-liquid-ignore')) {
      img.setAttribute('data-liquid-ignore', 'cross-origin')
    }
  }
}

/**
 * 为方案 C 的 liquidGL renderer 安装统一节流与长页显存护栏：
 * - 拦截 liquidGL 内部 ResizeObserver / removeLens 引发的连环整页光栅化，合并到最小间隔内；
 * - 页面高度超过阈值时温和压缩快照倍率，防止百图长页产生超大纹理与主线程长帧；
 * - 后台标签页直接跳过光栅化。
 */
function guardRenderer(renderer: LiquidGLRendererLike | null | undefined, baseResolution: number) {
  if (!renderer || wrappedRenderers.has(renderer) || typeof renderer.captureSnapshot !== 'function') {
    return
  }
  wrappedRenderers.add(renderer)
  // 构造函数内部已完成首帧 captureSnapshot，立刻记下时间戳避免紧接其后的 ResizeObserver 重复拍。
  rendererLastCaptureAt.set(renderer, Date.now())
  const internal = renderer as LiquidGLRendererInternal
  const originalCapture = renderer.captureSnapshot.bind(renderer)

  const runCapture = () => {
    const pending = rendererPendingCaptureTimer.get(renderer)
    if (pending !== undefined) {
      window.clearTimeout(pending)
      rendererPendingCaptureTimer.delete(renderer)
    }
    if (typeof document !== 'undefined' && document.hidden) return false
    if (renderer._destroyed) return false

    const target = renderer.snapshotTarget
    if (!target || !target.isConnected || target.scrollWidth <= 0 || target.scrollHeight <= 0) {
      return false
    }
    markCrossOriginNoCorsImages(target)
    if (typeof internal._snapshotResolution === 'number') {
      const scrollHeight = target.scrollHeight || 0
      if (scrollHeight > LIQUID_GLASS_MAX_SNAPSHOT_HEIGHT_PX) {
        const capped = Math.max(
          0.35,
          Math.min(baseResolution, baseResolution * (LIQUID_GLASS_MAX_SNAPSHOT_HEIGHT_PX / scrollHeight)),
        )
        internal._snapshotResolution = Number(capped.toFixed(2))
      } else {
        internal._snapshotResolution = baseResolution
      }
    }

    rendererLastCaptureAt.set(renderer, Date.now())
    return originalCapture()
  }

  renderer.captureSnapshot = () => {
    if (typeof document !== 'undefined' && document.hidden) return false
    if (renderer._destroyed) return false

    const last = rendererLastCaptureAt.get(renderer) ?? 0
    const elapsed = Date.now() - last
    if (elapsed < LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS) {
      if (!rendererPendingCaptureTimer.has(renderer)) {
        const wait = Math.max(80, LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS - elapsed)
        const timer = window.setTimeout(() => {
          rendererPendingCaptureTimer.delete(renderer)
          void runCapture()
        }, wait)
        rendererPendingCaptureTimer.set(renderer, timer)
      }
      return false
    }
    return runCapture()
  }
}

function scheduleIdle(task: () => void): () => void {
  const win = window as Window & {
    requestIdleCallback?: (cb: () => void, opts?: { timeout: number }) => number
    cancelIdleCallback?: (handle: number) => void
  }
  if (typeof win.requestIdleCallback === 'function') {
    const id = win.requestIdleCallback(task, { timeout: 220 })
    return () => win.cancelIdleCallback?.(id)
  }
  const timer = window.setTimeout(task, 90)
  return () => window.clearTimeout(timer)
}

/**
 * 双引擎液态玻璃背景折射层：
 * - **方案 A（优先，`'svg-backdrop'`）**：Chromium 桌面端采用原生 CSS `backdrop-filter: url(#svg)`
 *   + 圆角矩形 SDF 位移贴图，直接由浏览器合成器对真实屏幕帧缓冲做边缘折射，
 *   0 DOM 光栅化、0 WebGL/WebGPU 显存、0 rAF 空转、0 `liquid-gl` 分包下载，且能实时折射跨域缩略图；
 * - **方案 C（自动回退，`'liquid-gl'`）**：不支持 SVG backdrop-filter 的桌面浏览器（如 Safari / Firefox）
 *   自动懒加载调优版 `liquid-gl`，关闭全局流体连锁重绘与多余色散采样并强制节流光栅化；
 * - **CSS 兜底（`'css'`）**：移动端、弱设备、省流或减少动态偏好下保持轻量纯 CSS 磨砂玻璃。
 */
export default function LiquidGlassSurface({
  preset,
  snapshot,
  refreshKey,
  disabled = false,
  className = '',
}: LiquidGlassSurfaceProps) {
  const rawId = useId()
  const safeId = rawId.replace(/[^a-zA-Z0-9_-]/g, '')
  const targetId = `lg-${safeId}`
  const filterId = `lg-svg-${safeId}`
  const backdropRef = useRef<HTMLDivElement>(null)
  const lensRef = useRef<LiquidGLLens | null>(null)
  const activeEngineRef = useRef<LiquidGlassEngine>('css')
  const [svgAsset, setSvgAsset] = useState<SvgDisplacementAsset | null>(null)

  useEffect(() => {
    const node = backdropRef.current
    const host = (node?.closest('.liquid-glass-host') as HTMLElement | null) ?? node?.parentElement
    if (!node || !host || disabled) {
      setSvgAsset(null)
      activeEngineRef.current = 'css'
      if (host) {
        host.removeAttribute('data-liquidgl-active')
        host.removeAttribute('data-liquidgl-engine')
      }
      return
    }

    let cancelled = false
    let cancelIdle: (() => void) | null = null
    let lens: LiquidGLLens | null = null
    let imageRefreshTimer: number | undefined
    let observedSnapshotEl: Element | null = null
    let svgResizeObserver: ResizeObserver | null = null
    let svgMeasureRaf: number | null = null

    const clearHostAttrs = () => {
      host.removeAttribute('data-liquidgl-active')
      host.removeAttribute('data-liquidgl-engine')
    }

    const teardownLiquidGL = () => {
      cancelIdle?.()
      cancelIdle = null
      if (imageRefreshTimer !== undefined) {
        window.clearTimeout(imageRefreshTimer)
        imageRefreshTimer = undefined
      }
      if (observedSnapshotEl) {
        observedSnapshotEl.removeEventListener('load', scheduleImageRefresh, true)
        observedSnapshotEl = null
      }
      if (lens) {
        const renderer = lens.renderer
        if (renderer) {
          const pending = rendererPendingCaptureTimer.get(renderer)
          if (pending !== undefined) {
            window.clearTimeout(pending)
            rendererPendingCaptureTimer.delete(renderer)
          }
        }
        try {
          lens.destroy()
        } catch {
          // 清理阶段容错，避免页面卸载抛错。
        }
        lens = null
        lensRef.current = null
      }
    }

    const teardownSvg = () => {
      if (svgMeasureRaf !== null) {
        window.cancelAnimationFrame(svgMeasureRaf)
        svgMeasureRaf = null
      }
      svgResizeObserver?.disconnect()
      svgResizeObserver = null
      setSvgAsset(null)
    }

    const teardownAll = () => {
      teardownLiquidGL()
      teardownSvg()
      activeEngineRef.current = 'css'
      clearHostAttrs()
    }

    const scheduleImageRefresh = (event: Event) => {
      const target = event.target
      if (!(target instanceof HTMLImageElement)) return
      if (target.closest('[data-liquid-ignore]')) return
      const src = target.currentSrc || target.getAttribute('src')
      if (!target.crossOrigin && !isSameOriginOrInlineImageUrl(src, window.location.origin)) return
      const renderer = lens?.renderer
      if (!renderer || renderer._destroyed || document.hidden) return
      if (imageRefreshTimer !== undefined) window.clearTimeout(imageRefreshTimer)
      const last = rendererLastCaptureAt.get(renderer) ?? 0
      const delay = computeSnapshotDebounceMs(Date.now() - last, 480)
      imageRefreshTimer = window.setTimeout(() => {
        imageRefreshTimer = undefined
        if (cancelled || document.hidden || renderer._destroyed) return
        lens?.updateMetrics()
        void renderer.captureSnapshot?.()
      }, delay)
    }

    const mountSvgEngine = () => {
      const measureAndSync = () => {
        if (cancelled || !node.isConnected) return
        const rect = node.getBoundingClientRect()
        if (rect.width < 12 || rect.height < 12) return
        const radius = readBorderRadiusPx(node, rect.width, rect.height)
        const nextAsset = getOrCreateSvgDisplacementAsset(preset, rect.width, rect.height, radius)
        if (!nextAsset) return
        setSvgAsset((prev) => (prev?.key === nextAsset.key ? prev : nextAsset))
        host.setAttribute('data-liquidgl-active', 'true')
        host.setAttribute('data-liquidgl-engine', 'svg-backdrop')
      }

      measureAndSync()
      if (typeof ResizeObserver !== 'undefined') {
        svgResizeObserver = new ResizeObserver(() => {
          if (svgMeasureRaf !== null) window.cancelAnimationFrame(svgMeasureRaf)
          svgMeasureRaf = window.requestAnimationFrame(() => {
            svgMeasureRaf = null
            measureAndSync()
          })
        })
        svgResizeObserver.observe(node)
      }
    }

    const mountLiquidGLEngine = () => {
      cancelIdle = scheduleIdle(() => {
        cancelIdle = null
        if (cancelled) return
        void loadLiquidGL().then((liquidGL) => {
          if (cancelled || !node.isConnected) return
          if (selectLiquidGlassEngine(readEnvironment()) !== 'liquid-gl') return

          const snapshotEl = document.querySelector(snapshot)
          markCrossOriginNoCorsImages(snapshotEl)
          if (snapshotEl && observedSnapshotEl !== snapshotEl) {
            observedSnapshotEl?.removeEventListener('load', scheduleImageRefresh, true)
            snapshotEl.addEventListener('load', scheduleImageRefresh, true)
            observedSnapshotEl = snapshotEl
          }

          const presetOptions = LIQUID_GLASS_PRESETS[preset]
          const created = liquidGL({
            engine: 'auto',
            snapshot,
            target: `[data-liquid-glass-target="${targetId}"]`,
            ...presetOptions,
            on: {
              init(instance) {
                if (cancelled) {
                  instance.destroy()
                  return
                }
                guardRenderer(instance.renderer, presetOptions.resolution)
                host.setAttribute('data-liquidgl-active', 'true')
                host.setAttribute('data-liquidgl-engine', 'liquid-gl')
              },
            },
          })

          const resolved = Array.isArray(created) ? created[0] : created
          if (!resolved) return
          if (cancelled) {
            resolved.destroy()
            return
          }
          lens = resolved
          lensRef.current = resolved
          guardRenderer(resolved.renderer, presetOptions.resolution)
        }).catch(() => {
          // 加载或 GPU 初始化失败时无声保持 CSS 液态玻璃样式。
        })
      })
    }

    const reconcileEngine = () => {
      if (cancelled) return
      const nextEngine = selectLiquidGlassEngine(readEnvironment())
      if (nextEngine === activeEngineRef.current && nextEngine !== 'css') return
      teardownAll()
      activeEngineRef.current = nextEngine
      if (nextEngine === 'svg-backdrop') {
        mountSvgEngine()
      } else if (nextEngine === 'liquid-gl') {
        mountLiquidGLEngine()
      }
    }

    reconcileEngine()

    const motionQuery = window.matchMedia?.('(prefers-reduced-motion: reduce)')
    const onEnvChange = () => reconcileEngine()

    motionQuery?.addEventListener?.('change', onEnvChange)
    window.addEventListener('resize', onEnvChange, { passive: true })
    window.addEventListener('hashchange', onEnvChange)

    return () => {
      cancelled = true
      motionQuery?.removeEventListener?.('change', onEnvChange)
      window.removeEventListener('resize', onEnvChange)
      window.removeEventListener('hashchange', onEnvChange)
      teardownAll()
    }
  }, [disabled, preset, snapshot, targetId])

  useEffect(() => {
    if (activeEngineRef.current !== 'liquid-gl') return
    const lens = lensRef.current
    const renderer = lens?.renderer
    if (!lens || !renderer || renderer._destroyed || typeof renderer.captureSnapshot !== 'function') {
      return
    }
    const last = rendererLastCaptureAt.get(renderer) ?? 0
    const delay = computeSnapshotDebounceMs(Date.now() - last)
    const timer = window.setTimeout(() => {
      if (document.hidden || renderer._destroyed) return
      lens.updateMetrics()
      void renderer.captureSnapshot?.()
    }, delay)
    return () => window.clearTimeout(timer)
  }, [refreshKey])

  const optical = SVG_LIQUID_GLASS_PRESETS[preset]
  const hasChromatic = optical.chromaticSpread > 0
  const tintMatrix = buildTintColorMatrix(optical.tintRgb, optical.tintAlpha)
  const scaleR = svgAsset ? Number((svgAsset.scalePx * (1 + optical.chromaticSpread)).toFixed(2)) : 0
  const scaleG = svgAsset ? svgAsset.scalePx : 0
  const scaleB = svgAsset ? Number((svgAsset.scalePx * (1 - optical.chromaticSpread)).toFixed(2)) : 0
  const backdropStyle = svgAsset
    ? {
        backdropFilter: `url(#${filterId})`,
        WebkitBackdropFilter: `url(#${filterId})`,
      }
    : undefined

  return (
    <>
      {svgAsset && (
        <svg
          aria-hidden="true"
          width="0"
          height="0"
          className="liquid-glass-svg-defs"
        >
          <defs>
            <filter
              id={filterId}
              filterUnits="userSpaceOnUse"
              x="0"
              y="0"
              width={svgAsset.width}
              height={svgAsset.height}
              colorInterpolationFilters="sRGB"
            >
              <feImage
                href={svgAsset.dataUrl}
                x="0"
                y="0"
                width={svgAsset.width}
                height={svgAsset.height}
                preserveAspectRatio="none"
                result="dispMap"
              />
              {hasChromatic ? (
                <>
                  <feDisplacementMap
                    in="SourceGraphic"
                    in2="dispMap"
                    scale={scaleR}
                    xChannelSelector="R"
                    yChannelSelector="G"
                    result="dispR"
                  />
                  <feColorMatrix
                    in="dispR"
                    type="matrix"
                    values="1 0 0 0 0  0 0 0 0 0  0 0 0 0 0  0 0 0 1 0"
                    result="chanR"
                  />
                  <feDisplacementMap
                    in="SourceGraphic"
                    in2="dispMap"
                    scale={scaleG}
                    xChannelSelector="R"
                    yChannelSelector="G"
                    result="dispG"
                  />
                  <feColorMatrix
                    in="dispG"
                    type="matrix"
                    values="0 0 0 0 0  0 1 0 0 0  0 0 0 0 0  0 0 0 1 0"
                    result="chanG"
                  />
                  <feDisplacementMap
                    in="SourceGraphic"
                    in2="dispMap"
                    scale={scaleB}
                    xChannelSelector="R"
                    yChannelSelector="G"
                    result="dispB"
                  />
                  <feColorMatrix
                    in="dispB"
                    type="matrix"
                    values="0 0 0 0 0  0 0 0 0 0  0 0 1 0 0  0 0 0 1 0"
                    result="chanB"
                  />
                  <feBlend in="chanR" in2="chanG" mode="screen" result="chanRG" />
                  <feBlend in="chanRG" in2="chanB" mode="screen" result="refracted" />
                </>
              ) : (
                <feDisplacementMap
                  in="SourceGraphic"
                  in2="dispMap"
                  scale={scaleG}
                  xChannelSelector="R"
                  yChannelSelector="G"
                  result="refracted"
                />
              )}
              {optical.blurPx > 0 ? (
                <feGaussianBlur
                  in="refracted"
                  stdDeviation={optical.blurPx}
                  edgeMode="duplicate"
                  result="frosted"
                />
              ) : null}
              <feColorMatrix
                in={optical.blurPx > 0 ? 'frosted' : 'refracted'}
                type="saturate"
                values={String(optical.saturate)}
                result="saturated"
              />
              {tintMatrix ? (
                <feColorMatrix in="saturated" type="matrix" values={tintMatrix} />
              ) : null}
            </filter>
          </defs>
        </svg>
      )}
      <div
        ref={backdropRef}
        aria-hidden="true"
        data-liquid-glass-target={targetId}
        style={backdropStyle}
        className={`liquid-glass-backdrop${className ? ` ${className}` : ''}`}
      />
    </>
  )
}
