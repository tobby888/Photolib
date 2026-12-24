import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import {
  computeSnapshotDebounceMs,
  detectSvgBackdropFilterSupport,
  isSameOriginOrInlineImageUrl,
  LIQUID_GLASS_MIN_VIEWPORT_WIDTH,
  LIQUID_GLASS_PRESETS,
  LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS,
  parseLiquidGlassModeOverride,
  selectLiquidGlassEngine,
  shouldEnableLiquidGL,
} from '../src/liquidGlassPolicy.ts'

const surfaceSourcePath = fileURLToPath(new URL('../src/LiquidGlassSurface.tsx', import.meta.url))
const appSourcePath = fileURLToPath(new URL('../src/App.tsx', import.meta.url))
const adminShellSourcePath = fileURLToPath(new URL('../src/AdminShell.tsx', import.meta.url))
const photosPageSourcePath = fileURLToPath(new URL('../src/pages/PhotosPage.tsx', import.meta.url))
const projectDetailSourcePath = fileURLToPath(new URL('../src/pages/ProjectDetailPage.tsx', import.meta.url))

test('方案 C 所有 liquidGL 预设关闭持续高光、流体全局重绘与多余阴影，控制采样与显存开销', () => {
  for (const [name, preset] of Object.entries(LIQUID_GLASS_PRESETS)) {
    assert.equal(preset.specular, false, `${name} 应关闭 specular，避免静止时每帧持续 GPU 重绘`)
    assert.equal(preset.shadow, false, `${name} 应关闭 liquidGL 内置 shadow DOM`)
    assert.equal(preset.reveal, 'none', `${name} 应采用即时切换，避免 1s 淡入闪烁`)
    assert.equal(preset.interaction, 'none', `${name} 应关闭 interaction: fluid，避免鼠标移动引发全栈连锁 GPU 重绘`)
    assert.ok(
      preset.resolution >= 0.5 && preset.resolution <= 0.85,
      `${name} 分辨率 ${preset.resolution} 应控制在轻负载区间 [0.5, 0.85]`,
    )
  }
  // 强磨砂预设关闭色散以把片元采样数从 49~65 次降至 17 次
  assert.equal(LIQUID_GLASS_PRESETS.topbar.aberration, 0)
  assert.equal(LIQUID_GLASS_PRESETS.sidebar.aberration, 0)
  assert.equal(LIQUID_GLASS_PRESETS.adminSidebar.aberration, 0)
  assert.equal(LIQUID_GLASS_PRESETS.darkHeader.aberration, 0)
  // 高通透焦点胶囊保持清透与微色散
  assert.ok(LIQUID_GLASS_PRESETS.floatingDock.frost <= 1.5, '悬浮胶囊应保持通透低磨砂质感')
  assert.ok(LIQUID_GLASS_PRESETS.floatingDock.aberration > 0, '悬浮胶囊应保留边缘微色散')
  assert.ok(LIQUID_GLASS_PRESETS.sidebar.resolution <= 0.5, '静态渐变侧栏快照分辨率应保持极低开销')
  assert.ok(LIQUID_GLASS_PRESETS.adminSidebar.resolution <= 0.5, '管理员侧栏快照分辨率应保持极低开销')
})

test('detectSvgBackdropFilterSupport 仅在真正支持的 Blink/Chromium 桌面端启用方案 A，Safari/Firefox 回退方案 C', () => {
  const chromeDesktop = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
  const edgeDesktop = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0'
  const safariMac = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 14_6) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15'
  const firefoxDesktop = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:132.0) Gecko/20100101 Firefox/132.0'
  const chromeIos = 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/131.0.0.0 Mobile/15E148 Safari/604.1'

  assert.equal(detectSvgBackdropFilterSupport(chromeDesktop, true), true)
  assert.equal(detectSvgBackdropFilterSupport(edgeDesktop, true), true)
  assert.equal(detectSvgBackdropFilterSupport(chromeDesktop, false), false)
  assert.equal(detectSvgBackdropFilterSupport(safariMac, true), false)
  assert.equal(detectSvgBackdropFilterSupport(firefoxDesktop, true), false)
  assert.equal(detectSvgBackdropFilterSupport(chromeIos, true), false)
})

