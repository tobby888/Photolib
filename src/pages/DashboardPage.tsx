import { Button } from 'antd'
import {
  ArrowRightOutlined, CalendarOutlined, CameraOutlined, CloudUploadOutlined, FolderOpenOutlined,
  LeftOutlined, PictureOutlined, PlusOutlined, RightOutlined,
} from '@ant-design/icons'
import { useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { detailLinkProps } from '../detailTab'
import dayjs from 'dayjs'
import { useAuth } from '../auth'
import { api, emptyPage } from '../api'
import type { PageData, Photo, PhotoRequest, Project } from '../types'
import { DataState, statusText } from '../components'
import { useLoad, useRefreshOnResume } from '../hooks'
import { canViewProjects, hasPermission } from '../permissions'
import { PreviewPhotoImg } from '../PreviewPhoto'
import { pickPlaceholderImage, usePlaceholderImages } from '../photoPlaceholder'
import { refreshPhotoPreviewUrl } from '../previewRefresh'
import './dashboard.css'

function RecentPhotos({ photos, total }: { photos: Photo[]; total: number }) {
  const placeholders = usePlaceholderImages()
  const [selection, setSelection] = useState<string>()
  const index = Math.max(0, photos.findIndex(photo => photo.id === selection))
  const current = photos[index]
  const move = (step: number) => setSelection(photos[(index + step + photos.length) % photos.length].id)
  const image = (photo: Photo) => photo.thumbnailUrl
    ? <PreviewPhotoImg src={photo.thumbnailUrl} alt="" loading="eager"
        fallback={pickPlaceholderImage(placeholders, photo.id)} refresh={() => refreshPhotoPreviewUrl(photo.id)} />
    : <CameraOutlined />
  if (!current) return <div className="desk-empty"><PictureOutlined />暂无入库图片<Link to="/photos">打开图片库</Link></div>

  return <section className="desk-viewer" aria-label="最近入库" onKeyDown={event => {
    if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
      event.preventDefault()
      move(event.key === 'ArrowLeft' ? -1 : 1)
    }
  }}>
    <div className="desk-stage">
      <Link className="desk-cover" to={`/photos/${current.id}`} {...detailLinkProps} aria-label={`查看图片：${current.title}`}>
        {image(current)}
        <span className="desk-caption" aria-live="polite">
          <strong>{current.title || '未命名图片'}</strong>
          <span>{[current.photographerName, current.takenAt && dayjs(current.takenAt).format('YYYY.MM.DD')].filter(Boolean).join('  ·  ')}</span>
        </span>
      </Link>
      <Link className="desk-library" to="/photos" title={`图片库 · ${total} 张`}>
        <PictureOutlined /> 最近入库 <ArrowRightOutlined />
      </Link>
      {photos.length > 1 && <div className="desk-paging">
        <span>{String(index + 1).padStart(2, '0')} / {String(photos.length).padStart(2, '0')}</span>
        <button aria-label="上一张" onClick={() => move(-1)}><LeftOutlined /></button>
        <button aria-label="下一张" onClick={() => move(1)}><RightOutlined /></button>
      </div>}
    </div>
    {photos.length > 1 && <div className="desk-strip">
      {photos.map(photo => <button key={photo.id} aria-label={`预览：${photo.title}`} title={photo.title}
        aria-pressed={photo.id === current.id} onClick={() => setSelection(photo.id)}>{image(photo)}</button>)}
    </div>}
  </section>
}

function Schedule({ requests, projects, campusScoped }: {
  requests: PhotoRequest[]; projects: Project[]; campusScoped: boolean
}) {
  const today = dayjs()
  const deadlines = requests
    .filter(item => ['PUBLISHED', 'ACCEPTED', 'SUBMITTED'].includes(item.status))
    .sort((a, b) => {
      const first = dayjs(a.deadline)
      const second = dayjs(b.deadline)
      // 已过截止时间的记录排在未截止任务之后，避免挤掉临近交付的需求。
      if (first.isBefore(today) !== second.isBefore(today)) return first.isBefore(today) ? 1 : -1
      return first.isBefore(today) ? second.diff(first) : first.diff(second)
    })
    .slice(0, 5)
  return <section className="desk-schedule">
    <div className="desk-section-title">
      <h2>近期需求</h2>
      <Link to="/requests">全部需求 <ArrowRightOutlined /></Link>
    </div>
    {deadlines.length ? <div className="desk-events">{deadlines.map(item => {
      const due = dayjs(item.deadline)
      const day = due.startOf('day').diff(today.startOf('day'), 'day')
      const project = projects.find(project => project.id === item.projectId)
      const path = campusScoped && item.status === 'PUBLISHED' ? '/requests' : `/requests/${item.id}`
      return <Link to={path} key={item.id} className="desk-event" title={`${item.title} · ${due.format('YYYY-MM-DD HH:mm')} 截止`}>
        <time dateTime={item.deadline} className={day === 0 ? 'is-today' : ''}>
          <strong>{due.format('DD')}</strong>
          {day === 0 ? '今天' : day === 1 ? '明天' : due.format('M 月')}
        </time>
        <span className="desk-event-copy">
          <strong>{item.title}</strong>
          <span>{due.format('HH:mm')} {due.isBefore(today) ? '已截止' : '截止'}{project && ` · ${project.title}`}</span>
        </span>
        <span className="desk-status" data-status={item.status}>{statusText(item.status)}</span>
      </Link>
    })}</div> : <div className="desk-empty"><CalendarOutlined />暂无待处理需求</div>}
  </section>
}

