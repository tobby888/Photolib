import { sniffImageType } from '../animatedImage.ts'

function fileType(head: Uint8Array) {
  if (head[0] === 0xff && head[1] === 0xd8 && head[2] === 0xff) return 'image/jpeg'
  const brands = String.fromCharCode(...head)
  if (brands.startsWith('ftyp', 4) && /avi[fs]/.test(brands.slice(8))) return 'image/avif'
  return sniffImageType(head)
}

// 预览缺失时可能是成品原文件。不可仅凭 Content-Length 信任远端，也不能先
// response.blob() 把超限响应全部读进内存。完整帧由浏览器解码时再验证。
export async function boundedImageBlob(response: Response, maxBytes = 100 * 1024 * 1024) {
  const type = response.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase() || ''
  if (type && type !== 'application/octet-stream' && !type.startsWith('image/')) {
    await response.body?.cancel()
    throw new Error('图片格式不受支持')
  }
  const reader = response.body?.getReader()
  if (!reader) throw new Error('没有收到图片数据')
  const parts: Uint8Array<ArrayBuffer>[] = []
  let size = 0
  try {
    if (Number(response.headers.get('Content-Length')) > maxBytes) throw new Error('图片过大')
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      size += value.byteLength
      if (size > maxBytes) throw new Error('图片过大')
      parts.push(value)
    }
    if (!size) throw new Error('图片数据为空')
    // 旧对象可能只给出 application/octet-stream，经过 CDN 转码后声明的格式也可能已过时。
    const raw = new Blob(parts)
    const actualType = fileType(new Uint8Array(await raw.slice(0, 64).arrayBuffer()))
    if (!actualType) throw new Error('图片格式不受支持')
    return raw.slice(0, size, actualType)
  } catch (error) {
    await reader.cancel().catch(() => undefined)
    throw error
  } finally {
    reader.releaseLock()
  }
}
