import { Button } from 'antd'
import { PushpinFilled, PushpinOutlined } from '@ant-design/icons'
import { statusText } from './components'
import type { Project } from './types'
import './projectIdentity.css'

/** 置顶只影响个人排序，和项目的业务状态分开表示。 */
export default function ProjectIdentity({ project, pinning, onPin, list = false }: {
  project: Project
  pinning: boolean
  onPin: () => void
  list?: boolean
}) {
  const pinLabel = project.pinned ? '取消置顶' : '置顶'
  return <div className="project-identity">
    <span className="project-kind">
      {project.type === 'EVENT' ? '活动选题' : '创作选题'}
      {project.publicPhotosOnly && <span>仅收公共照片</span>}
    </span>
    <span className="project-status" data-status={project.status}>{statusText(project.status)}</span>
    <Button type="text" className="project-pin" loading={pinning}
      icon={project.pinned ? <PushpinFilled /> : <PushpinOutlined />}
      aria-pressed={!!project.pinned}
      aria-label={list ? `${pinLabel} ${project.title}` : pinLabel}
      title={project.pinned ? pinLabel : '置顶到列表最前面（只影响你自己的列表）'}
      onClick={onPin} />
  </div>
}
