export type Role = 'ADMIN' | 'MINISTER' | 'CAMPUS_MANAGER'
export type EntityId = string
export type DataScope = 'NONE' | 'CAMPUS' | 'GLOBAL'
// 权限组的图库可见范围，与数据范围正交：SELF 仅本人上传、CAMPUS 授权校区内全部、GLOBAL 全站全部。
export type PhotoVisibility = 'SELF' | 'CAMPUS' | 'GLOBAL'
export type PermissionCode =
  | 'PROJECT_VIEW' | 'PROJECT_VIEW_ALL' | 'PROJECT_ADOPT' | 'PROJECT_CREATE' | 'PROJECT_DELETE' | 'PROJECT_COMPLETE'
  | 'PROJECT_DOWNLOAD' | 'PROJECT_SHARE' | 'PROJECT_OPEN_UPLOAD'
  | 'REQUEST_VIEW' | 'REQUEST_CREATE' | 'REQUEST_DELETE' | 'REQUEST_CLOSE' | 'REQUEST_CONFIRM' | 'REQUEST_PHOTO_MANAGE'
  | 'PHOTO_VIEW' | 'PHOTO_DELETE' | 'PHOTO_ARCHIVE' | 'PHOTO_UPLOAD' | 'PHOTO_DOWNLOAD'
  | 'WORKLOG_SUBMIT' | 'WORKLOG_SUBMIT_ANY' | 'WORKLOG_CONFIRM' | 'WORKLOG_EXPORT'
  | 'DIRECTORY_VIEW' | 'DIRECTORY_MANAGE' | 'MESSAGE_SEND'
  | 'RECRUITMENT_VIEW' | 'RECRUITMENT_PUBLISH' | 'SURVEY_CREATE' | 'SURVEY_ACCESS' | 'SURVEY_RESULT_VIEW'
  | 'FEATURED_MANAGE' | 'DOC_MANAGE' | 'DOC_PUBLISH' | 'FILE_UPLOAD' | 'FILE_MANAGE'
  | 'TEACHING_MANAGE' | 'TEACHING_DELETE'
  | 'STATISTICS_DOWNLOAD' | 'SETTLEMENT_MAIL_SEND' | 'STATISTICS_EXPORT_MAIL_SEND' | 'SALARY_CALCULATE' | 'MANAGER_CAMPUS_ASSIGN'

export interface User {
  id: EntityId
  username: string
  displayName: string
  avatarUrl?: string | null
  role: Role
  permissionGroupId?: EntityId
  permissionGroupCode?: string
  permissionGroupName?: string
  dataScope?: DataScope
  permissions?: PermissionCode[]
  campusIds?: EntityId[]
  campusId?: EntityId | null
  campus?: string | null
  phone?: string
  email?: string
  /** 企业微信通讯录 userid，通知投递的收件标识；未绑定则该成员只收站内信。 */
  wecomUserid?: string | null
  enabled?: boolean
  /** 关联了统一认证中心账号：登录账号、姓名、邮箱、停用状态等以认证中心为准，会被自动同步覆盖。 */
  idpLinked?: boolean
  mustChangePassword?: boolean
  /** 两步验证状态，只在登录身份（`/auth/me`、登录应答）里有；旧缓存里可能没有。 */
  mfa?: MfaSummary
  version?: number
}

export type MfaPolicy = 'OFF' | 'SUGGESTED' | 'REQUIRED'

/** 与后端 `MfaSummary` 一致，派生字段由后端算好，前端不要自己拼规则。 */
export interface MfaSummary {
  systemEnabled: boolean
  policy: MfaPolicy
  enrolled: boolean
  active: boolean
  enrollmentRequired: boolean
  suggested: boolean
}

export interface MfaDevice {
  id: EntityId
  type: 'TOTP' | 'WEBAUTHN'
  name: string
  createdAt: string
  lastUsedAt?: string | null
}

export interface MfaTrustedBrowser {
  id: EntityId
  label?: string | null
  createdAt: string
  lastUsedAt: string
  expiresAt: string
}

export interface MfaOverview {
  summary: MfaSummary
  devices: MfaDevice[]
  trustedBrowsers: MfaTrustedBrowser[]
  totpAvailable: boolean
}

export interface MfaSettings {
  enabled: boolean
  totpAvailable: boolean
  webauthnRpId?: string | null
}

export interface PermissionDefinition {
  code: PermissionCode
  label: string
  /** 能打开要求再验证的操作（删除图片 / 选题 / 需求等）：勾了它的权限组固定强制两步验证。 */
  requiresMfa?: boolean
  /** 从哪条旧权限拆出来的（V62）。存量权限组持有旧权限的都已补上这一条。 */
  splitFrom?: PermissionCode | null
}

export interface PermissionCategoryDefinition {
  code: string
  label: string
  permissions: PermissionDefinition[]
}

export interface PermissionGroup {
  id: EntityId
  code: string
  name: string
  description?: string | null
  dataScope: DataScope
  photoVisibility: PhotoVisibility
  builtIn: boolean
  lowest: boolean
  permissions: PermissionCode[]
  memberCount: number
  mfaPolicy?: MfaPolicy
  version: number
}

export interface MessageRecipient {
  id: EntityId
  displayName: string
  permissionGroupName: string
}

export interface CampusAssignmentUser {
  id: EntityId
  displayName: string
  permissionGroupName: string
  campusIds: EntityId[]
  version: number
}

export interface PageData<T> {
  items: T[]
  page: number
  pageSize: number
  total: number
  totalPages: number
}

export interface BaseEntity {
  id: EntityId
  createdAt: string
  updatedAt: string
  version: number
}

/**
 * 选题的工作流程种类（issue #94）。`CREATION` 是原有流程；`EVENT` 是活动选题：
 * 图片整批进库、由指定选片人打标签、结束后清理未选中的图片。
 * 存量选题在后端按 `CREATION` 兜底，所以这个字段在旧响应里可能缺失。
 */
export type ProjectType = 'CREATION' | 'EVENT'

/** 活动选题的选片人。 */
export interface ProjectSelector {
  userId: EntityId
  displayName: string
  username: string
}

/**
 * 选题、需求的创建人资料（后端 CreatorProfileService）。对所有能打开详情的人都一样，含手机和邮箱。
 * `deleted` 为 true 时创建人的账号已被删除，只剩 `id`。
 */
export interface CreatorProfile {
  id: EntityId
  displayName?: string | null
  username?: string | null
  avatarUrl?: string | null
  /** 创建人当前所在的权限组。 */
  permissionGroupName?: string | null
  /** 创建人当前的授权校区；全局范围的账号通常为空。 */
  campusNames?: string[]
  phone?: string | null
  email?: string | null
  deleted: boolean
}

