import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import {
  computeSnapshotDebounceMs,
  isSameOriginOrInlineImageUrl,
  LIQUID_GLASS_MIN_VIEWPORT_WIDTH,
  LIQUID_GLASS_PRESETS,
  LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS,
  shouldEnableLiquidGL,
} from '../src/liquidGlassPolicy.ts'

const surfaceSourcePath = fileURLToPath(new URL('../src/LiquidGlassSurface.tsx', import.meta.url))
const appSourcePath = fileURLToPath(new URL('../src/App.tsx', import.meta.url))
const adminShellSourcePath = fileURLToPath(new URL('../src/AdminShell.tsx', import.meta.url))
const projectDetailSourcePath = fileURLToPath(new URL('../src/pages/ProjectDetailPage.tsx', import.meta.url))

test('所有 liquidGL 预设都关闭持续高光、全局流体指针重绘与多余阴影层，控制分辨率与显存开销', () => {
  for (const [name, preset] of Object.entries(LIQUID_GLASS_PRESETS)) {
    assert.equal(preset.specular, false, `${name} 应关闭 specular，避免静止时每帧持续 GPU 重绘`)
    assert.equal(preset.interaction, 'none', `${name} 应关闭 fluid 交互，避免鼠标在页面任意处移动触发全帧 GPU 重绘`)
    assert.equal(preset.shadow, false, `${name} 应关闭 liquidGL 内置 shadow DOM`)
    assert.equal(preset.reveal, 'none', `${name} 应采用即时切换，避免 1s 淡入闪烁`)
    assert.ok(
      preset.resolution >= 0.5 && preset.resolution <= 1.25,
      `${name} 分辨率 ${preset.resolution} 应控制在轻负载区间 [0.5, 1.25]`,
    )
  }
  assert.ok(LIQUID_GLASS_PRESETS.floatingDock.frost <= 1.5, '悬浮胶囊应保持通透低磨砂质感')
  assert.ok(LIQUID_GLASS_PRESETS.sidebar.resolution <= 1.0, '侧边导航栏快照分辨率应保持低开销')
  assert.ok(LIQUID_GLASS_PRESETS.adminSidebar.resolution <= 1.0, '管理员侧栏快照分辨率应保持低开销')
})

test('shouldEnableLiquidGL 仅在桌面且算力与偏好允许时启用 WebGPU/WebGL 折射', () => {
  const capableDesktop = {
    prefersReducedMotion: false,
    viewportWidth: 1440,
    saveData: false,
    deviceMemory: 8,
    hardwareConcurrency: 8,
    hasGpuBackend: true,
  }
  assert.equal(shouldEnableLiquidGL(capableDesktop), true)
  assert.equal(shouldEnableLiquidGL({ ...capableDesktop, hasGpuBackend: false }), false)
  assert.equal(shouldEnableLiquidGL({ ...capableDesktop, prefersReducedMotion: true }), false)
  assert.equal(shouldEnableLiquidGL({ ...capableDesktop, saveData: true }), false)
  assert.equal(shouldEnableLiquidGL({ ...capableDesktop, viewportWidth: LIQUID_GLASS_MIN_VIEWPORT_WIDTH - 1 }), false)
  assert.equal(shouldEnableLiquidGL({ ...capableDesktop, viewportWidth: LIQUID_GLASS_MIN_VIEWPORT_WIDTH }), true)
  assert.equal(shouldEnableLiquidGL({ ...capableDesktop, deviceMemory: 2 }), false)
  assert.equal(shouldEnableLiquidGL({ ...capableDesktop, hardwareConcurrency: 2 }), false)
})

test('isSameOriginOrInlineImageUrl 放行同源与内联图片，拦截跨域 no-cors 外链图片', () => {
  const origin = 'https://photolib.example.edu.cn'
  assert.equal(isSameOriginOrInlineImageUrl('', origin), true)
  assert.equal(isSameOriginOrInlineImageUrl(null, origin), true)
  assert.equal(isSameOriginOrInlineImageUrl('data:image/svg+xml;utf8,<svg/>', origin), true)
  assert.equal(isSameOriginOrInlineImageUrl('blob:https://photolib.example.edu.cn/abc', origin), true)
  assert.equal(isSameOriginOrInlineImageUrl('/api/v1/storage/photos/1', origin), true)
  assert.equal(isSameOriginOrInlineImageUrl('https://photolib.example.edu.cn/assets/logo.png', origin), true)
  assert.equal(isSameOriginOrInlineImageUrl('https://oss-cn-hangzhou.aliyuncs.com/bucket/a.jpg', origin), false)
  assert.equal(isSameOriginOrInlineImageUrl('https://cdn.example.com/photos/a.jpg', origin), false)
})

test('computeSnapshotDebounceMs 限制频繁 SPA 变更时的重拍快照频率', () => {
  assert.equal(computeSnapshotDebounceMs(0, 160), LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS)
  assert.equal(computeSnapshotDebounceMs(200, 160), LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS - 200)
  assert.equal(computeSnapshotDebounceMs(1000, 160), 160)
})

test('LiquidGlassSurface 仅通过动态 import 懒加载 liquid-gl，不阻塞首屏主包', () => {
  const source = readFileSync(surfaceSourcePath, 'utf8')
  assert.doesNotMatch(source, /^\s*import\s+(?!type\b)[^;\n]+from\s+['"]liquid-gl['"]/m)
  assert.match(source, /import\(['"]liquid-gl['"]\)/)
})

test('桌面端侧栏与选题详情悬浮胶囊均已接入 LiquidGlassSurface', () => {
  assert.match(readFileSync(appSourcePath, 'utf8'), /preset="sidebar"/)
  assert.match(readFileSync(adminShellSourcePath, 'utf8'), /preset="adminSidebar"/)
  assert.match(readFileSync(projectDetailSourcePath, 'utf8'), /preset="floatingDock"/)
})
