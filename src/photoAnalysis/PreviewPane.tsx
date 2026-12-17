import { App, Button, Image, Segmented, Tooltip } from 'antd'
import { CopyOutlined, ExperimentOutlined, ZoomInOutlined } from '@ant-design/icons'
import { cloneElement, isValidElement, useEffect, useRef, useState, type CSSProperties, type PointerEvent } from 'react'
import type { CameraFocusArea } from '../types'
import type { Analysis } from './analysis'
import type { FocusMap } from './focus'
import { colorValues, hex, type RGB } from './colors'
import type { Sample } from './measure'
import { falseColors, focusLabels, heatOverlay, overlayData, pixelAt, type Overlay } from './overlays'
import { percent } from './Scope'

interface Props {
  url: string
  zoomUrl?: string
  alt: string
  mode: Overlay
  clear: () => void
  picker: boolean
  setPicker: (active: boolean) => void
  threshold: number
  sample?: Sample
  analysis?: Analysis
  edges?: Uint8Array
  map?: FocusMap
  camera?: CameraFocusArea[] | null
}

function OverlayLayer({ mode, sample, analysis, edges, threshold, map, camera }: Props) {
  const ref = useRef<HTMLCanvasElement>(null)
  useEffect(() => {
    const canvas = ref.current
    if (!canvas || !sample || !analysis) return
    const ctx = canvas.getContext('2d')
    if (!ctx) return
    const layer = mode === 'heat' && map ? heatOverlay(sample, map)
      : overlayData(sample, analysis.brightness, edges, mode, threshold)
    ctx.putImageData(new ImageData(layer, sample.width, sample.height), 0, 0)
  }, [mode, sample, analysis, edges, threshold, map])
  if (mode === 'camera' || mode === 'estimate' || mode === 'compare') {
    const regions = mode === 'camera' ? [] : map?.regions ?? []
    const points = mode === 'estimate' ? [] : camera ?? []
    return <div className="pa-overlay pa-focus-boxes" aria-hidden>
      {[...regions, ...points].map((area, i) =>
        <span key={i} className={'kind' in area ? 'pa-camera-point' : 'pa-estimate'}
          data-kind={'kind' in area ? area.kind : undefined}
          style={{ left: area.x * 100 + '%', top: area.y * 100 + '%',
            width: area.width ? area.width * 100 + '%' : '18px', height: area.height ? area.height * 100 + '%' : '18px' }} />)}
    </div>
  }
  return sample && <canvas className="pa-overlay" ref={ref} width={sample.width} height={sample.height} aria-hidden />
}

const overlayNames: Record<Overlay, string> = {
  ...focusLabels,
  none: '', dark: '蓝色 · 近黑', bright: '红色 · 近白', both: '蓝色近黑 · 红色近白',
  falseColor: '伪色', zebra: '斑马纹', edge: '边缘强度', focus: '对焦峰值', contrast: '蓝色暗部 · 橙色亮部',
}

function copyColor(value: string) {
  if (navigator.clipboard?.writeText) return navigator.clipboard.writeText(value)
  const input = document.createElement('textarea')
  input.value = value
  input.style.position = 'fixed'
  input.style.opacity = '0'
  document.body.append(input)
  try {
    input.select()
    return document.execCommand('copy') ? Promise.resolve() : Promise.reject()
  } finally {
    input.remove()
  }
}