export interface Project extends BaseEntity {
  title: string
  description: string
  status: 'DRAFT' | 'ACTIVE' | 'COMPLETED' | 'CANCELLED'
  type?: ProjectType
  createdBy: EntityId
  /** 选题预设标签；为空表示上传者可以自定义标签。 */
  tags?: string[]
  /** 仅接收公共照片：传进来、加进来的图拍摄者都必须是「公共照片」（见 src/publicPhoto.ts）。 */
  publicPhotosOnly?: boolean
  requestCount?: number
  photoCount?: number
  adoptionCount?: number
  /** 当前账号有没有置顶这个选题（每个账号各置顶各的）。列表和详情都会返回。 */
  pinned?: boolean
  /** 以下四项只在选题详情（GET /projects/{id}）里返回，列表接口没有。两类选题都有选片。 */
  selectors?: ProjectSelector[]
  /** 当前账号能不能进这个选题的选片页。 */
  canSelect?: boolean
  /** 当前账号能不能改选片人；活动选题还意味着能在结束时清理图片（创作选题不清理）。 */
  canManageSelection?: boolean
  /** 相册里打了 deprecated 的图片数。 */
  deprecatedCount?: number
  /** 创建人资料，只在选题详情里返回。 */
  creator?: CreatorProfile | null
}

/** 选片页的图片。比 {@link Photo} 少：没有学号、上传者和校区。 */
export interface SelectionPhoto {
  id: EntityId
  title: string
  photographerName: string
  takenAt: string
  tags: string[]
  width?: number
  height?: number
  size: number
  contentType: string
  /** 签名预览图（省流量）。 */
  thumbnailUrl?: string
  /** 成品图的内联签名地址，就是选片时要看的「原图」。 */
  imageUrl?: string
  status: Photo['status']
  version: number
  /** 动图（多帧 GIF、APNG）不能裁切 / 旋转。 */
  animated?: boolean
}

/** 清理确认框里展示的一张待删图片。 */
export interface SelectionCleanupSample {
  id: EntityId
  title?: string
  photographerName: string
  takenAt: string
  tags: string[]
  thumbnailUrl?: string
}

/**
 * 按筛选条件清理图片前的预演。`ready` 为 false 表示选题还没完成，只能预览。
 * `samples` 是从待删图片里均匀挑出的几张；`planToken` 是这批图片的指纹，执行时原样带回，
 * 期间结果变了后端会拒绝。
 */
export interface SelectionCleanupPlan {
  ready: boolean
  deletableCount: number
  adoptedSkippedCount: number
  samples: SelectionCleanupSample[]
  planToken: string
}

export interface SelectionCleanupResult {
  deletedCount: number
  skippedAdoptedCount: number
}

/** 选片页编辑保存用的直传票据。`sourceObjectKey` 要原样回传给 apply-edit。 */
export interface PhotoEditTicket {
  photoId: EntityId
  sourceObjectKey: string
  uploadUrl: string
  method?: string
  contentType: string
  expiresAt: string
}

export interface PhotoRequest extends BaseEntity {
  projectId: EntityId
  title: string
  description: string
  batchId?: string | null
  campusId: EntityId
  requiredCount?: number | null
  deadline: string
  status: 'DRAFT' | 'PUBLISHED' | 'ACCEPTED' | 'SUBMITTED' | 'COMPLETED' | 'CANCELLED'
  createdBy: EntityId
  assigneeId?: EntityId | null
  firstAcceptedAt?: string
  returnReason?: string | null
  returnedBy?: EntityId | null
  returnedAt?: string | null
  /** 创建人资料，只在需求详情（GET /requests/{id}）里返回。 */
  creator?: CreatorProfile | null
}

export interface AssignableUser {
  id: EntityId
  username: string
  displayName: string
}

export interface BatchPublishResult {
  campusId: EntityId
  success: boolean
  request?: PhotoRequest | null
  errorCode?: string | null
  message?: string | null
}

/** 已旋正的当前画面，坐标是归一化的中心点。只有位置时宽高均为零。 */
export interface CameraFocusArea {
  kind: 'IN_FOCUS' | 'SELECTED' | 'POSITION'
  x: number
  y: number
  width: number
  height: number
}

/** 照片技术参数只在详情页读取，拍摄参数与用户填写的摄影者、时间相互独立。 */
export interface PhotoTechnicalInfo {
  focusAreas?: CameraFocusArea[] | null
  capture?: {
    make?: string | null
    model?: string | null
    lensMake?: string | null
    lens?: string | null
    aperture?: number | null
    exposureSeconds?: number | null
    iso?: number | null
    focalLength?: number | null
    equivalent35mm?: number | null
    exposureBias?: number | null
    exposureProgram?: number | null
    exposureMode?: number | null
    metering?: number | null
    whiteBalance?: number | null
    flash?: number | null
    dateTimeOriginal?: string | null
    software?: string | null
    colorSpace?: string | null
    iccProfile?: string | null
  } | null
  bitDepth?: number | null
  indexed: boolean
  hasAlpha?: boolean | null
  iccProfile?: string | null
  frames?: number | null
  durationMs?: number | null
}

export interface Photo extends BaseEntity {
  requestId?: EntityId
  projectId?: EntityId
  title: string
  description: string
  photographerStudentId: string
  photographerName: string
  uploadedBy: EntityId
  campusId?: EntityId
  takenAt: string
  tags: string[]
  width?: number
  height?: number
  size: number
  contentType: string
  thumbnailUrl?: string
  thumbnailSize?: number
  storedFileName: string
  status: 'UPLOADING' | 'PROCESSING' | 'AVAILABLE' | 'ARCHIVED' | 'DELETED'
  failureReason?: string
  adoptionCount?: number
  favorited: boolean
  relatedProjectIds?: EntityId[]
  relatedProjects?: { id: EntityId; title: string }[]
  /**
   * 动图（多帧 GIF、APNG）。成品图是原样保存的原文件，`thumbnailUrl` 只是静态首帧；
   * 网格里鼠标停住播放，详情页带暂停按钮播放，不能编辑，也不画直方图。见 src/AnimatedPhoto.tsx。
   */
  animated?: boolean
  /** 动图的播放地址（成品图的内联签名地址）；静态图没有。 */
  animationUrl?: string
}


/** 往某个需求上传时可用的标签：restricted 为 true 时只能从 tags 里选。 */
export interface TagOptions {
  restricted: boolean
  tags: string[]
  /** 需求所属选题仅接收公共照片：上传表单把拍摄者锁成「公共照片」。 */
  publicPhotosOnly?: boolean
}

/** POST /photos/batch-tags 逐张返回的新标签与新版本号。 */
export interface TaggedPhoto {
  id: EntityId
  tags: string[]
  version: number
}

export type BatchUploadStatus = 'UPLOADING' | 'PROCESSING' | 'WAITING_METADATA'
  | 'PARTIALLY_SUCCEEDED' | 'SUCCEEDED' | 'FAILED'

export interface BatchUploadItem {
  id: EntityId
  originalFileName: string
  /** ZIP 条目所在的文件夹（`/` 分隔），根目录为空；前端据此识别标签（V77）。 */
  folderPath?: string | null
  title?: string | null
  status: 'UPLOADING' | 'WAITING_METADATA' | 'PROCESSING' | 'SUCCEEDED' | 'FAILED'
  failureReason?: string | null
  photoId?: EntityId | null
}

