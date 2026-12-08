import { useEffect, useId, useRef } from 'react'
import type { LiquidGLFactory, LiquidGLLens, LiquidGLRendererLike } from 'liquid-gl'
import {
  computeSnapshotDebounceMs,
  isSameOriginOrInlineImageUrl,
  LIQUID_GLASS_MIN_VIEWPORT_WIDTH,
  LIQUID_GLASS_PRESETS,
  shouldEnableLiquidGL,
  type LiquidGlassPresetName,
} from './liquidGlassPolicy'

export interface LiquidGlassSurfaceProps {
  /** 视觉与性能预设，统一控制折射率、色散、柔焦与空闲零绘制策略。 */
  preset: LiquidGlassPresetName
  /** 被折射的背景容器选择器（建议限定到内容区域，避免对整个 body 光栅化）。 */
  snapshot: string
  /** 路由或布局变化键；变化后防抖刷新背景快照，确保 SPA 切换后折射内容同步。 */
  refreshKey?: string | number
  /** 覆盖当前元素是否启用 WebGPU/WebGL 折射。 */
  disabled?: boolean
  className?: string
}

let cachedLiquidGLModule: Promise<LiquidGLFactory> | null = null
let cachedHasGpu: boolean | null = null
const wrappedRenderers = new WeakSet<LiquidGLRendererLike>()
const rendererLastCaptureAt = new WeakMap<LiquidGLRendererLike, number>()

function loadLiquidGL(): Promise<LiquidGLFactory> {
  if (!cachedLiquidGLModule) {
    cachedLiquidGLModule = import('liquid-gl').then((mod) => mod.default)
  }
  return cachedLiquidGLModule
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

function readEnvironment() {
  const nav = navigator as Navigator & {
    deviceMemory?: number
    connection?: { saveData?: boolean }
  }
  return {
    prefersReducedMotion: window.matchMedia?.('(prefers-reduced-motion: reduce)').matches ?? false,
    viewportWidth: window.innerWidth,
    saveData: Boolean(nav.connection?.saveData),
    deviceMemory: nav.deviceMemory,
    hardwareConcurrency: nav.hardwareConcurrency,
    hasGpuBackend: detectGpuBackend(),
  }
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

function guardRenderer(renderer: LiquidGLRendererLike | null | undefined) {
  if (!renderer || wrappedRenderers.has(renderer) || typeof renderer.captureSnapshot !== 'function') {
    return
  }
  wrappedRenderers.add(renderer)
  const originalCapture = renderer.captureSnapshot.bind(renderer)
  renderer.captureSnapshot = () => {
    if (typeof document !== 'undefined' && document.hidden) return false
    markCrossOriginNoCorsImages(renderer.snapshotTarget)
    rendererLastCaptureAt.set(renderer, Date.now())
    return originalCapture()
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
 * 轻量级 liquidGL 背景折射层。
 *
 * 将 WebGPU/WebGL 折射限定在 `aria-hidden` 的独立背景层上，交互内容全部位于其上方，
 * 既能获得 Apple Liquid Glass 的真实边缘折射与微色散，又不影响按钮/菜单/下拉浮层点击；
 * 在移动端、弱设备或开启减少动态效果时自动回退为纯 CSS `backdrop-filter`，零额外分包开销。
 */
export default function LiquidGlassSurface({
  preset,
  snapshot,
  refreshKey,
  disabled = false,
  className = '',
}: LiquidGlassSurfaceProps) {
  const rawId = useId()
  const targetId = `lg-${rawId.replace(/[^a-zA-Z0-9_-]/g, '')}`
  const backdropRef = useRef<HTMLDivElement>(null)
  const lensRef = useRef<LiquidGLLens | null>(null)

  useEffect(() => {
    const node = backdropRef.current
    const host = (node?.closest('.liquid-glass-host') as HTMLElement | null) ?? node?.parentElement
    if (!node || !host || disabled) return

    let cancelled = false
    let cancelIdle: (() => void) | null = null
    let lens: LiquidGLLens | null = null
    let imageRefreshTimer: number | undefined
    let observedSnapshotEl: Element | null = null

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
      const delay = computeSnapshotDebounceMs(Date.now() - last, 420)
      imageRefreshTimer = window.setTimeout(() => {
        imageRefreshTimer = undefined
        if (cancelled || document.hidden || renderer._destroyed) return
        lens?.updateMetrics()
        void renderer.captureSnapshot?.()
      }, delay)
    }

    const teardown = () => {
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
        try {
          lens.destroy()
        } catch {
          // 清理阶段容错，避免页面卸载抛错。
        }
        lens = null
        lensRef.current = null
      }
      host.removeAttribute('data-liquidgl-active')
    }

    const tryMount = () => {
      if (cancelled || lens) return
      if (!shouldEnableLiquidGL(readEnvironment())) return

      cancelIdle = scheduleIdle(() => {
        cancelIdle = null
        if (cancelled) return
        void loadLiquidGL().then((liquidGL) => {
          if (cancelled || !node.isConnected) return
          if (!shouldEnableLiquidGL(readEnvironment())) return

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
                guardRenderer(instance.renderer)
                host.setAttribute('data-liquidgl-active', 'true')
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
          guardRenderer(resolved.renderer)
        }).catch(() => {
          // 加载或 GPU 初始化失败时无声保持 CSS 液态玻璃样式。
        })
      })
    }

    tryMount()

    const motionQuery = window.matchMedia?.('(prefers-reduced-motion: reduce)')
    const onPolicyChange = () => {
      if (shouldEnableLiquidGL(readEnvironment())) {
        tryMount()
      } else {
        teardown()
      }
    }
    const onResize = () => {
      const wideEnough = window.innerWidth >= LIQUID_GLASS_MIN_VIEWPORT_WIDTH
      if (!wideEnough && lens) {
        teardown()
      } else if (wideEnough && !lens) {
        tryMount()
      }
    }

    motionQuery?.addEventListener?.('change', onPolicyChange)
    window.addEventListener('resize', onResize, { passive: true })

    return () => {
      cancelled = true
      motionQuery?.removeEventListener?.('change', onPolicyChange)
      window.removeEventListener('resize', onResize)
      teardown()
    }
  }, [disabled, preset, snapshot, targetId])

  useEffect(() => {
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

  return (
    <div
      ref={backdropRef}
      aria-hidden="true"
      data-liquid-glass-target={targetId}
      className={`liquid-glass-backdrop${className ? ` ${className}` : ''}`}
    />
  )
}