export default function PreviewPane(props: Props) {
  const { url, alt, mode, sample, analysis, clear, picker, setPicker } = props
  const stage = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (mode in focusLabels) stage.current?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  }, [mode])
  const [point, setPoint] = useState<{ x: number; y: number }>()
  const [selected, setSelected] = useState(0)
  const [format, setFormat] = useState<'hex' | 'rgb' | 'hsl'>('hex')
  const { message } = App.useApp()
  const palette = analysis?.colors.palette || []
  const pixel = sample && point && pixelAt(sample, point.x, point.y)
  const color = pixel ? pixel.rgb : palette[selected]?.rgb
  const value = color && colorValues(color)[format]
  const transparent = pixel?.alpha === 0
  const copy = async (rgb: RGB) => {
    const text = colorValues(rgb)[format]
    try { await copyColor(text); message.success('已复制 ' + text) }
    catch { message.warning('无法访问剪贴板，请手动复制 ' + text) }
  }
  const pick = (event: PointerEvent<HTMLButtonElement>) => {
    const rect = event.currentTarget.getBoundingClientRect()
    setPoint({ x: (event.clientX - rect.left) / rect.width, y: (event.clientY - rect.top) / rect.height })
  }
  return <div className="pa-visual">
    <div className="pa-stage" ref={stage}>
      <div className="pa-picture" style={sample ? { aspectRatio: sample.width / sample.height,
        maxWidth: 'calc(var(--pa-height) * ' + sample.width / sample.height + ')' } : undefined}>
        <Image src={url} alt={alt} preview={{
          src: props.zoomUrl ?? url,
          cover: {
            placement: mode in focusLabels ? 'bottom' : 'center',
            coverNode: <><ZoomInOutlined /> {props.zoomUrl ? '查看成品' : '查看大图'}</>,
          },
          // 让图片和标记共享 antd 的平移、缩放、旋转、翻转，不改变图片本身的交互和 ref。
          imageRender: node => {
            if (!(mode in focusLabels) || !isValidElement<{ style?: CSSProperties }>(node)) return node
            const style = node.props.style
            return <div className="pa-zoom" style={style}>
              {cloneElement(node, { style: { ...style, transform: 'none' } })}
              <OverlayLayer {...props} />
            </div>
          },
        }} />
        {mode !== 'none' && <OverlayLayer {...props} />}
        {picker && <button type="button" autoFocus aria-label="移动或点击取色，方向键微调，回车锁定" className="pa-pick-area"
          onPointerMove={pick} onPointerDown={pick}
          onClick={() => setPicker(false)}
          onKeyDown={e => {
            if (e.key === 'Escape' || e.key === 'Enter') setPicker(false)
            if (!sample || !e.key.startsWith('Arrow')) return
            e.preventDefault()
            const dx = Number(e.key === 'ArrowRight') - Number(e.key === 'ArrowLeft')
            const dy = Number(e.key === 'ArrowDown') - Number(e.key === 'ArrowUp')
            const clamp = (n: number) => Math.min(1, Math.max(0, n))
            setPoint({ x: clamp((point?.x ?? .5) + dx / sample.width), y: clamp((point?.y ?? .5) + dy / sample.height) })
          }} />}
        {mode === 'none' && pixel && point && <i className="pa-target" style={{ left: point.x * 100 + '%', top: point.y * 100 + '%',
          backgroundColor: hex(pixel.rgb) }} />}
      </div>
      {mode !== 'none' && <button type="button" className="pa-clear" onClick={clear}>
        {overlayNames[mode]} · 关闭 ×
      </button>}
      {mode === 'falseColor' && <div className="pa-false-key">{falseColors.map(({ rgb, max }) =>
        <span key={max} style={{ borderTopColor: hex(rgb) }}>≤{max}</span>)}</div>}
      {mode === 'heat' && <div className="pa-heat-key">平滑<i />清晰</div>}
    </div>
    {analysis && <div className="pa-sampling">
      <div className="pa-palette">
        <span>主色</span>
        <div className="pa-swatches">
          {palette.map(({ rgb, count }, i) => {
            const label = hex(rgb) + ' · ' + percent(100 * count / analysis.histogram.pixelCount)
            return <Tooltip title={label} key={i}>
              <button type="button" aria-label={'选择并复制 ' + label} style={{ backgroundColor: hex(rgb) }}
                aria-pressed={selected === i && !pixel}
                onClick={() => { setSelected(i); setPoint(undefined); if (picker) setPicker(false); void copy(rgb) }} />
            </Tooltip>
          })}
        </div>
        <Button size="small" type={picker ? 'primary' : 'default'} icon={<ExperimentOutlined />}
          aria-pressed={picker} onClick={() => {
            if (!picker) setPoint(point ?? { x: .5, y: .5 })
            setPicker(!picker)
          }}>{picker ? '结束取色' : '取色'}</Button>
      </div>
      <div className="pa-color-value">
        <Segmented size="small" value={format} options={(['hex', 'rgb', 'hsl'] as const).map(v => ({ label: v.toUpperCase(), value: v }))}
          onChange={value => setFormat(value)} />
        <button type="button" className="pa-action pa-copy" disabled={transparent} onClick={() => color && void copy(color)}>
          {transparent ? '透明像素' : <><i style={{ background: color && hex(color) }} />{value} <CopyOutlined /></>}
        </button>
        <span>{pixel ? '采样点 ' + pixel.col + ', ' + pixel.row : '约占 ' + percent(palette[selected].count * 100 / analysis.histogram.pixelCount)}</span>
      </div>
    </div>}
  </div>
}
