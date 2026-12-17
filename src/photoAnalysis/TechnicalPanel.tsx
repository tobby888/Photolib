import { Alert, Button, Card, Skeleton } from 'antd'
import { CameraOutlined, FileImageOutlined } from '@ant-design/icons'
import { api } from '../api'
import { useLoad } from '../hooks'
import { formatBytes } from '../components'
import type { Photo, PhotoTechnicalInfo } from '../types'
import { cameraName, captureRows, dimensions, fileFormat, shotSettings } from './technical'

function Rows({ items }: { items: ReadonlyArray<readonly [string, string | null | undefined]> }) {
  return <dl className="pa-rows">{items.map(([name, value]) => value ?
    <div key={name}><dt>{name}</dt><dd>{value}</dd></div> : null)}</dl>
}

export default function TechnicalPanel({ photo, previewType }: { photo: Photo; previewType?: string }) {
  const available = photo.status === 'AVAILABLE' || photo.status === 'ARCHIVED'
  const { data, loading, error, reload } = useLoad(
    () => available ? api<PhotoTechnicalInfo>({ url: '/photos/' + photo.id + '/technical-info' }) : Promise.resolve(null),
    null as PhotoTechnicalInfo | null, [photo.id, available, photo.version],
  )
  const { width, height } = photo
  const size = width && height ? dimensions(width, height) : undefined
  const capture = data?.capture
  const camera = cameraName(capture?.make, capture?.model)
  const lens = cameraName(capture?.lensMake, capture?.lens)
  const settings = capture ? shotSettings(capture) : []
  const rows = capture ? captureRows(capture) : []
  const duration = data?.durationMs
  const frames = data?.frames
  const hasCapture = !!(camera || lens || settings.length || rows.some(([, v]) => v))
  const preview = photo.thumbnailSize
    ? [fileFormat(previewType), formatBytes(photo.thumbnailSize)].filter(Boolean).join(' · ')
    : available ? '直接显示成品' : ''
  return <Card className="pa-technical">
    {available && <>
      <h3><CameraOutlined /> 拍摄参数</h3>
      {loading ? <Skeleton active title={false} paragraph={{ rows: 2 }} /> : error
        ? <Alert title={error} type="info" action={<Button size="small" onClick={reload}>重试</Button>} />
        : hasCapture ? <>
          {camera && <div className="pa-camera">{camera}</div>}
          {lens && <div className="pa-lens">{lens}</div>}
          {settings.length > 0 && <div className="pa-settings">
            {settings.map(([key, value]) => <div key={key}><small>{key}</small><strong>{value}</strong></div>)}
          </div>}
          <Rows items={rows} />
        </> : <p className="pa-note">文件中没有可读取的拍摄参数。</p>}
      <hr />
    </>}
    <h3><FileImageOutlined /> 文件信息</h3>
    <Rows items={[
      ['成品文件', [fileFormat(photo.contentType, photo.animated), formatBytes(photo.size)].join(' · ')],
      ['分辨率', size?.resolution], ['画幅', size?.shape], ['打印尺寸', size && size.printSize + '（300 DPI）'],
      ['位深', data?.bitDepth ? data.bitDepth + (data.indexed ? ' 位索引色' : ' 位 / 通道') : ''],
      ['透明度', data?.hasAlpha == null ? '' : data.hasAlpha ? '支持透明' : '无透明通道'],
      ['成品 ICC', data?.iccProfile],
      ['预览图', preview],
      ['动图帧数', photo.animated && frames ? frames + ' 帧 · 原样保存' : ''],
      ['单轮时长', duration ? Number((duration / 1000).toFixed(3)) + ' 秒' : ''],
      ['平均帧率', frames && duration ? Number((frames * 1000 / duration).toFixed(2)) + ' fps' : ''],
      ['归档文件名', photo.storedFileName],
    ]} />
  </Card>
}
