import type { CameraFocusArea, PhotoTechnicalInfo } from '../types.ts'

export function focusSummary(areas: CameraFocusArea[]) {
  const labels = { IN_FOCUS: '合焦', SELECTED: '仅选中', POSITION: '位置记录' }
  return (Object.keys(labels) as CameraFocusArea['kind'][]).flatMap(kind => {
    const n = areas.filter(area => area.kind === kind).length
    return n ? [labels[kind] + ' ' + n + ' 处'] : []
  }).join(' · ')
}

type Capture = NonNullable<PhotoTechnicalInfo['capture']>
export function cameraName(make?: string | null, model?: string | null) {
  if (!make || !model) return model || make || ''
  return model.toLowerCase().startsWith(make.toLowerCase()) ? model : make + ' ' + model
}

export function shutter(seconds?: number | null) {
  if (seconds == null || !Number.isFinite(seconds) || seconds <= 0) return ''
  const reciprocal = Math.round(1 / seconds)
  return seconds < 1 && Math.abs(seconds * reciprocal - 1) < .02
    ? '1/' + reciprocal + ' s' : Number(seconds.toFixed(4)) + ' s'
}

export function shotSettings(capture: Capture) {
  const { aperture, exposureSeconds, iso, focalLength } = capture
  return [
    ['光圈', aperture && aperture > 0 ? 'ƒ/' + Number(aperture.toFixed(2)) : ''],
    ['快门', shutter(exposureSeconds)],
    ['感光度', iso && iso > 0 ? 'ISO ' + iso : ''],
    ['焦距', focalLength && focalLength > 0 ? Number(focalLength.toFixed(1)) + ' mm' : ''],
  ].filter(([, value]) => value)
}

export function captureRows(data: Capture) {
  const program = ['未定义', '手动', '程序自动', '光圈优先', '快门优先', '创意模式', '运动模式', '人像模式', '风景模式']
  const mode = ['自动', '手动', '自动包围']
  const metering = ['未知', '平均', '中央重点', '点测光', '多点', '多区评价', '局部']
  const bias = data.exposureBias
  const flash = data.flash
  return [
    ['等效焦距', data.equivalent35mm ? data.equivalent35mm + ' mm' : ''],
    ['曝光补偿', bias != null ? (bias > 0 ? '+' : '') + Number(bias.toFixed(2)) + ' EV' : ''],
    ['曝光程序', program[data.exposureProgram ?? -1]],
    ['曝光模式', mode[data.exposureMode ?? -1]],
    ['测光模式', data.metering === 255 ? '其他' : metering[data.metering ?? -1]],
    ['白平衡', ['自动', '手动'][data.whiteBalance ?? -1]],
    ['闪光灯', flash != null ? flash & 32 ? '无闪光灯' : flash & 1 ? '已闪光' : '未闪光' : ''],
    ['原始时间', data.dateTimeOriginal?.replace(/^(\d{4}):(\d{2}):(\d{2})/, '$1-$2-$3').replace('T', ' ')],
    ['处理软件', data.software],
    ['色彩空间', data.colorSpace],
    ['原始 ICC', data.iccProfile],
  ] as const
}

export function dimensions(w: number, h: number) {
  let a = w, b = h
  while (b) [a, b] = [b, a % b]
  const aspect = Math.max(w, h) / a <= 100 ? w / a + '∶' + h / a : (w / h).toFixed(2) + '∶1'
  const cm = (px: number) => (px * 2.54 / 300).toFixed(1)
  return {
    shape: (w === h ? '方形' : w > h ? '横构图' : '竖构图') + ' · ' + aspect,
    resolution: w + ' × ' + h + ' · ' + Number((w * h / 1e6).toFixed(2)) + ' MP',
    printSize: cm(w) + ' × ' + cm(h) + ' cm',
  }
}

export function fileFormat(type?: string, animated?: boolean) {
  if (!type) return ''
  if (animated && type === 'image/png') return 'APNG'
  const name = type.split('/').pop()?.toUpperCase()
  return name === 'WEBP' ? 'WebP' : name || ''
}
