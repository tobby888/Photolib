import assert from 'node:assert/strict'
import test from 'node:test'
import Vips from 'wasm-vips'
import { vipsDetails } from '../src/photoAnalysis/vips.ts'
import { analyze, details } from '../src/photoAnalysis/analysis.ts'
import { colorStats, colorValues, lab, hsl } from '../src/photoAnalysis/colors.ts'
import { createMeasurement, sampleSize, type Sample } from '../src/photoAnalysis/measure.ts'
import { overlayData, pixelAt, toggleClip } from '../src/photoAnalysis/overlays.ts'
import { cameraName, dimensions, fileFormat, shutter } from '../src/photoAnalysis/technical.ts'
import { boundedImageBlob } from '../src/photoAnalysis/imageBlob.ts'

function ramp(width: number, height: number, value: (index: number) => number): Sample {
  const pixels = new Uint8ClampedArray(width * height * 4)
  for (let i = 0; i < width * height; i++) {
    const n = value(i)
    pixels.set([n, n, n, 255], i * 4)
  }
  return { width, height, pixels }
}
const total = (b: Uint32Array) => b.reduce((a, v) => a + v, 0)

test('分析限制采样尺寸，逐像素统计的色阶、端点和分区保留原计数', () => {
  assert.deepEqual(sampleSize(6000, 4000, 960), { width: 960, height: 640 })
  assert.deepEqual(sampleSize(1, 47000, 960), { width: 1, height: 960 })
  assert.deepEqual(sampleSize(200, 180, 960), { width: 200, height: 180 })
  const s = ramp(16, 16, i => i)
  const a = analyze(s)
  assert.equal(a.histogram.meanLuminance, 127.5)
  assert.equal(a.median, 127)
  assert.deepEqual(a.zones, [85, 85, 86])
  assert.equal(a.entropy, 8)
  assert.equal(a.histogram.shadowPercent, 6 * 100 / 256)
  assert.ok(a.deviation > 73 && a.deviation < 74)
  assert.equal(a.colors.neutral, 256)
  assert.equal(total(a.colors.hue), 0)
  assert.equal(total(a.colors.saturation), 256)
  for (const scope of a.scopes) assert.equal(total(scope), 256)
})

test('透明像素不参与统计，纯色不重复补齐主色，取色在右下角不越界', () => {
  const s = ramp(8, 8, () => 0)
  s.pixels.fill(0)
  assert.throws(() => analyze(s), /完全透明/)
  s.pixels.set([255, 0, 0, 255], 252)
  assert.deepEqual(pixelAt(s, 1, 1), { col: 7, row: 7, rgb: [255, 0, 0], alpha: 255 })
  const a = analyze(s)
  assert.equal(a.histogram.pixelCount, 1)
  assert.deepEqual(a.colors.palette, [{ rgb: [255, 0, 0], count: 1 }])
  assert.equal(a.colors.warm, 1)
  assert.equal(a.colors.hue[0], 1)
  assert.equal(total(a.scopes[1]), 1)
  assert.equal(a.noise, null)
  assert.equal(a.sharpness, null)
})

test('主色聚类权重守恒，sRGB 转 Lab 和 HSL 使用标准单位', () => {
  const pixels = new Uint8ClampedArray(3500 * 4)
  for (let i = 0; i < 3500; i++) pixels.set([i % 256, i % 221, (i * 7) % 256, 255], i * 4)
  const colors = colorStats(pixels)
  assert.equal(colors.palette.length, 6)
  assert.equal(colors.palette.reduce((n, s) => n + s.count, 0), 3500)
  assert.equal(colors.warm + colors.neutral + colors.cool, 3500)
  assert.equal(colors.cool + colors.warm, total(colors.hue))
  assert.deepEqual(colorValues([0, 0, 255]), { hex: '#0000FF', rgb: 'rgb(0, 0, 255)', hsl: 'hsl(240deg, 100%, 50%)' })
  assert.equal(hsl(0, 255, 0)[0], 120)
  const [l, a, b] = lab(255, 0, 0)
  assert.ok(Math.abs(l - 53.24) < .05 && Math.abs(a - 80.09) < .05 && Math.abs(b - 67.2) < .05)
})

