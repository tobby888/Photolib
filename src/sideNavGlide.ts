export interface NavIndicatorRect {
  top: number
  left: number
  width: number
  height: number
}

export interface SpringConfig {
  /** 弹簧刚度 k，越大响应越干脆。 */
  stiffness: number
  /** 阻尼系数 c，配合 stiffness 决定约 0.78 阻尼比（轻柔弹性、无多余晃动）。 */
  damping: number
  /** 位置静止阈值（px）。 */
  restDelta: number
  /** 速度静止阈值（px/s）。 */
  restSpeed: number
}

export interface SpringAxisState {
  position: number
  velocity: number
}

export interface LiquidPillTransform {
  y: number
  scaleX: number
  scaleY: number
  /** 速度驱动的掠光强度 [0, 1]，只驱动合成层 opacity，零重绘。 */
  sheenOpacity: number
}

/**
 * 对齐 Apple iOS / macOS Liquid Glass 交互手感的参数：
 * ζ = damping / (2 * sqrt(stiffness)) ≈ 0.782，单次丝滑加速并在终点带约 2% 柔和弹性吸附。
 */
export const DEFAULT_NAV_SPRING: SpringConfig = {
  stiffness: 380,
  damping: 30.5,
  restDelta: 0.08,
  restSpeed: 0.5,
}

const FIXED_SUBSTEP_SEC = 1 / 240
const MAX_FRAME_DT_SEC = 1 / 30

/**
 * 固定微步长半隐式欧拉积分（240Hz 子步）：
 * - 在 60Hz / 120Hz / 144Hz / 240Hz 刷新率下轨迹完全一致且数值稳定；
 * - 帧间 dt 夹在 33.3ms 以内，避免路由挂载首帧长耗时导致胶囊瞬间“跳帧”。
 */
export function stepNavSpring(
  state: SpringAxisState,
  target: number,
  dtSec: number,
  config: SpringConfig = DEFAULT_NAV_SPRING,
): { state: SpringAxisState; settled: boolean } {
  const clampedDt = Math.min(Math.max(0, dtSec), MAX_FRAME_DT_SEC)
  let position = state.position
  let velocity = state.velocity

  if (clampedDt > 0) {
    let remaining = clampedDt
    while (remaining > 0) {
      const step = Math.min(remaining, FIXED_SUBSTEP_SEC)
      const acceleration = -config.stiffness * (position - target) - config.damping * velocity
      velocity += acceleration * step
      position += velocity * step
      remaining -= step
    }
  }

  const settled =
    Math.abs(position - target) <= config.restDelta &&
    Math.abs(velocity) <= config.restSpeed

  if (settled) {
    return {
      state: { position: target, velocity: 0 },
      settled: true,
    }
  }

  return {
    state: { position, velocity },
    settled: false,
  }
}

/**
 * 根据弹簧瞬时速度计算液态玻璃胶囊的连续形变：
 * 使用 C∞ 平滑的 tanh 曲线，速度为 0（起点、过冲折返点、终点）时自然回到 (1, 1)，
 * 彻底消除分段关键帧带来的“顿挫/变速断层”。
 */
export function computeLiquidPillTransform(positionY: number, velocityY: number): LiquidPillTransform {
  const intensity = Math.tanh(Math.abs(velocityY) / 1700)
  const scaleY = Number((1 + intensity * 0.14).toFixed(4))
  const scaleX = Number((1 - intensity * 0.042).toFixed(4))
  const sheenOpacity = Number((intensity * 0.85).toFixed(3))
  return {
    y: Number(positionY.toFixed(2)),
    scaleX,
    scaleY,
    sheenOpacity,
  }
}