test('selectLiquidGlassEngine 优先采用方案 A，不支持时自动切换方案 C，弱设备/偏好下兜底 CSS', () => {
  const baseDesktop = {
    prefersReducedMotion: false,
    viewportWidth: 1440,
    saveData: false,
    deviceMemory: 8,
    hardwareConcurrency: 8,
    hasGpuBackend: true,
    supportsSvgBackdropFilter: true,
  }

  // Chromium 桌面端默认优先方案 A
  assert.equal(selectLiquidGlassEngine(baseDesktop), 'svg-backdrop')
  // Safari / Firefox 不支持 SVG backdrop-filter 时自动切换方案 C
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, supportsSvgBackdropFilter: false }), 'liquid-gl')
  // 两者都不支持时兜底 CSS
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, supportsSvgBackdropFilter: false, hasGpuBackend: false }), 'css')
  // 弱设备、省流、窄屏、减少动态一律回退 CSS
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, prefersReducedMotion: true }), 'css')
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, saveData: true }), 'css')
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, viewportWidth: LIQUID_GLASS_MIN_VIEWPORT_WIDTH - 1 }), 'css')
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, deviceMemory: 2 }), 'css')
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, hardwareConcurrency: 2 }), 'css')
  // 调试覆盖参数可切换至方案 C 或 CSS
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, modeOverride: 'liquid-gl' }), 'liquid-gl')
  assert.equal(selectLiquidGlassEngine({ ...baseDesktop, modeOverride: 'css' }), 'css')
})

test('parseLiquidGlassModeOverride 兼容普通 search 与 HashRouter 查询串', () => {
  assert.equal(parseLiquidGlassModeOverride(''), 'auto')
  assert.equal(parseLiquidGlassModeOverride('?liquid-glass=svg'), 'svg-backdrop')
  assert.equal(parseLiquidGlassModeOverride('?liquid-glass=liquidgl'), 'liquid-gl')
  assert.equal(parseLiquidGlassModeOverride('', '#/photos?liquid-glass=c'), 'liquid-gl')
  assert.equal(parseLiquidGlassModeOverride('', '#/photos?liquid-glass=css'), 'css')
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
  assert.equal(computeSnapshotDebounceMs(0, 180), LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS)
  assert.equal(computeSnapshotDebounceMs(200, 180), LIQUID_GLASS_SNAPSHOT_MIN_INTERVAL_MS - 200)
  assert.equal(computeSnapshotDebounceMs(1000, 180), 180)
})

test('LiquidGlassSurface 仅在方案 C 分支通过动态 import 懒加载 liquid-gl，不阻塞首屏主包', () => {
  const source = readFileSync(surfaceSourcePath, 'utf8')
  assert.doesNotMatch(source, /^\s*import\s+(?!type\b)[^;\n]+from\s+['"]liquid-gl['"]/m)
  assert.match(source, /import\(['"]liquid-gl['"]\)/)
})

test('顶栏和侧栏使用纯色，选图浮层保留玻璃且勾选数量变化不触发整页快照重拍', () => {
  for (const source of [appSourcePath, adminShellSourcePath]) {
    const shell = readFileSync(source, 'utf8')
    assert.match(shell, /<Header className="topbar">/)
    assert.match(shell, /<ShellSidebar /)
    assert.doesNotMatch(shell, /LiquidGlassSurface|app-shell-ambient/)
  }
  assert.match(readFileSync(photosPageSourcePath, 'utf8'), /preset="floatingDock"/)
  assert.match(readFileSync(projectDetailSourcePath, 'utf8'), /preset="floatingDock"/)
  assert.doesNotMatch(
    readFileSync(photosPageSourcePath, 'utf8'),
    /preset="floatingDock"[\s\S]{0,180}selectedIds\.length/,
    '图库悬浮胶囊 refreshKey 不应包含 selectedIds.length，避免每勾选一张图就重拍整页',
  )
  assert.doesNotMatch(
    readFileSync(projectDetailSourcePath, 'utf8'),
    /preset="floatingDock"[\s\S]{0,180}selectedAlbumPhotoIds\.length/,
    '选题悬浮胶囊 refreshKey 不应包含 selectedAlbumPhotoIds.length，避免每勾选一张图就重拍整页',
  )
})