test('真实 libvips WASM 计算 Lab 与 Sobel，JS 回退在同一张图上给出相同的色彩和边缘位置', async () => {
  const vips = await Vips({ dynamicLibraries: [] })
  try {
    const s = ramp(12, 8, () => 0)
    for (let i = 0; i < 96; i++) {
      if (i % 12 < 6) s.pixels.set([255, 0, 0, 255], i * 4)
    }
    const { brightness } = analyze(s)
    const output = vipsDetails(vips, s, brightness)
    assert.ok(output)
    const actual = details(s, brightness, output)
    const fallback = details(s, brightness)
    assert.equal(actual.engine, 'libvips · WASM')
    assert.equal(fallback.engine, 'JavaScript')
    actual.labMean.forEach((mean, i) => assert.ok(Math.abs(mean - fallback.labMean[i]) < .1))
    assert.ok(actual.edges[17] > 150 && actual.edges[18] > 150)
    assert.deepEqual(actual.edges, fallback.edges)
  } finally {
    vips.shutdown()
  }
})

test('分块测量与整图一致，跨块边缘不会重复或漏算，平坦图噪声为零', () => {
  const s = ramp(181, 100, i => (i * 37 + Math.floor(i / 100)) % 254)
  const full = createMeasurement(), tiled = createMeasurement()
  full.add(s)
  const stride = s.width * 4
  for (let row = 0; row < 100; row += 10) {
    const above = +(row > 0), below = +(row < 90)
    tiled.add({ ...s, height: 10 + above + below,
      pixels: s.pixels.subarray((row - above) * stride, (row + 10 + below) * stride) }, above, below)
  }
  assert.deepEqual(tiled.finish(), full.finish())
  const flat = analyze(ramp(16, 16, () => 80))
  assert.equal(flat.sharpness, 0)
  assert.equal(flat.noise, 0)
  assert.equal(flat.entropy, 0)
  assert.ok((full.finish().sharpness ?? 0) > 100)
})

test('近黑和近白可叠加或单独关闭，伪色、斑马和对焦标记不改变原图', () => {
  assert.equal(toggleClip('none', true), 'dark')
  assert.equal(toggleClip('dark', false), 'both')
  assert.equal(toggleClip('both', true), 'bright')
  assert.equal(toggleClip('bright', false), 'none')
  const s = ramp(16, 16, i => i)
  const original = s.pixels.slice()
  const { brightness } = analyze(s)
  const { edges } = details(s, brightness)
  const mask = overlayData(s, brightness, edges, 'both', 0)
  assert.equal(mask[5 * 4 + 3], 255)
  assert.equal(mask[6 * 4 + 3], 0)
  assert.equal(mask[249 * 4 + 3], 0)
  assert.equal(mask[250 * 4 + 3], 255)
  assert.ok(edges[17] > 0)
  assert.ok(overlayData(s, brightness, edges, 'focus', 100)[17 * 4 + 3])
  assert.equal(overlayData(s, brightness, edges, 'zebra', 210)[209 * 4 + 3], 0)
  assert.equal(overlayData(s, brightness, edges, 'falseColor', 0)[255 * 4 + 3], 255)
  assert.deepEqual(s.pixels, original)
})

test('照片参数保留真实快门单位、画幅、打印尺寸和动图格式', () => {
  assert.equal(cameraName('Sony', 'SONY A7'), 'SONY A7')
  assert.equal(shutter(.0008), '1/1250 s')
  assert.equal(shutter(2.5), '2.5 s')
  assert.equal(shutter(.7), '0.7 s')
  assert.equal(shutter(0), '')
  assert.deepEqual(dimensions(6000, 4000), { shape: '横构图 · 3∶2', resolution: '6000 × 4000 · 24 MP', printSize: '50.8 × 33.9 cm' })
  assert.equal(fileFormat('image/png', true), 'APNG')
})

test('签名图片流即使没有 Content-Length 也能限制总字节并拒绝非图片响应', async () => {
  const res = (body: string) => new Response(body, { headers: { 'content-type': 'image/avif' } })
  await assert.rejects(boundedImageBlob(res('0123456789'), 8), /过大/)
  await assert.rejects(boundedImageBlob(new Response('text')), /格式/)
  await assert.rejects(boundedImageBlob(res('')), /为空/)
  await assert.rejects(boundedImageBlob(res('0123'), 4), /格式/)
  const blob = await boundedImageBlob(res('0123ftypavif'), 12)
  assert.equal(blob.size, 12)
  assert.equal(blob.type, 'image/avif')
  const old = new Response(Uint8Array.of(255, 216, 255, 224), { headers: { 'Content-Type': 'application/octet-stream' } })
  assert.equal((await boundedImageBlob(old)).type, 'image/jpeg')
  const transcoded = new Response('RIFF1234WEBP', { headers: { 'Content-Type': 'image/png' } })
  assert.equal((await boundedImageBlob(transcoded)).type, 'image/webp')
})
