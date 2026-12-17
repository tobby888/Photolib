import type { Sample } from './measure.ts'
import type { CameraFocusArea } from '../types.ts'

/** x、y 是已旋正画面中的归一化中心。置信度描述局部峰值有多突出，不代表相机合焦概率。 */
export interface ClearRegion {
  x: number
  y: number
  width: number
  height: number
  confidence: 'high' | 'medium'
}

export interface FocusMap {
  columns: number
  rows: number
  heat: Uint8Array
  regions: ClearRegion[]
}

export function matchedCenters(camera: CameraFocusArea[], regions: ClearRegion[]) {
  return camera.filter(point => regions.some(area =>
    Math.abs(point.x - area.x) <= area.width / 2 && Math.abs(point.y - area.y) <= area.height / 2)).length
}

function sobel(y: Uint8Array, i: number, w: number) {
  const gx = y[i - w + 1] + 2 * y[i + 1] + y[i + w + 1] - y[i - w - 1] - 2 * y[i - 1] - y[i + w - 1]
  const gy = y[i + w - 1] + 2 * y[i + w] + y[i + w + 1] - y[i - w - 1] - 2 * y[i - w] - y[i - w + 1]
  return Math.min(255, Math.abs(gx) + Math.abs(gy))
}

// 预览和成品共用同一套统计。每块上下各带一行邻域，在整幅图里只保留至多 64×64 个格子的累加量。
export function createFocusGrid(width: number, height: number) {
  const step = Math.max(6, Math.max(width, height) / 64)
  const columns = Math.max(1, Math.floor(width / step)), rows = Math.max(1, Math.floor(height / step))
  const size = columns * rows
  const count = new Uint32Array(size), support = new Uint32Array(size)
  const sum = new Float64Array(size), squares = new Float64Array(size), energy = new Float64Array(size)
  const differences = new Float64Array(size)
  const xCell = Uint8Array.from({ length: width }, (_, x) => Math.floor(x * columns / width))

  // start 是传入的第一行（含邻域）在原图的行号。返回值同时供边缘分布、峰值叠加使用。
  function add(sample: Sample, y: Uint8Array, start: number, native?: Uint8Array) {
    const { pixels, height: h } = sample
    const w = width, edges = native ?? new Uint8Array(y.length)
    edges.fill(0, 0, w)
    edges.fill(0, -w)
    for (let row = 1; row < h - 1; row++) {
      const base = Math.floor((start + row) * rows / height) * columns
      edges[row * w] = edges[(row + 1) * w - 1] = 0
      for (let x = 1; x < w - 1; x++) {
        const i = row * w + x, a = i * 4 + 3, stride = w * 4
        // 不把镂空 PNG 的轮廓或透明区的颜色当作锐利细节。
        if (!pixels[a] || !pixels[a - 4] || !pixels[a + 4] || !pixels[a - stride] || !pixels[a + stride]
          || !pixels[a - stride - 4] || !pixels[a - stride + 4] || !pixels[a + stride - 4] || !pixels[a + stride + 4]) {
          edges[i] = 0
          continue
        }
        const edge = native ? edges[i] : (edges[i] = sobel(y, i, w))
        const dx = y[i - 1] - y[i + 1], dy = y[i - w] - y[i + w]
        const lap = y[i - 1] + y[i + 1] + y[i - w] + y[i + w] - 4 * y[i]
        const cell = base + xCell[x]
        count[cell]++
        sum[cell] += lap
        squares[cell] += lap * lap
        energy[cell] += edge * edge
        differences[cell] += dx * dx + dy * dy
        if (edge >= 32) support[cell]++
      }
    }
    return edges
  }

  function finish(noise: number | null): FocusMap {
    const scores = new Float64Array(size)
    const variance = (noise ?? 0) ** 2
    const cellPixels = width * height / size
    // 3×3 重叠窗口。四邻域拉普拉斯核的平方和为 20，据此扣除白噪声能量；
    // Sobel 梯度用于抑制只有高频噪点的区域，二阶与一阶响应之比削弱宽而柔和的边缘。
    for (let i = 0; i < size; i++) {
      if (count[i] < cellPixels * .25) continue
      const x = i % columns, y = Math.floor(i / columns)
      let n = 0, hits = 0, l = 0, l2 = 0, e = 0, d = 0
      for (let yy = Math.max(0, y - 1); yy <= Math.min(rows - 1, y + 1); yy++) {
        for (let xx = Math.max(0, x - 1); xx <= Math.min(columns - 1, x + 1); xx++) {
          const j = yy * columns + xx
          n += count[j]; hits += support[j]; l += sum[j]; l2 += squares[j]; e += energy[j]; d += differences[j]
        }
      }
      if (n < 64 || hits < Math.max(12, n * .015)) continue
      const detail = Math.sqrt(Math.max(0, l2 / n - (l / n) ** 2 - 20 * variance))
      const gradient = Math.sqrt(Math.max(0, e / n - 36 * variance))
      // 局部噪声可能远高于全图中位数。白噪声的中心差分能量与拉普拉斯能量之比约 4/20，
      // 连贯的边缘通常更高。保留未截断的差分，防止 8 位 Sobel 在高反差处饱和。
      const coherence = Math.max(0, Math.min(1, (d / (l2 + 1) - .26) * 4))
      scores[i] = coherence * detail * Math.min(1, gradient / 36) * Math.min(1, 5 * detail / (gradient + 1))
    }
    const heat = new Uint8Array(size)
    const sorted = scores.slice().sort()
    const peak = sorted[size - 1], median = sorted[Math.floor(size / 2)]
    if (peak >= 4) {
      for (let i = 0; i < size; i++) heat[i] = Math.round(255 * Math.sqrt(scores[i] / peak))
    }
    // 缺少纹理、区域太小或整幅一样清晰时，允许查看分布，但不强行找出一个点。
    const regions = Math.min(columns, rows) < 5 || peak < 9 || peak < 1.6 * median + 4
      ? [] : findRegions(scores, columns, rows, peak, median)
    return { columns, rows, heat, regions }
  }
  return { add, finish }
}

