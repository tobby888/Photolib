import { api, qs } from './api'
import { waitForExportJob, type ExportJobView, type WaitOptions } from './batchDownloadProgress'
import type { ProjectPhotoFilters } from './photoTags'
import type {
  EntityId, PageData, ShareGuestAccess, ShareGuestSession, SharePhoto, ShareLinkPurpose,
  ShareArchiveTicket, ShareGuestWorklog, ShareOwnUpload, ShareOwnUploadsDeleted, ShareUploadBatch,
  ShareUploadTicket, ShareUploadedPhoto,
} from './types'

/** 访客图片列表的查询条件：分页、关键字，加上与选题详情页同一组筛选。 */
export interface SharePhotoQuery extends Partial<ProjectPhotoFilters> {
  page: number
  pageSize: number
  keyword?: string
}

/** 筛选下拉的候选，由服务端按这条链接看得到的图片算好（含项目预设标签）。 */
export interface ShareFilterOptions {
  tags: string[]
  photographers: string[]
}

/** 「我传的图片」的查询条件：分页、关键字（标题、标签）、标签同时包含、拍摄日期两端含整天。 */
export interface ShareOwnUploadQuery {
  page: number
  pageSize: number
  keyword?: string
  tags?: string[]
  takenFrom?: string | null
  takenTo?: string | null
}

/** 与后端 `ProjectSharePublicController.SESSION_HEADER` 必须一致。 */
export const SHARE_SESSION_HEADER = 'X-Share-Session'

const storageKey = (token: string) => `photolib_share_session_${token}`

interface StoredSession {
  sessionToken: string
  expiresAt: string
  downloadScope?: string
}

// 使用独立的随机标识分隔访客批次，不把口令、会话凭据或下载链接写入任务历史。
const newScope = () => Array.from(crypto.getRandomValues(new Uint32Array(4))).join('-')
export function guestDownloadScope(token: string, session: string) {
  try {
    const raw = localStorage.getItem(storageKey(token))
    const saved: StoredSession | null = raw && JSON.parse(raw)
    if (saved?.sessionToken === session) {
      if (!saved.downloadScope) {
        saved.downloadScope = newScope()
        localStorage.setItem(storageKey(token), JSON.stringify(saved))
      }
      return `guest-${saved.downloadScope}`
    }
  } catch { /* 站点存储被禁用时仅保留本次页面的记录。 */ }
  if (memoryGuest?.session !== session || memoryGuest.token !== token) {
    memoryGuest = { token, session, scope: `guest-${newScope()}` }
  }
  return memoryGuest.scope
}
let memoryGuest: { token: string; session: string; scope: string } | undefined

/**
 * 会话存在 localStorage 而不是内存：访客点开一张图、按了返回、或者手机上把页面
 * 切走再回来，都不该重新输一次密码。存的只是一把随机凭据，权限每次请求由服务端
 * 按链接现读（见 `ProjectShareService` 类注释第 2 条），所以这里缓存不了权限。
 */
export function readStoredShareSession(token: string): string | null {
  try {
    const raw = localStorage.getItem(storageKey(token))
    if (!raw) return null
    const stored = JSON.parse(raw) as StoredSession
    if (!stored?.sessionToken) return null
    if (stored.expiresAt && new Date(stored.expiresAt).getTime() <= Date.now()) {
      localStorage.removeItem(storageKey(token))
      return null
    }
    return stored.sessionToken
  } catch {
    // 隐私模式或损坏的值：当成没有会话，让访客重新输密码即可。
    return null
  }
}

export function storeShareSession(token: string, session: ShareGuestSession) {
  try {
    localStorage.setItem(storageKey(token), JSON.stringify({
      sessionToken: session.sessionToken,
      expiresAt: session.expiresAt,
      downloadScope: newScope(),
    } satisfies StoredSession))
  } catch {
    // 存不下也能用完这一次，只是刷新后要重新输密码。
  }
}

export function clearShareSession(token: string) {
  if (memoryGuest?.token === token) memoryGuest = undefined
  try {
    localStorage.removeItem(storageKey(token))
  } catch {
    // 同上：清不掉也不影响这次请求，服务端仍会拒绝失效会话。
  }
}

const guest = (session: string) => ({ headers: { [SHARE_SESSION_HEADER]: session } })

/** 上传链接的访客进门时自报的身份，作为这次会话里每一张照片的拍摄者。 */
export interface ShareUploaderIdentity {
  uploaderName: string
  uploaderStudentId: string
}

