export interface NavIndicatorRect {
  top: number
  left: number
  width: number
  height: number
}

export interface NavGlidePlan {
  /** 是否需要执行滑动动画（位移极小时直接吸附）。 */
  shouldAnimate: boolean
  durationMs: number
  fromY: number
  midY: number
  overshootY: number
  toY: number
  /** 液滴纵向拉伸比例（随滑动距离自适应，模拟液态玻璃惯性形变）。 */
  stretchY: number
  /** 体积守恒的横向微收窄比例。 */
  squeezeX: number
}

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value))
}

/**
 * 计算侧边导航栏液态玻璃指示胶囊从旧按钮滑向新按钮的弹性运动参数。
 * 纯函数实现，便于单元测试与在连续快速点击时从实时位置无缝接续。
 */
export function computeNavGlidePlan(from: NavIndicatorRect, to: NavIndicatorRect): NavGlidePlan {
  const deltaY = to.top - from.top
  const distance = Math.abs(deltaY)
  if (distance < 2) {
    return {
      shouldAnimate: false,
      durationMs: 0,
      fromY: to.top,
      midY: to.top,
      overshootY: to.top,
      toY: to.top,
      stretchY: 1,
      squeezeX: 1,
    }
  }

  const direction = Math.sign(deltaY)
  const durationMs = Math.round(clamp(320 + distance * 0.36, 330, 520))
  const overshootPx = clamp(distance * 0.045, 2.5, 7)
  const stretchY = Number((1 + clamp(distance / 320, 0.05, 0.22)).toFixed(3))
  const squeezeX = Number((1 - clamp(distance / 1100, 0.015, 0.048)).toFixed(3))

  return {
    shouldAnimate: true,
    durationMs,
    fromY: from.top,
    midY: from.top + deltaY * 0.72,
    overshootY: to.top + direction * overshootPx,
    toY: to.top,
    stretchY,
    squeezeX,
  }
}
