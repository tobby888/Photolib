import { Alert, Button, Segmented, Skeleton, Tooltip } from 'antd'
import { BarChartOutlined, InfoCircleOutlined } from '@ant-design/icons'
import { useState } from 'react'
import type { Photo } from '../types'
import type { Analysis, Details } from './analysis'
import type { FocusMap } from './focus'
import FocusPanel from './FocusPanel'
import type { Measurement } from './measure'
import { type Overlay, overlayAvailable, toggleClip } from './overlays'
import { channels, views, type View } from './paint'
import PreviewPane from './PreviewPane'
import Scope, { percent } from './Scope'
import { useFinishedMeasurement, usePhotoAnalysis, type TechnicalState } from './usePhotoAnalysis'
import './analysis.css'

const tabs = {
  exposure: { label: '曝光', scopes: ['luminance', 'rgb', 'channels', 'red', 'green', 'blue'] },
  color: { label: '色彩', scopes: ['hue', 'saturation', 'lab'] },
  monitor: { label: '示波器', scopes: ['wave', 'parade', 'vector'] },
  quality: { label: '质量', scopes: [] },
} as const
type Tab = keyof typeof tabs

function Distribution({ names, counts, colors }: { names: string[]; counts: number[]; colors: string[] }) {
  const total = counts.reduce((a, b) => a + b, 0)
  return <div className="pa-distribution">
    <div className="pa-track" aria-hidden>{counts.map((n, i) =>
      <span key={i} style={{ flex: n, background: colors[i] }} />)}</div>
    <div className="pa-labels">{counts.map((n, i) => <span key={i}>
      <i style={{ background: colors[i] }} />{names[i]} <b>{percent(n * 100 / total)}</b>
    </span>)}</div>
  </div>
}

function Stats({ items }: { items: [string, string, string][] }) {
  return <div className="pa-stats">{items.map(([label, value, tip]) => <Tooltip key={label} title={tip}>
    <div><span>{label}</span><strong>{value}</strong></div>
  </Tooltip>)}</div>
}

function Exposure({ data, overlay, change }: { data: Measurement; overlay: Overlay; change: (mode: Overlay) => void }) {
  const { histogram: hist } = data
  return <>
    <Stats items={[
      ['平均亮度', hist.meanLuminance.toFixed(1), '亮度取值 0–255'],
      ['中位亮度', String(data.median), '一半像素位于此亮度或以下'],
      ['标准差', data.deviation.toFixed(1), '亮度的离散程度'],
    ]} />
    <Distribution names={['阴影', '中间调', '高光']} counts={data.zones} colors={['#344758', '#88a6b9', '#d6e3ea']} />
    <div className="pa-clips">
      <button type="button" aria-pressed={overlay === 'dark' || overlay === 'both'}
        onClick={() => change(toggleClip(overlay, true))}>近黑 ≤ 5 <b>{percent(hist.shadowPercent)}</b></button>
      <button type="button" aria-pressed={overlay === 'bright' || overlay === 'both'}
        onClick={() => change(toggleClip(overlay, false))}>近白 ≥ 250 <b>{percent(hist.highlightPercent)}</b></button>
    </div>
    <div className="pa-endpoints">
      <span>通道端点</span><span>0</span><span>255</span>
      {channels.map((key, i) => <div key={key}>
        <span><i style={{ backgroundColor: ['#ec6368', '#35ae7f', '#518ee9'][i] }} />{'RGB'[i]}</span>
        <span>{percent(hist[key][0] * 100 / hist.pixelCount)}</span>
        <span>{percent(hist[key][255] * 100 / hist.pixelCount)}</span>
      </div>)}
    </div>
  </>
}

function ColorSummary({ base, more, view }: { base: Analysis; more?: Details; view: View }) {
  const { warm, cool, neutral } = base.colors
  return <>
    <Distribution names={['暖色', '中性', '冷色']} counts={[warm, neutral, cool]} colors={['#dc8745', '#aeb8b5', '#478ccc']} />
    {view === 'lab' && more && <Stats items={more.labMean.map((value, i) =>
      [['平均 L*', '平均 a*', '平均 b*'][i], value.toFixed(2), ['明度', '从绿到红', '从蓝到黄'][i]])} />}
    <p className="pa-note">按 HSL 色相粗分冷暖，低饱和或近灰的像素归入中性。主色块按相近色聚类，点击即可复制。</p>
  </>
}

