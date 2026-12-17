import assert from 'node:assert/strict'
import test from 'node:test'
import { acquireLocalImage } from '../src/useLocalImageUrl.ts'

test('失败的图片不会占用共享缓存，同一个地址可以手工重试', async () => {
  const originalFetch = globalThis.fetch
  let requests = 0
  globalThis.fetch = async (_, init) => {
    assert.equal(init?.cache, 'reload')
    assert.equal(init?.mode, 'cors')
    if (++requests === 1) return new Response('Content unavailable', { status: 403 })
    return new Response('RIFF1234WEBP', { headers: { 'Content-Type': 'application/octet-stream' } })
  }
  try {
    const url = 'https://example.test/refresh'
    const first = acquireLocalImage(url)
    await assert.rejects(first.promise, /加载/)
    const second = acquireLocalImage(url)
    first.release()
    assert.match(await second.promise, /^blob:/)
    assert.equal(second.contentType, 'image/webp')
    second.release()
    await new Promise(resolve => setTimeout(resolve, 5))
    assert.equal(requests, 2)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test('shares one remote request and releases the local Blob after the final consumer leaves', async () => {
  const originalFetch = globalThis.fetch
  const originalCreateObjectUrl = URL.createObjectURL
  const originalRevokeObjectUrl = URL.revokeObjectURL
  let fetchCount = 0
  const revoked: string[] = []

  globalThis.fetch = async () => {
    fetchCount += 1
    return new Response(Uint8Array.of(255, 216, 255, 224), { headers: { 'Content-Type': 'image/jpeg' } })
  }
  URL.createObjectURL = () => 'blob:photolib-preview'
  URL.revokeObjectURL = url => { revoked.push(url) }

  try {
    const first = acquireLocalImage('https://example.test/preview.jpg')
    first.release()
    const second = acquireLocalImage('https://example.test/preview.jpg')
    const third = acquireLocalImage('https://example.test/preview.jpg')

    const urls = await Promise.all([first.promise, second.promise, third.promise])
    assert.equal(fetchCount, 1)
    assert.equal(second.contentType, 'image/jpeg')
    assert.deepEqual(urls, Array(3).fill('blob:photolib-preview'))

    second.release()
    await new Promise(resolve => setTimeout(resolve, 5))
    assert.deepEqual(revoked, [])

    third.release()
    await new Promise(resolve => setTimeout(resolve, 5))
    assert.deepEqual(revoked, ['blob:photolib-preview'])
  } finally {
    globalThis.fetch = originalFetch
    URL.createObjectURL = originalCreateObjectUrl
    URL.revokeObjectURL = originalRevokeObjectUrl
  }
})
