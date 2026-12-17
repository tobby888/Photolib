import assert from 'node:assert/strict'
import test from 'node:test'
import Vips from 'wasm-vips'
import { analyze, details } from '../src/photoAnalysis/analysis.ts'
import { createFocusGrid, matchedCenters, type ClearRegion } from '../src/photoAnalysis/focus.ts'
import { createMeasurement, type Sample } from '../src/photoAnalysis/measure.ts'
import { heatOverlay, overlayAvailable } from '../src/photoAnalysis/overlays.ts'
import { focusSummary } from '../src/photoAnalysis/technical.ts'
import { vipsDetails, vipsEdges } from '../src/photoAnalysis/vips.ts'
import type { CameraFocusArea } from '../src/types.ts'

function sample(width: number, height: number, tone: (x: number, y: number) => number | null) {
  const pixels = new Uint8ClampedArray(width * height * 4)
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      const v = tone(x, y)
      if (v != null) pixels.set([v, v, v, 255], (y * width + x) * 4)
    }
  }
  return { width, height, pixels }
}

function checker(x: number, y: number) {
  return ((x >> 2) + (y >> 2)) % 2 ? 55 : 185
}

function preview(s: Sample) {
  const a = analyze(s)
  return details(s, a.brightness, undefined, a.noise).focus
}

const twin = sample(480, 320, (x, y) =>
  (Math.abs(x - 120) < 48 || Math.abs(x - 360) < 48) && Math.abs(y - 160) < 48 ? checker(x, y) : 120)

test('合并相邻窗口，分离两处清晰纹理，不把两者中间的空白当作中心', () => {
  const map = preview(twin)
  assert.equal(map.regions.length, 2)
  assert.ok(map.columns <= 64 && map.rows <= 64)
  for (const x of [.25, .75]) {
    assert.ok(map.regions.some(area => Math.abs(area.x - x) < .04 && Math.abs(area.y - .5) < .04
      && area.confidence === 'high' && area.width > 0 && area.height > 0))
  }
})

test('低置信度时不画框，屏蔽噪点、孤立线条、均匀纹理和透明边缘', () => {
  let seed = 379
  const noise = () => 90 + 60 * ((seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0) / 2 ** 32)
  const transparent = sample(240, 160, (x, y) => Math.hypot(x - 120, y - 80) < 55 ? 147 : null)
  for (const s of [
    sample(1, 1, () => 70), sample(1, 3200, () => 33), sample(240, 160, () => 80),
    sample(240, 160, (x, y) => x === 90 && y === 100 ? 240 : 70),
    sample(240, 160, x => x < 125 ? 90 : 220), sample(240, 160, checker),
    sample(240, 160, () => noise()),
    sample(240, 160, (x, y) => x > 80 && x < 160 && y > 40 && y < 120 ? noise() : 120),
    transparent,
  ]) {
    assert.deepEqual(preview(s).regions, [])
  }
  assert.ok(preview(transparent).heat.every(t => t === 0))
})

test('成品分块与整图给出一致的热力图和候选框，跨行边界只统计一次', () => {
  const meter = createMeasurement()
  const grid = createFocusGrid(twin.width, twin.height)
  for (let start = 0; start < twin.height; start += 37) {
    const end = Math.min(twin.height, start + 37)
    const above = Number(start > 0), below = Number(end < twin.height)
    const tile = { width: twin.width, height: end - start + above + below,
      pixels: twin.pixels.subarray((start - above) * twin.width * 4, (end + below) * twin.width * 4) }
    const tones = meter.add(tile, above, below)
    grid.add(tile, tones, start - above)
  }
  assert.deepEqual(grid.finish(meter.finish().noise), preview(twin))
})

test('真实 WASM 与 JS 都优先定位清晰纹理，排除同图案的高斯模糊副本', async () => {
  const vips = await Vips({ dynamicLibraries: [] })
  vips.Cache.max(0)
  vips.concurrency(1)
  const size = 96
  const bytes = Uint8Array.from({ length: size ** 2 }, (_, i) => checker(i % size, Math.floor(i / size)))
  const source = vips.Image.newFromMemory(bytes, size, size, 1, vips.BandFormat.uchar)
  const blurred = source.gaussblur(2)
  try {
    const soft = blurred.writeToMemory()
    const image = sample(480, 320, (x, y) => {
      if (y < 112 || y >= 208) return 120
      if (x >= 72 && x < 168) return checker(x, y)
      if (x >= 312 && x < 408) return soft[(y - 112) * size + x - 312]
      return 120
    })
    const a = analyze(image)
    const native = vipsDetails(vips, image, a.brightness)
    assert.ok(native)
    const result = details(image, a.brightness, native, a.noise)
    for (const map of [result.focus, preview(image)]) {
      assert.equal(map.regions.length, 1)
      assert.ok(Math.abs(map.regions[0].x - .25) < .05)
    }
    const grid = createFocusGrid(image.width, image.height)
    grid.add(image, a.brightness, 0, vipsEdges(vips, image, a.brightness))
    assert.deepEqual(grid.finish(a.noise), result.focus)
  } finally {
    blurred.delete()
    source.delete()
    vips.shutdown()
  }
})

test('热力图插值、边界和透明度按预览像素绘制，保留原图', () => {
  const img = sample(7, 1, x => x === 3 ? null : 30)
  const before = img.pixels.slice()
  const layer = heatOverlay(img, { columns: 2, rows: 1, heat: new Uint8Array([0, 255]), regions: [] })
  assert.deepEqual([...layer.slice(0, 3)], [22, 84, 250])
  assert.deepEqual([...layer.slice(12, 16)], [0, 0, 0, 0])
  assert.deepEqual([...layer.slice(-4, -1)], [255, 65, 50])
  assert.ok(layer[11] > layer[3] && layer[11] < layer[27])
  assert.deepEqual(img.pixels, before)
})

test('对照按相机点中心计数，重叠候选只计一次，并区分机身记录类型', () => {
  const area: ClearRegion = { x: .5, y: .5, width: .25, height: .25, confidence: 'high' }
  const camera: CameraFocusArea[] = [
    { x: .375, y: .5, width: 0, height: 0, kind: 'IN_FOCUS' },
    { x: .7, y: .5, width: .25, height: .1, kind: 'SELECTED' },
    { x: .5, y: .1, width: .2, height: .2, kind: 'POSITION' },
  ]
  assert.equal(matchedCenters(camera, [area, area]), 1)
  assert.equal(matchedCenters(camera, []), 0)
  assert.equal(focusSummary(camera), '合焦 1 处 · 仅选中 1 处 · 位置记录 1 处')
})

test('切换采样源后，仅显示当前数据支持的叠加层', () => {
  const map = preview(twin)
  const blank = preview(sample(240, 160, () => 80))
  assert.equal(overlayAvailable('camera', undefined, true), true)
  assert.equal(overlayAvailable('compare', map, true), true)
  assert.equal(overlayAvailable('compare', map, false), false)
  assert.equal(overlayAvailable('estimate', map, false), true)
  assert.equal(overlayAvailable('heat', { ...map, regions: [] }, false), true)
  for (const key of ['compare', 'estimate', 'heat'] as const) {
    assert.equal(overlayAvailable(key, blank, true), false)
    assert.equal(overlayAvailable(key, undefined, true), false)
  }
})