// 把相邻的强响应连成一片。不同主体各自保留，最多标出五片；合并后用区域内的高分格子定位，
// 避免把框中心落在两个主体之间的空隙里。
function findRegions(scores: Float64Array, columns: number, rows: number, peak: number, median: number) {
  const threshold = Math.max(peak * .55, (peak + median) / 2)
  const seen = new Uint8Array(scores.length)
  const candidates: { score: number; region: ClearRegion }[] = []
  for (let i = 0; i < scores.length; i++) {
    if (seen[i] || scores[i] < threshold) continue
    seen[i] = 1
    const cells = [i]
    let minX = columns, minY = rows, maxX = 0, maxY = 0, best = 0
    for (const id of cells) {
      const x = id % columns, y = Math.floor(id / columns)
      minX = Math.min(minX, x); maxX = Math.max(maxX, x)
      minY = Math.min(minY, y); maxY = Math.max(maxY, y)
      best = Math.max(best, scores[id])
      for (let yy = Math.max(0, y - 1); yy <= Math.min(rows - 1, y + 1); yy++) {
        for (let xx = Math.max(0, x - 1); xx <= Math.min(columns - 1, x + 1); xx++) {
          const j = yy * columns + xx
          if (seen[j] || scores[j] < threshold) continue
          cells.push(j)
          seen[j] = 1
        }
      }
    }
    if (cells.length < 3 || cells.length > scores.length * .45 || best < Math.max(9, peak * .68)) continue
    // 贯穿画面的单条线段没有明确的局部中心。
    if (maxX - minX > 6 * (maxY - minY + 1) || maxY - minY > 6 * (maxX - minX + 1)) continue
    const w = Math.min(maxX - minX + 2, Math.ceil(columns * .25))
    const h = Math.min(maxY - minY + 2, Math.ceil(rows * .25))
    const cx = (minX + maxX) / 2, cy = (minY + maxY) / 2
    let center = i, minCost = Infinity
    for (const id of cells) {
      const distance = Math.hypot((id % columns - cx) / w, (Math.floor(id / columns) - cy) / h)
      const cost = distance + 2 * (1 - scores[id] / best)
      if (cost < minCost) { center = id; minCost = cost }
    }
    candidates.push({ score: best, region: {
      x: (center % columns + .5) / columns, y: (Math.floor(center / columns) + .5) / rows,
      width: w / columns, height: h / rows,
      confidence: best >= Math.max(18, median * 2.5, peak * .85) && cells.length >= 6 ? 'high' : 'medium',
    } })
  }
  return candidates.sort((a, b) => b.score - a.score).slice(0, 5).map(item => item.region)
}
