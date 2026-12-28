// 浏览器对相机文件常返回空类型、厂商 MIME 或 image/tiff。上传时只统一 MIME，
// 保留原始字节以便服务端查重和 LibRaw 解码。
export const CAMERA_RAW_TYPE = 'image/x-camera-raw'
const rawExtensions = new Set([
  'arw', 'sr2', 'srf', 'cr2', 'cr3', 'crw', 'nef', 'nrw', 'dng', 'raf', 'orf', 'rw2',
  'pef', 'raw', 'rwl', 'srw', '3fr', 'fff', 'iiq', 'mos', 'mef', 'dcr', 'kdc', 'erf', 'mrw', 'x3f',
])

export const GALLERY_ACCEPT = ['jpg', 'jpeg', 'png', 'gif', ...rawExtensions]
  .map(extension => `.${extension}`).join(',')

export function isCameraRaw(name: string) {
  const dot = name.lastIndexOf('.')
  return dot >= 0 && rawExtensions.has(name.slice(dot + 1).toLowerCase())
}