export interface BatchUploadView {
  batch: {
    id: string
    mode: 'FILES' | 'ZIP'
    requestId?: EntityId | null
    projectId?: EntityId | null
    archiveFileName?: string | null
    status: BatchUploadStatus
    totalCount: number
    successCount: number
    failureCount: number
    failureReason?: string | null
  }
  items: BatchUploadItem[]
}

export interface Adoption {
  id: EntityId
  projectId: EntityId
  photoId: EntityId
  photographerStudentId: string
  photographerName: string
  remark?: string
  adoptedBy: EntityId
  adoptedAt: string
  createdAt: string
}

/**
 * 选题里被引图片的一位作者（`GET /projects/{id}/adoptions/photographers`）。
 *
 * 作者是图片上现在的拍摄者，不是采用记录里的快照——采用之后改过拍摄者的图片，
 * 这里跟着改，与相册里显示的拍摄者一致。
 */
export interface AdoptionPhotographer {
  /** 分享链接上传的图片可能没有学号（访客没有账号）。 */
  photographerStudentId?: string | null
  photographerName?: string | null
  adoptedCount: number
}

/**
 * 选题项目的对外分享链接（管理端视图）。
 *
 * 明文密码只在创建和重置密码的返回里出现一次，之后服务端只剩哈希——这个类型里
 * 因此没有 password 字段，要"再看一眼密码"只能重置。
 */
/**
 * 一条链接是用来看的还是用来传的。两种用途的能力互斥，建立后不可改
 * （后端 `ShareLinkPurpose`）。
 */
export type ShareLinkPurpose = 'BROWSE' | 'UPLOAD'

export interface ProjectShareLink {
  id: EntityId
  token: string
  projectId: EntityId
  name?: string | null
  purpose: ShareLinkPurpose
  allowDownload: boolean
  allowAdoption: boolean
  /** 只开放建链接时在相册里勾选的那几张（V70），建立后不可改。 */
  selectedPhotosOnly: boolean
  /** 限定范围里访客此刻看得到的张数（移出相册、删除、处理中的不算）；整个相册的链接恒为 0。 */
  selectedPhotoCount: number
  expiresAt?: string | null
  expired: boolean
  viewCount: number
  lastViewedAt?: string | null
  /** 通过这条上传链接传进来的图片张数；浏览链接恒为 0。 */
  uploadCount: number
  createdBy: EntityId
  createdAt: string
  version: number
}

/** 分享访客通过密码换来的会话，以及这条链接当下授予的能力。 */
export interface ShareGuestAccess {
  projectTitle: string
  projectStatus: Project['status']
  linkName?: string | null
  purpose: ShareLinkPurpose
  allowDownload: boolean
  allowAdoption: boolean
  /** 上传链接：选题当下还收不收图（选题结束后立刻变 false）。 */
  allowUpload: boolean
  /** 上传链接：选题当下还收不收通过链接申报的工时（选题完成或取消后变 false）。 */
  allowWorklog: boolean
  /** 上传链接：当前拍摄者的姓名（进门时自报，可中途切换），回显用。 */
  uploaderName?: string | null
  /** 上传链接：当前拍摄者的学号，回显用——切换拍摄者时要看得清现在记在谁名下。 */
  uploaderStudentId?: string | null
  /** 上传链接：选题的预设标签，上传者打标签时的首选候选。浏览链接为空。 */
  presetTags?: string[]
  /** 上传链接：相册里已经用过的其他标签（不含预设和 deprecated），同样只是候选，上传者也可以自己造。 */
  existingTags?: string[]
  expiresAt?: string | null
  /** 上传链接：当前传的是公共照片（不属于任何人，不能申报工时）。 */
  uploaderPublic?: boolean
  /** 上传链接：选题仅接收公共照片，访客不用报姓名学号，也不能切换成具体的人。 */
  publicPhotosOnly?: boolean
}

export interface ShareGuestSession {
  sessionToken: string
  expiresAt: string
  access: ShareGuestAccess
}

/**
 * 分享访客看到的图片。刻意比 {@link Photo} 少：没有学号、上传者和校区，
 * 站外的人没有理由拿到这些。被引状态和项目内是同一份数据。
 */
export interface SharePhoto {
  id: EntityId
  title: string
  description?: string
  photographerName: string
  takenAt: string
  width?: number
  height?: number
  size: number
  storedFileName: string
  thumbnailUrl?: string
  /** 成品图的内联签名地址，选图台看「大图（原图）」用；链接没开下载时为空。 */
  imageUrl?: string | null
  adopted: boolean
  /** 图片上的标签；卡片上点一下就按它筛选，与选题详情页一致。 */
  tags?: string[]
}

/** 上传链接签出来的一次性上传票据，与站内单张上传同一条流水线。 */
export interface ShareUploadTicket {
  photoId: EntityId
  uploadUrl: string | null
  method: string | null
  contentType: string
  expiresAt: string | null
  status: 'UPLOADING' | 'PROCESSING' | 'AVAILABLE' | 'ARCHIVED'
  /** 这张记在谁名下：会话中途可以切换拍摄者，列表里每一张要写清楚。 */
  photographerName?: string | null
}

/**
 * ZIP 批次签出来的上传地址，字段与后端 `BatchUploadService.ItemTicket` 对应——
 * 它和单张的 {@link ShareUploadTicket} 不是一个形状：没有 photoId，也没有 method
 * （压缩包一律是 PUT）。
 */
export interface ShareArchiveTicket {
  itemId?: EntityId | null
  fileName: string
  uploadUrl: string
  contentType: string
  expiresAt: string
}

/**
 * 访客的 ZIP 批次。状态与站内批量上传同一套（`BatchUploadStatus`），因为走的就是
 * 同一张批次表和同一条解包流水线；访客看到的字段比站内少：没有条目明细。
 */
export interface ShareUploadBatch {
  batchId: string
  status: BatchUploadStatus
  totalCount: number
  successCount: number
  failureCount: number
  failureReason?: string | null
  /** 只在待整理（WAITING_METADATA）时有：「确认标签」对话框按它识别标签、配缩略图。 */
  items?: ShareUploadBatchItem[]
}

export interface ShareUploadBatchItem {
  itemId: EntityId
  originalFileName: string
  folderPath?: string | null
}

/**
 * 上传链接「我传的图片」里的一张：这条链接上、记在会话当前拍摄者学号名下、已经处理完的图片。
 * 对应后端 `ProjectShareUploadService.OwnUpload`；没有学号、上传账号和对象键。
 */
export interface ShareOwnUpload {
  id: EntityId
  title?: string | null
  thumbnailUrl?: string | null
  /** 缩略图尚未就绪，当前地址是回退用的成品图。 */
  previewPending?: boolean
  takenAt?: string | null
  createdAt?: string | null
  size?: number | null
  width?: number | null
  height?: number | null
  /** 除保留标签以外的标签。 */
  tags: string[]
  /** 现在能不能删；不能删时 lockedReason 说明原因（已被采用 / 已加入其他选题）。 */
  deletable: boolean
  lockedReason?: string | null
}

/** 删除自己的图片的结果：删掉、跳过（被采用 / 在其他选题 / 处理中）、之前就删掉了的张数。 */
export interface ShareOwnUploadsDeleted {
  deleted: number
  skipped: number
  alreadyDeleted: number
}

