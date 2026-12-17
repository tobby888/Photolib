import { useEffect, useRef, useState } from 'react'
import type { Analysis, Details } from './analysis'
import type { Measurement } from './measure'
import { channels, drawScope, views, type View } from './paint'

interface Props {
  view: View
  base: Analysis
  measurement: Measurement
  more?: Details
}

export function percent(value: number) {
  return value && value < .01 ? '<0.01%' : Number(value.toFixed(value < 10 ? 2 : 1)) + '%'
}

export default function Scope({ view, base, more, measurement }: Props) {
  const ref = useRef<HTMLCanvasElement>(null)
  const [level, setLevel] = useState<number>()
  const [log, setLog] = useState(view === 'rgb')
  const { histogram } = measurement
  const saturation = view === 'saturation'
  const max = saturation ? 100 : 255
  const tone = view === 'luminance' || view === 'rgb' || view === 'channels'
    || view === 'red' || view === 'green' || view === 'blue'
  const interactive = saturation || tone
  const round = view === 'hue' || view === 'vector' || view === 'lab'
  const scale = view === 'parade' ? ['R', 'G', 'B'] : view === 'wave' ? ['画面左侧', '中心', '画面右侧']
    : saturation ? ['0%', '25%', '50%', '75%', '100%'] : ['0', '64', '128', '192', '255']
  const labels = {
    wave: '横向对应画面位置，纵轴从 0 到 255',
    parade: '从左至右为红、绿、蓝通道，纵轴从 0 到 255',
    vector: '中心为中性色，方框表示 75% 色条目标',
    hue: '按 5° 分组，扇形面积表示像素占比，已排除近灰色',
    lab: 'CIELAB · D65，横轴 a*，纵轴 b*',
  }
  const caption = view === 'channels' ? '各通道独立缩放' : view === 'rgb' ? '三通道共用纵轴'
    : saturation ? 'HSL 饱和度分布' : '色阶分布'
  useEffect(() => {
    const canvas = ref.current
    if (!canvas) return
    const paint = () => drawScope(canvas, view, measurement, base, log, more)
    const observer = new ResizeObserver(paint)
    observer.observe(canvas)
    paint()
    return () => observer.disconnect()
  }, [view, measurement, base, log, more])

  const readout = (n: number) => {
    if (saturation) return n + '% · ' + base.colors.saturation[n].toLocaleString() + ' 像素'
    if (view === 'rgb' || view === 'channels') {
      return n + ' · ' + channels.map((key, i) => 'RGB'[i] + ' ' + histogram[key][n].toLocaleString()).join('  ')
    }
    if (view === 'red' || view === 'green' || view === 'blue' || view === 'luminance') {
      const count = histogram[view][n]
      return '色阶 ' + n + ' · ' + count.toLocaleString() + ' 像素 · ' + percent(count * 100 / histogram.pixelCount)
    }
    return ''
  }
  return <div className="pa-scope">
    <div className={'pa-plot' + (round ? ' is-round' : '')}>
      <canvas ref={ref} role="img" aria-label={views[view] + (tone ? '直方图' : '分布')} />
      {interactive && <>
        {level != null && <i style={{ left: (level + .5) / (max + 1) * 100 + '%' }} />}
        <input type="range" min={0} max={max} value={level ?? Math.floor(max / 2)}
          aria-label="查看像素数量" aria-valuetext={readout(level ?? Math.floor(max / 2))}
          onFocus={e => setLevel(e.currentTarget.valueAsNumber)}
          onBlur={() => setLevel(undefined)}
          onPointerLeave={e => { if (e.pointerType === 'mouse') setLevel(undefined) }}
          onPointerMove={e => {
            const rect = e.currentTarget.getBoundingClientRect()
            setLevel(Math.min(max, Math.max(0, Math.floor((e.clientX - rect.left) / rect.width * (max + 1)))))
          }}
          onChange={e => setLevel(e.currentTarget.valueAsNumber)} />
      </>}
    </div>
    {!round && <div className={'pa-scale' + (view === 'parade' ? ' is-parade' : '')}>
      {scale.map(label => <span key={label}>{label}</span>)}
    </div>}
    <div className="pa-caption">
      {interactive ? <>
        <span>{level == null ? caption : readout(level)}</span>
        <button type="button" className="pa-action" aria-label="切换纵轴刻度" onClick={() => setLog(!log)}>
          {log ? '对数' : '线性'} ⇄
        </button>
      </> : <span>{labels[view]}</span>}
    </div>
  </div>
}
