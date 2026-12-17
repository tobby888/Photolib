import type Vips from 'wasm-vips'
import type { VipsOutput } from './analysis.ts'
import type { Sample } from './measure.ts'

export function vipsEdges(vips: typeof Vips, { width, height }: Sample, tones: Uint8Array) {
  const gray = vips.Image.newFromMemory(tones, width, height, 1, vips.BandFormat.uchar)
  let gradient: Vips.Image | undefined
  try {
    gradient = gray.sobel()
    const edges = gradient.writeToMemory()
    if (!(edges instanceof Uint8Array) || edges.length !== width * height) throw new Error('边缘数据格式异常')
    return edges
  } finally {
    gradient?.delete()
    gray.delete()
  }
}

export function vipsDetails(vips: typeof Vips, sample: Sample, tones: Uint8Array): VipsOutput | undefined {
  const { pixels, width, height } = sample
  const images: Vips.Image[] = []
  const keep = (im: Vips.Image) => { images.push(im); return im }
  try {
    const bytes = new Uint8Array(pixels.buffer, pixels.byteOffset, pixels.byteLength)
    const rgba = keep(vips.Image.newFromMemory(bytes, width, height, 4, vips.BandFormat.uchar))
    const rgb = keep(keep(rgba.extractBand(0, { n: 3 })).copy({ interpretation: 'srgb' }))
    const labValues = keep(rgb.colourspace('lab')).writeToMemory()
    if (labValues instanceof Float32Array) return { labValues, edges: vipsEdges(vips, sample, tones) }
  } finally {
    for (const image of images.reverse()) image.delete()
  }
}