/** 进门 / 切换时发给后端的身份：要么自报姓名学号，要么勾选公共照片。 */
export type ShareUploaderChoice = ShareUploaderIdentity | { publicPhoto: true }

export const shareApi = {
  // purpose 决定这个 token 该由哪一页接（相册还是上传台），所以密码页之前就要问一次。
  greet: (token: string) =>
    api<{ requiresPassword: boolean; purpose: ShareLinkPurpose; publicPhotosOnly?: boolean }>({
      url: `/public/shares/${token}`,
    }),

  openSession: (token: string, password: string, identity?: ShareUploaderChoice) =>
    api<ShareGuestSession>({
      method: 'POST', url: `/public/shares/${token}/sessions`, data: { password, ...identity },
    }),

  access: (token: string, session: string) =>
    api<ShareGuestAccess>({ url: `/public/shares/${token}/access`, ...guest(session) }),

  photos: (token: string, session: string, query: SharePhotoQuery) =>
    api<PageData<SharePhoto>>({
      url: `/public/shares/${token}/photos`,
      params: qs({
        ...query,
        tags: query.tags?.length ? query.tags : undefined,
        photographers: query.photographers?.length ? query.photographers : undefined,
      }),
      // 多选条件发成 tags=a&tags=b，Spring 的 List 参数只认这种；axios 默认的 tags[]=a 绑不上。
      paramsSerializer: { indexes: null },
      ...guest(session),
    }),

  photoFilterOptions: (token: string, session: string) =>
    api<ShareFilterOptions>({ url: `/public/shares/${token}/photo-filter-options`, ...guest(session) }),

  downloadUrl: (token: string, session: string, photoId: EntityId) =>
    api<{ downloadUrl: string }>({
      method: 'POST', url: `/public/shares/${token}/photos/${photoId}/download-url`, ...guest(session),
    }),

  adopt: (token: string, session: string, photoId: EntityId) =>
    api<{ photoId: EntityId; adopted: boolean }>({
      method: 'POST', url: `/public/shares/${token}/photos/${photoId}/adoption`, ...guest(session),
    }),

  cancelAdoption: (token: string, session: string, photoId: EntityId) =>
    api<{ photoId: EntityId; adopted: boolean }>({
      method: 'DELETE', url: `/public/shares/${token}/photos/${photoId}/adoption`, ...guest(session),
    }),
}

/**
 * 上传链接的访客通道。与站内单张上传是同一条流水线：签票据 → PUT 到对象存储 →
 * complete 交给压缩管线，只是凭据换成了"链接 + 密码"换来的会话。
 */