/**
 * 开放项目上传页打开时本人的身份：姓名取账号，学号取统一认证中心。
 * `needsStudentId` 为真时要先让本人填学号（写回统一认证中心）；读不到学号时原因在 `studentIdProblem`。
 */
export interface OpenUploadMe {
  displayName: string
  studentId?: string | null
  needsStudentId: boolean
  studentIdProblem?: string | null
}

/** 开放项目上传页能传的选题：所有进行中的选题（含仅收公共照片的）。 */
export interface OpenProject {
  id: EntityId
  title: string
  description?: string | null
  type: ProjectType
  /** 仅接收公共照片：传进来的照片拍摄者固定为「公共照片」，不计入被引，也不能申报工时。 */
  publicPhotosOnly?: boolean
}

export interface OpenProjectTags {
  projectId: EntityId
  presetTags: string[]
  existingTags: string[]
  publicPhotosOnly?: boolean
  /** 本人是否已在该选题以本人身份交过照片（不含公共照片），用于判断能否申报工时。 */
  hasPersonalPhotos?: boolean
}

/** 开放项目上传的单张票据；与上传链接的 {@link ShareUploadTicket} 同形，只是没有拍摄者——由服务端按本人或公共照片解析。 */
export type OpenUploadTicket = Omit<ShareUploadTicket, 'photographerName'>

/** 本人在一个开放选题里传的一张图（本人名下或本人作为公共照片上传）。 */
export interface OpenOwnPhoto {
  id: EntityId
  title?: string | null
  thumbnailUrl?: string | null
  status: Photo['status']
  takenAt?: string | null
  createdAt?: string | null
  tags: string[]
  /** 是否为作为公共照片上传的图片（拍摄者为「公共照片」）。 */
  publicPhoto?: boolean
}

/** 本人在开放项目上传页申报的一条工时。 */
export interface OpenOwnWorklog {
  id: EntityId
  projectId: EntityId
  projectTitle?: string | null
  memberName: string
  memberStudentId: string
  workDate: string
  shootingMinutes: number
  retouchingMinutes: number
  remark?: string | null
  status: Worklog['status']
  rejectReason?: string | null
  createdAt?: string | null
}

/** 访客刚传的那一张当下的处理结果。失败时 status 会被打回 UPLOADING 并带上原因。 */
export interface ShareUploadedPhoto {
  photoId: EntityId
  title?: string | null
  status: Photo['status']
  failureReason?: string | null
}

/**
 * 访客通过上传链接申报的一条工时。比 {@link Worklog} 少：没有填报账号、确认人，
 * 姓名学号也不回——它们就是这次会话进门时填的那一份。
 */
export interface ShareGuestWorklog {
  id: EntityId
  workDate: string
  shootingMinutes: number
  retouchingMinutes: number
  remark?: string | null
  status: Worklog['status']
  rejectReason?: string | null
  createdAt?: string | null
}

export interface Worklog extends BaseEntity {
  /** 站内填报的工时挂在需求下；通过上传链接申报的没有需求，见 {@link shareLinkId}。 */
  requestId?: EntityId | null
  requestTitle?: string | null
  /** 通过哪条上传链接申报的；站内填报的为空。 */
  shareLinkId?: EntityId | null
  /** 在开放项目上传页申报的工时挂在选题上（Flyway V86），申报人就是填报账号本人；其他来源为空。 */
  openProjectId?: EntityId | null
  /** 链接申报和开放项目申报的工时由列表接口补充所属选题；链接申报的另有那条链接的备注名。 */
  projectId?: EntityId | null
  projectTitle?: string | null
  shareLinkName?: string | null
  /** 填报账号；链接申报的工时记的是开链接的成员，不是干活的人。 */
  userId: EntityId
  userDisplayName?: string
  memberName: string
  memberStudentId: string
  workDate: string
  shootingMinutes: number
  retouchingMinutes: number
  remark: string
  /**
   * 管理员手写的选题名。非空时这条工时在统计、导出、清算单、工资计算里算在这个选题下，
   * 不再算进需求 / 链接所属的选题，按工作日期计入清算期。
   */
  customProjectTitle?: string | null
  status: 'DRAFT' | 'SUBMITTED' | 'CONFIRMED' | 'REJECTED'
  rejectReason?: string
}

export interface MyWorklog {
  id: EntityId
  source: 'IN_APP' | 'OPEN_PROJECT' | 'SHARE_LINK'
  projectTitle: string
  customProject: boolean
  requestTitle?: string | null
  campusName?: string | null
  memberName?: string | null
  memberStudentId?: string | null
  workDate: string
  shootingMinutes: number
  retouchingMinutes: number
  remark?: string | null
  status: Worklog['status']
  /** 最近一次提交时间。草稿可能从未提交，历史回填时间仅供参考。 */
  submittedAt?: string | null
  backfilled: boolean
  reviewedAt?: string | null
  rejectReason?: string | null
  history: {
    action: 'SUBMITTED' | 'CONFIRMED' | 'REJECTED'
    reviewedByMe: boolean
    at: string
    backfilled: boolean
    reason?: string | null
    shootingMinutes?: number | null
    retouchingMinutes?: number | null
  }[]
}

export interface MyWorklogResult {
  studentId: string | null
  studentIdProblem?: string | null
  records: PageData<MyWorklog>
  totals: { status: Worklog['status']; count: number; minutes: number }[]
  /** 只包含当前视图下有工时的选题，自定义选题没有 id。 */
  projects: { id: EntityId | null; title: string }[]
}

export interface Campus extends BaseEntity {
  code: string
  name: string
  enabled: boolean
}

export interface CampusMember extends BaseEntity {
  campusId: EntityId
  studentId: string
  name: string
  enabled: boolean
}

export interface DedupedMember {
  id: EntityId
  studentId: string
  name: string
  campusNames: string[]
}

export interface MemberStats {
  /** 填报账号；只有被引、没有已确认工时的摄影师没有账号可对应，为 null。 */
  userId: EntityId | null
  studentId: string
  displayName: string
  campus: string
  adoptedCount: number
  shootingMinutes: number
  retouchingMinutes: number
  totalMinutes: number
}

/** 搜索提示用的工时成员（学号 + 姓名）配对。 */
export interface WorklogMemberPair {
  studentId: string
  displayName: string
}

export interface MemberWorklogDetail {
  worklogId: EntityId
  workDate: string
  /** 通过上传链接申报的工时没有需求，这两项为空，{@link viaShareLink} 为 true。 */
  requestId?: EntityId | null
  requestTitle?: string | null
  viaShareLink: boolean
  /** 管理员写了自定义选题的工时：{@link projectId} 为空，{@link projectTitle} 是自定义选题名。 */
  customProject?: boolean
  projectId?: EntityId | null
  projectTitle: string
  campus: string
  shootingMinutes: number
  retouchingMinutes: number
  totalMinutes: number
}

export interface FooterLink {
  label: string
  url: string
}

