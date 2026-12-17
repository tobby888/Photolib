import type Vips from 'wasm-vips'
import type { VipsOutput } from './analysis.ts'
import type { Sample } from './measure.ts'

export function vipsDetails(vips: typeof Vips, sample: Sample, tones: Uint8Array): VipsOutput | undefined {
  vips.Cache.max(0)
  vips.concurrency(1)
  const { pixels, width, height } = sample
  const images: Vips.Image[] = []
  const keep = (im: Vips.Image) => { images.push(im); return im }
  try {
    const bytes = new Uint8Array(pixels.buffer, pixels.byteOffset, pixels.byteLength)
    const rgba = keep(vips.Image.newFromMemory(bytes, width, height, 4, vips.BandFormat.uchar))
    const rgb = keep(keep(rgba.extractBand(0, { n: 3 })).copy({ interpretation: 'srgb' }))
    const labValues = keep(rgb.colourspace('lab')).writeToMemory()
    const gray = keep(vips.Image.newFromMemory(tones, width, height, 1, vips.BandFormat.uchar))
    const edges = keep(gray.sobel()).writeToMemory()
    if (labValues instanceof Float32Array && edges instanceof Uint8Array) return { labValues, edges }
  } finally {
    for (const image of images.reverse()) image.delete()
  }
}
