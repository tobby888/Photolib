import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { computeNavGlidePlan } from '../src/sideNavGlide.ts'

const appSource = fileURLToPath(new URL('../src/App.tsx', import.meta.url))
const adminShellSource = fileURLToPath(new URL('../src/AdminShell.tsx', import.meta.url))

test('位移小于 2px 时直接吸附，不触发多余动画', () => {
  const plan = computeNavGlidePlan(
    { top: 48, left: 10, width: 214, height: 42 },
    { top: 49, left: 10, width: 214, height: 42 },
  )
  assert.equal(plan.shouldAnimate, false)
  assert.equal(plan.durationMs, 0)
  assert.equal(plan.stretchY, 1)
  assert.equal(plan.squeezeX, 1)
})

test('向下跨多格滑动产生正向弹性过冲与液滴纵向拉伸', () => {
  const shortJump = computeNavGlidePlan(
    { top: 0, left: 10, width: 214, height: 42 },
    { top: 45, left: 10, width: 214, height: 42 },
  )
  const longJump = computeNavGlidePlan(
    { top: 0, left: 10, width: 214, height: 42 },
    { top: 360, left: 10, width: 214, height: 42 },
  )

  assert.equal(shortJump.shouldAnimate, true)
  assert.equal(longJump.shouldAnimate, true)
  assert.ok(longJump.overshootY > longJump.toY, '向下滑动应略微过冲再回弹')
  assert.ok(longJump.stretchY > shortJump.stretchY, '长距离滑动拉伸幅度应大于相邻切换')
  assert.ok(longJump.stretchY <= 1.22, '拉伸比例应受上限约束避免形变过度')
  assert.ok(longJump.squeezeX < 1 && longJump.squeezeX >= 0.952, '横向应微幅收窄以保持液滴体积感')
  assert.ok(longJump.durationMs >= shortJump.durationMs && longJump.durationMs <= 520)
})

test('向上滑动产生负向过冲，回弹方向与运动方向一致', () => {
  const plan = computeNavGlidePlan(
    { top: 320, left: 10, width: 214, height: 42 },
    { top: 40, left: 10, width: 214, height: 42 },
  )
  assert.equal(plan.shouldAnimate, true)
  assert.ok(plan.midY < plan.fromY && plan.midY > plan.toY)
  assert.ok(plan.overshootY < plan.toY, '向上滑动的过冲点应位于目标上方')
})

test('主工作台和管理员侧栏均接入 SlidingNavStage 滑动胶囊', () => {
  assert.match(readFileSync(appSource, 'utf8'), /<SlidingNavStage\b/)
  assert.match(readFileSync(adminShellSource, 'utf8'), /<SlidingNavStage\b/)
})