export interface BrandingSettings {
  title: string
  iconType: 'builtin' | 'custom'
  builtinIcon: 'camera' | 'aperture' | 'picture' | 'bulb' | 'star'
  customIconUrl?: string | null
  slogan: string
  displayIconType?: 'builtin' | 'custom'
  displayIconUrl?: string | null
  nextIconRefreshAt?: string
  loginHeadline?: string
  loginSubheadline?: string
  loginHighlights?: string[]
  loginNotice?: string
  footerText?: string
  footerLinks?: FooterLink[]
  /** 管理员上传的缺图占位图，前端从中任取一张顶替加载不出来的图片。 */
  placeholderImageUrls?: string[]
}

export interface PlaceholderImage {
  id: EntityId
  fileName: string
  imageUrl: string
}

export interface ScheduledBrandIcon {
  id: EntityId
  cronExpression: string
  iconUrl: string
}

export interface Notification {
  id: EntityId
  eventType: string
  title: string
  content?: string | null
  actionUrl?: string | null
  senderId?: EntityId | null
  contentHtml?: string | null
  readAt?: string | null
  createdAt: string
}

export interface PreviewGenerationStatus {
  status: 'PENDING' | 'GENERATING' | 'SUCCEEDED' | 'FAILED'
  total: number
  processed: number
  percentage: number
  message: string
  errorMessage?: string | null
  startedAt?: string | null
  completedAt?: string | null
}

export interface AuditLog {
  id: EntityId
  operatorId?: EntityId | null
  operatorUsername?: string | null
  operatorDisplayName?: string | null
  /** 操作者现在的角色和权限组（不是操作当时的）。 */
  operatorRole?: string | null
  operatorGroupName?: string | null
  /** HTTP 方法。导出、下载备份这类读操作是 GET。 */
  action: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  /** 「删除图片」这样的操作名；升级前的老记录由后端按路径推断（actionNameInferred）。 */
  actionName?: string | null
  actionNameInferred?: boolean
  resourceType: string
  resourceLabel?: string | null
  resourceId?: string | null
  /** 操作对象当时的名字。 */
  resourceName?: string | null
  requestId: string
  httpStatus?: number | null
  success?: boolean | null
  errorCode?: string | null
  errorMessage?: string | null
  detailJson?: string | null
  ipAddress?: string | null
  userAgent?: string | null
  durationMs?: number | null
  createdAt: string
}

/** `GET /audit-logs/catalog`：筛选框的选项。 */
export interface AuditLogCatalog {
  actions: Array<{ value: string; resourceType: string; resourceLabel: string }>
  resourceTypes: Array<{ value: string; label: string }>
}

export type DatabaseBackupType = 'SCHEDULED' | 'MANUAL' | 'PRE_RESTORE' | 'UPLOADED'
export type DatabaseBackupStatus = 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'EXPIRED'

export interface DatabaseBackup {
  id: string
  type: DatabaseBackupType
  status: DatabaseBackupStatus
  sizeBytes?: number | null
  sha256?: string | null
  tableCount?: number | null
  rowCount?: number | null
  schemaVersion?: string | null
  errorMessage?: string | null
  sourceFileName?: string | null
  createdBy?: EntityId | null
  createdByName?: string | null
  startedAt: string
  finishedAt?: string | null
  downloadable: boolean
  restorable: boolean
}

export interface DatabaseRestore {
  id: string
  backupId: string
  safetyBackupId?: string | null
  status: 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  tableCount?: number | null
  rowCount?: number | null
  errorMessage?: string | null
  createdBy?: EntityId | null
  createdByName?: string | null
  startedAt: string
  finishedAt?: string | null
}

export interface DatabaseBackupDownload {
  url: string
  fileName: string
  expiresAt: string
}

export type FeaturedCollectionStatus = 'DRAFT' | 'PUBLISHED' | 'CLOSED'
export type FeaturedDocumentStatus = 'PENDING' | 'GENERATING' | 'READY' | 'FAILED'
export type FeaturedCloseReason = 'MANUAL' | 'DEADLINE'

export interface FeaturedCollection {
  id: EntityId
  title: string
  /** 已由服务端清洗过的要求正文，仍须经 RichTextContent 渲染，不要直接注入 DOM。 */
  requirementHtml?: string | null
  requirementText?: string | null
  startsAt: string
  endsAt: string
  status: FeaturedCollectionStatus
  assignAll: boolean
  entryLimit: number
  campusIds: EntityId[]
  userIds: EntityId[]
  documentStatus: FeaturedDocumentStatus
  documentGeneratedAt?: string | null
  documentSize?: number | null
  documentError?: string | null
  createdBy: EntityId
  creatorDisplayName?: string | null
  publishedAt?: string | null
  closedAt?: string | null
  closedReason?: FeaturedCloseReason | null
  entryCount: number
  /** 这份精选是否要求当前用户提交。 */
  assignedToMe: boolean
  /** 指派给我且正处在开始/截止时间之间——只有这时才能增删改条目。 */
  submissionOpen: boolean
  myEntryCount: number
  canManage: boolean
  createdAt: string
  version: number
}

export interface FeaturedEntry {
  id: EntityId
  collectionId: EntityId
  photoId: EntityId
  campusId?: EntityId | null
  campusName?: string | null
  photoTitle?: string | null
  previewUrl?: string | null
  /** 图片是否还在图库里。为 false 时条目只剩提交时的文字快照。 */
  photoAvailable: boolean
  idea: string
  location: string
  photographerName?: string | null
  photographerStudentId?: string | null
  takenAt?: string | null
  submittedBy: EntityId
  submitterDisplayName?: string | null
  sortOrder: number
  mine: boolean
  version: number
}

export interface FeaturedDocumentDownload {
  downloadUrl: string
  expiresAt: string
  fileName: string
}

// ---------------------------------------------------------------------------
// 文档中心
// ---------------------------------------------------------------------------

/** FOLDER 是容器；DOCUMENT 的正文是 Markdown，PDF 的正文就是上传的那份文件。 */
export type DocNodeType = 'FOLDER' | 'DOCUMENT' | 'PDF'
/**
 * PUBLIC：未登录也能看；MEMBERS：必须登录；RESTRICTED：必须登录且属于指定的权限组或成员。
 * 与 published 正交，两个条件都要满足。文件库的下载范围用的是同一套三档。
 */
export type DocVisibility = 'PUBLIC' | 'MEMBERS' | 'RESTRICTED'

/** 编辑视角的节点，包含草稿和仅限成员的文档。只有 DOC_MANAGE 拿得到。 */
export interface DocManageNode {
  id: EntityId
  publicId: string
  parentId?: EntityId | null
  nodeType: DocNodeType
  title: string
  sortOrder: number
  published: boolean
  visibility: DocVisibility
  /** 只在 RESTRICTED 时有内容：能读这篇文档的权限组与成员。 */
  readerGroupIds?: EntityId[]
  readerUserIds?: EntityId[]
  /** 是否已经写过正文。没有正文的文档不允许发布。 */
  hasContent: boolean
  contentSize?: number | null
  summary?: string | null
  updaterDisplayName?: string | null
  updatedAt?: string | null
  version: number
  children: DocManageNode[]
}

/** 写操作统一返回整棵新树，前端直接替换，不做局部打补丁。 */
export interface DocTreeMutation {
  tree: DocManageNode[]
  focusId?: EntityId | null
}

