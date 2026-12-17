export type RGB = [number, number, number]
export interface Swatch {
  rgb: RGB
  count: number
}

export const hex = (rgb: RGB) => '#' + rgb.map(n => n.toString(16).padStart(2, '0')).join('').toUpperCase()

/** HSL 色相以度数表示，S、L 均为 0–100。 */
export function hsl(r: number, g: number, b: number): RGB {
  const high = Math.max(r, g, b), low = Math.min(r, g, b)
  const delta = high - low, sum = high + low
  const lightness = sum / 5.1
  if (!delta) return [0, 0, lightness]
  const sector = high === r ? (g - b) / delta : high === g ? (b - r) / delta + 2 : (r - g) / delta + 4
  return [(sector * 60 + 360) % 360, 100 * delta / (255 - Math.abs(sum - 255)), lightness]
}

export function colorValues(rgb: RGB) {
  const [h, s, l] = hsl(...rgb).map(Math.round)
  return { hex: hex(rgb), rgb: 'rgb(' + rgb.join(', ') + ')', hsl: 'hsl(' + h % 360 + 'deg, ' + s + '%, ' + l + '%)' }
}

const distance = (a: RGB, b: RGB) =>
  (a[0] - b[0]) ** 2 + (a[1] - b[1]) ** 2 + (a[2] - b[2]) ** 2

function average({ rgb, count }: Swatch): Swatch {
  return { rgb: [Math.round(rgb[0] / count), Math.round(rgb[1] / count), Math.round(rgb[2] / count)], count }
}

// 先按每通道 5 位归并，聚类成本有界。用像素数加权，纯色照片不凑出重复色块。
function palette(cells: Swatch[]) {
  const colors = cells.map(average).sort((a, b) => b.count - a.count)
  if (colors.length <= 6) return colors
  let centers = [colors[0]]
  while (centers.length < 6) {
    let best = 0, next: Swatch | undefined
    for (const cell of colors) {
      let nearest = Infinity
      for (const center of centers) nearest = Math.min(nearest, distance(cell.rgb, center.rgb))
      const score = nearest * cell.count
      if (score > best) { best = score; next = cell }
    }
    if (!next) break
    centers.push(next)
  }
  for (let pass = 0; pass < 10; pass++) {
    const groups: Swatch[] = centers.map(() => ({ rgb: [0, 0, 0], count: 0 }))
    for (const cell of colors) {
      let nearest = Infinity, id = 0
      for (let j = 0; j < centers.length; j++) {
        const d = distance(cell.rgb, centers[j].rgb)
        if (d < nearest) { nearest = d; id = j }
      }
      const group = groups[id]
      group.count += cell.count
      for (let k = 0; k < 3; k++) group.rgb[k] += cell.rgb[k] * cell.count
    }
    const updated = groups.filter(group => group.count > 0).map(average)
    const stable = updated.length === centers.length && updated.every((c, i) => !distance(c.rgb, centers[i].rgb))
    centers = updated
    if (stable) break
  }
  return centers.sort((a, b) => b.count - a.count)
}

export function colorStats(pixels: Uint8ClampedArray) {
  const hue = new Uint32Array(72), saturation = new Uint32Array(101)
  const cells = new Map<number, Swatch>()
  let warm = 0, cool = 0, neutral = 0
  for (let i = 0; i < pixels.length; i += 4) {
    if (!pixels[i + 3]) continue
    const r = pixels[i], g = pixels[i + 1], b = pixels[i + 2]
    const [h, s] = hsl(r, g, b)
    saturation[Math.round(s)]++
    // 近灰、近黑和近白的色相极不稳定，单列出来，不让灰度图看起来偏红。
    if (Math.max(r, g, b) - Math.min(r, g, b) < 12 || s < 10) neutral++
    else {
      hue[Math.floor(h / 5)]++
      if (h < 90 || h >= 270) warm++
      else cool++
    }
    const key = (r >> 3) * 1024 + (g >> 3) * 32 + (b >> 3)
    const cell = cells.get(key)
    if (cell) {
      cell.count++
      cell.rgb[0] += r; cell.rgb[1] += g; cell.rgb[2] += b
    } else cells.set(key, { count: 1, rgb: [r, g, b] })
  }
  return { hue, saturation, palette: palette([...cells.values()]), warm, cool, neutral }
}

const linear = Float64Array.from({ length: 256 }, (_, n) => {
  const v = n / 255
  return v <= .04045 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4
})
const labF = (x: number) => x > 216 / 24389 ? Math.cbrt(x) : x * (841 / 108) + 4 / 29

/** sRGB → CIELAB D65，供不能运行线程版 wasm-vips 的浏览器使用。 */
export function lab(r: number, g: number, b: number): RGB {
  r = linear[r]; g = linear[g]; b = linear[b]
  const x = labF((.4124564 * r + .3575761 * g + .1804375 * b) / .95047)
  const y = labF(.2126729 * r + .7151522 * g + .072175 * b)
  const z = labF((.0193339 * r + .119192 * g + .9503041 * b) / 1.08883)
  return [116 * y - 16, 500 * (x - y), 200 * (y - z)]
}
