import assert from 'node:assert/strict'
import test from 'node:test'
import { LIQUID_GLASS_PRESETS, type LiquidGlassPresetName } from '../src/liquidGlassPolicy.ts'
import {
  buildTintColorMatrix,
  computeDisplacementField,
  quantizeGlassBox,
  SVG_LIQUID_GLASS_PRESETS,
} from '../src/svgLiquidGlass.ts'

test('SVG_LIQUID_GLASS_PRESETS 覆盖全部 6 个液态玻璃预设且参数处于安全光学区间', () => {
  const names = Object.keys(LIQUID_GLASS_PRESETS) as LiquidGlassPresetName[]
  for (const name of names) {
    const cfg = SVG_LIQUID_GLASS_PRESETS[name]
    assert.ok(cfg, `缺少 ${name} 的方案 A 光学预设`)
    assert.ok(cfg.refraction > 0 && cfg.refraction <= 0.05)
    assert.ok(cfg.bevelDepth > 0 && cfg.bevelDepth <= 0.2)
    assert.ok(cfg.blurPx >= 0 && cfg.blurPx <= 20)
    assert.ok(cfg.maxDisplacementPx > 0 && cfg.maxDisplacementPx <= 32)
  }
  // 悬浮胶囊低磨砂 + 微色散；强磨砂导航栏关闭三通道分离以降低合成开销
  assert.ok(SVG_LIQUID_GLASS_PRESETS.floatingDock.chromaticSpread > 0)
  assert.equal(SVG_LIQUID_GLASS_PRESETS.topbar.chromaticSpread, 0)
  assert.equal(SVG_LIQUID_GLASS_PRESETS.sidebar.chromaticSpread, 0)
})

test('quantizeGlassBox 将尺寸与圆角量化对齐并夹紧到最大允许圆角', () => {
  assert.deepEqual(quantizeGlassBox(237.4, 875.2, 20.3), { width: 236, height: 876, radius: 20 })
  assert.deepEqual(quantizeGlassBox(420, 56, 999), { width: 420, height: 56, radius: 28 })
  assert.deepEqual(quantizeGlassBox(4, 6, 10), { width: 16, height: 16, radius: 8 })
})

test('computeDisplacementField 输出尺寸有上限、中心接近零位移、左右/上下严格反对称', () => {
  const field = computeDisplacementField(640, 56, 28, SVG_LIQUID_GLASS_PRESETS.floatingDock)
  assert.ok(field.mapWidth <= 144 && field.mapHeight <= 144, '位移贴图长边应不超过 144px')
  assert.equal(field.rgba.length, field.mapWidth * field.mapHeight * 4)
  assert.ok(field.scalePx > 1 && field.scalePx <= SVG_LIQUID_GLASS_PRESETS.floatingDock.maxDisplacementPx * 2 + 0.1)

  const pixelAt = (col: number, row: number) => {
    const i = (row * field.mapWidth + col) * 4
    return {
      r: field.rgba[i],
      g: field.rgba[i + 1],
      b: field.rgba[i + 2],
      a: field.rgba[i + 3],
    }
  }

  // 中心点应几乎无偏移（接近中性值 128）
  const center = pixelAt(Math.floor(field.mapWidth / 2), Math.floor(field.mapHeight / 2))
  assert.ok(Math.abs(center.r - 128) <= 3, `中心 R=${center.r} 应接近 128`)
  assert.ok(Math.abs(center.g - 128) <= 3, `中心 G=${center.g} 应接近 128`)
  assert.equal(center.a, 255)

  // 左右边缘应呈相反方向折射（一侧 < 128，一侧 > 128）
  const midRow = Math.floor(field.mapHeight / 2)
  const leftEdge = pixelAt(1, midRow)
  const rightEdge = pixelAt(field.mapWidth - 2, midRow)
  assert.ok(leftEdge.r < 120, `左边缘 R=${leftEdge.r} 应小于 120`)
  assert.ok(rightEdge.r > 136, `右边缘 R=${rightEdge.r} 应大于 136`)
  assert.ok(Math.abs((leftEdge.r - 128) + (rightEdge.r - 128)) <= 2, '左右边缘折射应对称')

  // 上下边缘应呈相反方向折射
  const midCol = Math.floor(field.mapWidth / 2)
  const topEdge = pixelAt(midCol, 0)
  const bottomEdge = pixelAt(midCol, field.mapHeight - 1)
  assert.ok(topEdge.g < 120, `上边缘 G=${topEdge.g} 应小于 120`)
  assert.ok(bottomEdge.g > 136, `下边缘 G=${bottomEdge.g} 应大于 136`)
})

test('buildTintColorMatrix 对纯白 tint 跳过多余矩阵，对深色玻璃输出与 liquidGL 等价的乘法缩放矩阵', () => {
  assert.equal(buildTintColorMatrix(null, 0.5), null)
  assert.equal(buildTintColorMatrix([255, 255, 255], 0.72), null)
  const darkHeaderMatrix = buildTintColorMatrix([15, 23, 42], 0.68)
  assert.ok(darkHeaderMatrix)
  const nums = darkHeaderMatrix.trim().split(/\s+/).map(Number)
  assert.equal(nums.length, 20)
  // 1 - 0.68 + 0.68 * (15/255) = 0.36
  assert.ok(Math.abs(nums[0] - 0.36) < 0.005)
  assert.ok(Math.abs(nums[6] - 0.3813) < 0.005)
  assert.ok(Math.abs(nums[12] - 0.432) < 0.005)
  assert.equal(nums[18], 1)
})
