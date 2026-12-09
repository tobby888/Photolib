import { useEffect, useLayoutEffect, useRef, type ReactNode } from 'react'
import {
  computeLiquidPillTransform,
  stepNavSpring,
  type NavIndicatorRect,
  type SpringAxisState,
} from './sideNavGlide'

export interface SlidingNavStageProps {
  /** 当前选中菜单项的 key；变化时触发液态玻璃胶囊平滑滑动。 */
  activeKey: string
  /** 侧栏折叠状态；切换时重新测量尺寸并平滑对齐。 */
  collapsed: boolean
  /** 管理员深色侧栏使用深色光学胶囊主题。 */
  variant?: 'light' | 'dark'
  children: ReactNode
}

function measureSelectedItem(stage: HTMLElement): NavIndicatorRect | null {
  const selected = stage.querySelector<HTMLElement>('.ant-menu-item-selected')
  if (!selected) return null
  const stageRect = stage.getBoundingClientRect()
  const itemRect = selected.getBoundingClientRect()
  if (itemRect.width <= 0 || itemRect.height <= 0) return null
  return {
    top: itemRect.top - stageRect.top,
    left: itemRect.left - stageRect.left,
    width: itemRect.width,
    height: itemRect.height,
  }
}

/**
 * 苹果 Liquid Glass 风格的侧栏滑动选中胶囊容器。
 *
 * 采用真物理二阶阻尼弹簧（240Hz 子步积分）与瞬时速度耦合液滴形变：
 * - 单条连续物理轨迹，无分段贝塞尔曲线的速度断层；
 * - 连续快速点击时保留实时位置与动量无缝转向；
 * - 首帧 dt 保护，避免路由页面挂载耗时造成胶囊跳帧；
 * - 动画期间仅更新 GPU 合成属性 `transform` 与高光层 `opacity`，静止后立刻停掉 rAF。
 */
export default function SlidingNavStage({
  activeKey,
  collapsed,
  variant = 'light',
  children,
}: SlidingNavStageProps) {
  const stageRef = useRef<HTMLDivElement>(null)
  const pillRef = useRef<HTMLDivElement>(null)
  const sheenRef = useRef<HTMLSpanElement>(null)
  const springYRef = useRef<SpringAxisState | null>(null)
  const targetRef = useRef<NavIndicatorRect | null>(null)
  const rafRef = useRef<number | null>(null)
  const lastFrameTimeRef = useRef<number | null>(null)
  const prevCollapsedRef = useRef(collapsed)
  const syncNoAnimRef = useRef<(() => void) | null>(null)

  useLayoutEffect(() => {
    const stage = stageRef.current
    const pill = pillRef.current
    if (!stage || !pill) return

    const applyBox = (rect: NavIndicatorRect) => {
      pill.style.left = `${rect.left}px`
      pill.style.width = `${rect.width}px`
      pill.style.height = `${rect.height}px`
    }

    const paintFrame = (y: number, velocity: number) => {
      const { y: roundedY, scaleX, scaleY, sheenOpacity } = computeLiquidPillTransform(y, velocity)
      pill.style.transform = `translate3d(0, ${roundedY}px, 0) scale3d(${scaleX}, ${scaleY}, 1)`
      pill.style.opacity = '1'
      if (sheenRef.current) {
        sheenRef.current.style.opacity = String(sheenOpacity)
      }
      stage.setAttribute('data-sliding-indicator', 'ready')
    }

    const stopLoop = () => {
      if (rafRef.current !== null) {
        window.cancelAnimationFrame(rafRef.current)
        rafRef.current = null
      }
      lastFrameTimeRef.current = null
      pill.removeAttribute('data-gliding')
    }

    const runLoop = () => {
      if (rafRef.current !== null) return
      lastFrameTimeRef.current = null
      pill.setAttribute('data-gliding', 'true')

      const tick = (now: number) => {
        const current = springYRef.current
        const target = targetRef.current
        if (!current || !target) {
          stopLoop()
          return
        }

        // 首帧使用标准 1/60s，避免点击当帧因新路由组件挂载耗时过长导致直接跳到动画中段。
        const dtSec = lastFrameTimeRef.current === null
          ? 1 / 60
          : (now - lastFrameTimeRef.current) / 1000
        lastFrameTimeRef.current = now

        const result = stepNavSpring(current, target.top, dtSec)
        springYRef.current = result.state
        paintFrame(result.state.position, result.state.velocity)

        if (result.settled) {
          stopLoop()
          return
        }
        rafRef.current = window.requestAnimationFrame(tick)
      }

      rafRef.current = window.requestAnimationFrame(tick)
    }

    const sync = (allowAnimate: boolean) => {
      const next = measureSelectedItem(stage)
      if (!next) {
        stopLoop()
        pill.style.opacity = '0'
        stage.removeAttribute('data-sliding-indicator')
        springYRef.current = null
        targetRef.current = null
        return
      }

      targetRef.current = next
      applyBox(next)
      const reducedMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches ?? false
      const prevSpring = springYRef.current

      if (!allowAnimate || !prevSpring || reducedMotion) {
        stopLoop()
        springYRef.current = { position: next.top, velocity: 0 }
        paintFrame(next.top, 0)
        return
      }

      if (Math.abs(prevSpring.position - next.top) <= 0.5 && Math.abs(prevSpring.velocity) <= 1) {
        stopLoop()
        springYRef.current = { position: next.top, velocity: 0 }
        paintFrame(next.top, 0)
        return
      }

      // 保留当前实时位置与速度，立即朝新目标启动/续跑弹簧，实现可打断的丝滑衔接。
      paintFrame(prevSpring.position, prevSpring.velocity)
      runLoop()
    }

    syncNoAnimRef.current = () => sync(false)

    const collapsedChanged = prevCollapsedRef.current !== collapsed
    prevCollapsedRef.current = collapsed
    sync(!collapsedChanged)

    let settleTimer: number | undefined
    if (collapsedChanged) {
      settleTimer = window.setTimeout(() => sync(false), 240)
    }

    return () => {
      if (settleTimer !== undefined) window.clearTimeout(settleTimer)
      stopLoop()
    }
  }, [activeKey, collapsed])

  // ResizeObserver 仅挂载一次并用 rAF 合帧，避免每次切导航都重建 observer，也消除侧栏折叠动画期每帧重排。
  useEffect(() => {
    const stage = stageRef.current
    if (!stage || typeof ResizeObserver === 'undefined') return
    let resizeRaf: number | null = null
    const observer = new ResizeObserver(() => {
      if (rafRef.current !== null || resizeRaf !== null) return
      resizeRaf = window.requestAnimationFrame(() => {
        resizeRaf = null
        if (rafRef.current === null) syncNoAnimRef.current?.()
      })
    })
    observer.observe(stage)
    return () => {
      if (resizeRaf !== null) window.cancelAnimationFrame(resizeRaf)
      observer.disconnect()
    }
  }, [])

  return (
    <div ref={stageRef} className={`side-nav-menu-stage side-nav-menu-stage-${variant}`}>
      <div
        ref={pillRef}
        aria-hidden="true"
        className={`side-nav-glass-indicator side-nav-glass-indicator-${variant}`}
      >
        <span ref={sheenRef} className="side-nav-glass-sheen" />
      </div>
      {children}
    </div>
  )
}
