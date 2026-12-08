import { useLayoutEffect, useRef, type ReactNode } from 'react'
import { computeNavGlidePlan, type NavIndicatorRect } from './sideNavGlide'

export interface SlidingNavStageProps {
  /** 当前选中菜单项的 key；变化时触发液态玻璃胶囊滑动。 */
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
 * 将单个高光折射玻璃胶囊放在菜单项正后方；切换路由时自动读取旧胶囊的实时视觉位置，
 * 用纯 GPU 合成的 `transform` 弹性曲线平滑滑向目标按钮，并在高速滑动中附带轻微的
 * 液滴拉伸形变与掠光高光，即使连续快速点击也能随时中断并无缝转向。
 */
export default function SlidingNavStage({
  activeKey,
  collapsed,
  variant = 'light',
  children,
}: SlidingNavStageProps) {
  const stageRef = useRef<HTMLDivElement>(null)
  const pillRef = useRef<HTMLDivElement>(null)
  const lastRectRef = useRef<NavIndicatorRect | null>(null)
  const activeAnimRef = useRef<Animation | null>(null)
  const prevCollapsedRef = useRef(collapsed)

  useLayoutEffect(() => {
    const stage = stageRef.current
    const pill = pillRef.current
    if (!stage || !pill) return

    const applyStaticRect = (rect: NavIndicatorRect) => {
      pill.style.left = `${rect.left}px`
      pill.style.width = `${rect.width}px`
      pill.style.height = `${rect.height}px`
      pill.style.transform = `translate3d(0, ${rect.top}px, 0)`
      pill.style.opacity = '1'
      stage.setAttribute('data-sliding-indicator', 'ready')
    }

    const sync = (allowAnimate: boolean) => {
      const next = measureSelectedItem(stage)
      if (!next) {
        pill.style.opacity = '0'
        stage.removeAttribute('data-sliding-indicator')
        lastRectRef.current = null
        return
      }

      const stageRect = stage.getBoundingClientRect()
      const currentVisualTop = activeAnimRef.current
        ? pill.getBoundingClientRect().top - stageRect.top
        : lastRectRef.current?.top

      const prev = currentVisualTop != null && lastRectRef.current
        ? { ...lastRectRef.current, top: currentVisualTop }
        : null

      activeAnimRef.current?.cancel()
      activeAnimRef.current = null
      pill.classList.remove('is-gliding')

      const reducedMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches ?? false
      if (!allowAnimate || !prev || reducedMotion || typeof pill.animate !== 'function') {
        applyStaticRect(next)
        lastRectRef.current = next
        return
      }

      const plan = computeNavGlidePlan(prev, next)
      applyStaticRect(next)
      lastRectRef.current = next
      if (!plan.shouldAnimate) return

      pill.classList.add('is-gliding')
      const anim = pill.animate(
        [
          {
            transform: `translate3d(0, ${plan.fromY}px, 0) scaleX(1) scaleY(1)`,
            offset: 0,
            easing: 'cubic-bezier(0.22, 1, 0.36, 1)',
          },
          {
            transform: `translate3d(0, ${plan.midY}px, 0) scaleX(${plan.squeezeX}) scaleY(${plan.stretchY})`,
            offset: 0.38,
            easing: 'cubic-bezier(0.2, 0.9, 0.25, 1)',
          },
          {
            transform: `translate3d(0, ${plan.overshootY}px, 0) scaleX(1.018) scaleY(0.972)`,
            offset: 0.74,
            easing: 'cubic-bezier(0.34, 1.2, 0.64, 1)',
          },
          {
            transform: `translate3d(0, ${plan.toY}px, 0) scaleX(1) scaleY(1)`,
            offset: 1,
          },
        ],
        {
          duration: plan.durationMs,
          fill: 'none',
        },
      )
      activeAnimRef.current = anim
      const finish = () => {
        if (activeAnimRef.current === anim) {
          activeAnimRef.current = null
          pill.classList.remove('is-gliding')
        }
      }
      anim.onfinish = finish
      anim.oncancel = finish
    }

    const collapsedChanged = prevCollapsedRef.current !== collapsed
    prevCollapsedRef.current = collapsed
    sync(!collapsedChanged)

    let settleTimer: number | undefined
    if (collapsedChanged) {
      // Ant Design Sider 宽度过渡约 200ms，过渡结束后补一次精确对齐。
      settleTimer = window.setTimeout(() => sync(false), 240)
    }

    const observer = typeof ResizeObserver !== 'undefined'
      ? new ResizeObserver(() => {
        if (!activeAnimRef.current) sync(false)
      })
      : null
    observer?.observe(stage)

    return () => {
      if (settleTimer !== undefined) window.clearTimeout(settleTimer)
      observer?.disconnect()
    }
  }, [activeKey, collapsed])

  return (
    <div ref={stageRef} className={`side-nav-menu-stage side-nav-menu-stage-${variant}`}>
      <div
        ref={pillRef}
        aria-hidden="true"
        className={`side-nav-glass-indicator side-nav-glass-indicator-${variant}`}
      />
      {children}
    </div>
  )
}
