import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import {
  computeLiquidPillTransform,
  DEFAULT_NAV_SPRING,
  stepNavSpring,
  type SpringAxisState,
} from '../src/sideNavGlide.ts'

const appSource = fileURLToPath(new URL('../src/App.tsx', import.meta.url))
const adminShellSource = fileURLToPath(new URL('../src/AdminShell.tsx', import.meta.url))
const themeCssSource = fileURLToPath(new URL('../src/theme.css', import.meta.url))

function simulate(fromY: number, toY: number, hz: number, maxFrames = 180) {
  let state: SpringAxisState = { position: fromY, velocity: 0 }
  let settledAt = -1
  let peakOvershoot = 0
  const direction = Math.sign(toY - fromY)
  for (let i = 1; i <= maxFrames; i += 1) {
    const res = stepNavSpring(state, toY, 1 / hz, DEFAULT_NAV_SPRING)
    state = res.state
    const overshoot = (state.position - toY) * direction
    if (overshoot > peakOvershoot) peakOvershoot = overshoot
    if (res.settled) {
      settledAt = i / hz
      break
    }
  }
  return { state, settledAt, peakOvershoot }
}

test('阻尼弹簧在 60Hz 与 120Hz 下都能在 ~0.5s 内精准收敛并带轻柔弹性吸附', () => {
  const sim60 = simulate(0, 240, 60)
  const sim120 = simulate(0, 240, 120, 360)

  assert.equal(sim60.state.position, 240)
  assert.equal(sim60.state.velocity, 0)
  assert.ok(sim60.settledAt > 0.25 && sim60.settledAt < 0.75, `60Hz 收敛时长异常: ${sim60.settledAt}s`)
  assert.ok(sim120.settledAt > 0.25 && sim120.settledAt < 0.75, `120Hz 收敛时长异常: ${sim120.settledAt}s`)
  assert.ok(Math.abs(sim60.settledAt - sim120.settledAt) < 0.05, '60Hz 与 120Hz 物理收敛时间应基本一致')
  assert.ok(sim60.peakOvershoot > 1 && sim60.peakOvershoot < 10, `轻柔过冲应在 (1, 10)px 内，实际 ${sim60.peakOvershoot}`)
})

test('高速滑动中途反向打断时保留实时位置与惯性，平滑减速转向不跳帧', () => {
  let state: SpringAxisState = { position: 0, velocity: 0 }
  for (let i = 0; i < 6; i += 1) {
    state = stepNavSpring(state, 400, 1 / 60).state
  }
  assert.ok(state.velocity > 500, '应已加速向下移动')
  const prevPos = state.position
  // 突然改向回 0，下一帧受原向下惯性影响应平滑减速，不会瞬移回 0。
  const next = stepNavSpring(state, 0, 1 / 60).state
  assert.ok(next.velocity < state.velocity, '反向引力应立刻开始减速')
  assert.ok(Math.abs(next.position - prevPos) < 40, '打断瞬间位置必须连续无跳变')
})

test('单帧卡顿 250ms 会被 dt 上限夹住，避免路由挂载首帧把胶囊直接跳到终点', () => {
  const res = stepNavSpring({ position: 0, velocity: 0 }, 300, 0.25)
  assert.equal(res.settled, false)
  assert.ok(res.state.position < 80, `卡顿单帧推进过大: ${res.state.position}`)
})

test('瞬时速度耦合形变：静止精确还原 (1, 1)，高速平滑拉伸并受上限约束', () => {
  const rest = computeLiquidPillTransform(120, 0)
  assert.deepEqual(rest, { y: 120, scaleX: 1, scaleY: 1, sheenOpacity: 0 })

  const fast = computeLiquidPillTransform(120, 1800)
  assert.ok(fast.scaleY > 1.08 && fast.scaleY <= 1.14)
  assert.ok(fast.scaleX < 1 && fast.scaleX >= 0.958)
  assert.ok(fast.sheenOpacity > 0.5 && fast.sheenOpacity <= 0.85)
})

test('主工作台和管理员侧栏均接入 SlidingNavStage，且滑动胶囊不在 WebGL 上叠 backdrop-filter', () => {
  assert.match(readFileSync(appSource, 'utf8'), /<SlidingNavStage\b/)
  assert.match(readFileSync(adminShellSource, 'utf8'), /<SlidingNavStage\b/)
  const css = readFileSync(themeCssSource, 'utf8')
  const indicatorBlock = css.slice(
    css.indexOf('.side-nav-glass-indicator {'),
    css.indexOf('.side-nav .ant-menu {'),
  )
  assert.doesNotMatch(indicatorBlock, /backdrop-filter:/, '滑动胶囊位于 liquidGL WebGL 画布上方，不得叠加 backdrop-filter 导致掉帧')
})