export interface DocDocumentDetail {
  node: DocManageNode
  content: string
  breadcrumb: string[]
}

/**
 * 读者视角的节点。未登录时需要登录的文档根本不会出现在树里，
 * 所以 requiresLogin 只在已登录的读者那里才会为 true（用来显示一把锁）。
 */
export interface DocReaderNode {
  publicId: string
  nodeType: DocNodeType
  title: string
  summary?: string | null
  requiresLogin: boolean
  /** 只对指定的权限组 / 成员开放。名单本身不下发给读者。 */
  restricted?: boolean
  updatedAt?: string | null
  children: DocReaderNode[]
}

/**
 * 一篇打开的文档。两种叶子共用这一个结构：Markdown 文档带 content，
 * PDF 文档带 fileUrl（要带令牌取 Blob，不能直接塞给 iframe），另一个为空。
 */
export interface DocReaderDocument {
  publicId: string
  nodeType: DocNodeType
  title: string
  content: string
  /** 形如 `/api/v1/public/docs/{publicId}/file`，只有 PDF 文档有。 */
  fileUrl?: string | null
  fileSize?: number | null
  requiresLogin: boolean
  restricted?: boolean
  updatedAt?: string | null
  updaterDisplayName?: string | null
  breadcrumb: string[]
}

/** 挑选"指定成员"名单的候选（`GET /doc-audience`）。 */
export interface DocAudienceOptions {
  groups: { id: EntityId; name: string; memberCount: number }[]
  users: {
    id: EntityId
    displayName: string
    username: string
    permissionGroupId?: EntityId | null
    permissionGroupName?: string | null
  }[]
}

/** 文件库里的一个文件。读者名单只对能管理它的人（上传者 / FILE_MANAGE）下发。 */
export interface DocFile {
  id: EntityId
  publicId: string
  title: string
  fileName: string
  contentType: string
  previewType: 'video/mp4' | 'audio/mpeg' | 'application/pdf' | null
  size: number
  description?: string | null
  visibility: DocVisibility
  readerGroupIds?: EntityId[]
  readerUserIds?: EntityId[]
  downloadCount: number
  uploaderId?: EntityId | null
  uploaderDisplayName?: string | null
  createdAt?: string | null
  updatedAt?: string | null
  version: number
  canManage: boolean
}

export interface DocFileShare {
  id: EntityId
  token: string
  version: number
  expiresAt: string | null
  expired: boolean
  memberVisibility: Exclude<DocVisibility, 'PUBLIC'> | null
  readerGroupIds: EntityId[]
  readerUserIds: EntityId[]
  excludedUserIds: EntityId[]
  hasPassword: boolean
  allowDownload: boolean
  createdAt: string
}

export interface DocFileTicket {
  token: string
  expiresAtMs: number
}

export interface DocFileAccess {
  version: number
  expiresAt: string | null
  membersEnabled: boolean
  hasPassword: boolean
  byMember: boolean
  file: (Pick<DocFile, 'title' | 'fileName' | 'size' | 'description' | 'previewType'> & { allowDownload: boolean }) | null
}

/** 短期附件地址。分享下载通过可撤销的票据取文件。 */
export interface DocFileDownload {
  downloadUrl: string
  expiresAt: string
  fileName: string
  size: number
}

/** 上传者自己的用量和管理员定的上限。 */
export interface DocFileUsage {
  usedBytes: number
  quotaBytes: number
  uploadedToday: number
  dailyUploads: number
  maxFileBytes: number
}

/**
 * 一条待批准的 MCP 客户端配对请求（`GET /auth/mcp/authorizations/{requestId}`）。
 * 刻意不包含配对码：那串码只出现在发起配对的终端上，批准页要求成员手敲一遍，
 * 页面自己知道答案的话这道关卡就没有意义了。
 */
export interface McpAuthorizationRequest {
  requestId: string
  clientName: string
  deviceLabel?: string | null
  requestedIp?: string | null
  status: 'PENDING' | 'APPROVED' | 'DENIED' | 'CONSUMED'
  createdAt: string
  expiresAt: string
  /** 配对码还能猜错几次，归零后该请求作废。 */
  remainingAttempts: number
}

// ---------------------------------------------------------------------------
// 教学资料
// ---------------------------------------------------------------------------

/** 首版只有 PDF；WORD/PPT 是服务端预留值，前端暂不展示。 */
export type TeachingMaterialFormat = 'PDF' | 'WORD' | 'PPT'

/**
 * 一份教学资料。authorName 是「作者」（内容原作者，从图库成员中选），
 * uploaderName 是「上传人」（把文件录入系统的管理者），两者是不同概念。
 */
export interface TeachingMaterial {
  id: EntityId
  publicId: string
  title: string
  description?: string | null
  category: string
  authorId?: number | null
  authorName?: string | null
  uploaderName?: string | null
  format: TeachingMaterialFormat
  size: number
  downloadCount: number
  createdAt?: string | null
  updatedAt?: string | null
  version: number
  /** 预览地址（inline，不计数），形如 `/api/v1/teaching/materials/{publicId}/file`。 */
  fileUrl: string
  /** 下载入口（POST，计数 +1 并返回签名地址），形如 `/api/v1/teaching/materials/{publicId}/download`。 */
  downloadUrl: string
}

// ---------------------------------------------------------------------------
// 网站问题反馈（消息中心承担）
// ---------------------------------------------------------------------------

/** 反馈分类：问题 / 建议。与后端 {@code FeedbackCategory} 名值一致。 */
export type FeedbackCategory = 'ISSUE' | 'SUGGESTION'

/** 反馈工单状态：待处理 / 处理中 / 已解决。与后端 {@code FeedbackStatus} 名值一致。 */
export type FeedbackStatus = 'PENDING' | 'IN_PROGRESS' | 'RESOLVED'

export interface FeedbackSummary {
  id: EntityId
  submitterId: EntityId
  submitterName: string
  title: string
  category: FeedbackCategory
  status: FeedbackStatus
  createdAt: string
  updatedAt: string
  version: number
}

export interface FeedbackReply {
  id: EntityId
  authorId: EntityId
  authorName: string
  content?: string | null
  contentHtml?: string | null
  createdAt: string
}

export interface FeedbackStatusChange {
  id: EntityId
  fromStatus?: FeedbackStatus | null
  toStatus: FeedbackStatus
  operatorId: EntityId
  operatorName: string
  createdAt: string
}

export interface FeedbackDetail extends FeedbackSummary {
  content?: string | null
  contentHtml?: string | null
  replies: FeedbackReply[]
  statusChanges: FeedbackStatusChange[]
}

/** 注册码的状态由后端按启用开关、有效期、名额和权限组是否还在算出来，前端只展示。 */
export type RegistrationCodeStatus = 'ACTIVE' | 'NOT_STARTED' | 'EXPIRED' | 'EXHAUSTED' | 'DISABLED' | 'INVALID'

