import assert from 'node:assert/strict'
import test from 'node:test'
import { CAMERA_RAW_TYPE, GALLERY_ACCEPT, isCameraRaw } from '../src/cameraRaw.ts'
import { prepareImageForUpload } from '../src/prepareUploadImage.ts'
import { rejectReason } from '../src/shareUpload.ts'
import { createZipThumbnailer } from '../src/zipThumbnails.ts'

test('相机原片保持字节、名称和修改时间，统一票据 MIME', async () => {
  for (const [name, type] of [['a.NEF', ''], ['b.CR3', 'image/x-canon-cr3'],
    ['c.ARW', 'image/tiff'], ['d.dng', 'image/jpeg'], ['e.RAF', 'application/octet-stream']]) {
    const file = new File([new Uint8Array([73, 73, 42, 0, 10, 255])], name, { type, lastModified: 1000 })
    assert.equal(rejectReason(file), null)
    assert.ok(GALLERY_ACCEPT.split(',').includes(name.toLowerCase().slice(1)))
    const result = await prepareImageForUpload(file)
    assert.equal(result.name, name)
    assert.equal(result.lastModified, 1000)
    assert.equal(result.type, CAMERA_RAW_TYPE)
    assert.deepEqual(await result.arrayBuffer(), await file.arrayBuffer())
  }
  assert.equal(isCameraRaw('a.cr3.exe'), false)
  assert.ok(rejectReason({ name: 'a.cr3', type: '', size: 0 }))
})

test('ZIP 的 RAW 条目从不在浏览器内解压、解码或转码', async () => {
  let reads = 0
  class Archive extends Blob {
    override slice() { reads++; return new Blob() }
    override arrayBuffer() { reads++; return Promise.resolve(new ArrayBuffer(0)) }
  }
  const viewer = createZipThumbnailer(new Archive(['zip']))
  assert.equal(await viewer.thumbnail('现场/P1090.ARW'), null)
  viewer.dispose()
  assert.equal(reads, 0)
})