interface DisplayTools {
  overlay: Overlay
  threshold: number
  update: (mode: Overlay) => void
  setThreshold: (n: number) => void
}

function Slider({ tools }: { tools: DisplayTools }) {
  const zebra = tools.overlay === 'zebra'
  return <label className="pa-range">
    {zebra ? '亮度下限' : '边缘阈值'}
    <input type="range" min={1} max={255} value={tools.threshold}
      onChange={e => tools.setThreshold(e.target.valueAsNumber)} />
    <strong>{tools.threshold}</strong>
  </label>
}

function Quality({ data, tools, more, map, technical }: {
  data: Measurement; tools: DisplayTools; more?: Details; map?: FocusMap; technical: TechnicalState
}) {
  const { overlay, update } = tools
  const buttons = [['edge', '边缘分布'], ['focus', '对焦峰值'], ['contrast', '明暗细节']] as const
  return <>
    <FocusPanel mode={overlay} change={update} map={map} technical={technical} />
    <Stats items={[
      ['清晰度参考', data.sharpness?.toFixed(1) ?? '—', '亮度拉普拉斯方差，纹理和锐化都会提高数值'],
      ['噪声估计', data.noise?.toFixed(2) ?? '—', '平坦区域高频噪声标准差，样本不足时不显示'],
      ['对比度', (data.deviation / 255).toFixed(3), 'RMS 对比度，按亮度标准差除以 255 计算'],
      ['信息熵', data.entropy.toFixed(2) + ' bit', '亮度分布的香农熵，范围 0–8 bit'],
    ]} />
    <h4>画面辅助</h4>
    <div className="pa-tools">
      {buttons.map(([key, text]) => <button type="button" key={key} aria-pressed={overlay === key}
        disabled={!more && key !== 'contrast'} onClick={() => update(overlay === key ? 'none' : key)}>{text}</button>)}
    </div>
    {!more && <Skeleton active title={false} paragraph={{ rows: 1 }} />}
    {overlay === 'focus' && <Slider tools={tools} />}
    <p className="pa-note">{overlay === 'contrast'
      ? '蓝色显示暗部，橙色显示亮部。局部明暗差异放大 4 倍，中间调以深灰显示。'
      : overlay === 'focus' ? '红色标记超过阈值的强边缘，可辅助检查对焦位置。'
        : overlay === 'edge' ? '越亮的区域边缘越明显。背景虚化会减少边缘。'
          : '选择一种辅助模式，在照片上检查纹理、对焦和明暗细节。'}</p>
    <p className="pa-note">推测结果受纹理、锐化和分辨率影响，请放大检查细节。置信度仅表示局部清晰度的突出程度。</p>
  </>
}

