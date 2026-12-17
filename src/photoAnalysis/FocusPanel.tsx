import { Button } from 'antd'
import { matchedCenters, type FocusMap } from './focus'
import { focusLabels, overlayAvailable, type Overlay } from './overlays'
import { focusSummary } from './technical'
import type { TechnicalState } from './usePhotoAnalysis'

interface Props {
  map?: FocusMap
  technical: TechnicalState
  mode: Overlay
  change: (overlay: Overlay) => void
}

export default function FocusPanel({ map, technical, mode, change }: Props) {
  const camera = technical.data?.focusAreas ?? []
  const regions = map?.regions ?? []
  const showCamera = mode === 'camera' || mode === 'compare'
  const showEstimate = mode === 'estimate' || mode === 'compare'
  const high = regions.filter(r => r.confidence === 'high').length
  const confidence = [high && '高置信度 ' + high + ' 处', high < regions.length && '中等置信度 ' + (regions.length - high) + ' 处']
    .filter(Boolean).join('，')
  return <section className="pa-focus-tools" aria-label="对焦检查">
    <h4>对焦检查</h4>
    <div className="pa-tools">
      {(['camera', 'estimate', 'compare', 'heat'] as const).map(key =>
        <button type="button" key={key} aria-pressed={mode === key} disabled={!overlayAvailable(key, map, !!camera.length)}
          onClick={() => change(mode === key ? 'none' : key)}>
          <i className={'pa-key pa-key-' + key} aria-hidden />{focusLabels[key]}
        </button>)}
    </div>
    <div className="pa-note" aria-live="polite">
      {technical.loading ? '正在读取相机对焦信息…' : technical.error || technical.data?.focusAreas === null ?
        <>相机对焦信息读取失败。<Button type="link" size="small" onClick={technical.reload}>重试</Button></>
        : !camera.length ? <div>文件中没有可定位的相机对焦点。</div>
          : showCamera && <div>绿框 · {focusSummary(camera)}。{camera.some(a => a.kind !== 'IN_FOCUS') &&
            '实心点表示机身确认合焦，空心点仅标位置。'}</div>}
      {!map && <div>正在分析画面清晰度…</div>}
      {map && !regions.length && <div>清晰区域不够突出，已省略推测框。</div>}
      {showEstimate && !!regions.length && <div>黄虚框 · {confidence}。</div>}
      {mode === 'compare' && !!camera.length && !!regions.length &&
        <div>{matchedCenters(camera, regions)} / {camera.length} 个相机点中心在推测框内。重新构图可能造成偏移。</div>}
      {mode === 'heat' && <div>暖色表示局部细节较清晰，冷色表示较平滑。颜色只在当前画面内比较。</div>}
      {!showCamera && !showEstimate && mode !== 'heat' && !!camera.length && !!regions.length &&
        '选择「对焦对照」同时查看相机记录和推测位置。'}
    </div>
  </section>
}
