import { api } from './api'
import type {
  EntityId, OpenOwnPhoto, OpenOwnWorklog, OpenProject, OpenProjectTags, OpenUploadMe, OpenUploadTicket, PageData,
  ShareArchiveTicket, ShareUploadBatch, ShareUploadedPhoto,
} from './types'

/**
 * 开放项目上传页的接口（后端 `OpenProjectUploadController`）。所有接口只作用于当前登录的本人：
 * 这里没有、也不能有「替谁传 / 替谁报」的参数——拍摄者和申报人由服务端按账号解析。
 */
const BASE = '/open-project-uploads'

export const openUploadApi = {
  me: () => api<OpenUploadMe>({ url: `${BASE}/me` }),

  /** 本人还没有学号时补录一次，写回统一认证中心；已有学号的不会被覆盖（409）。 */
  fillStudentId: (studentId: string) =>
    api<OpenUploadMe>({ method: 'PUT', url: `${BASE}/me/student-id`, data: { studentId } }),

  projects: () => api<OpenProject[]>({ url: `${BASE}/projects` }),

  tags: (projectId: EntityId) => api<OpenProjectTags>({ url: `${BASE}/projects/${projectId}/tags` }),

  ownPhotos: (projectId: EntityId, page = 1, pageSize = 24) =>
    api<PageData<OpenOwnPhoto>>({ url: `${BASE}/projects/${projectId}/photos`, params: { page, pageSize } }),

  ticket: (projectId: EntityId, file: {
    fileName: string; contentType: string; size: number; sha256: string; takenAt?: string | null
    publicPhoto?: boolean
  }) => api<OpenUploadTicket>({ method: 'POST', url: `${BASE}/projects/${projectId}/upload-tickets`, data: file }),

  // tags 与上传链接同一条规则：预设、相册里已有的或自己造的都行，保留标签 deprecated 除外。
  complete: (photoId: EntityId, data: { title?: string | null; description?: string | null; tags?: string[] }) =>
    api<ShareUploadedPhoto>({ method: 'POST', url: `${BASE}/uploads/${photoId}/complete`, data }),

  status: (photoId: EntityId) => api<ShareUploadedPhoto>({ url: `${BASE}/uploads/${photoId}` }),

  updateTags: (photoId: EntityId, tags: string[]) =>
    api<{ photoId: EntityId; tags: string[] }>({ method: 'PUT', url: `${BASE}/uploads/${photoId}/tags`, data: { tags } }),

  // ZIP：建批次 → PUT 压缩包 → complete（后台解包）→ 轮询到待整理 → finish。限额与站内同一套。
  createBatch: (projectId: EntityId, archive: { archiveFileName: string; archiveSize: number; publicPhoto?: boolean }) =>
    api<{ batchId: string; tickets: ShareArchiveTicket[] }>({
      method: 'POST', url: `${BASE}/projects/${projectId}/upload-batches`, data: archive,
    }),

  completeBatch: (batchId: string) =>
    api<ShareUploadBatch>({ method: 'POST', url: `${BASE}/upload-batches/${batchId}/complete` }),

  batchStatus: (batchId: string) => api<ShareUploadBatch>({ url: `${BASE}/upload-batches/${batchId}` }),

  finishBatch: (batchId: string, takenAt?: string | null, tags: string[] = [],
                itemTags?: { itemId: EntityId; tags: string[] }[], publicPhoto = false) =>
    api<ShareUploadBatch>({
      method: 'POST', url: `${BASE}/upload-batches/${batchId}/finish`,
      data: { takenAt: takenAt ?? null, tags, itemTags: itemTags ?? null, publicPhoto },
    }),

  // 申报本人的工时；姓名学号由服务端取本人的，不在这里发。
  declareWorklog: (projectId: EntityId, declaration: {
    workDate: string; shootingMinutes: number; retouchingMinutes: number; remark?: string | null
  }) => api<OpenOwnWorklog>({ method: 'POST', url: `${BASE}/projects/${projectId}/worklogs`, data: declaration }),

  worklogs: (projectId?: EntityId | null) =>
    api<OpenOwnWorklog[]>({ url: `${BASE}/worklogs`, params: projectId ? { projectId } : undefined }),
}