export interface RegistrationCode {
  id: EntityId
  code: string
  name: string
  permissionGroupId: EntityId
  /** 权限组被删除后为空，这枚码随之失效。 */
  permissionGroupName?: string | null
  campusIds: EntityId[]
  maxUses: number
  /** 待审核 + 已通过的申请数；驳回会归还名额。 */
  usedCount: number
  pendingCount: number
  validFrom: string
  validUntil: string
  enabled: boolean
  status: RegistrationCodeStatus
  createdAt: string
  version: number
}

export type RegistrationStatus = 'PENDING' | 'APPROVED' | 'REJECTED'

export interface RegistrationApplication {
  id: EntityId
  username: string
  displayName: string
  email: string
  status: RegistrationStatus
  codeId: EntityId
  codeName?: string | null
  permissionGroupName?: string | null
  createdAt: string
  reviewedAt?: string | null
  reviewerName?: string | null
  rejectReason?: string | null
  userId?: EntityId | null
}

export interface RegistrationReviewResult {
  succeeded: EntityId[]
  failed: { id: EntityId; username?: string | null; message: string }[]
}

/* 管理员面板 · 数据面板（/admin-dashboard） */

export interface TrafficWindow {
  requests: number
  successes: number
  redirects: number
  clientErrors: number
  serverErrors: number
  bytesIn: number
  bytesOut: number
  avgLatencyMs: number
  maxLatencyMs: number
}

export interface TrafficPoint {
  /** 这一格的起点（毫秒时间戳）。 */
  time: number
  requests: number
  qps: number
  clientErrors: number
  serverErrors: number
  bytesIn: number
  bytesOut: number
  avgLatencyMs: number
}

export type TrafficRange = '5m' | '1h' | '24h'

export interface EndpointTraffic {
  endpoint: string
  requests: number
  clientErrors: number
  serverErrors: number
  avgLatencyMs: number
  maxLatencyMs: number
}

export interface DailyCount {
  day: string
  count: number
}

export interface DashboardMetrics {
  generatedAt: number
  business: {
    updatedAt: number
    users: { total: number; enabled: number; newLast7Days: number; newLast30Days: number;
      pendingRegistrations: number; liveSessions: number }
    content: { photos: number; photoBytes: number; photosToday: number; projects: number;
      activeProjects: number; openRequests: number; unresolvedAlerts: number }
    dailyUsers: DailyCount[]
    dailyPhotos: DailyCount[]
  } | null
  businessError?: string | null
  activeUsers: { last5Minutes: number; lastHour: number; last24Hours: number }
  traffic: {
    generatedAt: number
    startedAt: number
    qps: number
    peakQpsLastHour: number
    lastMinute: TrafficWindow
    lastHour: TrafficWindow
    last24Hours: TrafficWindow
    sinceStart: TrafficWindow
    series: Record<TrafficRange, TrafficPoint[]>
    topEndpoints: EndpointTraffic[]
  }
  runtime: {
    startedAt: number
    uptimeMs: number
    heapUsed: number
    heapMax: number
    processCpu?: number | null
    systemCpu?: number | null
    loadAverage?: number | null
    processors: number
    threads: number
    memoryTotal?: number | null
    memoryFree?: number | null
    diskTotal: number
    diskUsable: number
    javaVersion: string
  }
}

export type DashboardWidgetType = 'stat' | 'gauge' | 'trend' | 'endpoints' | 'status' | 'note' | 'shortcuts'
export type DashboardWidgetSize = 'small' | 'medium' | 'large'

export interface DashboardWidget {
  id: string
  type: DashboardWidgetType
  title?: string
  size: DashboardWidgetSize
  metric?: string
  range?: TrafficRange
  warnAt?: number
  criticalAt?: number
  text?: string
  links?: string[]
  limit?: number
}

export interface DashboardLayout {
  widgets: DashboardWidget[]
  refreshSeconds: number
}

export interface DashboardLayoutView {
  layout: DashboardLayout | null
  version: number | null
  updatedAt: string | null
}

// ------------------------------------------------------------------ 性能分析（管理员面板）

/** 一组耗时统计，单位毫秒。 */
export interface PerformanceStats {
  count: number
  errors: number
  avgMs: number
  p50Ms: number
  p90Ms: number
  p95Ms: number
  p99Ms: number
  maxMs: number
}

export type PerformanceKind = 'REQUEST' | 'IMAGE'

export interface PerformanceFeature {
  kind: PerformanceKind
  /** 接口是「方法 + 路由模板」，图片处理是 THUMBNAIL / COMPRESS。 */
  key: string
  /** 功能名（接口上的操作名）；没有标操作名的读接口为空。 */
  label?: string | null
  module?: string | null
  stats: PerformanceStats
  lastAt?: number | null
}

export interface PerformanceCall {
  at: number
  kind: PerformanceKind
  key: string
  label?: string | null
  module?: string | null
  status: number
  durationMs: number
  detail?: string | null
}

export interface PerformanceLive {
  generatedAt: number
  windowSeconds: number
  truncated: boolean
  capacity: number
  callsPerSecond: number
  requests: PerformanceStats
  thumbnails: PerformanceStats
  compressions: PerformanceStats
  features: PerformanceFeature[]
  images: PerformanceFeature[]
  recent: PerformanceCall[]
}

export interface PerformanceDailyPoint {
  day: string
  requests: PerformanceStats
  thumbnails: PerformanceStats
  compressions: PerformanceStats
}

export interface PerformanceWeekly {
  from: string
  to: string
  requests: PerformanceStats
  thumbnails: PerformanceStats
  compressions: PerformanceStats
  features: PerformanceFeature[]
  images: PerformanceFeature[]
  daily: PerformanceDailyPoint[]
}

export type PerformanceSnapshotStatus = 'RECORDING' | 'EXPORTING' | 'COMPLETED' | 'FAILED'
export type PerformanceStopReason = 'MANUAL' | 'TIMEOUT' | 'LIMIT'

export interface PerformanceSnapshot {
  id: string
  status: PerformanceSnapshotStatus
  note?: string | null
  startedBy?: EntityId | null
  startedByName?: string | null
  startedAt: string
  plannedEndAt: string
  endedAt?: string | null
  stopReason?: PerformanceStopReason | null
  stoppedBy?: EntityId | null
  stoppedByName?: string | null
  sampleIntervalSeconds: number
  eventCount: number
  sampleCount: number
  droppedCount: number
  queuedEvents: number
  eventsSize?: number | null
  samplesSize?: number | null
  exportedAt?: string | null
  errorMessage?: string | null
  downloadable: boolean
}

export interface PerformanceSnapshotOverview {
  current?: PerformanceSnapshot | null
  maxDurationMinutes: number
  sampleIntervalSeconds: number
  maxEvents: number
}

export interface PerformanceDownload {
  url: string
  fileName: string
  expiresAt: string
}

/** 一次工资计算（快照）的概况。金额单位是元。 */
export interface SalaryCalculationSummary {
  id: EntityId
  from: string
  to: string
  /** 这次用的工资公式，例如 `max(工时 * 20, 被引张数 * 10)`。 */
  formula: string
  projectCount: number
  memberCount: number
  lineCount: number
  totalAmount: number
  /** 计算时还在待审核的工时条数（默认公式不计入）。 */
  pendingWorklogCount: number
  createdByName: string
  createdAt: string
  /** 单独设置了公式的选题数；`formula` 是其余选题用的统一公式。旧计算为 0。 */
  customFormulaProjectCount?: number
}

