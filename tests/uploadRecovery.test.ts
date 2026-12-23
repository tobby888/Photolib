import assert from 'node:assert/strict'
import test from 'node:test'
import { sendDeliveryFiles } from '../src/deliveryUploads.ts'
import { uploadReturnDelta } from '../src/useUploadLeaveGuard.ts'
import { prepareZipMetadata } from '../src/zipUploadPolling.ts'
import type { BatchUploadStatus, BatchUploadView } from '../src/types.ts'

const files = ['a', 'b', 'c', 'd'].map(uid => ({
  uid, name: uid, originFileObj: new File([uid], uid),
}))

const upload = new URL('https://example.org/photos/#/photos/batch-upload?requestId=7')
const gallery = new URL('#/photos', upload)
const entry = (idx: number) => ({ idx, key: 'q80k2lca', usr: null })

test('旧浏览器取消离页只按 HashRouter 条目计算恢复步数，后退、前进、跨多页都不创建记录', () => {
  assert.equal(uploadReturnDelta(upload, entry(2), gallery, entry(1), 4), 1)
  assert.equal(uploadReturnDelta(upload, entry(2), gallery, entry(3), 4), -1)
  assert.equal(uploadReturnDelta(upload, entry(2), gallery, { idx: 0 }, 4), 2)
  assert.equal(uploadReturnDelta(upload, { idx: 0 }, gallery, entry(2), 4), -2)
})

test('旧浏览器对无效索引、路由外记录及同地址历史不做恢复', () => {
  for (const invalid of [null, {}, { idx: 1 }, entry(2), entry(-1), entry(0.5), entry(6)]) {
    assert.equal(uploadReturnDelta(upload, entry(2), gallery, invalid, 4), undefined)
    assert.equal(uploadReturnDelta(upload, invalid, gallery, entry(2), 4), undefined)
  }
  for (const other of [upload, new URL('#section', upload), new URL('/external#/photos', upload),
    new URL('?other=1#/photos', upload), new URL('https://other.example/photos/#/photos')]) {
    assert.equal(uploadReturnDelta(upload, entry(2), other, entry(1), 4), undefined)
  }
})

test('第三张传输中断后暂停，继续只上传失败项和剩余项，并报告单张进度', async () => {
  const transfers: string[] = []
  const committed: string[] = []
  const progress: number[] = []
  const ops: Parameters<typeof sendDeliveryFiles>[2] = {
    signal: new AbortController().signal,
    transfer: async (file, update) => {
      transfers.push(file.name)
      update(38)
      if (transfers.length === 3) throw new Error('网络中断')
      return file.name
    },
    complete: async id => { committed.push(id) },
    lookup: async () => assert.fail('PUT 中断时还未提交处理'),
    progress: current => { if (current.percent) progress.push(current.percent) },
  }
  const { completed, failure } = await sendDeliveryFiles(files, undefined, ops)
  assert.equal(completed, 2)
  assert.equal(failure?.uid, 'c')
  assert.equal(failure?.pendingPhotoId, undefined)
  assert.deepEqual(progress, [38, 38, 38])
  assert.deepEqual(await sendDeliveryFiles(files.slice(completed), failure, ops), { completed: 2 })
  assert.deepEqual(transfers, ['a', 'b', 'c', 'c', 'd'])
  assert.deepEqual(committed, ['a', 'b', 'c', 'd'])
})

test('complete 响应丢失，核对失败后继续保留票据。只有仍为上传中才重发确认', async () => {
  for (const status of ['UPLOADING', 'PROCESSING', 'AVAILABLE', 'ARCHIVED'] as const) {
    let transfers = 0, submissions = 0, checks = 0
    const single = files.slice(0, 1)
    const ops: Parameters<typeof sendDeliveryFiles>[2] = {
      signal: new AbortController().signal,
      transfer: async () => { transfers++; return 'ticket' },
      complete: async () => { if (++submissions === 1) throw new Error('响应丢失') },
      lookup: async () => {
        if (++checks === 1) throw new Error('离线')
        return { status }
      },
      progress: () => {},
    }
    const lost = await sendDeliveryFiles(single, undefined, ops)
    assert.equal(lost.failure?.pendingPhotoId, 'ticket')
    const offline = await sendDeliveryFiles(single, lost.failure, ops)
    assert.equal(offline.failure?.pendingPhotoId, 'ticket')
    assert.equal(offline.failure?.reason, '离线')
    assert.deepEqual(await sendDeliveryFiles(single, offline.failure, ops), { completed: 1 })
    assert.equal(checks, 2)
    assert.equal(transfers, 1)
    assert.equal(submissions, status === 'UPLOADING' ? 2 : 1)
  }
})

test('处理失败保留原因，移除该文件后不会把票据套给下一张', async () => {
  const ids: string[] = []
  const ops: Parameters<typeof sendDeliveryFiles>[2] = {
    signal: new AbortController().signal,
    transfer: async file => file.name,
    complete: async id => { ids.push(id) },
    lookup: async () => ({ status: 'UPLOADING', failureReason: '图片损坏' }),
    progress: () => {},
  }
  const stopped = await sendDeliveryFiles(files, { uid: 'a', reason: '未知', pendingPhotoId: 'old' }, ops)
  assert.equal(stopped.failure?.reason, '图片损坏')
  assert.equal(stopped.completed, 0)
  await sendDeliveryFiles(files.slice(1), stopped.failure, ops)
  assert.deepEqual(ids, ['b', 'c', 'd'])
})

test('离页后迟到的对象上传回调不再提交处理或触发下一张', async () => {
  const controller = new AbortController()
  const result = sendDeliveryFiles(files, undefined, {
    signal: controller.signal,
    transfer: async () => { controller.abort(); return 'ticket' },
    complete: async () => assert.fail('不应调用 complete'),
    lookup: async () => assert.fail('不应发起核对'),
    progress: () => {},
  })
  await assert.rejects(result, { name: 'AbortError' })
})

function view(status: BatchUploadStatus): BatchUploadView {
  return { batch: { id: 'zip', mode: 'ZIP', status, totalCount: 1, successCount: 0, failureCount: 0 }, items: [] }
}

test('ZIP 丢失 complete 响应，只有确认后台仍未启动才重新请求解压', async () => {
  for (const status of ['UPLOADING', 'PROCESSING', 'WAITING_METADATA', 'FAILED'] as const) {
    let calls = 0, checks = 0
    const result = await prepareZipMetadata('extracting', new AbortController().signal,
      async () => view(++checks === 1 ? status : 'WAITING_METADATA'), async () => { calls++ })
    assert.equal(calls, status === 'UPLOADING' ? 1 : 0)
    assert.equal(result.batch.status, status === 'FAILED' ? 'FAILED' : 'WAITING_METADATA')
  }
})

test('ZIP 整理响应不明时按原批次查状态，PROCESSING 已是生成成品，不再解压或重复确认', async () => {
  for (const status of ['WAITING_METADATA', 'PROCESSING', 'SUCCEEDED', 'PARTIALLY_SUCCEEDED', 'FAILED'] as const) {
    const result = await prepareZipMetadata('organizing', new AbortController().signal, async () => view(status),
      async () => assert.fail('不应重新解压'))
    assert.equal(result.batch.status, status)
  }
})

test('ZIP 核对期间离页，不能因迟到的 UPLOADING 而自动启动解压', async () => {
  const controller = new AbortController()
  const result = prepareZipMetadata('extracting', controller.signal,
    async () => { controller.abort(); return view('UPLOADING') }, async () => assert.fail('不应启动解压'))
  await assert.rejects(result, { name: 'AbortError' })
})
