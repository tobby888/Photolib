// 与身份认证站共用同一条轨迹。每段记录振翅周期和落地停顿，单位为毫秒。
const flights = [
  { beats: [900, 660, 510, 440, 520, 870, 1300], rest: 1500 },
  { beats: [750, 580, 470, 410, 440, 510, 840, 1300], rest: 1000 },
]

function pose(t: number, stroke: number, glide: number) {
  // 收翅比展翅略快，翅尖跟随翅根，两个方向都稍有延迟。
  const closing = stroke < .44
  const u = closing ? stroke / .44 : (1 - stroke) / .56
  const flex = u * u * (3 - 2 * u)
  const lift = 2 * flex * glide - 1
  const fold = 10 + 60 * flex
  const tipLag = (closing ? 56 : -56) * u * (1 - u)

  // 停留时间只影响播放进度，不改变飞行路线。
  const sweep = 2 * t + .3 * Math.sin(3 * t)
  const climb = 3 * t - .5
  const x = Math.sin(sweep)
  const y = -.8 * Math.sin(climb) + .2 * Math.cos(5 * t)
  const heading = (46 - 14 * Math.cos(climb)) * Math.cos(sweep + .22)
  const size = .74 - .27 * x * x + .04 * Math.cos(t)

  // 向左飞近时让躯干靠近画面中心，只有翅尖越过边缘。
  const approach = Math.max(0, -Math.cos(2 * t - .84)) ** 2
  const pitch = 26 - 13 * Math.cos(climb) + 5 * lift
  const bank = 26 * x + 6 * Math.sin(5 * t)
  return {
    path: `translate(${(22 - 3 * approach) * x}%, ${(21 - 7 * approach) * y + lift}%) scale(${size})`,
    filter: approach
      ? `brightness(${1 - .15 * approach}) drop-shadow(0 ${20 * approach}px 9px rgb(46 53 29 / ${.4 * approach}))`
      : 'none',
    flight: `perspective(180cqw) translateZ(${50 * approach}cqw) rotateZ(${heading}deg) rotateX(${pitch}deg) rotateY(${bank}deg)`,
    wing: `translateY(-50%) rotateY(${-fold}deg)`,
    tip: `rotateY(${tipLag}deg)`,
  }
}

function flightFrames() {
  let time = 0
  const frames = [{ time, ...pose(0, 0, 1) }]
  for (const [leg, { beats, rest }] of flights.entries()) {
    for (const [i, duration] of beats.entries()) {
      // 六层共用三次插值，使相邻振翅速度衔接，起飞和降落时速度归零。
      const start = i === 0 ? 0 : 2 * duration / (beats[i - 1] + duration)
      const end = i === beats.length - 1 ? 0 : 2 * duration / (duration + beats[i + 1])
      const samples = Math.ceil(duration / 30)
      for (let j = 1; j <= samples; j++) {
        const u = j / samples
        const stroke = u * u * (3 - 2 * u) + u * (1 - u) * ((1 - u) * start - u * end)
        // 逐渐缩短位移和起伏，落地时速度和加速度都归零。
        const fraction = (i + stroke) / beats.length
        const glide = 1 - fraction ** 5
        const progress = (leg + 1 - (1 - fraction) * glide) / flights.length
        const angle = (progress % 1) * 2 * Math.PI
        frames.push({ time: time + duration * u, ...pose(angle, stroke, glide) })
      }
      time += duration
    }
    // 停留期间六层保持最后一帧的姿态。
    time += rest
    frames.push({ ...frames[frames.length - 1], time })
  }
  return { frames, duration: time }
}

export function animateButterfly(path: HTMLElement, reduced: MediaQueryList) {
  const animations: Animation[] = []
  function updateMotion() {
    // 只暂停和恢复原来的时间轴，切换系统偏好也不会超过三遍。
    for (const animation of animations) {
      if (reduced.matches && animation.playState === 'running') animation.pause()
      if (!reduced.matches && animation.playState === 'paused') animation.play()
    }
    if (reduced.matches || animations.length) return

    const { frames, duration } = flightFrames()
    const offset = frames.map(frame => frame.time / duration)
    function animate(part: 'path' | 'flight' | 'wing' | 'tip', elements: Iterable<Element>, effects: PropertyIndexedKeyframes = {}) {
      const transform = frames.map(frame => frame[part])
      for (const element of elements) {
        animations.push(element.animate({ offset, transform, ...effects }, { duration, iterations: 3, fill: 'forwards' }))
      }
    }
    animate('path', [path], { filter: frames.map(frame => frame.filter) })
    animate('flight', path.querySelectorAll('.idp-butterfly-flight'))
    animate('wing', path.querySelectorAll('.idp-butterfly-wing'))
    animate('tip', path.querySelectorAll('.idp-butterfly-tip'))
  }
  updateMotion()
  reduced.addEventListener('change', updateMotion)
  return () => {
    reduced.removeEventListener('change', updateMotion)
    for (const animation of animations) animation.cancel()
  }
}