export const shareUploadApi = {
  ticket: (token: string, session: string, file: {
    fileName: string; contentType: string; size: number; sha256: string; takenAt?: string | null
  }) =>
    api<ShareUploadTicket>({
      method: 'POST', url: `/public/shares/${token}/upload-tickets`, data: file, ...guest(session),
    }),

  // tags 可以是预设（access.presetTags）、相册里已有的（access.existingTags）或自己造的；保留标签 deprecated 除外。
  complete: (token: string, session: string, photoId: EntityId,
             data: { title?: string | null; description?: string | null; tags?: string[] }) =>
    api<ShareUploadedPhoto>({
      method: 'POST', url: `/public/shares/${token}/uploads/${photoId}/complete`,
      data, ...guest(session),
    }),

  // 给自己传的一张图改标签：只改预设范围内的那部分，预设以外的标签服务端原样保留。
  // 只限记在当前拍摄者名下、已经处理完的图。
  updateTags: (token: string, session: string, photoId: EntityId, tags: string[]) =>
    api<{ photoId: EntityId; tags: string[] }>({
      method: 'PUT', url: `/public/shares/${token}/uploads/${photoId}/tags`,
      data: { tags }, ...guest(session),
    }),

  // 切换这场会话的拍摄者（一个人替两个人交图）。之后的上传和工时申报都记在新身份名下。
  switchUploader: (token: string, session: string, identity: ShareUploaderChoice) =>
    api<ShareGuestAccess>({
      method: 'PUT', url: `/public/shares/${token}/session/uploader`,
      data: identity, ...guest(session),
    }),

  status: (token: string, session: string, photoId: EntityId) =>
    api<ShareUploadedPhoto>({
      url: `/public/shares/${token}/uploads/${photoId}`, ...guest(session),
    }),

  // ZIP 批量：建批次 → PUT 压缩包 → complete（后台解包）→ 轮询到待整理 → finish。
  // 与站内需求批量上传是同一条通道和同一套限额，区别只在访客没有元数据要填。
  createBatch: (token: string, session: string, archive: { archiveFileName: string; archiveSize: number }) =>
    api<{ batchId: string; tickets: ShareArchiveTicket[] }>({
      method: 'POST', url: `/public/shares/${token}/upload-batches`, data: archive, ...guest(session),
    }),

  completeBatch: (token: string, session: string, batchId: string) =>
    api<ShareUploadBatch>({
      method: 'POST', url: `/public/shares/${token}/upload-batches/${batchId}/complete`,
      ...guest(session),
    }),

  batchStatus: (token: string, session: string, batchId: string) =>
    api<ShareUploadBatch>({
      url: `/public/shares/${token}/upload-batches/${batchId}`, ...guest(session),
    }),

  // tags 整包共用；itemTags 是按压缩包文件夹识别、访客在「确认标签」对话框里确认过的
  // 逐张标签，列出的图整份替换 tags。
  finishBatch: (token: string, session: string, batchId: string, takenAt?: string | null,
                tags: string[] = [], itemTags?: { itemId: EntityId; tags: string[] }[]) =>
    api<ShareUploadBatch>({
      method: 'POST', url: `/public/shares/${token}/upload-batches/${batchId}/finish`,
      data: { takenAt: takenAt ?? null, tags, itemTags: itemTags ?? null }, ...guest(session),
    }),

  // 传完图之后申报这次的工时：直接落成「待确认」，进部长和管理员的审核面板。
  // 姓名学号不在这里发——服务端取会话上的那一份，和照片上的拍摄者是同一个人。
  declareWorklog: (token: string, session: string, declaration: {
    workDate: string; shootingMinutes: number; retouchingMinutes: number; remark?: string | null
  }) =>
    api<ShareGuestWorklog>({
      method: 'POST', url: `/public/shares/${token}/worklogs`, data: declaration, ...guest(session),
    }),

  // 「我传的图片」：只有这条链接上、记在当前拍摄者学号名下、处理完的图片。切换拍摄者后看到的是那个人的。
  ownUploads: (token: string, session: string, query: ShareOwnUploadQuery) =>
    api<PageData<ShareOwnUpload>>({
      url: `/public/shares/${token}/my-uploads`,
      params: qs({ ...query, tags: query.tags?.length ? query.tags : undefined }),
      // 与相册列表同理：Spring 的 List 参数只认 tags=a&tags=b。
      paramsSerializer: { indexes: null },
      ...guest(session),
    }),

  ownUploadFilterOptions: (token: string, session: string) =>
    api<{ tags: string[] }>({ url: `/public/shares/${token}/my-uploads/filter-options`, ...guest(session) }),

  // 删除自己的图片（多选，一次最多 MAX_OWN_DELETE 张）。被采用的、已加入其他选题的跳过并计数。
  deleteOwnUploads: (token: string, session: string, photoIds: EntityId[]) =>
    api<ShareOwnUploadsDeleted>({
      method: 'POST', url: `/public/shares/${token}/my-uploads/delete`,
      data: { photoIds }, ...guest(session),
    }),

  // 自己在这条链接上申报过的工时和审核结果。退回原因只有从这里才到得了申报人手上：
  // 通知发给的是开链接的成员，申报人没有账号。
  worklogs: (token: string, session: string) =>
    api<ShareGuestWorklog[]>({ url: `/public/shares/${token}/worklogs`, ...guest(session) }),
}

/**
 * 分享链接的打包下载，和站内的 `preparePhotoBatchDownload` 是同一套任务与轮询，
 * 只是走访客通道：任务归属认的是分享链接而不是账号。
 */
export async function prepareSharedBatchDownload(
  token: string, session: string, photoIds: EntityId[],
  options: Pick<WaitOptions, 'onProgress' | 'signal' | 'onCreated'> = {},
): Promise<string> {
  const job = await api<{ id: string }>({
    method: 'POST',
    url: `/public/shares/${token}/batch-downloads`,
    data: { photoIds },
    ...guest(session),
  })
  options.onCreated?.(job.id)
  return waitForExportJob(() => api<ExportJobView>({
    url: `/public/shares/${token}/batch-downloads/${job.id}`, ...guest(session), signal: options.signal,
  }), {
    ...options,
    // 进度和浏览相册共用限流额度，短任务及时完成，长任务逐步降至五秒一次。
    intervalMs: polls => Math.min(5000, 1000 * Math.ceil(polls / 3)),
    failureMessage: '这批图片没能打包成 ZIP。可能其中有图片已被移出项目或删除，重新选一次再试。',
  })
}