export default function PhotoAnalysis({ photo, url, canDownload, technical }: {
  photo: Photo; url: string; canDownload: boolean; technical: TechnicalState
}) {
  const [tab, setTab] = useState<Tab>('exposure')
  const [view, setView] = useState<View>('luminance')
  const [tool, setTool] = useState<Overlay | 'picker'>('none')
  const [threshold, setThreshold] = useState(240)
  const [advanced, setAdvanced] = useState(false)
  const { ready, extra, error, retry } = usePhotoAnalysis(url, advanced)
  const full = useFinishedMeasurement(photo, url)
  const base = ready?.analysis
  const data = full.result ?? base
  const map = full.result?.focus ?? extra?.focus
  const overlay = tool !== 'picker' && overlayAvailable(tool, map, !!technical.data?.focusAreas?.length) ? tool : 'none'
  const supportsFull = tab === 'exposure' || tab === 'quality'
  const update = (mode: Overlay) => {
    if (mode === 'focus') setThreshold(140)
    if (mode === 'zebra') setThreshold(240)
    setTool(mode)
  }
  const tools = { overlay, update, threshold, setThreshold }
  const scopes: readonly View[] = tabs[tab].scopes
  const changeView = (value: View) => {
    if (value === 'lab') setAdvanced(true)
    setView(value)
  }
  const changeTab = (value: Tab) => {
    setTab(value)
    setTool('none')
    if (value === 'quality') setAdvanced(true)
    else changeView(tabs[value].scopes[0])
  }
  return <section className="pa-workbench" aria-label="影调与色彩">
    <div className={tab === 'quality' ? 'pa-layout pa-quality' : 'pa-layout'}>
      <PreviewPane {...ready} url={url} alt={photo.title || '图片 ' + photo.id}
        picker={tool === 'picker'} setPicker={active => setTool(active ? 'picker' : 'none')}
        mode={overlay} clear={() => update('none')} threshold={threshold} edges={extra?.edges}
        map={map} camera={technical.data?.focusAreas} zoomUrl={supportsFull && canDownload ? full.result?.url : undefined} />
      <div className="pa-panel">
        <header><h3><BarChartOutlined /> 影调与色彩</h3>
          {ready && <Tooltip title="主色、取色、示波器和对焦峰值基于预览。成品复核会重算清晰度热力图和推测框。">
            <span>采样 {ready.sample.width} × {ready.sample.height} <InfoCircleOutlined /></span>
          </Tooltip>}
        </header>
        {error ? <Alert type="info" title={error} action={<Button size="small" onClick={retry}>重试</Button>} />
          : !base || !data ? <Skeleton active paragraph={{ rows: 6 }} /> : <>
            <Segmented block options={(Object.keys(tabs) as Tab[]).map(value => ({ value, label: tabs[value].label }))}
              value={tab} onChange={changeTab} />
            {tab !== 'quality' && <>
              <div className="pa-modes">{scopes.map(key =>
                <button type="button" key={key} aria-pressed={key === view} onClick={() => changeView(key)}>{views[key]}</button>)}</div>
              {view === 'lab' && !extra ? <Skeleton active paragraph={{ rows: 5 }} />
                : <Scope key={view} view={view} measurement={data} base={base} more={extra} />}
            </>}
            {tab === 'exposure' && <Exposure data={data} overlay={overlay} change={update} />}
            {tab === 'color' && <ColorSummary view={view} base={base} more={extra} />}
            {tab === 'monitor' && <>
              <div className="pa-tools">
                <button type="button" aria-pressed={overlay === 'falseColor'}
                  onClick={() => update(overlay === 'falseColor' ? 'none' : 'falseColor')}>伪色曝光</button>
                <button type="button" aria-pressed={overlay === 'zebra'}
                  onClick={() => update(overlay === 'zebra' ? 'none' : 'zebra')}>斑马纹</button>
              </div>
              {overlay === 'zebra' && <Slider tools={tools} />}
              <p className="pa-note">{overlay === 'falseColor' ? '色标数字是各区间的亮度上限，从左至右由暗到亮。'
                : '伪色用颜色区分亮度区间。斑马纹标出达到指定亮度的区域。'}</p>
            </>}
            {tab === 'quality' && <Quality tools={tools} data={data} more={extra} map={map} technical={technical} />}
            <footer>
              <span>{supportsFull && full.result ? '成品统计' : '预览采样'}
                {tab === 'quality' && (full.result || extra) && ' · ' + (full.result ?? extra)?.engine}
                {tab === 'color' && view === 'lab' && extra && ' · ' + extra.engine}</span>
              {supportsFull && canDownload && <Tooltip title={full.result ? '切回预览采样，已复核的结果会保留。'
                : '读取成品并复核曝光、质量、推测合焦区和热力图。首次复核会记录一次下载，峰值等画面辅助仍使用预览。'}>
                <Button type="link" size="small" loading={full.loading} onClick={full.measure}>
                  {full.result ? '切回预览' : '成品复核'}
                </Button>
              </Tooltip>}
            </footer>
            {supportsFull && full.error && <Alert type="warning" title={full.error} />}
          </>}
      </div>
    </div>
  </section>
}