export default function DashboardPage() {
  const { user } = useAuth()
  const navigate = useNavigate()
  const showPhotos = hasPermission(user, 'PHOTO_VIEW')
  const showProjects = canViewProjects(user)
  const showRequests = hasPermission(user, 'REQUEST_VIEW')
  const photos = useLoad(() => showPhotos
    ? api<PageData<Photo>>({ url: '/photos', params: { page: 1, pageSize: 8, status: 'AVAILABLE' } })
    : Promise.resolve(emptyPage<Photo>()), emptyPage<Photo>(), [user?.id, showPhotos])
  useRefreshOnResume(photos.refresh)
  const projects = useLoad(() => showProjects
    ? api<PageData<Project>>({ url: '/projects', params: { page: 1, pageSize: 8, status: 'ACTIVE' } })
    : Promise.resolve(emptyPage<Project>()), emptyPage<Project>(), [user?.id, showProjects])
  const requests = useLoad(() => showRequests
    ? api<PageData<PhotoRequest>>({ url: '/requests', params: { page: 1, pageSize: 20 } })
    : Promise.resolve(emptyPage<PhotoRequest>()), emptyPage<PhotoRequest>(), [user?.id, showRequests])

  return <div className="desk">
    <header className="desk-title">
      <div><h1>工作台</h1><span>{dayjs().format('M月D日')} · {new Intl.DateTimeFormat('zh-CN', { weekday: 'long' }).format(new Date())}</span></div>
      <div className="desk-actions">
        {showProjects && hasPermission(user, 'PROJECT_CREATE') &&
          <Button icon={<PlusOutlined />} title="新建项目" aria-label="新建项目" onClick={() => navigate('/projects', { state: { createProject: true } })}>新建项目</Button>}
        {showPhotos && hasPermission(user, 'PHOTO_UPLOAD') &&
          <Button type="primary" icon={<CloudUploadOutlined />} onClick={() => navigate('/photos', { state: { upload: true } })}>上传图片</Button>}
      </div>
    </header>
    {(showPhotos || showRequests) && <div className={showPhotos && showRequests ? 'desk-grid' : 'desk-grid single'}>
      {showPhotos && <DataState loading={photos.loading} error={photos.error} onRetry={photos.reload}>
        <RecentPhotos photos={photos.data.items} total={photos.data.total} />
      </DataState>}
      {showRequests && <DataState loading={requests.loading} error={requests.error} onRetry={requests.reload}>
        <Schedule requests={requests.data.items} projects={projects.data.items} campusScoped={user?.dataScope === 'CAMPUS'} />
      </DataState>}
    </div>}
    {showProjects && <section>
      <div className="desk-section-title">
        <h2>进行中项目 {!projects.loading && !projects.error && <span>{projects.data.total}</span>}</h2>
        <Link to="/projects">全部项目 <ArrowRightOutlined /></Link>
      </div>
      <DataState loading={projects.loading} error={projects.error} onRetry={projects.reload}
        empty={!projects.data.items.length} emptyText="暂无进行中的项目">
        <div className="desk-projects">
          {projects.data.items.slice(0, 3).map(project => {
            const cover = photos.data.items.find(photo => photo.thumbnailUrl &&
              (photo.projectId === project.id || photo.relatedProjectIds?.includes(project.id)))
            return <Link key={project.id} className="desk-project" to={`/projects/${project.id}`} {...detailLinkProps}>
              <span className="desk-project-art">{cover?.thumbnailUrl ?
                <PreviewPhotoImg src={cover.thumbnailUrl} alt="" refresh={() => refreshPhotoPreviewUrl(cover.id)} />
                : <FolderOpenOutlined />}</span>
              <span><strong title={project.title}>{project.title}</strong>
                <span>{project.photoCount ?? 0} 张图片 · {project.requestCount ?? 0} 项需求</span></span>
              <RightOutlined />
            </Link>
          })}
        </div>
      </DataState>
    </section>}
    {!showProjects && !showPhotos && !showRequests && <div className="desk-projects">
      <Link className="desk-project" to="/featured">好图精选 <RightOutlined /></Link>
      <Link className="desk-project" to="/documents">文档中心 <RightOutlined /></Link>
      <Link className="desk-project" to="/notifications">消息中心 <RightOutlined /></Link>
    </div>}
  </div>
}