/** 一个选题里一位成员的工资，按这次计算的公式算出来。 */
export interface SalaryLine {
  /** 自定义选题（管理员给工时手写的选题名）没有选题 id，也没有结束时间。 */
  projectId?: EntityId | null
  projectTitle: string
  projectCompletedAt?: string | null
  /** `id:<学号>`，没有学号的老记录是 `name:<姓名>`。 */
  memberKey: string
  studentId?: string | null
  memberName: string
  campus?: string | null
  shootingMinutes: number
  retouchingMinutes: number
  confirmedWorklogCount: number
  pendingWorklogCount: number
  pendingMinutes: number
  adoptedPhotos: number
  uploadedPhotos: number
  salaryAmount: number
  /** 这个选题单独设置的公式；沿用统一公式时为空。 */
  formula?: string | null
  /** 计算过程：公式代入这一行的数值，例如 `max(4.5 × 20, 5 × 10) = 90.00`。 */
  process?: string | null
}

export interface SalaryProjectGroup {
  /** 分组键：真实选题 `p:<id>`，自定义选题 `c:<名字>`（同名合并）。 */
  key: string
  /** 自定义选题为空。 */
  projectId?: EntityId | null
  projectTitle: string
  /** 自定义选题为空：它按工时的工作日期计入，没有结束时间。 */
  completedAt?: string | null
  confirmedMinutes: number
  adoptedPhotos: number
  uploadedPhotos: number
  salaryAmount: number
  pendingWorklogCount: number
  /** 这个选题实际用的公式。 */
  formula?: string | null
  /** 为真表示公式是这个选题单独设置的，不是这次计算的统一公式。 */
  customFormula?: boolean
  lines: SalaryLine[]
}

/** 计算前按选题设置公式用：这一期会结算的选题（和计算同一口径）。 */
export interface SalaryProjectOption {
  /** 分组键：真实选题 `p:<id>`，自定义选题 `c:<名字>`；按选题设置公式时用它。 */
  key: string
  /** 自定义选题为空。 */
  projectId?: EntityId | null
  projectTitle: string
  /** 自定义选题为空。 */
  completedAt?: string | null
  memberCount: number
  confirmedMinutes: number
  adoptedPhotos: number
  pendingWorklogCount: number
}

/** 一个选题单独设置的公式，`key` 是选题分组键。 */
export interface SalaryProjectFormula {
  key: string
  formula: string
}

export interface SalaryMemberTotal {
  memberKey: string
  studentId?: string | null
  memberName: string
  campus?: string | null
  projectCount: number
  shootingMinutes: number
  retouchingMinutes: number
  adoptedPhotos: number
  uploadedPhotos: number
  salaryAmount: number
  pendingWorklogCount: number
}

/** 公式编辑器的参考：能用的字段（中文名 + 英文别名）和函数。 */
export interface SalaryFormulaReference {
  defaultFormula: string
  /** 最近一次计算用的统一公式，没算过时为空。 */
  lastFormula?: string | null
  /** 最近一次计算里各选题单独设置的公式。 */
  lastProjectFormulas?: SalaryProjectFormula[]
  variables: { name: string; alias: string; description: string; sample: number }[]
  functions: { name: string; chineseName: string; signature: string; description: string }[]
}

/** 公式检查结果；`position` 是出错字符的下标（从 0 数）。写对了时附带用示例值试算的结果。 */
export interface SalaryFormulaCheck {
  valid: boolean
  error?: string | null
  position?: number | null
  formula: string
  variables: string[]
  sampleSalary?: number | null
  sampleProcess?: string | null
}

export interface SalaryCalculationDetail {
  calculation: SalaryCalculationSummary
  projects: SalaryProjectGroup[]
  members: SalaryMemberTotal[]
}

export interface EciStatus {
  enabled: boolean
  paused: boolean
  state: 'DISABLED' | 'IDLE' | 'PREPARING' | 'STARTING' | 'RUNNING' | 'DRAINING' | 'RELEASING'
    | 'UNKNOWN' | 'COOLDOWN' | 'PAUSED'
  waiting: number | null
  instanceId: string | null
  workers: number
  inFlight: number
  startedAt: string | null
  lastContact: string | null
  lastResult: string | null
  retryAt: string | null
  error: string | null
  targetBytes: number
}

/** 管理员面板 · OSS 文件核对（后端 `cn.photolib.storage.consistency`）。时长一律按分钟。 */
export type OssCheckResult = 'EXISTS' | 'MISSING' | 'ERROR'
export type OssConsistencyRunMode = 'INCREMENTAL' | 'FORCE'
export type OssConsistencyRunStatus = 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'INTERRUPTED'

export interface OssConsistencySettings {
  cacheTtlMinutes: number
  recheckIntervalMinutes: number
  updatedBy: number | null
  updatedAt: string | null
}

export interface OssConsistencyLimits {
  minCacheTtlMinutes: number
  maxCacheTtlMinutes: number
}

export interface OssConsistencyCounts {
  total: number
  exists: number
  missing: number
  error: number
  unchecked: number
  dueForRecheck: number
  lastCheckedAt: string | null
}

export interface OssConsistencyRun {
  id: number
  mode: OssConsistencyRunMode
  status: OssConsistencyRunStatus
  total: number
  processed: number
  cacheHits: number
  heads: number
  exists: number
  missing: number
  errors: number
  message: string | null
  startedBy: number | null
  startedByName: string | null
  startedAt: string
  updatedAt: string
  finishedAt: string | null
}

export interface OssConsistencyOverview {
  settings: OssConsistencySettings
  limits: OssConsistencyLimits
  counts: OssConsistencyCounts
  activeRun: OssConsistencyRun | null
  recentRuns: OssConsistencyRun[]
}

export interface OssCheckRecord {
  photoId: number
  title: string | null
  photographerName: string | null
  photoStatus: string
  objectKey: string
  result: OssCheckResult
  objectSize: number | null
  errorMessage: string | null
  checkedAt: string
  recheckAfter: string
  expiresAt: string
}

/** 管理员面板 · OSS 文件核对 · 迁移学号修正：占位学号（legacy-photo-*）的图片。 */
export interface LegacyStudentIdPhoto {
  id: EntityId
  title: string | null
  photographerName: string | null
  photographerStudentId: string
  takenAt: string | null
  createdAt: string | null
  width: number | null
  height: number | null
  size: number | null
  contentType: string | null
  status: string | null
  thumbnailUrl: string | null
  projectId: EntityId | null
  projectTitle: string | null
  uploaderName: string | null
  adoptionCount: number
}

export interface LegacyStudentIdSummary {
  photoCount: number
  photographerCount: number
  adoptionCount: number
  /** 按拍摄者姓名的分布，张数多的在前；没有姓名的那一组 name 是空串。 */
  photographers: { name: string; count: number }[]
}

export interface LegacyStudentIdReassignment {
  photoCount: number
  changedCount: number
  adoptionsUpdated: number
  studentId: string
  photographerName: string | null
  source: 'CONTACT' | 'MANUAL'
}
