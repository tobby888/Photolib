import { Tag, Typography } from 'antd'
import { ContentFitTable } from './ContentFitTable'
import type { EntityId, PageData, Photo, Project } from './types'

function isLinkedToProject(photo: Photo, projectId: EntityId) {
  return photo.relatedProjects?.some(project => String(project.id) === String(projectId))
    || photo.relatedProjectIds?.some(id => String(id) === String(projectId))
    || false
}

export interface ProjectPickerTableProps {
  loading: boolean
  error: string
  data: PageData<Project>
  photos: Photo[]
  selectedProjectId: string | null
  showPublicOnlyTag?: boolean
  onSelectProject: (projectId: string | null) => void
  onPageChange: (page: number) => void
}

/**
 * 「添加图片到选题项目」弹窗内的项目选择表格。
 * 独立拆出按需懒加载，避免图库和图片详情页仅浏览图片时就下载 90KB+ 的 AntD Table。
 */
export default function ProjectPickerTable({
  loading, error, data, photos, selectedProjectId, showPublicOnlyTag = false,
  onSelectProject, onPageChange,
}: ProjectPickerTableProps) {
  const single = photos.length === 1
  return (
    <ContentFitTable<Project>
      rowKey="id"
      size="small"
      loading={loading}
      dataSource={data.items}
      rowSelection={{
        type: 'radio',
        selectedRowKeys: selectedProjectId ? [selectedProjectId] : [],
        onChange: keys => onSelectProject(keys.length ? String(keys[0]) : null),
        getCheckboxProps: project => ({
          disabled: !!photos.length && photos.every(photo => isLinkedToProject(photo, project.id)),
          name: project.title,
        }),
      }}
      pagination={{
        current: data.page,
        pageSize: data.pageSize,
        total: data.total,
        showSizeChanger: false,
        onChange: onPageChange,
      }}
      locale={{ emptyText: error ? '暂时无法加载项目' : '没有匹配的进行中项目' }}
      columns={[
        {
          title: '选题项目',
          dataIndex: 'title',
          render: (title, project) => (
            <div className="table-title">
              <strong>{title}</strong>
              <span>
                项目 #{project.id}
                {showPublicOnlyTag && project.publicPhotosOnly && (
                  <Tag color="cyan" style={{ marginLeft: 8 }}>仅收公共照片</Tag>
                )}
              </span>
            </div>
          ),
        },
        {
          title: '关联状态',
          width: 130,
          render: (_, project) => {
            if (single) {
              return isLinkedToProject(photos[0], project.id)
                ? <Tag color="blue">已关联</Tag>
                : <Typography.Text type="secondary">可添加</Typography.Text>
            }
            const linkedCount = photos.filter(photo => isLinkedToProject(photo, project.id)).length
            if (!linkedCount) return <Typography.Text type="secondary">可添加</Typography.Text>
            if (linkedCount === photos.length) return <Tag color="blue">已全部关联</Tag>
            return <Tag color="orange">已关联 {linkedCount}/{photos.length}</Tag>
          },
        },
      ]}
    />
  )
}
