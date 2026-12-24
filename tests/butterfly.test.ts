import assert from 'node:assert/strict'
import test from 'node:test'
import { animateButterfly } from '../src/idp/flight.ts'

function stage(reduce = false) {
  const preference = Object.assign(new EventTarget(), { matches: reduce })
  const records: {
    frames: { offset: number[]; transform: string[]; filter?: string[] }
    options: KeyframeAnimationOptions
    playState: AnimationPlayState
  }[] = []
  const path = {
    querySelectorAll(selector: string) {
      if (selector === '.idp-butterfly-flight') return [this]
      if (selector === '.idp-butterfly-wing' || selector === '.idp-butterfly-tip') return [this, this]
      throw new Error(selector)
    },
    animate(frames: typeof records[number]['frames'], options: KeyframeAnimationOptions) {
      const animation = {
        frames, options, playState: 'running' as AnimationPlayState,
        pause() { this.playState = 'paused' },
        play() { this.playState = 'running' },
        cancel() { this.playState = 'idle' },
      }
      records.push(animation)
      return animation
    },
  }
  return {
    records,
    mount: () => animateButterfly(path as unknown as HTMLElement, preference as MediaQueryList),
    setReduced(matches: boolean) {
      preference.matches = matches
      preference.dispatchEvent(new Event('change'))
    },
  }
}

test('蝴蝶六层共用 13 秒时间轴，落地停留，完整播放三次', () => {
  const { records, mount } = stage()
  const dispose = mount()
  assert.equal(records.length, 6)
  const { offset, filter } = records[0].frames
  assert.equal(offset.length, 357)
  assert.equal(filter?.length, offset.length)
  for (const { frames, options } of records) {
    assert.deepEqual(options, { duration: 13000, iterations: 3, fill: 'forwards' })
    assert.deepEqual(frames.offset, offset)
    assert.equal(frames.transform.length, offset.length)
    assert.equal(frames.transform[0], frames.transform.at(-1))
    for (const [start, end] of [[5200, 6700], [12000, 13000]]) {
      const i = offset.indexOf(start / 13000)
      assert.ok(i > 0)
      assert.equal(offset[i + 1], end / 13000)
      assert.equal(frames.transform[i], frames.transform[i + 1])
    }
  }
  dispose()
})

test('减少动态效果时按需启动与暂停，恢复时不重播已经完成的动画', () => {
  const { records, mount, setReduced } = stage(true)
  const dispose = mount()
  assert.equal(records.length, 0)
  setReduced(false)
  assert.equal(records.length, 6)
  setReduced(true)
  assert.ok(records.every(record => record.playState === 'paused'))
  setReduced(false)
  assert.ok(records.every(record => record.playState === 'running'))
  records.forEach(record => { record.playState = 'finished' })
  setReduced(true)
  setReduced(false)
  assert.equal(records.length, 6)
  assert.ok(records.every(record => record.playState === 'finished'))
  dispose()
})

test('重复挂载时旧监听不会启动动画，卸载时取消所有动画', () => {
  const { records, mount, setReduced } = stage(true)
  const firstDispose = mount()
  firstDispose()
  const dispose = mount()
  setReduced(false)
  assert.equal(records.length, 6)
  dispose()
  assert.ok(records.every(record => record.playState === 'idle'))
})
