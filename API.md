# PhotoLib API 接口文档

> 本文依据当前后端控制器、Service、实体、安全配置以及现有 Web 客户端逐项核对，描述的是**已经实现的接口契约**，不是规划稿。
> 核对日期：2026-08-28
> API 版本：v1
> Base URL：`/api/v1`

本文面向新的 Web、桌面或移动客户端开发者。若本文与运行中的同版本服务存在差异，以服务实际响应为准；若修改后端接口，请同步更新本文和 `src/types.ts`。

## 1. 快速接入

### 1.1 服务地址

同源部署时直接使用：

```text
/api/v1
```

本地开发的默认地址：

```text
http://localhost:8080/api/v1
```

现有 Vite 客户端通过 `VITE_API_BASE_URL` 覆盖地址，未配置时使用 `/api/v1`。

除下列接口外，所有业务接口都需要登录：

- `POST /auth/login`
- `POST /auth/refresh`
- `GET /branding`
- `GET /branding/icon`
- `GET /branding/scheduled-icons/{id}/icon`
- `GET /branding/placeholder-images/{id}/image`
- `GET /local-storage/objects/{token}` 和 `PUT /local-storage/objects/{token}`：仅本地存储模式下存在，且必须使用服务端签发的 token
- `GET /actuator/health`

注意：品牌读取接口对匿名开放，登录页、公开招募页和文档中心在未登录时就要显示管理员配置的标识、
页脚和缺图占位图；写接口（`PUT /branding`、`PUT /branding/site` 及占位图的上传、删除）仍然只对 A 开放。

### 1.2 请求头与 Cookie

业务 JSON 请求：

```http
Authorization: Bearer <accessToken>
Content-Type: application/json
```

刷新令牌不出现在 JSON 中，而是 Cookie：

```text
photolib_refresh
```

Cookie 属性为 `HttpOnly`、`SameSite=Strict`、`Path=/api/v1/auth`；生产环境通常还带 `Secure`。浏览器客户端必须启用凭据，例如 Axios 的 `withCredentials: true` 或 Fetch 的 `credentials: "include"`。

### 1.3 统一成功响应

除文件流、CSV 和对象存储读写外，响应均使用统一信封：

```json
{
  "code": "OK",
  "message": "success",
  "data": {}
}
```

当前业务 Controller 的创建、更新、状态操作和删除成功均返回 HTTP `200`。删除类接口也返回信封，`data` 为 `null`，不要按 `204 No Content` 处理。

分页数据位于 `data` 内：

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "items": [],
    "page": 1,
    "pageSize": 20,
    "total": 0,
    "totalPages": 0
  }
}
```

分页从 `1` 开始。除审计日志会主动夹紧页码外，分页接口通常要求 `page >= 1`、`1 <= pageSize <= 100`。

### 1.4 统一错误响应

```json
{
  "code": "VALIDATION_ERROR",
  "message": "请求参数不合法",
  "details": [
    {
      "field": "title",
      "message": "标题不能为空"
    }
  ],
  "requestId": "c55e3668-5110-4e08-a1d9-f2d231df660e"
}
```

错误码与 HTTP 状态：

| HTTP | `code` | 含义 |
| --- | --- | --- |
| `400` | `VALIDATION_ERROR` | 参数、日期范围或业务输入不合法 |
| `401` | `UNAUTHORIZED` | 未登录、令牌过期、会话失效或密码校验失败 |
| `403` | `FORBIDDEN` | 已登录但无权限；首次登录未改密也使用此码 |
| `404` | `RESOURCE_NOT_FOUND` | 资源不存在或当前用户没有可见的目标资源 |
| `409` | `RESOURCE_STATE_CONFLICT` | 状态不允许、版本冲突或并发修改 |
| `409` | `DUPLICATE_RESOURCE` | 用户名、邮箱、图片 hash、采用记录等重复 |
| `413` | `FILE_TOO_LARGE` | 文件或 multipart 请求超过限制 |
| `415` | `UNSUPPORTED_FILE_TYPE` | 文件扩展名、MIME 或文件魔数不支持 |
| `500` | `INTERNAL_ERROR` | 未预期的服务端错误 |

`details` 可能为空，`requestId` 在部分由安全过滤器或上传大小过滤器直接产生的错误中可能缺失。客户端应优先显示 `details[].message`，其次显示顶层 `message`。

### 1.5 ID 类型：客户端必须归一化

业务主键大多是 Java `Long`。服务端会把超过 JavaScript 安全整数范围 `2^53 - 1` 的 Long 序列化成十进制字符串，小整数仍可能序列化成 JSON number：

```json
{ "id": "2012345678901234567" }
```

也可能是：

```json
{ "id": 12 }
```

客户端不要对 ID 做算术。推荐在数据边界统一执行 `String(id)`，内部一律使用字符串。批次 ID、导出任务 ID、说明图片 ID 和消息图片 ID 本来就是字符串。

### 1.6 日期与时间

应用业务时区为 `Asia/Shanghai`。

| Java 类型/用途 | JSON 形式 | 示例 |
| --- | --- | --- |
| `LocalDate` | `YYYY-MM-DD` | `2026-07-24` |
| 业务 `LocalDateTime` | 无时区 ISO 字符串 | `2026-07-24T18:30:00` |
| 签名 URL 的 `Instant` | UTC，通常以 `Z` 结尾 | `2026-07-24T10:45:00Z` |
| 品牌图标刷新时间 `OffsetDateTime` | 含偏移 | `2026-07-25T00:00:00+08:00` |

创建需求、上传图片等请求中的 `deadline`、`takenAt` 应发送无偏移的上海本地时间，例如 `YYYY-MM-DDTHH:mm:ss`。不要把它先转换成 UTC 再去掉 `Z`。

日期范围中的 `to` 通常包含整天：审计和采用排行会转换成 `< to + 1 day`；工时列表使用 `<= to`。每个统计接口的口径见对应章节。

### 1.7 当前不支持的通用能力

- 服务端未实现 `Idempotency-Key`。
- 列表接口没有统一 `sort` 参数；按接口内置顺序返回。
- 不支持公开注册和“忘记密码”；账号创建、删除和密码重置由管理员完成。
- 除明确列出的字段外，不应假定服务端接受额外筛选条件。

## 2. 推荐客户端封装

### 2.1 TypeScript 基础类型

```ts
export type EntityId = string

export interface ApiEnvelope<T> {
  code: 'OK'
  message: string
  data: T
}

export interface ApiErrorBody {
  code: string
  message: string
  details?: Array<{ field?: string; message: string }>
  requestId?: string | null
}

export interface PageData<T> {
  items: T[]
  page: number
  pageSize: number
  total: number
  totalPages: number
}

export const normalizeId = (value: string | number): EntityId => String(value)
```

建议在 DTO 映射层递归归一化所有 `id`、`...Id` 和 ID 数组，不要仅依赖 TypeScript 的静态声明。

### 2.2 Axios 认证与单次刷新

```ts
import axios, { type AxiosRequestConfig } from 'axios'

const http = axios.create({
  baseURL: '/api/v1',
  withCredentials: true,
  timeout: 20_000,
})

http.interceptors.request.use(config => {
  const token = localStorage.getItem('photolib_access_token')
  if (token) config.headers.Authorization = `Bearer ${token}`
  return config
})

let refreshing: Promise<string> | null = null

http.interceptors.response.use(undefined, async error => {
  const original = error.config as AxiosRequestConfig & { _retry?: boolean }
  const isAuthEndpoint = String(original.url || '').includes('/auth/')
  if (error.response?.status !== 401 || original._retry || isAuthEndpoint) throw error

  original._retry = true
  try {
    refreshing ??= http.post('/auth/refresh')
      .then(response => {
        const token = response.data.data.accessToken as string
        localStorage.setItem('photolib_access_token', token)
        return token
      })
      .finally(() => { refreshing = null })

    const token = await refreshing
    original.headers = { ...original.headers, Authorization: `Bearer ${token}` }
    return http(original)
  } catch (refreshError) {
    localStorage.removeItem('photolib_access_token')
    localStorage.removeItem('photolib_user')
    throw refreshError
  }
})
```

并发请求同时收到 `401` 时必须合并为一次刷新。刷新令牌会轮换，如果并发调用多次 `/auth/refresh`，后发请求可能使用已撤销的旧 Cookie 导致整个会话退出。

`20_000` 的超时只适合普通接口。经后端转存的大文件上传（教学资料、文档中心 PDF、备份导入）要覆盖"浏览器传到后端 + 后端转存到对象存储"整段，必须单独取消超时并显示上传进度（前端见 `largeUploadConfig`），否则文件远小于上传限额也会报"请求超时"。

### 2.3 二进制资源

以下响应不是 `ApiEnvelope`：

- 审计日志 CSV：`GET /audit-logs/export`
- 品牌图标：`GET /branding/icon`
- 定时品牌图标：`GET /branding/scheduled-icons/{id}/icon`
- 缺图占位图：`GET /branding/placeholder-images/{id}/image`
- 用户头像：`GET /users/me/avatar`、`GET /users/{id}/avatar`
- 说明图片：`GET /description-images/{id}`
- 消息图片：`GET /notifications/images/{id}`
- 对象存储签名 URL 的 `GET`/`PUT`

用户头像、说明图片和消息图片读取接口需要 Bearer token。若内容要显示在头像、Markdown 或富文本中，应先用带认证的 HTTP 客户端读取为 Blob，再创建 `URL.createObjectURL(blob)`；不要把这些受鉴权路径直接作为普通 `<img src>`。组件销毁或图片更新时调用 `URL.revokeObjectURL`。

## 3. 角色、枚举和权限缩写

文中使用以下缩写：

| 缩写 | 角色代码 | 含义 |
| --- | --- | --- |
| A | `ADMIN` | 管理员 |
| M | `MINISTER` | 正副部长 |
| C | `CAMPUS_MANAGER` | 校区负责人 |

枚举：

```ts
type Role = 'ADMIN' | 'MINISTER' | 'CAMPUS_MANAGER'
type ProjectStatus = 'DRAFT' | 'ACTIVE' | 'COMPLETED' | 'CANCELLED'
type RequestStatus = 'DRAFT' | 'PUBLISHED' | 'ACCEPTED' | 'SUBMITTED' | 'COMPLETED' | 'CANCELLED'
type PhotoStatus = 'UPLOADING' | 'PROCESSING' | 'AVAILABLE' | 'ARCHIVED' | 'DELETED'
type WorklogStatus = 'DRAFT' | 'SUBMITTED' | 'CONFIRMED' | 'REJECTED'
type BatchMode = 'FILES' | 'ZIP'
type BatchStatus =
  | 'UPLOADING' | 'PROCESSING' | 'WAITING_METADATA'
  | 'PARTIALLY_SUCCEEDED' | 'SUCCEEDED' | 'FAILED'
type BatchItemStatus = 'UPLOADING' | 'WAITING_METADATA' | 'PROCESSING' | 'SUCCEEDED' | 'FAILED'
```

权限最终以后端校验为准。页面隐藏按钮只是体验优化，不能代替授权。

## 4. 核心返回结构

### 4.1 用户 `UserView`

```json
{
  "id": "2012345678901234567",
  "username": "zhangsan",
  "displayName": "张三",
  "role": "CAMPUS_MANAGER",
  "campusId": "2012345678901234001",
  "phone": "13800000000",
  "email": "zhangsan@example.edu.cn",
  "wecomUserid": "ZhangSan",
  "enabled": true,
  "mustChangePassword": false,
  "avatarUrl": "/api/v1/users/2012345678901234567/avatar?v=3",
  "idpLinked": true,
  "createdAt": "2026-07-24T10:00:00",
  "updatedAt": "2026-07-24T10:00:00",
  "version": 3
}
```

`idpLinked` 为 `true` 表示账号关联了统一认证中心（PhotolibIdp）的账号：登录账号、显示姓名、邮箱、手机、企业微信 UserID 和启用状态以认证中心为准，会被自动同步覆盖（见 6.1「统一认证中心账号同步」），客户端应把这些字段显示为只读。

`avatarUrl` 可空。非空值指向受鉴权的头像读取接口，并带有用于缓存更新的 `v` revision 查询参数；它不会暴露对象存储 key。值为 `null` 时表示用户没有自定义头像，现有 Web 客户端使用 Ant Design 的 `UserOutlined` 作为默认头像。

`/auth/me` 返回的是面向当前会话的 `AuthenticatedUser`：包含 `id`、`username`、`displayName`、`role`、`campusId`、`mustChangePassword`、权限组字段（`permissionGroupId`、`permissionGroupCode`、`permissionGroupName`）、`dataScope`、`photoVisibility`、`permissions`、`campusIds` 和 `avatarUrl`，不包含联系方式及实体审计字段。

### 4.2 基础实体字段

项目、需求、校区、通讯录成员和工时等直接返回 MyBatis 实体时，通常还包含：

```json
{
  "id": "...",
  "version": 1,
  "deleted": false,
  "createdAt": "2026-07-24T10:00:00",
  "updatedAt": "2026-07-24T10:00:00"
}
```

`deleted` 是实现字段，正常列表中应为 `false`；客户端不应依赖它执行权限或状态判断。

### 4.3 项目实体与详情

项目列表、创建、更新和状态操作返回 `ProjectEntity`：

```json
{
  "id": "...",
  "version": 1,
  "deleted": false,
  "createdAt": "2026-07-24T10:00:00",
  "updatedAt": "2026-07-24T10:00:00",
  "title": "2026 毕业季",
  "description": "Markdown 文本",
  "status": "ACTIVE",
  "createdBy": "...",
  "completedAt": null
}
```

`GET /projects/{id}` 返回 `ProjectDetail`，字段为：

```json
{
  "id": "...",
  "title": "2026 毕业季",
  "description": "Markdown 文本",
  "status": "ACTIVE",
  "createdBy": "...",
  "createdAt": "2026-07-24T10:00:00",
  "updatedAt": "2026-07-24T10:00:00",
  "version": 1,
  "type": "CREATION",
  "requestCount": 3,
  "photoCount": 40,
  "adoptionCount": 12,
  "tags": ["合影"],
  "selectors": [],
  "canSelect": false,
  "canManageSelection": false,
  "deprecatedCount": 0,
  "publicPhotosOnly": false,
  "creator": {
    "id": "...",
    "displayName": "周创建",
    "username": "zhou",
    "avatarUrl": "/api/v1/users/.../avatar?v=3",
    "permissionGroupName": "摄影部部长",
    "campusNames": ["北校区"],
    "phone": "138...",
    "email": "zhou@example.com",
    "deleted": false
  }
}
```

`creator`：创建人资料（`CreatorProfileService`），`GET /requests/{id}` 上同名字段格式相同。
能打开详情的人都能看到全部字段，包括手机和邮箱，**不看通讯录权限**。权限组和授权校区取创建人当前的，
不是创建时的；全局范围的账号 `campusNames` 通常为空。没登记的字段为 `null`。创建人账号已被删除时
只有 `id`，`deleted = true`。

`publicPhotosOnly`（V75，`ProjectEntity` 上同名字段）：选题仅接收公共照片。`POST /projects` 与
`PUT /projects/{id}` 都接受可选的 `publicPhotosOnly`，创建时省略为 `false`，更新时省略保留原值。
打开后，传进选题的图（需求交付、选题相册直传、批量上传、上传链接）以及 `POST /projects/{id}/photos`、
复制 / 移动进来的图，拍摄者都必须是公共照片，否则 `400`。改开关不回写相册里已有的图。

**公共照片**是一个固定的拍摄者：`photographerName = "公共照片"`、`photographerStudentId = ""`。
图库 `GET /photos?photographers=公共照片` 就能筛出全部公共照片。公共照片不能标记被引（`409`），
已被引的图也不能改成公共照片；上传链接里选了公共照片不能申报工时。

项目相册归属和 `photoCount` 以多对多表为准。一张图片可以属于多个项目；`Photo.projectId` 只是主/来源项目。

`type` 是选题的工作流程种类（issue #94）：`CREATION`（创作选题，原有流程）或 `EVENT`（活动选题）。
建立时由 `POST /projects` 的 `type` 决定，省略即 `CREATION`，**建立后不可更改**。
`selectors`、`canSelect`、`canManageSelection`、`deprecatedCount` 只对活动选题有意义，
创作选题分别是空数组、`false`、`false`、`0`。

### 4.3.1 活动选题的选片接口

全部挂在 `/projects/{projectId}` 下，方法级权限是 `PROJECT_VIEW|PROJECT_VIEW_ALL`，
但真正的授权在服务层：读写选片要求调用者是这个选题的**选片人**、选题创建者或管理员；
改名单和清理图片额外要求 `PROJECT_CREATE` 且是选题创建者或管理员。

| 接口 | 授权 | 请求 | 响应 |
| --- | --- | --- | --- |
| `GET /projects/{id}/selectors` | 能看这个选题 | — | `Selector[]` |
| `GET /projects/{id}/selector-candidates` | 选题负责人 | — | `Selector[]`（全部已启用账号） |
| `PUT /projects/{id}/selectors` | 选题负责人 | `{ userIds: [] }` | `Selector[]`，整组替换 |
| `GET /projects/{id}/selection/photos` | 选片人 | `page`、`pageSize`（≤200） | `PageData<SelectionPhoto>` |
| `GET /projects/{id}/selection/photos/{photoId}/image-url` | 选片人 | — | `{ downloadUrl, expiresAt, fileName }` |
| `POST /projects/{id}/selection/tags` | 选片人 | `{ photoIds, addTags?, removeTags? }` | `TaggedPhoto[]` |
| `POST /projects/{id}/selection/photos/{photoId}/edit-tickets` | 选片人 | `{ contentType, size }` | `EditTicket` |
| `POST /projects/{id}/selection/photos/{photoId}/apply-edit` | 选片人 | `{ sourceObjectKey, contentType, size, sha256, transform? }` | `PhotoView` |
| `GET /projects/{id}/selection/cleanup` | 选题负责人 | 筛选参数（见下） | `{ ready, deletableCount, adoptedSkippedCount, samples, planToken }` |
| `POST /projects/{id}/selection/cleanup` | 选题负责人 | `{ tags?, takenFrom?, takenTo?, photographers?, adoption?, planToken? }`（可省略请求体） | `{ deletedCount, skippedAdoptedCount }` |

- `Selector` = `{ userId, displayName, username }`。
- `SelectionPhoto` 比 `PhotoView` 少：没有学号、上传者和校区；多一个 `imageUrl`——成品图的
  **内联**签名地址（不带 `Content-Disposition`），也就是选片时要看的「原图」，和 `thumbnailUrl`
  （480px 预览）一起返回，省得逐张再请求一次。只返回 `AVAILABLE`/`ARCHIVED` 的图片，按 id 升序。
- 标签规则与 §预设标签一致，另加一条：保留标签 `deprecated` 永远可加，且永远不会出现在选题预设里。
- `apply-edit` 会**就地替换成品图**：新的 `objectKey`（全新 UUID）、新的 `sha256`/`size`/`width`/`height`，
  重新生成预览，并删掉被替换掉的旧对象。任何一步失败，图片记录保持原样。
- 可选的 `transform` 形如 `{ "rotation": 90, "x": 0.1, "y": 0, "width": 0.8, "height": 1 }`。先相对当前显示方向顺时针旋转 0、90、180 或 270 度，再按旋转后的画幅比例指定裁切框左上角及宽高。裁切框必须位于画幅内且宽高为正。服务端将保留的相机对焦点映射到新画面，丢弃中心已被裁掉的点。未传变换或结果比例与变换不符时清空位置，保留其它拍摄参数。
- 清理按筛选条件删除图片，条件与选题详情页那一排筛选一致：`tags` 同时包含（多值写成
  `tags=a&tags=b`，「不可用」是 `deprecated`）、`takenFrom`/`takenTo`（`YYYY-MM-DD`，两端都含整天）、
  `photographers` 任意其一、`adoption`（`ADOPTED`/`NOT_ADOPTED`，指在本选题里是否被采用）。
  **一个条件都不带时按 `tags=deprecated` 处理**，与引入筛选之前的行为一致。开始日期晚于结束日期返回 `400`。
- 只考虑相册里 `AVAILABLE`/`ARCHIVED` 的图片；在**任何**选题里被采用过的图片一律跳过，计入
  `adoptedSkippedCount`，不论筛选条件怎么选。
- `GET` 是预演，选题没完成时也能调（`ready=false`）。`samples` 是从待删图片里均匀挑出的至多 24 张
  （`{ id, title, photographerName, takenAt, tags, thumbnailUrl }`），`planToken` 是这批待删图片的指纹。
- `POST` 会永久删除图片及其 OSS 对象，**不可撤销**；仅在选题 `COMPLETED` 之后可用。带上预演拿到的
  `planToken` 时，若此后结果变了（有人改了标签、采用了图片）返回 `409`，要求重新预览；不带则按当下的结果删除。
  审计日志的 `details` 记录筛选条件和删除/跳过张数。

### 4.4 图片需求 `PhotoRequestEntity`

```json
{
  "id": "...",
  "version": 2,
  "deleted": false,
  "createdAt": "2026-07-24T10:00:00",
  "updatedAt": "2026-07-24T10:10:00",
  "projectId": "...",
  "title": "毕业典礼现场图",
  "description": "Markdown 文本",
  "campusId": "...",
  "requiredCount": null,
  "deadline": "2026-07-31T18:00:00",
  "status": "PUBLISHED",
  "createdBy": "...",
  "firstAcceptedAt": null,
  "completedAt": null,
  "cancelReason": null,
  "returnReason": null,
  "returnedBy": null,
  "returnedAt": null
}
```

`requiredCount` 可空；传值时至少为 `1`。需求允许零图片提交，客户端不得自行强制“至少上传一张”。

### 4.5 图片 `PhotoView`

图片接口不直接返回存储 object key，而返回：

```json
{
  "id": "...",
  "requestId": "...",
  "projectId": "...",
  "title": "会场全景",
  "description": "典礼开始前拍摄",
  "photographerStudentId": "20260001",
  "photographerName": "王同学",
  "uploadedBy": "...",
  "campusId": "...",
  "takenAt": "2026-07-24T09:10:00",
  "tagsJson": "[\"毕业季\",\"典礼\"]",
  "width": 6000,
  "height": 4000,
  "size": 9845123,
  "contentType": "image/jpeg",
  "storedFileName": "张三-王同学-20260724T091000.jpg",
  "thumbnailUrl": "https://signed.example/...",
  "thumbnailSize": 152340,
  "status": "AVAILABLE",
  "failureReason": null,
  "uploadedAt": "2026-07-24T12:00:00",
  "version": 3,
  "adoptionCount": 1,
  "relatedProjectIds": ["..."],
  "relatedProjects": [{ "id": "...", "title": "2026 毕业季" }]
}
```

重要：服务端当前字段名是 `tagsJson`，值是 JSON 数组字符串，不是 `tags: string[]`。客户端应安全解析：

```ts
function parseTags(value?: string | null): string[] {
  try {
    const parsed = JSON.parse(value || '[]')
    return Array.isArray(parsed) ? parsed.filter(v => typeof v === 'string') : []
  } catch {
    return []
  }
}
```

`thumbnailUrl` 和下载 URL 均为短期签名地址，默认有效期约 15 分钟，不要持久化。`uploadedAt` 对应数据库创建时间；`PhotoView` 没有 `createdAt`/`updatedAt` 字段。

### 4.6 工时 `WorklogEntity`

```json
{
  "id": "...",
  "version": 1,
  "deleted": false,
  "createdAt": "2026-07-24T19:00:00",
  "updatedAt": "2026-07-24T19:00:00",
  "requestId": "...",
  "userId": "...",
  "memberName": "王同学",
  "memberStudentId": "20260001",
  "workDate": "2026-07-24",
  "shootingMinutes": 120,
  "retouchingMinutes": 60,
  "remark": "现场拍摄与基础调色",
  "status": "SUBMITTED",
  "rejectReason": null,
  "confirmedBy": null,
  "confirmedAt": null,
  "requestTitle": "毕业典礼现场图",
  "userDisplayName": "张三"
}
```

`requestTitle`、`userDisplayName` 由工时列表接口补充；创建或状态操作的响应中可能为 `null`。

**通过上传链接申报的工时**（§19.2，Flyway V63）没有需求：`requestId`、`requestTitle` 为 `null`，
`shareLinkId` 是那条上传链接，`userId` 是**开链接的成员**（不是申报人），`memberName` /
`memberStudentId` 是申报人进门时自报的身份。列表接口为这类工时另外补充 `projectId`、
`projectTitle`（所属选题，由链接现读）和 `shareLinkName`（链接备注名）。站内填报的工时
`shareLinkId` 为 `null`，这三个补充字段也为 `null`。

**在开放项目上传页申报的工时**（§23，Flyway V86）同样没有需求：`openProjectId` 是所属选题，
`userId` 就是申报人本人的账号，`memberName` / `memberStudentId` 是本人的姓名和统一认证中心登记的学号。
列表接口补充 `projectId`、`projectTitle`。其他来源的工时 `openProjectId` 为 `null`。

## 5. 认证接口

### 5.1 登录

`POST /auth/login`，公开。

```json
{
  "username": "admin-or-email@example.edu.cn",
  "password": "********"
}
```

`username` 实际是登录标识，可传用户名或邮箱。用户名精确匹配；用户名未命中时，邮箱会转小写匹配。字段限制：登录标识非空且最长 320，密码非空且最长 72。

响应：

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "accessToken": "...",
    "tokenType": "Bearer",
    "expiresIn": 900,
    "mustChangePassword": true,
    "user": {
      "id": "...",
      "username": "admin",
      "displayName": "系统管理员",
      "role": "ADMIN",
      "campusId": null,
      "mustChangePassword": true,
      "avatarUrl": null
    }
  }
}
```

同时通过 `Set-Cookie` 写入刷新令牌。错误信息统一为“账号、邮箱或密码错误”，客户端不要据此判断账号是否存在。

### 5.2 当前用户

`GET /auth/me`，已登录。

返回 `AuthenticatedUser`。首次登录未改密时仍允许调用。

### 5.3 刷新会话

`POST /auth/refresh`，公开但需要有效 `photolib_refresh` Cookie，无请求体。

成功响应与登录相同，并轮换刷新 Cookie。访问令牌默认 15 分钟；会话连续 30 分钟无活动后失效。成功的已认证业务请求会延长空闲过期时间。

### 5.4 首次登录修改密码

`PUT /auth/initial-password`，首次登录账号可用。

```json
{
  "initialPassword": "管理员提供的初始密码",
  "newPassword": "newPassword123"
}
```

新密码必须为 10～72 个字符，且至少包含一个字母和一个数字。成功后撤销旧会话，响应返回一套新的登录 token 和 Cookie，客户端应立即替换本地 token。

`mustChangePassword=true` 时，Bearer token 只允许访问：

- `GET /auth/me`
- `PUT /auth/initial-password`
- `POST /auth/logout`

访问其他接口返回 `403 FORBIDDEN`，消息为“首次登录必须先修改密码”。

### 5.5 修改自己的密码

`PUT /auth/password`，已登录。

```json
{
  "oldPassword": "oldPassword123",
  "newPassword": "newPassword123"
}
```

成功后撤销该用户全部会话、清除刷新 Cookie 并返回 `data: null`。当前访问令牌随即失效，客户端应清理登录状态并跳转登录页。

### 5.6 退出

`POST /auth/logout`，已登录，无请求体。

撤销当前刷新会话并清除 Cookie。客户端无论请求是否成功，都应清理本地访问令牌和用户快照。

## 6. 用户、校区与通讯录

### 6.1 用户接口

| 方法与路径 | 权限 | 请求/查询 | 返回与说明 |
| --- | --- | --- | --- |
| `POST /users` | A | `CreateUserRequest` | `CreatedUser`，初始密码只返回一次 |
| `GET /users` | A/M | `page`、`pageSize`、`keyword?`、`role?`、`campusId?`、`enabled?` | `PageData<UserView>`，按创建时间倒序 |
| `GET /users/{id}` | A 或本人 | — | `UserView` |
| `PUT /users/{id}` | A | `UpdateUserRequest` | `UserView` |
| `PUT /users/{id}/campus` | A/M | `campusId`、`version` | 仅可修改 `CAMPUS_MANAGER` 的校区 |
| `PUT /users/{id}/password` | A | 无请求体 | `{ "initialPassword": "..." }` |
| `POST /users/{id}/enable` | A | 无请求体 | `UserView` |
| `POST /users/{id}/disable` | A | 无请求体 | `UserView`，并撤销其全部会话 |
| `DELETE /users/{id}` | A | 无请求体 | `data: null`，软删除并释放用户名 |
| `PUT /users/me/avatar` | 所有登录用户 | `multipart/form-data`，字段 `file` | `{ "avatarUrl": "..." }` |
| `DELETE /users/me/avatar` | 所有登录用户 | 无请求体 | `{ "avatarUrl": null }`，恢复默认头像 |
| `GET /users/me/avatar` | 所有登录用户 | — | 当前用户头像二进制，不使用统一信封 |
| `GET /users/{id}/avatar` | 所有登录用户 | — | 指定用户头像二进制，不使用统一信封 |

创建请求：

```json
{
  "username": "zhangsan",
  "displayName": "张三",
  "role": "CAMPUS_MANAGER",
  "campusId": "...",
  "phone": "13800000000",
  "email": "zhangsan@example.edu.cn",
  "wecomUserid": "ZhangSan"
}
```

校验：

- `username`：`^[A-Za-z0-9_.-]{3,64}$`
- `displayName`：非空，最多 100
- `phone`：可空，最多 32
- `email`：可空，合法邮箱，最多 255；保存时 trim 并转小写，未删除用户中唯一
- `wecomUserid`：可空，`^[A-Za-z0-9_@.-]{1,64}$`；保存时 trim、保留大小写，未删除用户中唯一。留空表示该成员只收站内信
- `CAMPUS_MANAGER` 必须指定已启用校区

创建响应：

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "user": { "id": "...", "username": "zhangsan", "version": 1 },
    "initialPassword": "P1!..."
  }
}
```

更新请求：

```json
{
  "displayName": "张三",
  "role": "CAMPUS_MANAGER",
  "campusId": "...",
  "phone": "13800000000",
  "email": "zhangsan@example.edu.cn",
  "wecomUserid": "ZhangSan",
  "enabled": true,
  "version": 1
}
```

更新、停用、重置密码、修改密码和删除账号会按相应规则撤销会话。不能删除当前登录账号，也不能停用或删除唯一仍启用的管理员。删除账号会保留历史业务引用，但释放原用户名、邮箱和企业微信 UserID，以后可重新创建同名账号并绑定同一个 UserID。

#### 统一认证中心账号同步

接入统一认证中心后，账号资料由 PhotoLib 后端从认证中心拉取（`GET /api/v1/oauth/users`，客户端凭证），无需管理员手动操作：

- 定时：默认每 5 分钟一次，`photolib.idp.user-sync-delay-ms` 可调，`photolib.idp.user-sync-enabled=false` 关闭；
- 管理员打开账号管理页时：`POST /auth/idp/sync/refresh`，距上次拉取（成功或失败）超过一分钟才真正拉取，拉取失败只体现在返回的状态里，不报错；不记操作日志；
- 管理员手动「立即同步」：`POST /auth/idp/sync`，整批拉取失败时返回 `409 RESOURCE_STATE_CONFLICT`，记操作日志。

`GET /auth/idp/sync` 只返回当前状态。三个接口都要求管理员（并通过两步验证的二次确认），返回同一个结构：

```json
{
  "enabled": true,
  "lastAttemptAt": "2026-12-06T09:05:00Z",
  "lastSyncedAt": "2026-12-06T09:05:00Z",
  "lastError": null,
  "synced": 42,
  "skipped": 1,
  "problems": ["zhangsan：登录账号、邮箱或企业微信 UserID 与 PhotoLib 里的其他账号重复"],
  "studentIdReleased": true,
  "studentIds": { "2012345678901234567": "S2023001" }
}
```

- 拉取失败时 `lastError` 给出原因，`lastSyncedAt`、`studentIds` 等保留上次成功的结果。
- 单个账号写入失败（如企业微信 UserID 与另一个本地账号重复）只跳过该账号，计入 `skipped` / `problems`（最多 20 条），不影响其他账号。
- 在 PhotoLib 删除过的认证中心账号不会被同步重新创建；本人再通过认证中心登录会得到 `403 FORBIDDEN`。
- 学号只存在认证中心，`studentIds` 以 PhotoLib 账号 id 为键，没登记学号的账号不出现；认证中心没有把学号开放给 PhotoLib 时 `studentIdReleased` 为 `false`。
- 时间字段是带 `Z` 的 UTC 时间。

#### 用户头像

上传头像使用 `PUT /users/me/avatar`，请求为 `multipart/form-data`，文件字段名是 `file`。只支持 JPEG、PNG，文件不得超过 1 MiB，宽、高分别不得超过 1024 像素。服务端会校验声明的 MIME、文件魔数、真实解码格式和实际尺寸，并在规范化后再次检查大小；不能只依赖客户端校验或文件扩展名。

成功响应仍使用统一信封：

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "avatarUrl": "/api/v1/users/2012345678901234567/avatar?v=3"
  }
}
```

头像经统一的 `ObjectStorageService` 保存，生产环境存入私有 OSS。`avatarUrl` 是稳定的业务读取路径，revision 查询参数用于替换头像后的缓存失效；客户端不得推导、保存或依赖底层对象 key。

`DELETE /users/me/avatar` 删除当前自定义头像并恢复默认头像，返回 `data.avatarUrl: null`；用户本来没有自定义头像时也可重复调用。

`GET /users/me/avatar` 和 `GET /users/{id}/avatar` 仅登录用户可读，直接返回 `image/jpeg` 或 `image/png` 二进制以及私有、需重新验证的缓存头，不使用 `ApiEnvelope`。目标用户或头像不存在时返回 `404 RESOURCE_NOT_FOUND`。浏览器客户端必须使用带 Bearer token 的 HTTP 客户端读取 Blob，再把临时 Blob URL 交给头像组件；不能把 `avatarUrl` 直接放进不会附带 Authorization header 的 `<img src>`。

### 6.2 校区接口

| 方法与路径 | 权限 | 请求/查询 | 返回 |
| --- | --- | --- | --- |
| `POST /campuses` | A | `{ code, name }` | `CampusEntity` |
| `GET /campuses` | A/M/C | `enabled?` | `CampusEntity[]`，不是分页 |
| `GET /campuses/{id}` | A/M/C | — | `CampusEntity` |
| `PUT /campuses/{id}` | A | `{ name, enabled, version }` | `CampusEntity` |
| `POST /campuses/{id}/enable` | A | 无 | `CampusEntity` |
| `POST /campuses/{id}/disable` | A | 无 | `CampusEntity` |

创建示例：

```json
{
  "code": "SOUTH",
  "name": "南校区"
}
```

`code` 需匹配 `^[A-Za-z0-9_-]{2,32}$`，服务端转大写并保证唯一；创建后没有修改 code 的接口。`name` 最多 100。当前没有删除校区接口。

### 6.3 校区通讯录

照片拍摄者和工时成员必须从 `campus_member` 选择。照片和工时只保存姓名、学号快照，不保存 contactId，因此通讯录修改或删除不会改写历史数据。

| 方法与路径 | 权限 | 请求/查询 | 返回/作用域 |
| --- | --- | --- | --- |
| `GET /campus-members` | A/M/C | `campusId?`、`enabled?` | `CampusMemberEntity[]`；C 始终被限制到本人校区 |
| `GET /campus-members/deduped` | A/M | — | `DedupedMember[]` |
| `POST /campus-members` | A/M/C | `{ campusId?, studentId, name }` | `CampusMemberEntity` |
| `PUT /campus-members/{id}` | A/M/C | `{ studentId, name, enabled, version }` | `CampusMemberEntity` |
| `DELETE /campus-members/{id}` | A/M/C | — | 物理删除，`data: null` |

当前代码允许 A、M 维护任意所选校区，C 只能维护本人校区。C 创建时可不传 `campusId`，服务端使用账号校区；A、M 创建时必须传。已停用校区不能维护成员或作为拍摄者来源。

创建同校区、同学号的现有成员时，服务端会更新姓名并重新启用该行，而不是返回重复错误。更新可能因唯一约束返回 `DUPLICATE_RESOURCE`。

去重视图结构：

```json
{
  "id": "代表 contactId",
  "studentId": "20260001",
  "name": "王同学",
  "campusNames": ["南校区", "北校区"]
}
```

只汇总已启用校区中的已启用成员，按学号去重，取最小成员 ID 作为可提交的 `photographerContactId`。

## 7. 项目接口

### 7.1 路由

| 方法与路径 | 权限 | 请求/查询 | 返回 |
| --- | --- | --- | --- |
| `POST /projects` | A/M | `{ title, description?, status, type?, tags? }` | `ProjectEntity` |
| `GET /projects` | A/M/C | `page`、`pageSize`、`keyword?`、`status?` | `PageData<ProjectEntity>` |
| `GET /projects/{id}` | A/M/C | — | `ProjectDetail` |
| `POST /projects/{id}/photos` | A/M/C | `{ photoIds }` | `data: null` |
| `POST /projects/{id}/photos/remove` | A/M/C | `{ photoIds }` | `{ removed, skippedAdopted, skippedUploadedHere }` |
| `PUT /projects/{id}` | A/M | `{ title, description?, version }` | `ProjectEntity` |
| `POST /projects/{id}/status` | A/M | `{ status, version }` | `ProjectEntity` |
| `POST /projects/{id}/reopen` | A | `{ reason, version }` | `ProjectEntity` |
| `DELETE /projects/{id}` | A/M | — | `data: null` |
| 活动选题选片接口 | 见 §4.3.1 | | |
| `GET /projects/{id}/share-links` | `PROJECT_SHARE` | — | `ProjectShareLink[]` |
| `POST /projects/{id}/share-links` | `PROJECT_SHARE` | 见 §19 | `{ link, password }` |
| `PUT /projects/{id}/share-links/{linkId}` | `PROJECT_SHARE` | 见 §19 | `ProjectShareLink` |
| `POST /projects/{id}/share-links/{linkId}/password` | `PROJECT_SHARE` | `{ password? }` | `{ link, password }` |
| `DELETE /projects/{id}/share-links/{linkId}` | `PROJECT_SHARE` | — | `data: null` |

创建请求：

```json
{
  "title": "2026 毕业季",
  "description": "支持 GFM 的 Markdown，最多 5000 字符",
  "status": "DRAFT"
}
```

新项目状态只能是 `DRAFT` 或 `ACTIVE`。标题最多 200。

列表的 `keyword` 匹配标题和说明，默认按 `createdAt` 倒序。C 只能看到自己已参与需求所属的项目；无参与项目时返回空页。

### 7.2 所有者与状态规则

项目更新、删除，以及启动（`DRAFT -> ACTIVE`）和取消，不仅检查权限，还要求当前用户是 `createdBy` 或 A。也就是说，M 不能修改、取消另一位 M 创建的项目。

**结束选题（`ACTIVE -> COMPLETED`）例外**：只看 `PROJECT_COMPLETE`，不要求是创建人。持有它的人可以结束任何一个自己看得见的选题；
只看接到的选题的账号（没有 `PROJECT_VIEW_ALL`）结束不了没参与过的选题，返回 `403`。这条与
「向开放的项目上传图片和申报工时」（`PROJECT_OPEN_UPLOAD`）互不相干：只有后者的账号结束不了选题，两者都有的账号两件事都能做。

允许的状态流转：

```text
DRAFT  -> ACTIVE
DRAFT  -> CANCELLED
ACTIVE -> COMPLETED
ACTIVE -> CANCELLED
COMPLETED -> ACTIVE 仅管理员通过 /reopen
```

完成时服务端设置 `completedAt`，重新开放时清空。`reopen.reason` 必填且最多 500；当前实现不把该原因写回项目实体。

项目已经关联任何需求、采用记录或项目相册图片时不能删除，只能取消。删除使用逻辑删除。

### 7.3 加入项目相册

`POST /projects/{id}/photos`

```json
{
  "photoIds": ["...", "..."]
}
```

规则：

- 1～200 个 ID；重复 ID 会去重。
- 项目必须是 `ACTIVE`。
- 图片必须是 `AVAILABLE`。
- 操作是幂等的，已经属于相册的图片不会导致整个请求失败。
- C 只能向自己可见的项目加入本人上传的图片。
- 加入相册不会创建采用记录；采用是另一个动作。

项目相册列表通过 `GET /photos?projectId={id}` 获取。

### 7.4 移出项目相册

`POST /projects/{id}/photos/remove`，请求体与 7.3 相同，返回：

```json
{ "removed": 2, "skippedAdopted": 1, "skippedUploadedHere": 0 }
```

规则：

- 权限、1～200 个 ID、项目必须 `ACTIVE`、C 只能操作本人上传的图片，均与 7.3 相同；C 选中他人上传的图片时整个请求 403。
- 只解除本项目的相册归属，不删除图片，也不影响图片在其他项目中的归属。
- 在本项目已被采用的图片跳过（计入 `skippedAdopted`），需先取消采用。
- 来源项目就是本项目的图片（按需求或上传链接传入的）跳过（计入 `skippedUploadedHere`）。
- 操作是幂等的：不存在或已不在相册里的图片不报错，也不计入 `removed`。

## 8. 图片需求接口

### 8.1 路由

| 方法与路径 | 权限 | 请求/查询 | 返回 |
| --- | --- | --- | --- |
| `POST /projects/{projectId}/requests` | A/M | `CreateRequest` | `PhotoRequestEntity`，固定为 `DRAFT` |
| `POST /projects/{projectId}/requests/batch-publish` | A/M | `BatchPublishRequest` | `BatchPublishResult[]` |
| `GET /requests` | A/M/C | 分页与筛选 | `PageData<PhotoRequestEntity>` |
| `GET /requests/{id}` | A/M/C | — | `PhotoRequestEntity`，额外带 `creator`（创建人资料，格式见 §4.3） |
| `PUT /requests/{id}` | A/M | `UpdateRequest` | `PhotoRequestEntity` |
| `POST /requests/{id}/publish` | A/M | `{ version }` | `PhotoRequestEntity` |
| `POST /requests/{id}/accept` | A/C | 无请求体 | `PhotoRequestEntity` |
| `GET /requests/{id}/participants` | A/M/C | — | `RequestParticipantEntity[]` |
| `DELETE /requests/{id}/participants/me` | C | 无 | `data: null` |
| `POST /requests/{id}/submit` | A/C | `{ version }` | `PhotoRequestEntity` |
| `POST /requests/{id}/complete` | A/M | `{ version }` | `PhotoRequestEntity` |
| `POST /requests/{id}/return` | A/M | `{ reason, version }` | `PhotoRequestEntity` |
| `POST /requests/{id}/cancel` | A/M | `{ reason, version }` | `PhotoRequestEntity` |
| `DELETE /requests/{id}` | A | 无 | 逻辑删除，`data: null` |

创建请求：

```json
{
  "title": "毕业典礼现场图",
  "description": "Markdown，最多 5000 字符",
  "campusId": "...",
  "requiredCount": null,
  "deadline": "2026-07-31T18:00:00"
}
```

标题最多 200；`campusId`、未来的 `deadline` 必填；`requiredCount` 可空，非空时至少 1。已完成或已取消项目不能创建需求；`DRAFT` 和 `ACTIVE` 项目均可创建草稿。

更新请求与创建相同，并增加：

```json
{ "version": 1 }
```

只有 `DRAFT` 可编辑。编辑、发布、取消要求需求创建者或 A；M 角色本身不能操作另一位 M 创建的需求。

### 8.2 列表与可见性

`GET /requests?page=1&pageSize=20&projectId=...&status=PUBLISHED&campusId=...&participantId=...`

筛选均可选。A/M 可查看全部。C 的行为：

- `campusId` 会被强制替换为本人校区。
- 列表隐藏 `DRAFT`。
- 未传 `participantId` 时，可看到本人校区内的非草稿需求，便于接单。
- 传了任意 `participantId` 时，都会按当前 C 本人参与关系筛选。
- 详情和参与人接口比列表更严格：C 必须已经参与该需求；未接受的已发布需求可以出现在列表中，但详情可能返回 `403`。

客户端的接单列表应直接使用列表项中的 ID 调用 `/accept`，不要以“必须先成功获取详情”为前置条件。

### 8.3 多校区批量发布

`POST /projects/{projectId}/requests/batch-publish`

```json
{
  "title": "毕业典礼现场图",
  "description": "说明",
  "campusIds": ["...", "..."],
  "requiredCount": null,
  "deadline": "2026-07-31T18:00:00"
}
```

`campusIds` 为 1～50 个。项目必须 `ACTIVE`，截止时间必须在未来。每个校区在独立事务中创建一条直接为 `PUBLISHED` 的需求；一个校区失败不会回滚其他校区。

HTTP 层整体成功时仍可能存在逐项失败：

```json
[
  {
    "campusId": "...",
    "success": true,
    "request": { "id": "...", "status": "PUBLISHED" },
    "errorCode": null,
    "message": null
  },
  {
    "campusId": "...",
    "success": false,
    "request": null,
    "errorCode": "VALIDATION_ERROR",
    "message": "不能向已停用校区发布需求"
  }
]
```

同一请求中的重复校区以逐项 `VALIDATION_ERROR` 返回。客户端应保留失败校区供重试。

### 8.4 接受、退出与状态流转

`POST /requests/{id}/accept` 无请求体，也不接收版本号。C 只能接受本人校区的 `PUBLISHED` 或 `ACCEPTED` 需求；同一用户重复接受返回 `DUPLICATE_RESOURCE`。A 也可以接受，并成为参与人。

参与人结构：

```json
{
  "id": "...",
  "requestId": "...",
  "userId": "...",
  "acceptedAt": "2026-07-24T10:00:00",
  "createdAt": "2026-07-24T10:00:00"
}
```

最后一位参与人退出后，需求回到 `PUBLISHED` 并清空 `firstAcceptedAt`。参与人已经为该需求上传图片或创建工时后不能退出。

主状态流转：

```text
DRAFT -> PUBLISHED -> ACCEPTED -> SUBMITTED -> COMPLETED
                      ^             |
                      |--- return ---|

DRAFT/PUBLISHED/ACCEPTED/SUBMITTED -> CANCELLED
```

- `submit`：仅参与人或 A；只要求当前为 `ACCEPTED`，**不要求已有图片**。
- `return`：仅把 `SUBMITTED` 打回 `ACCEPTED`，原因必填、最多 500，并通知参与人和创建者。
- 再次 `submit` 或 `complete` 会清空打回字段。
- `complete`：仅 `SUBMITTED`。
- `cancel`：已完成或已取消需求不能再取消，原因必填、最多 500。
- 管理员删除只逻辑删除需求，不级联删除历史图片、工时或参与记录。

## 9. 图片、单张上传与批量上传

### 9.1 图片列表和管理路由

| 方法与路径 | 权限 | 请求/查询 | 返回 |
| --- | --- | --- | --- |
| `GET /photos` | A/M/C | 分页和筛选 | `PageData<PhotoView>` |
| `GET /photos/{id}` | A/M/C | — | `PhotoView` |
| `GET /photos/{id}/technical-info` | 与图片详情相同 | — | `PhotoTechnicalInfo` |
| `PUT /photos/{id}` | 上传人或 A/M | `MetadataRequest` | `PhotoView` |
| `PATCH /photos/{id}/campus` | A | `{ campusId, version }` | `PhotoView` |
| `PUT /photos/{id}/admin-metadata` | A | `AdminMetadataRequest` | `PhotoView` |
| `POST /photos/batch-metadata` | A | `BatchMetadataRequest` | `{ photoCount, changedCount, adoptionsUpdated }` |
| `POST /photos/{id}/download-url` | 上传人或 A/M | 无请求体 | `DownloadUrl` |
| `POST /photos/{id}/archive` | A/M | 无请求体 | `PhotoView` |
| `POST /photos/{id}/restore` | A/M | 无请求体 | `PhotoView` |
| `DELETE /photos/{id}` | A/M | 无请求体 | `data: null` |

列表：

```text
GET /photos?page=1&pageSize=30
  &keyword=毕业
  &projectId=...
  &requestId=...
  &photographerStudentId=20260001
  &photographerName=王
  &photographers=王小明&photographers=李雷
  &uploadedBy=...
  &campusId=...
  &status=AVAILABLE
  &includeAllStatuses=false
  &favoritesOnly=false
  &selectableOnly=false
```

实际支持的查询参数只有上表这些；当前不支持 `tag`、`takenFrom`、`takenTo`、`adopted` 或 `sort`。`keyword` 模糊匹配标题、说明和 `tagsJson`。

按人筛选有三个参数，含义不同：

- `photographers`（可重复，最多 200 个）：拍摄者姓名**精确匹配、任意其一**。图库页的「按拍摄者筛选」用它，候选来自 `GET /photos/photographers`。
- `photographerName`：拍摄者姓名模糊匹配（包含即可）；`photographerStudentId`：拍摄者学号精确匹配。
- `uploadedBy`：上传账号的用户 id。**上传的人不一定是拍的人**（负责人替同学上传、上传链接进来的图片记在链接创建者名下），找某个人拍的图片不要用它。

拍摄者候选：

```text
GET /photos/photographers?favoritesOnly=false
```

需要 `PHOTO_VIEW`。返回调用方可见的图片里出现过的拍摄者姓名（`string[]`，按姓名排序），可见范围与 `GET /photos` 完全一致，不随 `status` 变化。

可见范围：

- 默认按调用方权限组的**图库可见范围**（`photoVisibility`）过滤：`SELF` 只返回本人上传的图片，`CAMPUS` 返回授权校区内的全部图片，`GLOBAL` 不受校区授权限制。数据范围为 `CAMPUS` 的账号只有在 `GLOBAL` 档才能跨校区，也只有这时 `campusId` 筛选对它生效。
- `favoritesOnly=true` 在上述范围上再叠加"当前用户收藏过"，需要 `PHOTO_VIEW`。
- `selectableOnly=true` 改用**好图精选选图范围**（授权校区内的全部图片，与 `photoVisibility` 无关），需要 `PHOTO_VIEW`。选图弹窗用它保证列出的图片都能真正提交。

状态规则：

- 明确传 `status` 时按该状态筛选。
- 未传 `status` 且 `includeAllStatuses=false` 时默认只返回 `AVAILABLE`。
- 未传 `status` 且 `includeAllStatuses=true` 时不加状态条件，项目详情页用它让相册数量与 `photoCount` 对齐。
- C 的 `uploadedBy` 会被强制替换为当前用户，只能列出本人上传图片。
- C 查询单张详情时也必须是上传人。
- 默认按上传时间倒序。

元数据更新：

```json
{
  "title": "毕业典礼会场全景",
  "description": "说明",
  "photographerContactId": "...",
  "takenAt": "2026-07-24T09:10:00",
  "tags": ["毕业季", "典礼"],
  "version": 3
}
```

标题必填、最多 200；说明最多 5000；标签最多 30 个、每个最多 50；拍摄时间不能在未来。拍摄者必须是符合图片校区范围的启用通讯录成员。更新会覆盖照片上的姓名/学号快照，但不会追溯修改已有采用记录的作者快照。

修改校区时 `campusId` 可为 `null`，用于清空旧数据校区；非空时校区必须存在。该操作使用乐观锁。

管理员直接编辑（仅 A，`hasRole('ADMIN')`；有 `PHOTO_UPLOAD` 的全局账号也是 403）：

```json
PUT /photos/{id}/admin-metadata
{
  "title": "毕业典礼会场全景",
  "description": "",
  "photographerName": "张三",
  "photographerStudentId": "20260001",
  "takenAt": "2026-07-24T09:10:00",
  "campusId": null,
  "tags": ["毕业季"],
  "version": 3,
  "syncAdoptions": true
}
```

- 拍摄者**直接填姓名/学号，不经通讯录**（迁移来的老图、上传链接进来的站外拍摄者不在通讯录里）。姓名必填、最多 100；学号可空、最多 64。其余上限同上面的元数据更新。
- 整张覆盖写、带乐观锁；`description` 空串与 `campusId: null` 都会真正清空（不是「不改」）。
- 新加的标签仍受来源选题预设约束。
- 只能改 `AVAILABLE` / `ARCHIVED` 的图片：处理中的图片改了版本号会让处理流水线完成时落库失败，返回冲突。
- `syncAdoptions`（缺省为 `true`）且拍摄者确有变化时，把这张图**未撤销**的被引记录上的拍摄者快照一起改掉——成员核算、被引排行按快照算。传 `false` 保留原快照。

```json
POST /photos/batch-metadata
{
  "photoIds": ["...", "..."],
  "photographer": { "name": "张三", "studentId": "20260001" },
  "campus": { "campusId": null },
  "title": "开学典礼",
  "description": "",
  "syncAdoptions": true
}
```

- 每次 1–200 张；`photographer` / `campus` / `title` / `description` 至少给一项，**缺省的项不改**。`campus` 包一层是为了区分「不改校区」（整个字段缺省）和「改成无校区」（`{ "campusId": null }`）；`description` 传空串表示清空。
- 不提供批量改拍摄时间（一批图改成同一时刻会抹掉先后顺序）；批量改标签用 `batch-tags`。
- 全部成功或全部回滚；任一张处理中即整批冲突。已经是目标值的图片不写库、不涨版本号，`changedCount` 只数真正改了的。
- 审计日志记录改之前的标题、拍摄者、拍摄时间、校区（`previous`）和同步了几条被引记录。

归档只允许 `AVAILABLE -> ARCHIVED`，恢复只允许 `ARCHIVED -> AVAILABLE`。M 删除已被采用图片时返回冲突，A 可删除；删除会逻辑删除数据库行，并 best-effort 清理成品、预览和原图对象。

下载地址响应：

```json
{
  "downloadUrl": "https://signed.example/...",
  "expiresAt": "2026-07-24T10:45:00Z",
  "fileName": "张三-王同学-20260724T091000.jpg"
}
```

只有 `AVAILABLE` 或 `ARCHIVED` 可下载。该接口没有请求体，旧客户端不要再发送 `purpose`。

#### 拍摄参数与文件属性

`GET /photos/{id}/technical-info` 复用图片详情的校区、图库可见性和需求参与人校验。仅 `AVAILABLE` 和 `ARCHIVED` 可读取，未处理完成返回 409。该接口不签发下载地址。缺失的字段可能为 `null`，前端只展示有值的项目。

| 字段 | 含义 |
| --- | --- |
| `capture.make`、`model`、`lensMake`、`lens` | 相机、镜头的厂商及型号 |
| `capture.aperture`、`exposureSeconds`、`iso`、`exposureBias` | 光圈值、曝光秒数、感光度、曝光补偿 EV |
| `capture.focalLength`、`equivalent35mm` | 实际焦距、35 mm 等效焦距，单位 mm |
| `capture.exposureProgram`、`exposureMode`、`metering`、`whiteBalance`、`flash` | EXIF 枚举值，闪光灯为 EXIF 位标志 |
| `capture.dateTimeOriginal`、`software`、`colorSpace`、`iccProfile` | 文件内原始时间文本、软件、色彩空间与原始 ICC 描述。原始时间不覆盖业务字段 `takenAt` |
| `focusAreas[]` | 相机记录的区域，每项为 `{ kind, x, y, width, height }`。以已按 EXIF 旋正并完成站内编辑的画面左上角为原点，向右、向下为正，中心 `x/y` 和框宽高均为 0～1 的画幅比例。只有坐标时宽高均为 0。无有效记录时返回空数组，旧缓存未补齐时可能为 `null`。 |
| `bitDepth`、`indexed`、`hasAlpha`、`iccProfile` | 成品通道位深（索引色为索引位数）、是否索引色、透明通道或透明色声明、ICC 描述 |
| `frames`、`durationMs` | 总帧数、播放一轮的毫秒数。按播放器规则，帧延时不超过 10 ms 时按 100 ms 计 |

`kind` 区分机身确认合焦的 `IN_FOCUS`、仅选中的 `SELECTED`、仅记录位置的 `POSITION`。后两类均没有合焦确认。相机是否记录这些字段取决于型号、拍摄模式和导出方式。

V89 新增 `photo.technical_json`。新上传在图片处理完成时写入，裁切后保留拍摄参数并更新成品属性。旧图首次访问时读取成品，必要时从尚未清理的上传文件补齐拍摄参数。旧缓存按需补读对焦信息，写回时校验成品对象键和原缓存，不改变业务版本。该字段和接口不包含完整 EXIF、GPS、作者、设备序列号或存储对象键。清晰度热力图、推测合焦区域和其它画面分析均在客户端计算，不写入数据库。

### 9.2 单张上传完整流程

上传使用三阶段：

```text
创建票据 -> 浏览器 PUT 到签名 URL -> complete-upload -> 轮询图片状态
```

#### 第一步：创建上传票据

`POST /photos/upload-tickets`，A/M/C 均可调用。

```json
{
  "requestId": "...",
  "projectId": "...",
  "fileName": "IMG_0001.jpg",
  "contentType": "image/jpeg",
  "size": 12345678,
  "sha256": "64位十六进制SHA-256",
  "photographerContactId": "...",
  "takenAt": "2026-07-24T09:10:00",
  "publicPhoto": false
}
```

`requestId`、`projectId` 可空，表示普通图库上传。存在 `requestId` 时服务端会使用需求的 `projectId` 和 `campusId`，C 必须是需求参与人；因此单张需求上传中的 `projectId` 即使传错也不会成为最终来源项目。

规则：

- 图库支持 JPG/JPEG、PNG、GIF 和相机 RAW。RAW 使用 `image/x-camera-raw`，保留原文件名与原始字节。常见后缀有 ARW、CR2、CR3、NEF、DNG、RAF，完整清单见 [ImageUploadPolicy](backend/src/main/java/cn/photolib/common/upload/ImageUploadPolicy.java)。
- `fileName` 扩展名必须与 `contentType` 一致。
- 单张大小 `1..104857600` 字节（默认 100 MiB，管理员可调，见 16.5）。
- `sha256` 必须为 64 位十六进制；服务端转小写并对未删除图片做全库查重。
- 拍摄者必须来自通讯录，或者传 `publicPhoto: true` 选公共照片（此时不看 `photographerContactId`，拍摄者记为「公共照片」、学号为空串）。需求上传按需求校区校验；C 的普通图库上传按本人校区校验；A/M 普通图库上传可使用 `/campus-members/deduped` 返回的代表 ID。批量上传的两个元数据接口、`PUT /photos/{id}` 同样接受 `publicPhoto`。
- 来源选题 `publicPhotosOnly` 时只收公共照片，选通讯录成员返回 `400`。`GET /requests/{id}/tag-options` 带回 `publicPhotosOnly`，供上传表单锁定拍摄者。
- 文件校验和参与权限在拍摄者校验之前执行，客户端不要依赖错误顺序之外的推断。

响应：

```json
{
  "photoId": "...",
  "uploadUrl": "https://...",
  "method": "PUT",
  "contentType": "image/jpeg",
  "expiresAt": "2026-07-24T10:45:00Z"
}
```

#### 第二步：直传对象存储

必须向完整的 `uploadUrl` 发起原始文件 PUT，不使用 `/api/v1` 基础地址，也不加业务 Bearer token：

```ts
await axios.request({
  method: ticket.method || 'PUT',
  url: ticket.uploadUrl,
  data: file,
  headers: { 'Content-Type': ticket.contentType },
  transformRequest: [value => value],
})
```

`Content-Type` 必须与票据的 `contentType` **完全一致**。生产环境为 OSS URL，本地环境为 `/api/v1/local-storage/objects/{token}`。成功时 OSS 通常返回 `200`，本地存储 PUT 返回 `204`；客户端只应判断 2xx。

#### 第三步：确认上传

`POST /photos/{id}/complete-upload`，其中 `{id}` 是票据返回的 `photoId`；仅票据创建者或 A。

```json
{
  "title": "毕业典礼会场全景",
  "description": "典礼开始前拍摄",
  "tags": ["毕业季", "典礼", "全景"]
}
```

服务端检查对象存在与实际大小，把图片从 `UPLOADING` 原子切换到 `PROCESSING`，然后异步校验文件魔数、MIME、SHA-256，压缩成品并生成预览图。响应中的图片通常仍是 `PROCESSING`。

#### 第四步：轮询处理结果

每 1.5～2 秒调用 `GET /photos/{photoId}`：

- `AVAILABLE`：成功。
- `PROCESSING`：继续等待。
- `UPLOADING` 且 `failureReason` 非空：处理失败，可提示用户重新上传/重新创建票据。
- `ARCHIVED`：可视为已处理成功但已归档。

现有 Web 客户端最多等待约 90 秒。不要在 `complete-upload` 返回 200 后立即假定图片已经可检索。

处理成功后，JPEG 仍为 JPEG、PNG 仍为 PNG，PNG 保留透明通道。相机 RAW 转为 `image/jpeg`，成品文件后缀为 `.jpg`，SHA-256 仍标识上传原件。静态成品默认目标不超过 10 MiB。`PhotoView.size`、`width`、`height` 是处理后成品值，不一定等于客户端原文件。可用成品生成后，原始对象默认再保留 30 天，并由后台任务在到期后清理。

### 9.3 批量上传票据

`POST /photos/batch-upload-tickets`，A/M/C 均可调用。

批量模式：

- `FILES`：1～100 个 JPG/PNG，每个最多 100 MiB（默认值，见 16.5），每个必须提供 SHA-256。
- `ZIP`：一个最多 1,500,000,000 字节的 ZIP；图库解压后接受 JPG/JPEG、PNG、GIF 和相机 RAW，最多 100 张有效图片，单张最多 100 MiB，总展开大小最多「张数 × 单张」且不超过 10 GiB。以上均为默认值，管理员可调，见 16.5。

ZIP 请求：

```json
{
  "mode": "ZIP",
  "requestId": "...",
  "projectId": "...",
  "archiveFileName": "毕业典礼图片.zip",
  "archiveSize": 123456789
}
```

FILES 请求：

```json
{
  "mode": "FILES",
  "requestId": null,
  "projectId": "...",
  "files": [
    {
      "fileName": "IMG_0001.jpg",
      "contentType": "image/jpeg",
      "size": 12345678,
      "sha256": "64位十六进制SHA-256"
    }
  ]
}
```

需求批量上传时，C 必须是参与人。与单张上传不同，当前批量服务只校验 `requestId`，**不会自动把 `projectId` 改成需求的项目**；客户端必须同时传入 `request.projectId`，否则新照片的来源项目/项目相册归属可能为空或错误。

批量票据响应：

```json
{
  "batchId": "01K...",
  "mode": "ZIP",
  "tickets": [
    {
      "itemId": null,
      "fileName": "毕业典礼图片.zip",
      "uploadUrl": "https://...",
      "contentType": "application/zip",
      "expiresAt": "2026-07-24T10:45:00Z"
    }
  ]
}
```

FILES 每项的 `itemId` 非空，ZIP 的归档票据 `itemId` 为 `null`。用与单张上传相同的方式逐个 PUT，且精确使用票据 `contentType`。

### 9.4 批次确认、查询和元数据

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `POST /photos/batches/{id}/complete-upload` | 创建者或 A | `{id}` 为 `batchId`；确认对象上传完成，开始校验/解压 |
| `GET /photos/batches/{id}` | 创建者或 A | `{id}` 为 `batchId`；查询批次和所有条目 |
| `PUT /photos/batches/{batchId}/items/{itemId}/metadata` | 创建者或 A | 单条填写元数据 |
| `PUT /photos/batches/{batchId}/metadata` | 创建者或 A | 对所有等待条目应用共同元数据 |

批次查询响应：

```json
{
  "batch": {
    "id": "01K...",
    "mode": "ZIP",
    "requestId": "...",
    "projectId": "...",
    "createdBy": "...",
    "archiveObjectKey": "temporary/batches/.../archive.zip",
    "archiveFileName": "毕业典礼图片.zip",
    "archiveSize": 123456789,
    "status": "WAITING_METADATA",
    "totalCount": 20,
    "successCount": 0,
    "failureCount": 0,
    "failureReason": null,
    "createdAt": "2026-07-24T10:00:00",
    "updatedAt": "2026-07-24T10:01:00"
  },
  "items": [
    {
      "id": "...",
      "batchId": "01K...",
      "originalFileName": "IMG_0001.jpg",
      "tempObjectKey": "temporary/batches/...",
      "contentType": "image/jpeg",
      "size": 12345678,
      "sha256": null,
      "title": null,
      "description": null,
      "photographerStudentId": null,
      "photographerName": null,
      "takenAt": null,
      "tagsJson": null,
      "status": "WAITING_METADATA",
      "failureReason": null,
      "photoId": null,
      "createdAt": "2026-07-24T10:01:00",
      "updatedAt": "2026-07-24T10:01:00"
    }
  ]
}
```

`tempLocalPath` 被服务端隐藏，但批次和条目仍返回若干存储实现字段；客户端只应使用状态、计数、文件名、失败原因和 `photoId`，不要依赖 `archiveObjectKey`/`tempObjectKey`。

ZIP 确认后异步解压：

```text
UPLOADING -> PROCESSING -> WAITING_METADATA -> PROCESSING
                                              -> SUCCEEDED
                                              -> PARTIALLY_SUCCEEDED
                                              -> FAILED
```

路径穿越、绝对路径、图片数量/单图/展开总量超限等会使批次失败；目录和非图片条目会跳过。最终没有有效图片也会失败。

单条元数据：

```json
{
  "title": "毕业典礼会场全景",
  "description": "说明",
  "photographerContactId": "...",
  "takenAt": "2026-07-24T09:10:00",
  "tags": ["毕业季", "典礼"]
}
```

批量共同元数据：

```json
{
  "description": "毕业典礼交付",
  "photographerContactId": "...",
  "takenAt": "2026-07-24T09:10:00",
  "tags": ["毕业季", "典礼"]
}
```

共同元数据接口会为每个 `WAITING_METADATA` 条目创建照片，标题取 ZIP/条目原始文件名去掉最后一个扩展名，最长 200 个 Unicode code point。当前前端 ZIP 流程统一使用这一个接口。

建议先每 2 秒轮询到 `WAITING_METADATA`，提交元数据后再轮询到 `SUCCEEDED`、`PARTIALLY_SUCCEEDED` 或 `FAILED`。大型 ZIP 现有客户端最多等待约 10 分钟。

批量上传与单张上传的去重规则：

- FILES 会保存并在处理时校验每项 SHA-256；ZIP 解压时也会为每个条目计算并保存 SHA-256。
- 批量生成 photo 前会按 SHA-256 做全库查重（同一批次内的重复文件也算），需求交付和图库一致。重复条目会标记为 `FAILED`，并提示“图片已存在，已跳过重复项”，不会新增重复 photo；批次其余条目照常处理。
- 与单张上传的差异：单张遇到重复时整个请求返回 `DUPLICATE_RESOURCE`；批量只把重复的那一条标为失败。
- 处理失败留下的照片（`UPLOADING` 且带失败原因）不算重复，重传同一个 ZIP 可以把这些图补上。

### 9.5 预览图后台状态

`GET /preview-generation/status`，A/M/C。

```json
{
  "status": "GENERATING",
  "total": 500,
  "processed": 120,
  "percentage": 24,
  "message": "预览图正在后台生成",
  "errorMessage": null,
  "startedAt": "2026-07-24T02:00:00Z",
  "completedAt": null
}
```

状态为 `PENDING`、`GENERATING`、`SUCCEEDED`、`FAILED`。这是进程内状态，重启后会从 `PENDING` 重新核对。失败不影响其他业务使用；完成后客户端应刷新图库，以取得新 `thumbnailUrl` 和 `thumbnailSize`。

## 10. 项目采用接口

### 10.1 加入采用

`POST /projects/{projectId}/adoptions`，A/M/C 均可调用，但受服务层可见性约束。所选图片中有公共照片（拍摄者「公共照片」）时整批 `409`：公共照片不计入被引记录。

```json
{
  "photoIds": ["...", "..."],
  "remark": "用于毕业季推文"
}
```

返回 `AdoptionEntity[]`：

```json
{
  "id": "...",
  "projectId": "...",
  "photoId": "...",
  "photographerStudentId": "20260001",
  "photographerName": "王同学",
  "remark": "用于毕业季推文",
  "adoptedBy": "...",
  "adoptedAt": "2026-07-24T10:00:00",
  "deleted": false,
  "createdAt": "2026-07-24T10:00:00"
}
```

规则：

- 1～200 张，重复 ID 去重。
- 项目必须 `ACTIVE`。
- 图片必须 `AVAILABLE`，并且已经通过 `/projects/{id}/photos` 属于目标项目相册。
- 同一项目同一图片只有一条有效采用；重复采用返回 `DUPLICATE_RESOURCE`。
- 以前取消的记录会恢复并更新作者快照、备注、操作者和时间。
- C 只能操作本人已参与需求所属的可见项目，并且只能采用本人上传的图片。

### 10.2 查询与取消

| 方法与路径 | 权限 | 查询/说明 |
| --- | --- | --- |
| `GET /projects/{projectId}/adoptions` | A/M | `page=1`、`pageSize=50`、`photographerStudentId?` |
| `DELETE /projects/{projectId}/adoptions/{id}` | A/M | `{id}` 为采用记录 ID；项目不是 `COMPLETED` 时可取消 |

取消采用只逻辑删除采用记录，不删除项目相册归属，图片仍显示在项目详情中。

### 10.3 被引图片作者名单

`GET /projects/{projectId}/adoptions/photographers`，权限与 `GET /projects/{projectId}/adoptions` 完全一致（`PROJECT_VIEW` 或 `PROJECT_VIEW_ALL`，**不要求** `STATISTICS_DOWNLOAD`），选题负责人署名、核工时用。

返回非分页数组，按被引张数从多到少，同张数时按姓名、学号：

```json
{
  "photographerStudentId": "20260001",
  "photographerName": "王同学",
  "adoptedCount": 12
}
```

规则：

- 只统计本选题里**仍然有效**的采用记录（`adoption.deleted=0`），取消的被引不算；按 `COUNT(DISTINCT photo_id)` 计数。
- 作者取**图片上现在的拍摄者**，不是采用记录里的作者快照——采用之后改过拍摄者的图片，这里跟着改，与选题详情页按拍摄者筛选同一个口径。
- C（校区范围账号）与查询采用记录同一条收窄规则：只统计授权校区的图片；分享链接传进来的图片 `campusId` 为空，对校区范围账号同样不可见。授权校区为空的账号一律返回空数组。
- 分享链接上传的图片可能没有学号（访客没有账号），此时 `photographerStudentId` 为 `null`。

### 10.4 采用排行

`GET /statistics/adoptions/ranking?from=2026-01-01&to=2026-12-31&projectId=...&campusId=...`，A/M。

返回非分页数组：

```json
{
  "rank": 1,
  "photographerStudentId": "20260001",
  "photographerName": "王同学",
  "adoptedCount": 36
}
```

按采用记录的 `adoptedAt` 过滤，`to` 包含全天；按采用数降序，同数量并列排名。返回结构没有 `campus` 字段。

## 11. 工时接口

### 11.1 路由

| 方法与路径 | 权限 | 请求/查询 | 返回 |
| --- | --- | --- | --- |
| `POST /requests/{requestId}/worklogs` | A/C | `WorklogRequest` | `WorklogEntity` |
| `POST /worklogs` | 持有 `WORKLOG_SUBMIT_ANY` 且不限校区（默认管理员） | `WorklogRequest`，`customProjectTitle` 必填 | `WorklogEntity`（不关联需求） |
| `GET /worklogs` | A/M/C | 分页和筛选 | `PageData<WorklogEntity>` |
| `GET /worklogs/mine/availability` | 已登录 | 无 | 是否已登记可用学号（布尔值） |
| `GET /worklogs/mine` | 已登录并登记学号，审核视图另需 `WORKLOG_CONFIRM` | 工时筛选（§11.2） | `{ studentId, studentIdProblem, records, totals, projects }` |
| `PUT /worklogs/{id}?version=1` | 本人或 A | `WorklogRequest` | `WorklogEntity`，状态重置为 `DRAFT` |
| `POST /worklogs/{id}/submit` | 本人或 A | `{ version }` | `WorklogEntity` |
| `POST /worklogs/{id}/confirm` | A/M | `{ version }` | `WorklogEntity` |
| `POST /worklogs/{id}/reject` | A/M | `{ reason, version }` | `WorklogEntity` |
| `PUT /worklogs/{id}/correction` | 仅权限组 `ADMIN` | `CorrectionRequest` | `WorklogEntity`（可改状态、关联需求、自定义选题） |
| `DELETE /worklogs/{id}` | A/M/C | 无 | `data: null` |

创建/编辑请求：

```json
{
  "workDate": "2026-07-24",
  "memberContactId": "...",
  "shootingMinutes": 120,
  "retouchingMinutes": 60,
  "remark": "现场拍摄及基础调色",
  "status": "SUBMITTED",
  "customProjectTitle": "迎新晚会"
}
```

规则：

- `workDate` 不能晚于今天。
- 两类分钟均为 `0..1440`，且不能同时为 0。
- `remark` 最多 1000。
- `customProjectTitle` 选填，最多 200，去首尾空白，空串存为空。填了这条工时就算在这个自定义选题下（同名合并），按 `workDate` 计入清算期，不再算进需求所属选题；口径见下面「管理员更正」。`PUT /worklogs/{id}`（改草稿 / 被退回的）同样收这个字段，不传即清空。走 `POST /requests/{id}/worklogs` 时需求必填，校区、参与人、选题是否结束的校验不变。
- **不关联需求（`POST /worklogs`，V79）**：系统里没有这个选题、也就没有需求时用。`customProjectTitle` 必填；`memberContactId` 可以是**任意校区**的启用通讯录成员（停用成员 / 停用校区仍然拒绝）。只给持有 `WORKLOG_SUBMIT_ANY` 且不限校区的账号（默认管理员），其他账号 `403`：这类工时和链接申报的一样没有校区，校区范围账号看不到。之后改草稿（`PUT /worklogs/{id}`）同样从任意校区选人、不能清掉自定义选题；提交不查选题状态。管理员更正时，填了自定义选题的站内工时也可以 `clearRequest` 清掉需求，需求、链接、自定义选题至少要留一样。
- `memberContactId` 必须是需求校区的已启用通讯录成员；服务端把姓名/学号快照写入工时。
- C 必须是需求参与人；A 可代建。
- 创建时只有传 `DRAFT` 会保存为草稿，传其他任意工时枚举都会保存为 `SUBMITTED`。客户端只应发送 `DRAFT` 或 `SUBMITTED`。
- 编辑仅允许 `DRAFT`/`REJECTED`，并固定重置为 `DRAFT`、清空退回原因。版本号是 query 参数，不在请求体中。
- 提交仅允许 `DRAFT`/`REJECTED`。
- 确认/退回仅允许 `SUBMITTED`，并记录审核人和时间。
- 通过上传链接申报的工时（`shareLinkId` 非空）不能走 `PUT /worklogs/{id}` 和 `/submit`，返回 `409 RESOURCE_STATE_CONFLICT`：被退回的由申报人在上传页重新申报一条。确认、退回、删除照常。它们不属于任何校区，校区范围账号在列表里看不到，凭 id 操作返回 `403`。退回/确认通知发给开链接的成员。
- 在开放项目上传页申报的工时（`openProjectId` 非空）同理：不能走 `PUT /worklogs/{id}` 和 `/submit`（`409`），被退回的回上传页重新申报。确认、退回、删除照常，通知发给申报人本人。它们没有校区，校区范围账号看不到。
- 列表的 `source` 筛选：`IN_APP`（站内填报）、`SHARE_LINK`（上传链接申报）、`OPEN_PROJECT`（开放项目申报）；`projectId` 筛选同时匹配需求所属选题、链接所属选题和 `openProjectId`。
- C 只能编辑/提交自己的填报记录。M 是审核人，不能编辑他人记录。
- A/M 可删除任意状态；普通填报人只能删除自己的 `DRAFT`/`REJECTED`。

管理员更正（`PUT /worklogs/{id}/correction`）：

```json
{
  "memberName": "李四",
  "memberStudentId": "20260002",
  "workDate": "2026-07-24",
  "shootingMinutes": 90,
  "retouchingMinutes": 15,
  "remark": "补拍",
  "version": 3,
  "status": "CONFIRMED",
  "requestId": 128,
  "clearRequest": false,
  "customProjectTitle": "迎新晚会",
  "rejectReason": null
}
```

- 只给权限组 `ADMIN`（`hasRole('ADMIN')`，服务端再判一次），部长和其他持有工时权限的账号都是 `403`。
- 四种状态的工时都能改（含 `DRAFT`）。`status`、`requestId`、`customProjectTitle` 不传（`null`）就保持原样：
  - `status`：四种任选。改成 `CONFIRMED` / `REJECTED` 时审核人记为这位管理员、审核时间记现在，并在 `worklog_review_log` 补一行；改回 `SUBMITTED` / `DRAFT` 时清空审核人、审核时间和退回原因。状态不变时审核信息不动。改成 `REJECTED` 可带 `rejectReason`（最多 500），不带时记为「管理员修改为已退回」。
  - `requestId`：换成任意一条没删除的需求（不限校区、参与人、选题是否结束），不存在返回 `404`。站内填报的工时必须挂需求；链接申报的可以挂上一条，也可以用 `clearRequest: true` 清掉。
  - `customProjectTitle`：管理员手写的选题名（最多 200，去首尾空白），空串清掉。填了之后这条工时在成员核算、工时导出、清算单、工资计算、工时分析里都算在这个选题下（同名合并），按 `workDate` 落清算期，不再算进需求 / 链接所属的选题；`GET /worklogs?projectId=` 也不再把它算进原选题。
- 已确认的改完立即按新值计入统计和导出。
- 不看是否本人填报、所属选题是否已结束；站内填报和上传链接申报的都能改。
- 姓名学号直接写入，不对照通讯录。学号按链接申报同一套格式校验（NFKC 全角转半角、去首尾空白，去空白后为 2~64 位字母/数字/下划线/连字符），保存去首尾空白后的写法。其余校验与填报相同：日期不晚于今天、两类分钟 `0..1440` 且不同时为 0、说明最多 1000。
- 什么都没改时不写库、版本号不变。改了的字段（旧值 → 新值）写进审计日志详情 `changes`；填报账号不是管理员本人时收到一条 `WORKLOG_CORRECTED` 站内通知（说明只写"已修改"，原文在审计里）。

列表：

```text
GET /worklogs?page=1&pageSize=20
  &requestId=...
  &userId=...
  &status=SUBMITTED
  &from=2026-07-01
  &to=2026-07-31
```

C 的 `userId` 会被强制为本人。日期按 `workDate >= from AND workDate <= to`。默认按 `workDate` 倒序。

### 11.2 我的工时

`GET /worklogs/mine` 从当前账号的 `idp_sub` 读取统一认证中心登记的学号，按上传链接和开放项目使用的规则规范化。仅返回未删除的记录。客户端不能指定本人学号、填报账号或审核人。未关联认证中心、未登记学号或无法取得有效学号时，返回 `studentIdProblem` 和空的记录、汇总、选题，两个视图均不可用。缺少审核权限请求审核视图返回 403。

查询个人工时无需站内填报或开放项目上传权限。未分配权限组的已登录成员也能在完成首次改密和必需的两步验证后使用这两个 GET 接口。`GET /worklogs/mine/availability` 只返回是否有可用学号，供前端决定是否展示入口，不返回学号或工时明细。

| 查询参数 | 说明 |
| --- | --- |
| `page`、`pageSize` | 默认第 1 页，每页 20 条。每页可取 1～100 条。 |
| `scope` | 默认 `STUDENT`，按 `member_student_id` 匹配本人学号，含他人代填和外部上传链接。选 `REVIEWED` 仅查本人有过批准或退回操作的工时，遵守当前审核权限和校区范围。 |
| `reviewAction` | 仅限 `REVIEWED` 视图。可选 `CONFIRMED`（我批准过）或 `REJECTED`（我退回过），省略时两种都查。与当前 `status` 独立。 |
| `dateField`、`from`、`to` | 最近申报时间 `SUBMITTED_AT`（个人视图默认）、工作日期 `WORK_DATE` 或本人审核时间 `REVIEWED_AT`（仅审核视图，默认）。日期可省略，格式 `YYYY-MM-DD`，两端均含。审核时间与审核动作需命中同一次操作，按最近一次命中的时间排序。其他日期按所选时间排序，同一时间按工时 ID 倒序。按申报时间限定区间时不含从未提交的草稿。 |
| `keyword` | 姓名、学号、选题名、需求标题、说明的子串，最多 100 字，`%` 和 `_` 按字面匹配。 |
| `projectId` 或 `customProjectTitle` | 精确选择真实选题或自定义选题（最多 200 字）。同名的两类选题分开。 |
| `status` | 可选 `DRAFT`、`SUBMITTED`、`CONFIRMED`、`REJECTED`。 |

- `records` 为标准分页。每条包含工时 ID、`source`（`IN_APP`、`OPEN_PROJECT` 或 `SHARE_LINK`）、选题、需求、校区、工作人员快照、工作日期、拍摄与修图分钟数、说明、当前状态、最近申报时间 `submittedAt`、当前审核时间 `reviewedAt` 和当前退回原因 `rejectReason`。撤销上传链接后原工时仍显示所属选题。
- `history` 按时间顺序列出每次提交、确认和退回，以及提交时的时长、退回原因。`reviewedByMe` 表示当前有审核权限的用户本人执行的批准或退回。没有提交流水时 `submittedAt` 为空。记录和流水上的 `backfilled=true` 表示回填的近似时间。
- `totals` 按当前状态返回 `{ status, count, minutes }`。视图、审核动作、日期、关键词、选题筛选生效，状态和分页不影响各状态合计。重交或多次审核不重复计数。
- `projects` 只列当前视图中有记录的选题 `{ id, title }`，独立于其他筛选条件。自定义选题的 `id` 为空。

## 12. 统计、导出与批量下载

### 12.1 成员统计

`GET /statistics/members?from=2026-01-01&to=2026-12-31&projectId=...&campusId=...&userId=...`，A/M。

返回非分页数组：

```json
{
  "userId": "...",
  "studentId": "20260001",
  "displayName": "王同学",
  "campus": "南校区",
  "shootingMinutes": 1200,
  "retouchingMinutes": 600,
  "totalMinutes": 1800,
  "adoptedCount": 36
}
```

口径：

- 先选出状态为 `COMPLETED` 且 `completedAt` 落在 `[from, to + 1 day)` 的项目。
- 工时只统计这些项目需求中的 `CONFIRMED` 记录；这里不是按 `workDate` 直接筛选。
- 通过上传链接申报的工时（§19.2）没有需求，所属项目按那条链接所在的选题算，与站内填报的按同一个学号归并成一行；它们没有校区，传了 `campusId` 或由校区范围账号查看时不计入。工时导出同理。
- 采用按摄影师学号关联，统计这些已完成项目中的 `COUNT(DISTINCT photo_id)`。
- 有被引、却没有任何符合条件的已确认工时的摄影师也各占一行：工时为 0、`userId` 为 `null`，姓名取采用记录上的作者快照，校区取被引图片的校区。与工时导出的 `export_people` 同一口径。传了 `userId` 时这类行不出现。
- `campusId` 同时限制需求校区和照片校区；`userId` 限制工时填报账号。
- `from`/`to` 可空；空值相当于极宽时间范围。

### 12.2 统计总览

`GET /statistics/overview?from=2026-01-01&to=2026-12-31&projectId=...`，A/M。

```json
{
  "projects": 10,
  "requests": 30,
  "photos": 500,
  "adoptions": 120,
  "shootingMinutes": 10000,
  "retouchingMinutes": 8000
}
```

`projects`、`requests`、`photos`、`adoptions` 是当前数据库计数，只受 `projectId` 影响，不受 `from`/`to` 影响；其中照片只计 `AVAILABLE`，项目过滤按项目相册多对多关系。时间范围只通过成员统计口径影响两类工时分钟数。

### 12.3 创建导出任务

统计 XLSX：

`POST /statistics/members/export`，A/M。

```json
{
  "from": "2026-01-01",
  "to": "2026-12-31",
  "projectId": null,
  "campusId": null,
  "format": "XLSX"
}
```

工时 XLSX：

`POST /worklogs/export`，A/M。

```json
{
  "from": "2026-07-01",
  "to": "2026-07-31",
  "format": "XLSX"
}
```

工时导出要求 `from <= to`，日期均必填；统计导出的日期可空。工时导出的 `from`/`to` 是**选题结束时间**范围（两端日期都含）：工时和被引都只算所属选题已完成、且 `completed_at` 落在区间内的记录，选题没结束的工时不进表，与成员核算、清算单同一口径。`format` 字段必填，但当前实现始终生成 XLSX，客户端固定传 `XLSX`。

批量图片 ZIP：

`POST /photos/batch-download`，A/M/C。

```json
{
  "photoIds": ["...", "..."],
  "purpose": "公众号排版"
}
```

1～200 张，去重后必须全部存在且状态为 `AVAILABLE` 或 `ARCHIVED`。C 只能下载同时满足“本人上传”和“本人校区”的图片。`purpose` 当前可选且未参与后端逻辑。

三个接口都立即返回 `ExportJobEntity`：

```json
{
  "id": "01K...",
  "type": "PHOTO_BATCH",
  "status": "PENDING",
  "progress": 0,
  "createdBy": "...",
  "objectKey": null,
  "errorMessage": null,
  "expiresAt": null,
  "createdAt": "2026-07-24T10:00:00",
  "updatedAt": "2026-07-24T10:00:00"
}
```

类型为 `MEMBER_STATISTICS`、`WORKLOGS` 或 `PHOTO_BATCH`。

### 12.4 查询导出任务

`GET /export-jobs/{id}`，任务创建者或 A。

响应不是扁平 Job，而是：

```json
{
  "job": {
    "id": "01K...",
    "type": "PHOTO_BATCH",
    "status": "SUCCEEDED",
    "progress": 100,
    "createdBy": "...",
    "objectKey": "exports/01K....zip",
    "errorMessage": null,
    "expiresAt": "2026-07-25T10:00:00",
    "createdAt": "2026-07-24T10:00:00",
    "updatedAt": "2026-07-24T10:00:05"
  },
  "downloadUrl": "https://signed.example/...",
  "expiresAt": "2026-07-24T10:15:05Z"
}
```

当前实际状态迁移为：

```text
PENDING -> SUCCEEDED
PENDING -> FAILED
```

实现目前不会显式写入 `PROCESSING`，也不会把任务状态改成 `EXPIRED`。任务文件有效期默认为生成后 1 天；过期后 `job.status` 仍可能是 `SUCCEEDED`，但顶层 `downloadUrl` 和 `expiresAt` 为 `null`。顶层 `expiresAt` 是本次签名 URL 的约 15 分钟到期时间，和 `job.expiresAt` 不是同一个概念。

建议每秒轮询，成功后使用顶层 `downloadUrl`，失败时显示 `job.errorMessage`。ZIP 条目名为 `{photoId}-{storedFileName}`，路径分隔符会被清理并处理重名。

### 12.5 被引分析

`GET /statistics/adoption-analysis?from=2026-01-01&to=2026-06-30&basis=ADOPTED&projectId=...&campusId=...&studentId=...&granularity=AUTO`，需要 `STATISTICS_DOWNLOAD`。

- `from`、`to` 必填，两端都含，最长三年。
- `basis`：`ADOPTED`（默认）按被引时间 `adoptedAt` 落在 `[from, to + 1 day)` 取；`PROJECT_COMPLETED` 按选题 `completedAt` 落在同一区间、且选题为 `COMPLETED` 取，与 §12.1 的被引侧同一口径——带上 `studentId` 时 `summary.photoCount` 等于成员统计那一行的 `adoptedCount`。
- `projectId` / `campusId` / `studentId` 可空，用来收窄；校区按图片的校区。摄影师按被引时的学号快照（`adoption.photographer_student_id`），与成员统计一致。
- 校区范围账号只看图片在授权校区的被引，授权校区为空时结果为空；传了无权的 `campusId` 返回 403。
- `granularity`：`AUTO` / `DAY` / `WEEK` / `MONTH`，跨度太长时自动放粗。走势、星期分布始终按被引时间分组；`PROJECT_COMPLETED` 口径下走势的横轴从最早一次被引画到最晚一次。
- 命中超过 50000 条返回 400，请缩小范围；`rows` 最多带回最新 500 条，`rowsTruncated` 表示是否截断。

```json
{
  "basis": "ADOPTED",
  "summary": { "adoptionCount": 170, "photoCount": 157, "projectCount": 10, "photographerCount": 8,
               "reusedPhotoCount": 13, "activeDays": 110 },
  "trend": [{ "key": "2026-03-02", "label": "2026-03-02 起一周", "adoptionCount": 5, "photoCount": 5,
              "projectCount": 2, "photographerCount": 3 }],
  "granularity": "WEEK",
  "weekdays": [], "lags": [], "campuses": [],
  "projects": [{ "projectId": "...", "title": "校运会", "status": "COMPLETED", "completedAt": "...",
                 "adoptionCount": 19, "photoCount": 19, "photographerCount": 4,
                 "firstAdoptedAt": "...", "lastAdoptedAt": "..." }],
  "photographers": [{ "studentId": "2023001", "name": "张三", "adoptionCount": 19, "photoCount": 19,
                      "projectCount": 2, "campus": "南校区、西校区" }],
  "rows": [{ "adoptionId": "...", "adoptedAt": "...", "projectId": "...", "projectTitle": "...",
             "projectStatus": "COMPLETED", "projectCompletedAt": "...", "photoId": "...", "photoTitle": "IMG_1.jpg",
             "takenAt": "...", "campusId": "...", "campusName": "...", "photographerStudentId": "...",
             "photographerName": "...", "adoptedByName": "...", "remark": null }],
  "rowsTruncated": false
}
```

`adoptionCount` 是被引次数（adoption 行数，一张图被几个选题引用算几次），`photoCount` 是按图片去重的被引张数；`reusedPhotoCount` 是被两个及以上选题引用的图片数。`lags` 是从拍摄到被引的间隔分布（当天 / 1~3 天 / 4~7 天 / 8~30 天 / 31~90 天 / 90 天以上，按自然日）。

`GET /statistics/adoption-analysis/options?from=...&to=...&basis=...` 返回 `{ projects, campuses, photographers }` 三组 `{ value, label }` 下拉候选，与分析共用可见范围。

### 12.6 清算单（站内信 / 邮件 / PDF）

给成员发清算单：每人一份，列出清算时间内本人参与的选题（每个选题上传了多少张图）、全部工时（含每次申报时间、每次退回原因和审核记录）与被引明细（图片可点开详情页）。可以发站内信、发邮件，或两种都发；也可以在前端导出 PDF。发信邮箱读自 `.env` 的 `SMTP_*`（见 README「清算单」），只发站内信不需要配置邮箱。

**收件人与匹配规则**：收件人是系统账号（`app_user`）。工时按 `worklog.member_name`、被引按 `adoption.photographer_name`、参与的选题按 `photo.photographer_name` 与账号姓名（去首尾空白）完全相等来取。两个在用账号同名时无法区分，这类账号不能收（`sameNameCount > 0`）。只发邮件时还要有邮箱；两种都发时没邮箱的人只收站内信。**按所属选题的结束时间清算**：工时和被引只取所属选题 `status=COMPLETED` 且 `completed_at` 落在 `[from, to + 1 day)` 的记录，选题没结束的不出现；工时列出待审核 / 已确认 / 已退回（不含草稿），合计以已确认为准。参与的选题分两组：已结束（期内结束的选题，本人的图全算，计入 `projectCount` / `uploadedPhotos`）和未结束（截至期末仍进行中或期末后才结束的选题，算期末前上传的图，计入 `ongoingProjectCount` / `ongoingPhotos`，只列出不计入）；取消的选题不列。只算传完的图（`PROCESSING / AVAILABLE / ARCHIVED`）。图片属于的选题有两种：来源选题（`photo.project_id`，为空时取所属需求的选题，按上传时间算）和后来添加进去的选题相册（`photo_project` 里来源选题以外的行：从图库添加、从别的选题复制 / 移动，按添加时间算，V73 起记下添加人 `added_by`）。每个选题按上传方式拆开（`UploadChannel`）：添加进选题的为 `ALBUM_ADDED`（「X 从图库 / 其他选题添加进选题」，V73 之前添加的不知道是谁）；其余按 `share_link_id` 非空为上传链接（`SHARE_LINK`），`uploaded_by` 是收件人本人为本人上传（`SELF`），否则挂需求的为他人代传（`REQUEST_PROXY`）、不挂需求的为他人直接传到选题（`PROJECT_ADDED`）。范围最长三年。

除模板接口外都要 `SETTLEMENT_MAIL_SEND`（V71 默认给管理员组、部长组），且校区范围的账号即使有这条权限也返回 403（清算单汇总全部校区）。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/settlement-mails/status` | `{ configured, fromAddress, activeBatchId, siteUrlConfigured }`；`activeBatchId` 为正在发送的批次 |
| GET | `/settlement-mails/recipients?from=&to=` | 全部在用账号及期内概况：`userId, username, displayName, email, campus, groupName, worklogCount, confirmedMinutes, pendingCount, rejectedCount, adoptedPhotos, adoptionCount, sameNameCount, uploadedPhotos, projectCount, ongoingPhotos, ongoingProjectCount` |
| POST | `/settlement-mails/preview` | `{ userId, from, to, subject?, html? }` → `{ subject, html }`；只读、不审计。前端导出 PDF 用的也是它。带 `subject` / `html`（未保存的模板）只给管理员 |
| POST | `/settlement-mails/batches` | `{ from, to, userIds, sendEmail, sendInbox }`（最多 500 人）建批次并在后台发送，立即返回批次；审计「发送清算单」。两个开关都不带时按只发邮件处理（兼容旧请求），都为 false 返回 400 |
| GET | `/settlement-mails/batches?limit=20` | 最近的批次（不含明细），带 `sendEmail / sendInbox` |
| GET | `/settlement-mails/batches/{id}` | 批次及每人的投递：`status` 为整行状态 `PENDING / SENDING / SENT / FAILED`（所选渠道全部成功才是 SENT）；`emailStatus` / `inboxStatus` 为各渠道结果 `PENDING / SENT / FAILED`（邮件另有 `SKIPPED`：没有邮箱），`null` 表示这次没发这一种；`statementId` 为站内信里那份清算单；失败带 `errorMessage`（两种都发时注明是哪一种） |
| GET | `/settlement-statements/{id}` | 站内信里的清算单（发送那一刻的快照）：`{ id, userId, recipientName, from, to, subject, html, createdByName, createdAt }`。收件人本人，或有 `SETTLEMENT_MAIL_SEND` 的全局账号能看，其他人一律 404 |
| GET | `/settlement-mails/template` | 管理员。`{ template: { subject, html, customized, updatedAt, updatedByName, version }, defaultSubject, defaultHtml, variables }` |
| PUT | `/settlement-mails/template` | 管理员，需再验证。`{ subject, html, version }`，`version` 为打开时看到的版本（内置模板为 0），不一致返回 409 |
| DELETE | `/settlement-mails/template` | 管理员，需再验证。恢复内置模板 |
| POST | `/settlement-mails/template/test` | 管理员。同 preview 的请求体，把所选成员的清算单发一封到自己的邮箱，返回 `{ email }` |

**站内信**：每人一条消息中心通知（`eventType = SETTLEMENT_STATEMENT`，正文是摘要，`actionUrl = /settlements/{statementId}`），绑定了企业微信的照常推送。完整清算单存在 `settlement_statement`（V72），和通知在同一个事务里写入；图标存成 `cid:brand-logo`，读取时换成当前图标。前端在 `#/settlements/{id}` 显示，可下载 PDF。

**并发**：全站同一时刻只有一个批次在发（`settlement_mail_batch.active_slot` 唯一索引），后发起的返回 409「X 发起的一批清算单正在发送」。每个收件人先把投递行从 PENDING 条件更新为 SENDING 才发（先站内信、后邮件），计数在库里累加；同时发信的连接数和每封邮件的间隔由 `SMTP_CONCURRENCY` / `SMTP_SEND_INTERVAL` 控制，只发站内信时不等。进程重启时 RUNNING 的批次会接着发：SENDING 的那几个人记为失败（无法确认邮件是否送达），PENDING 的照常发出。

收件人不满足条件（同名、已停用；只发邮件时无邮箱）时整批返回 400 并列出是谁；要发邮件但邮件服务未配置返回 409。

**模板变量**：`{{name}}` 引用变量，`{{#name}}…{{/name}}` 只在变量非空时保留。普通变量 HTML 转义后填入，`logo`、`summaryCards`、`projectTable`、`worklogTable`、`adoptionTable` 是系统生成的 HTML 片段，原样填入。站内信和预览 / PDF 里的图片、选题链接用站内路径 `/#/photos/{id}`、`/#/projects/{id}`；邮件里只有配置了 `SMTP_SITE_BASE_URL` 才有链接（绝对地址），否则只显示文字。站内信里 `{{siteUrl}}` 为空（「登录查看」按钮不显示）。完整清单见 `GET /settlement-mails/template` 的 `variables`。品牌图标以内嵌附件（`cid:brand-logo`）发送；内置图标用预先渲染的 PNG，因为多数邮件客户端不显示 SVG。

### 12.7 工资计算

统计面板「工资计算」页签。**按选题结算**：只算选题结束时间（`status=COMPLETED` 且 `completed_at` 落在 `[from, to + 1 day)`）在范围内的选题，与成员核算、清算单同一口径。每个选题里每位有记录的成员一行，工资按**计算时给的公式**算（V74 起；默认公式就是第一版的固定规则）：

```
max(工时 * 20, 被引张数 * 10)
```

**公式字段**（中文名和英文别名都认，英文不分大小写）：

| 字段 | 别名 | 含义 |
|---|---|---|
| `工时` | `totalHours` | 已确认工时（拍摄 + 修图），小时，分钟 ÷ 60 不取整 |
| `拍摄时长` / `修图时长` | `shootingHours` / `retouchingHours` | 已确认工时里的拍摄 / 修图，小时 |
| `被引张数` | `adoptedPhotos` | 这个选题里被引用、拍摄者是他的图片张数 |
| `上传张数` | `uploadedPhotos` | 进入这个选题、拍摄者是他的图片张数（上传或添加进来的，口径同清算单「参与的选题」） |
| `工时条数` | `worklogCount` | 已确认工时条数 |
| `待审核时长` / `待审核条数` | `pendingHours` / `pendingCount` | 还在待审核的工时（默认公式不用） |

**运算与函数**：`+ - * /`、括号、比较 `> < >= <= == !=`（成立为 1、不成立为 0）；函数 `max(a, b, …)`、`min(a, b, …)`、`round(x)` / `round(x, 位数)`（四舍五入，位数 0～6 的整数常量）、`floor(x)`、`ceil(x)`、`abs(x)`、`if(条件, 成立时, 不成立时)`（只算选中的那一支）；函数也认中文名（最大、最小、四舍五入、向下取整、向上取整、绝对值、如果）。全角括号、逗号和 `×`、`÷` 按半角处理。公式最长 500 字符。结果小于 0 按 0 计，四舍五入到分；某一行算不下去（例如除以 0）整次计算返回 400 并指出是哪个选题、哪个人。公式只在后端解析（`SalaryFormula`，不经过脚本引擎）。

- 「有记录」= 这个选题里有他的已确认或待审核工时，或有被引图片；只有上传、没有工时也没被引的人不列。
- 成员按学号归并（`member_student_id` / `photographer_student_id`），没有学号的老记录按姓名归并；`memberKey` 是 `id:<学号>` 或 `name:<姓名>`。

计算结果是**快照**（`salary_calculation` / `salary_calculation_line`），连同公式；之后工时再审核、被引再取消都不改它，要新结果就再算一次。明细里每行的 `process`（计算过程，例如 `max(4.5 × 20, 5 × 10) = 90.00`）是查看时用快照里的公式和数值现渲染的，不落库。V73 的老计算回填了等价公式。

**按选题设置公式**（V84）：一次计算有一条**统一公式**（`formula`），另可给个别选题单独设置公式（`projectFormulas`，按选题分组键 `p:<id>` / `c:<自定义选题名>`）。没有单独设置的选题按统一公式算；单独公式留空或与统一公式相同视为沿用统一公式；不在本期的分组键忽略；单独公式写错返回 400 并指出是哪个选题。单独公式存在该选题各行的 `salary_calculation_line.formula`（NULL = 统一公式，V84 之前的计算全为 NULL，照旧显示）。前端「各选题的工资公式」支持搜索、勾选（含「全选筛选结果」，勾选跨搜索保留）、批量修改所选选题、单独修改、一键应用到全部选题（统一公式改为该公式并清除所有单独设置）。

全部接口要 `SALARY_CALCULATE`（V73 默认给管理员组、部长组），校区范围的账号即使有这条权限也返回 403。范围最长三年。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/salary-calculations?limit=50` | 计算记录（新的在前，不含已删除）：`id, from, to, formula, projectCount, memberCount, lineCount, totalAmount, pendingWorklogCount, createdByName, createdAt` |
| GET | `/salary-calculations/formula` | 公式编辑器参考：`{ defaultFormula, lastFormula, variables: [{ name, alias, description, sample }], functions: [{ name, chineseName, signature, description }] }`；`lastFormula` 是最近一次计算用的公式 |
| POST | `/salary-calculations/formula/check` | `{ formula }` → `{ valid, error, position, formula, variables, sampleSalary, sampleProcess }`。只读、不审计。写错时 `valid=false`，`position` 是出错字符下标（从 0 数）；写对时用各字段的示例值试算一次（试算除以 0 时 `valid` 仍为 true，原因在 `error`） |
| GET | `/salary-calculations/projects?from=&to=` | 计算前挑公式用：本期会结算的选题（与计算同一口径、同一顺序），每项 `key, projectId, projectTitle, completedAt, memberCount, confirmedMinutes, adoptedPhotos, pendingWorklogCount`；自定义选题 `projectId` / `completedAt` 为空。只读 |
| POST | `/salary-calculations` | `{ from, to, formula?, projectFormulas?: [{ key, formula }] }`（V84：`projectFormulas` 最多 2000 项，`key` 不能为空）。计算并保存（`formula` 为空用默认公式，写错返回 400），返回同上的概况；审计「计算工资」 |
| GET | `/salary-calculations/{id}` | 明细 `{ calculation, projects, members }`。`projects` 按选题结束时间排，每组 `projectId, projectTitle, completedAt, confirmedMinutes, adoptedPhotos, uploadedPhotos, salaryAmount, pendingWorklogCount, lines`；`lines` 每行 `memberKey, studentId, memberName, campus, shootingMinutes, retouchingMinutes, confirmedWorklogCount, pendingWorklogCount, pendingMinutes, adoptedPhotos, uploadedPhotos, salaryAmount, process`（组内应发高的在前）。`members` 是按成员跨选题的合计 `shootingMinutes, retouchingMinutes, adoptedPhotos, uploadedPhotos, salaryAmount, …`（应发高的在前） |
| GET | `/salary-calculations/{id}/export` | 下载 XLSX（审计「导出工资明细」）：第一张 sheet「汇总」按成员合计，之后每个选题一张 sheet（名为「序号 选题标题」，去掉 Excel 不认的字符、截到 31 个字符），列出参与的摄影师的拍摄 / 修图 / 已确认工时、被引张数、上传张数、待审核条数、计算过程和应发工资，末行合计；表头写着这次用的公式。数值写数值不写公式 |
| DELETE | `/salary-calculations/{id}` | 软删除，之后列表、明细、导出都看不到；审计「删除工资计算」 |

**清算单预留字段**（V73，暂不写入）：`settlement_mail_batch.salary_calculation_id`、`settlement_statement.salary_calculation_id` / `salary_amount`，用于以后在清算单里附上对应那次工资计算的应发金额。

### 12.8 公共邮件版式与工时邮件内容

以下路径相对于 `/api/v1`，仅管理员可用。`kind` 为 `WORKLOG_SUBMITTED`（上传链接工时申报回执）或 `WORKLOG_APPROVED`（审核通过通知）。清算单内容仍使用 §12.6 的接口。

| 方法 | 路径 | 请求与行为 |
|---|---|---|
| GET、PUT、DELETE | `/mail-templates/layout` | 读取、用 `{ html, version }` 保存、或恢复默认公共版式。版式需要保留 `{{content}}` |
| GET、PUT、DELETE | `/mail-templates/worklog/{kind}` | 读取、用 `{ subject, html, version }` 保存、或恢复该类邮件的默认内容 |
| POST | `/mail-templates/worklog/{kind}/preview` | 用示例数据返回 `{ subject, html }`。请求可选 `{ subject, html, layout }` 临时覆盖已保存的设置 |
| POST | `/mail-templates/worklog/{kind}/test` | 请求同预览。发送到当前管理员绑定的邮箱并返回 `{ email }` |

读取、保存、恢复接口返回 `{ template, defaultSubject, defaultHtml, variables }`；保存使用读取到的版本号做并发保护，保存和恢复需要敏感操作再验证。工时邮件按事务提交后异步发送，仅向姓名唯一匹配的启用且绑定邮箱的账号投递；工时接口返回成功不代表邮件已送达。

## 13. 站内通知、管理消息与邮件日志

### 13.1 当前用户通知

| 方法与路径 | 权限 | 请求/查询 | 返回 |
| --- | --- | --- | --- |
| `GET /notifications` | A/M/C | `unreadOnly=false` | 当前用户最近 50 条 `UserNotificationEntity[]` |
| `GET /notifications/{id}` | 所有登录用户 | — | 仅本人通知 |
| `GET /notifications/unread-count` | 所有登录用户 | — | `{ count }` |
| `POST /notifications/{id}/read` | 所有登录用户 | 无 | 标为已读，幂等 |
| `POST /notifications/read-all` | 所有登录用户 | 无 | 全部标为已读 |
| `POST /notifications/messages` | A/M | `SendMessageRequest` | `{ recipientCount }` |

通知结构：

```json
{
  "id": "...",
  "userId": "...",
  "eventType": "REQUEST_PUBLISHED",
  "title": "新的图片需求",
  "content": "纯文本摘要",
  "actionUrl": "/requests",
  "senderId": null,
  "contentHtml": null,
  "readAt": null,
  "createdAt": "2026-07-24T10:00:00"
}
```

列表不是分页接口，固定最多 50 条。系统通知通常只有 `content`；人工管理消息可有 `contentHtml`。

### 13.2 广播与定向消息

`POST /notifications/messages`

广播：

```json
{
  "broadcast": true,
  "targetUserId": null,
  "title": "本周工作提醒",
  "contentHtml": "<p>请及时提交工时。</p>"
}
```

定向：

```json
{
  "broadcast": false,
  "targetUserId": "...",
  "title": "补充材料提醒",
  "contentHtml": "<p>请补充原图。</p>"
}
```

标题最多 100，HTML 最多 20000。定向发送必须提供已启用用户。广播发给所有已启用用户，包括发送者本人。

消息除写入站内信外，还会推送到收件人的企业微信（见 13.4）；未绑定企业微信的收件人只有站内信。企业微信消息不支持图片，正文里的消息图片显示为占位，跳转链接指向该条站内消息。

服务端会清理 HTML，只保留受控的基础格式以及 `p`、`div`、`h1`～`h3`、`img` 等；图片 `src` 只允许 `/api/v1/notifications/images/{26位PublicId}`。客户端必须把服务端清理后的 `contentHtml` 当成最终内容。

### 13.3 消息图片

上传：`POST /notifications/images`，A/M，`multipart/form-data`，字段名 `file`。

```json
{ "url": "/api/v1/notifications/images/01K..." }
```

只支持 JPEG、PNG、WebP，最大 5 MiB，同时校验声明 MIME 与文件魔数。

读取：`GET /notifications/images/{id}`，A/M/C，返回图片二进制，`Cache-Control: private, max-age=7 days`。

### 13.4 通知投递日志

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `GET /notification-logs?status=FAILED&userId=...` | A | 最近 200 条，非分页 |
| `POST /notification-logs/{id}/retry` | A | 重置重试计数并立即投递 |

日志字段：`id`、`userId`、`channel`、`recipient`、`email`、`eventType`、`actionPath`、`status`、`retryCount`、`lastError`、`payloadJson`、`createdAt`、`updatedAt`。`actionPath` 是消息里跳转链接指向的站内路径（管理消息指向消息本身），V39 之前的记录为空，投递时兜底跳站内信列表。状态会出现 `PENDING`、`RETRYING`、`SENT`、`FAILED`。`payloadJson` 是服务端内部载荷，客户端只应展示，不应解析或回传。

`channel` 为 `WECOM` 时 `recipient` 是企业微信 UserID，这是当前唯一会新增的通道；`EMAIL` 只出现在 V38 之前的历史记录里，`recipient` 与 `email` 都是收件邮箱。未绑定企业微信的成员只有站内信，不会产生投递记录。

系统通知和管理消息（广播、定向）都会产生投递记录。广播是**每个绑定了企业微信的收件人一条记录、一次调用**，未绑定的收件人只有站内信。

外发失败不会回滚站内通知或主业务。自动重试最多 3 次，最终失败会创建 `NOTIFICATION_DELIVERY_FAILED` 管理员告警。

## 14. Markdown 说明图片

项目和需求说明是受控 Markdown，后端只保存文本；前端建议使用 GFM 渲染并禁止任意 HTML。

上传：`POST /description-images`，需要 `PROJECT_CREATE`、`REQUEST_CREATE`、`FEATURED_MANAGE` 或 `SURVEY_CREATE` 之一，`multipart/form-data`，字段名 `file`。

```json
{ "url": "/api/v1/description-images/01K..." }
```

只支持 JPEG、PNG、WebP，最大 5 MiB，同时校验文件魔数。把响应 URL 原样插入 Markdown：

```md
![现场参考图](/api/v1/description-images/01K...)
```

读取：`GET /description-images/{id}`，返回二进制并使用私有 7 天缓存。权限：

- A/M 可读取所有说明图片。
- 上传者可读取自己上传的图片。
- C 只有在图片被其可见的项目或已参与的非草稿需求说明引用时可读取。
- 问卷简介里的图片：发放对象在问卷发布后可读取；持有 `SURVEY_CREATE` 或 `SURVEY_RESULT_VIEW` 的人都可读取。

当前没有删除接口、引用计数或自动垃圾回收。客户端不要构造外部图片 URL；现有 Markdown 渲染策略只支持站内说明图片。

## 15. 品牌设置

### 15.1 基础品牌

`GET /branding`，公开。

```json
{
  "title": "PhotoLib",
  "iconType": "builtin",
  "builtinIcon": "camera",
  "customIconUrl": null,
  "slogan": "摄影工作站",
  "displayIconType": "builtin",
  "displayIconUrl": null,
  "nextIconRefreshAt": "2026-07-25T00:00:00+08:00",
  "loginHeadline": "让每一次快门，
都抵达它该去的地方。",
  "loginSubheadline": "从拍摄需求到图片采纳，把散落的协作收进一条清晰的工作流。",
  "loginHighlights": ["项目协作", "素材管理", "贡献统计"],
  "loginNotice": "首次登录后，系统会引导你修改初始密码",
  "footerText": "© 2026 校园摄影部",
  "footerLinks": [{ "label": "使用指南", "url": "#/docs" }],
  "placeholderImageUrls": ["/api/v1/branding/placeholder-images/1/image?v=..."]
}
```

`iconType` 是持久配置；`displayIconType`/`displayIconUrl` 已考虑当天定时图标，是客户端当前应展示的图标。`customIconUrl` 和 `displayIconUrl` 是以 `/api/v1` 开头的站内路径。

更新：`PUT /branding`，A。

```json
{
  "title": "校园摄影部",
  "iconType": "builtin",
  "builtinIcon": "camera",
  "slogan": "摄影工作站"
}
```

标题最多 40，Slogan 最多 80，均非空。内置图标为：`camera`、`aperture`、`picture`、`bulb`、`star`。选择 `custom` 前必须已经上传自定义图标。

上传自定义图标：`POST /branding/icon`，A，`multipart/form-data` 字段 `file`。只支持 PNG/JPEG，最大 512 KiB，宽高均不超过 1024；上传成功后自动把 `iconType` 切为 `custom`。

读取自定义图标：`GET /branding/icon`，公开，返回二进制；不存在时返回裸 `404`。

### 15.2 登录页文案与全站页脚

`PUT /branding/site`，A。和 `PUT /branding` 分开：两块在后台是两张表单，
合成一个请求体会逼着任何一块的保存都回传另一块的当前值，少传一个字段就是一次静默清空。

```json
{
  "loginHeadline": "让每一次快门，
都抵达它该去的地方。",
  "loginSubheadline": "从拍摄需求到图片采纳，把散落的协作收进一条清晰的工作流。",
  "loginHighlights": ["项目协作", "素材管理", "贡献统计"],
  "loginNotice": "首次登录后，系统会引导你修改初始密码",
  "footerText": "© 2026 校园摄影部",
  "footerLinks": [{ "label": "使用指南", "url": "#/docs" }]
}
```

- 长度上限：`loginHeadline` 120、`loginSubheadline` 200、`loginNotice` 200、`footerText` 300；
  关键词最多 6 个、每个最多 12 字；页脚链接最多 6 条，名称 20、地址 200。
- 文本首尾空白会被去掉，换行保留（前端按 `white-space: pre-line` 渲染）。
- 页脚链接地址只接受 `http://`、`https://`、`mailto:` 或站内的 `#/` 开头；
  其余（包括 `javascript:`）一律拒绝——页脚挂在每个页面上，伪协议就是存储型 XSS。
- 空字符串和空数组表示"这一项没配"，对应区块在前端整块不渲染。
- 返回体与 `GET /branding` 相同。

### 15.3 缺图占位图

图片没有预览地址、预览地址取不回来（对象存储故障、签名过期）或图片已被软删除时，
前端从这些图片里任取一张展示；一张都没配就沿用内置的灰底占位。

| 方法与路径 | 权限 | 返回 |
| --- | --- | --- |
| `GET /branding/placeholder-images` | A | `PlaceholderImageView[]` |
| `POST /branding/placeholder-images` | A | `multipart/form-data`，重复的 `files` part；返回新数组 |
| `DELETE /branding/placeholder-images/{id}` | A | 删除后的数组 |
| `GET /branding/placeholder-images/{id}/image` | 公开 | 图片二进制 |

```json
{
  "id": "1",
  "fileName": "gray-card.png",
  "imageUrl": "/api/v1/branding/placeholder-images/1/image?v=..."
}
```

只支持 PNG/JPEG，单张最大 3 MiB、宽高均不超过 4096，最多保存 12 张；
图片会重新编码后入库（丢掉尾部附加数据）。一批里只要有一张不合格，整批都不落库。
所有地址也会挂在 `GET /branding` 的 `placeholderImageUrls` 上，页面只需读一次品牌接口。

### 15.4 定时品牌图标

| 方法与路径 | 权限 | 返回 |
| --- | --- | --- |
| `GET /branding/scheduled-icons` | A | `ScheduledIconView[]` |
| `PUT /branding/scheduled-icons` | A | 全量替换并返回新数组 |
| `GET /branding/scheduled-icons/{id}/icon` | 公开 | 图片二进制 |

视图结构：

```json
{
  "id": "...",
  "cronExpression": "0 0 0 1 10 *",
  "iconUrl": "/api/v1/branding/scheduled-icons/.../icon?v=..."
}
```

替换接口使用 multipart：

- `rules`：`application/json` 的规则数组。
- `files`：0～20 个重复文件 part。
- 新规则 `id=null` 且必须提供 `fileIndex`。
- 保留旧图的规则传旧 `id`，可不传 `fileIndex`。
- `fileIndex` 是 `files` 数组的零基索引，每个文件只能引用一次。
- 未出现在新数组的旧规则会删除；传空数组会清空全部规则。

浏览器示例：

```ts
const form = new FormData()
form.append('rules', new Blob([JSON.stringify([
  { id: null, cronExpression: '0 0 0 1 10 *', fileIndex: 0 },
])], { type: 'application/json' }))
form.append('files', iconFile)
await http.put('/branding/scheduled-icons', form)
```

Cron 使用 Spring 六字段表达式，最长 128。最多 20 条；服务端会检查不同规则未来日期冲突。图标限制与普通品牌图标相同。

## 16. 管理员告警、审计与基础选项

### 16.1 管理员告警

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `GET /admin-alerts?resolved=false` | A | 最多 500 条，按创建时间倒序 |
| `POST /admin-alerts/{id}/resolve` | A | 标记已处理；不存在的 ID 也返回成功 |

结构：

```json
{
  "id": "...",
  "type": "NOTIFICATION_DELIVERY_FAILED",
  "message": "通知连续投递失败：...",
  "resourceType": "NOTIFICATION",
  "resourceId": "...",
  "resolved": false,
  "createdAt": "2026-07-24T10:00:00",
  "resolvedAt": null,
  "resolvedBy": null
}
```

### 16.2 审计日志

`GET /audit-logs`，A。

查询参数：

```text
operatorId? action? resourceType? keyword? from? to? page=1 pageSize=20
```

- `action` 实际为 HTTP 方法：`POST`、`PUT`、`PATCH`、`DELETE`。
- `resourceType` 是路径 `/api/v1/` 后第一段的大写形式，例如 `PHOTOS`、`REQUESTS`。
- `keyword` 匹配操作者用户名/姓名、资源 ID、请求 ID 和 IP。
- `from`/`to` 为日期，`to` 包含全天。
- `page` 小于 1 会夹到 1，`pageSize` 会夹在 1～100。

返回 `PageData<AuditLogView>`：

```json
{
  "id": "...",
  "operatorId": "...",
  "operatorUsername": "admin",
  "operatorDisplayName": "系统管理员",
  "action": "POST",
  "resourceType": "PHOTOS",
  "resourceId": "...",
  "requestId": "...",
  "detailJson": "{\"path\":\"/api/v1/photos/...\",\"status\":200}",
  "ipAddress": "127.0.0.1",
  "createdAt": "2026-07-24T10:00:00"
}
```

导出：`GET /audit-logs/export`，A。查询筛选与列表相同，不含分页。响应为带 UTF-8 BOM 的 `text/csv`，所有字段双引号转义，最大 100,000 条。客户端必须以 Blob/文件方式处理，不要按统一 JSON 信封解析。服务端边查边写，响应不带 `Content-Length`；导出中途出错时连接直接断开、文件不完整，不会再改成 JSON 错误体。

审计当前只记录写操作，登录和刷新被排除；日志写入失败不会让主业务失败。

### 16.3 基础选项

`GET /metadata/options`，A/M/C。

```json
{
  "roles": ["ADMIN", "MINISTER", "CAMPUS_MANAGER"],
  "projectStatuses": ["DRAFT", "ACTIVE", "COMPLETED", "CANCELLED"],
  "requestStatuses": ["DRAFT", "PUBLISHED", "ACCEPTED", "SUBMITTED", "COMPLETED", "CANCELLED"],
  "photoStatuses": ["UPLOADING", "PROCESSING", "AVAILABLE", "ARCHIVED", "DELETED"],
  "worklogStatuses": ["DRAFT", "SUBMITTED", "CONFIRMED", "REJECTED"],
  "allowedImageTypes": ["image/jpeg", "image/png"],
  "singleImageMaxBytes": 104857600,
  "batchImageMaxCount": 100,
  "zipMaxBytes": 1500000000,
  "batchDownloadMaxCount": 200
}
```

客户端可用它生成筛选选项和上传限制（上传限额为管理员设的当前值，完整列表见 16.5），但角色对应的中文标签仍由客户端本地化。

### 16.4 数据库备份与回滚

仅 A。这组接口刻意不对应任何权限码，因此不会出现在权限面板，也无法授予自定义权限组；后端按"系统管理员"直接判定。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/database-backups` | 立即发起一次手动备份，异步执行 |
| POST | `/database-backups/upload` | 导入管理员上传的备份文件（multipart，字段名 `file`），同步校验后入库 |
| GET | `/database-backups?page&pageSize` | 备份列表，按开始时间倒序 |
| GET | `/database-backups/{id}` | 单条备份 |
| GET | `/database-backups/{id}/download` | 取备份文件的短期签名下载地址 |
| POST | `/database-backups/{id}/restore` | 回滚到该备份，异步执行 |
| GET | `/database-restores?page&pageSize` | 回滚记录列表 |
| GET | `/database-restores/{id}` | 单条回滚记录 |

备份实体：

```json
{
  "id": "01J8Z...",
  "type": "SCHEDULED",
  "status": "SUCCEEDED",
  "sizeBytes": 2906,
  "sha256": "…64 位小写…",
  "tableCount": 36,
  "rowCount": 65,
  "schemaVersion": "33",
  "errorMessage": null,
  "createdBy": null,
  "createdByName": null,
  "startedAt": "2026-08-27T00:00:00",
  "finishedAt": "2026-08-27T00:00:03",
  "downloadable": true,
  "restorable": true
}
```

- `type`：`SCHEDULED`（每天凌晨 0 点自动）、`MANUAL`（管理员手动）、`PRE_RESTORE`（回滚前自动生成的兜底备份）、`UPLOADED`（管理员上传导入）。`UPLOADED` 会额外返回 `sourceFileName`（原始文件名）。
- `status`：`RUNNING`、`SUCCEEDED`、`FAILED`、`EXPIRED`（超过保留期，文件已删除，记录保留）。
- `restorable` 为 `false` 时不要展示回滚入口：备份只含数据不含表结构，`schemaVersion` 与当前库不一致时不能回滚。
- `POST` 两个接口都立刻返回 `RUNNING` 记录，实际执行是异步的；客户端应轮询列表或单条记录直到状态不再是 `RUNNING`。已有任务在执行时再次发起会返回 `409 RESOURCE_STATE_CONFLICT`。
- 回滚会先自动生成一份 `PRE_RESTORE` 备份并记录在 `safetyBackupId` 上，再用目标备份整体替换数据库；备份文件的大小和 SHA-256 校验不通过时会中止，不会改动数据。
- 回滚只替换业务数据，不会删除对象存储中的图片文件；但数据库中已不存在的图片记录将无法再访问。回滚后所有会话可能失效，客户端应能正常走 401 → refresh → 登录页链路。
- 下载响应是 `{ "url": "...", "fileName": "...", "expiresAt": "..." }`，`url` 是短期签名地址，直接跳转下载，不要加 Bearer 头。
- **导入备份文件**：`POST /database-backups/upload` 是 `multipart/form-data`，字段名固定为 `file`，只接受本系统导出的 `.jsonl.gz`。该接口**同步**完成校验和入库，成功返回一条 `status=SUCCEEDED` 的 `UPLOADED` 备份，随后按普通备份调用 `/restore` 回滚；导入本身不会改动数据库。校验不通过时不会留下任何记录，按错误码区分：`413 FILE_TOO_LARGE`（体积或解压体积超限）、`415 UNSUPPORTED_FILE_TYPE`（不是 gzip 文件）、`409 RESOURCE_STATE_CONFLICT`（当前库缺少备份里的表，或结构版本不一致）、`400 VALIDATION_ERROR`（归档损坏、格式无法识别、表或字段与当前表结构对不上、行结构非法），`message` 会指出具体是哪张表、哪个字段。

### 16.5 上传限额

所有上传的文件大小上限、以及 ZIP 压缩包内的图片张数上限，都由管理员在「系统管理 → 上传限额」里统一管理，保存后立即生效（多实例部署时其他实例最迟 30 秒内跟上）。本文其余章节写的 100 MiB、1.5 GB、100 张等数字都是**默认值**；客户端应按下面的接口取当前值做提示和预检，真正的拦截始终在服务端。

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| GET | `/upload-limits` | 匿名可读 | 当前生效的全部限额，`{ "<键>": 数值 }`；选题上传链接、公开招募等访客页面也用它 |
| GET | `/upload-limits/settings` | A（需两步验证复核） | 管理页面用：每一项的当前值、默认值、可调范围、分组与说明 |
| PUT | `/upload-limits` | A（需两步验证复核） | `{ "values": { "<键>": 数值 } }`，只传要改的项；值等于默认值即恢复默认 |

键（字节数，`*_IMAGES` 为张数）：

| 键 | 默认值 | 可调范围 | 作用范围 |
| --- | --- | --- | --- |
| `PHOTO_IMAGE_MAX_BYTES` | 100 MiB | 1 MiB – `storage.image-max-bytes`（≤ 100 MiB） | 图库单张、需求交付、选题上传链接、ZIP 内每张 |
| `PHOTO_ZIP_MAX_BYTES` | 1.5 GB | 1 MiB – 5 GB | 站内批量上传与选题上传链接的 ZIP |
| `PHOTO_ZIP_MAX_IMAGES` | 100 | 1 – 1000 | ZIP 内图片张数 |
| `RECRUITMENT_IMAGE_MAX_BYTES` | 20 MiB | 1 MiB – 100 MiB | 公开招募单张作品 |
| `RECRUITMENT_ZIP_MAX_BYTES` | 200 MiB | 1 MiB – 1.5 GB | 公开招募 ZIP |
| `RECRUITMENT_MAX_IMAGES` | 20 | 1 – 200 | 公开招募逐张一次最多张数 / ZIP 内张数 |
| `FORM_FILE_MAX_BYTES` | 50 MiB | 1 MiB – 1 GiB | 招募与问卷「上传文件」题单个文件 |
| `INLINE_IMAGE_MAX_BYTES` | 5 MiB | 256 KiB – 20 MiB | 需求/选题描述、站内消息与反馈、文档正文插图 |
| `DOC_PDF_MAX_BYTES` | 50 MiB | 1 MiB – 1 GiB | 文档中心 PDF |
| `TEACHING_PDF_MAX_BYTES` / `TEACHING_WORD_MAX_BYTES` / `TEACHING_PPT_MAX_BYTES` | 100 / 20 / 100 MiB | 1 MiB – 1 GiB | 教学资料 |
| `AVATAR_MAX_BYTES` | 1 MiB | 256 KiB – 5 MiB | 个人头像 |
| `BRAND_ICON_MAX_BYTES` | 512 KiB | 64 KiB – 2 MiB | 站点图标、定时图标 |
| `PLACEHOLDER_IMAGE_MAX_BYTES` | 3 MiB | 256 KiB – 10 MiB | 缺图占位图 |
| `DATABASE_BACKUP_MAX_BYTES` | 512 MiB（`photolib.backup.max-upload-bytes`） | 1 MiB – 1500 MiB | 数据备份导入 |

- 招募三项的默认值仍取自 `photolib.recruitment.upload.*`，备份一项取自 `photolib.backup.max-upload-bytes`，图库单张取自 `photolib.storage.image-max-bytes`：管理员没改过之前，升级上来的部署行为不变。
- 可调范围的上限是系统能力（解码内存、对象存储单次 PUT、multipart 请求体上限），不是业务偏好；越界的 `PUT` 整批返回 `400 VALIDATION_ERROR`，一项都不改。
- ZIP 解压总量不单独设置：按「张数 × 单张上限」推出，再以 10 GiB 封顶防压缩炸弹。
- `PUT` 会写审计日志（资源类型 `UPLOAD-LIMITS`），详情里记录每一项的旧值和新值。
- `/metadata/options` 里的 `singleImageMaxBytes`、`batchImageMaxCount`、`zipMaxBytes` 同样返回当前生效值。

### 16.6 性能分析

仅 A（需两步验证复核）。和数据备份一样刻意不对应任何权限码，不会出现在权限面板里。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/performance/live?windowSeconds=60` | 实时窗口：最近 N 秒（5～600）每次功能调用的明细与按功能汇总，分位数精确计算 |
| GET | `/performance/weekly` | 最近 7 天各功能 P50 / P90 / P95 / P99、每天走势，以及缩略图与原图压缩耗时 |
| GET | `/performance/snapshots/current` | 正在记录的快照（没有为 `null`）与上限：`maxDurationMinutes`、`sampleIntervalSeconds`、`maxEvents` |
| GET | `/performance/snapshots?page&pageSize` | 快照记录，按开始时间倒序 |
| GET | `/performance/snapshots/{id}` | 单条快照 |
| POST | `/performance/snapshots` | `{ "durationMinutes": 60, "note": "可选" }` 开始记录，时长 1～4320 分钟（72 小时） |
| POST | `/performance/snapshots/{id}/stop` | 手动停止，随后异步导出 |
| POST | `/performance/snapshots/{id}/retry-export` | 导出失败（`FAILED`）的快照重新导出 |
| GET | `/performance/snapshots/{id}/download?file=events\|samples\|session` | 取事件明细、系统指标或采集说明 CSV 的短期签名下载地址。省略 `file` 时下载事件明细。 |

统计对象（毫秒）：`{ "count", "errors", "avgMs", "p50Ms", "p90Ms", "p95Ms", "p99Ms", "maxMs" }`。`errors` 只算 5xx（图片处理算失败次数）。

- **实时窗口**只在内存里（每实例最多保留 65536 次调用），重启清零；`truncated=true` 表示窗口内的调用多于容量，最早的已被挤掉。`features` 是接口按「方法 + 路由模板」汇总，`label` 取接口的操作名（「登录」「上传图片」…，没标的读接口为空），`module` 与操作日志的模块名一致；`images` 是 `THUMBNAIL`（生成缩略图）/ `COMPRESS`（压缩原图）；`recent` 是最新 300 条明细。`/performance/**` 自己的请求不计入。
- **一周分位数**来自每小时一行的分桶直方图，误差不超过 8%（取所在区间上界，且不超过实测最大值）；时间范围是 `[from, to]`，`from` 为 7×24 小时前所在的整点。
- **快照**：`status` 为 `RECORDING` → `EXPORTING` → `COMPLETED`，导出失败为 `FAILED`（库内明细保留，可重试）；`stopReason` 为 `MANUAL` / `TIMEOUT`（到达计划时长）/ `LIMIT`（事件数到上限）。同一时刻只能有一个 `RECORDING`，再开返回 `409`；时长越界返回 `400`。
- 快照期间记录每次 HTTP 请求、SQL（只有 `?` 占位符，不含参数值）、对象存储操作、图片处理，并每 5 秒采集 CPU / 内存 / GC / 连接池 / 图片处理队列。停止后生成 `events.csv`、`samples.csv`、`session.csv`（UTF-8 BOM）写入对象存储 `performance-snapshots/<开始时间>-<id>/`，**永久保留**；随即删除库内明细。`downloadable=true` 时才能下载。
- `events.csv` 中的 `STAGE` 事件按 `operation` 区分阶段。数据库获取连接为 `DB_ACQUIRE`，显式提交为 `DB_COMMIT`，分享口令比对为 `SHARE_PASSWORD`，同步组装并写入审计日志为 `AUDIT_WRITE`。阶段成功表示调用正常返回，口令是否正确以 HTTP 状态为准。审计写入包含取连接和 SQL 执行时间，不能把嵌套事件的耗时相加。
- `STAGE / PHOTO_QUEUE` 从提交到图片线程池计时，到工作线程开始执行时记录。用结束时间减去耗时即可估算入队时刻。包含单图和编辑等经 `NativeImageTaskPool` 提交的任务，不包括 ZIP 条目在数据库中等待调度的时间。
- 系统采样由独立定时器执行，采集完成后再等待下一个间隔，不追赶补采。写库线程在事件批次之间保存样本，采样缓冲区最多 300 条。`events.csv` 中的 `MARK / SAMPLE_DROPPED` 在数量列记录未保存的样本数，`MARK / SNAPSHOT_FLUSH_SLOW` 记录耗时达到采样周期的事件批次及行数。
- `samples.csv` 保留原有 23 列，依次追加进程 RSS、系统 MemAvailable、系统 Cached、系统 Swap 总量、系统 Swap 空闲、进程 VmSwap（均为字节）及距上次采样的毫秒数。首条和时钟回拨时不填间隔。Linux 内存数据来自 `/proc/self/status` 和 `/proc/meminfo`，非 Linux 或数据缺失时相应列留空，实测为零则保留 0。原有「物理内存可用」使用 JVM 的空闲内存读数，与 MemAvailable 的含义不同。容器内的系统读数可能反映宿主机的内存状况。
- `session.csv` 提供采集时段、停止原因、事件和采样计数。新导出还汇总丢样标记中的样本数、最长采样间隔及慢写入批次数。丢样数与丢弃事件数分开统计。历史快照仍可下载原有文件，不补写历史指标。
- 应用重启：没到计划结束时间的快照继续记（CSV 里有一条 `MARK,RESUME`），已过点的直接收尾导出。
- 开始、停止、重新导出、下载都写审计日志（资源类型 `PERFORMANCE`）。

### 16.7 OSS 文件核对

仅 A（需两步验证复核）。核对图库记录的成品图（`photo.object_key`，仅 `AVAILABLE` / `ARCHIVED`、未删除）在对象存储中是否存在。**只读存储、只写自己的表，不修改、不删除任何图片记录。**

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/oss-consistency` | 概况：`settings`、`limits`、`counts`、`activeRun`（没有为 `null`）、`recentRuns`（最近 10 次） |
| GET | `/oss-consistency/records?result=PROBLEM&page=1&pageSize=20` | 按结论分页列出仍有效的核对记录。`result`：`PROBLEM`（缺失 + HEAD 失败，默认）/ `MISSING` / `ERROR` / `EXISTS` / `ALL`；`pageSize` 1～100 |
| GET | `/oss-consistency/runs/{id}` | 单次核对的进度与结果 |
| POST | `/oss-consistency/runs` | `{ "force": false }` 发起一次核对，立即返回（`status=RUNNING`），后台执行。已有核对在进行时 `409` |
| PUT | `/oss-consistency/settings` | `{ "cacheTtlMinutes": 10080, "recheckIntervalMinutes": 1440 }`，两项必填 |

- **缓存**：每张图片一条记录（`oss_object_check`），记录 object key、结论（`EXISTS` / `MISSING` / `ERROR`）、对象大小、错误信息与 `checkedAt`。数据库持久化，应用重启、重新部署后仍然有效。
- **复查间隔（冷却期）** `recheckIntervalMinutes`：0 ～ 保留时长。增量核对（`force=false`）遇到冷却期内、object key 未变、结论为 `EXISTS` / `MISSING` 的记录直接沿用，不发 HEAD；`ERROR` 永不作为缓存命中，下次一定重试。`force=true` 无视冷却期，全部重新 HEAD 并覆盖记录。应用启动时的缺失记录清理（`MissingObjectPhotoCleanupJob`）同样跳过冷却期内确认「存在」的照片。
- **保留时长** `cacheTtlMinutes`：60（1 小时）～ 129600（90 天），默认 10080（7 天）。超过的记录被删除：每小时定时清理（`OSS_CONSISTENCY_EVICTION_CRON`，默认每小时第 25 分）、启动时与每次核对开始时各清一次，单条读到过期记录时也会顺手删除。两个时长都按**当前**设置现算，改短立即生效。
- `counts`：`total`（图库图片数）、`exists` / `missing` / `error`、`unchecked`（没有有效记录）、`dueForRecheck`（有记录但已过冷却期或上次失败）、`lastCheckedAt`。下一次增量核对预计 HEAD 数 ≈ `unchecked + dueForRecheck`。
- 核对记录（run）：`mode`（`INCREMENTAL` / `FORCE`）、`status`（`RUNNING` / `SUCCEEDED` / `FAILED` / `INTERRUPTED`）、`total`、`processed`、`cacheHits`、`heads`（实际发出的 HEAD 次数）、`exists` / `missing` / `errors`、`message`、`startedBy` / `startedByName`、`startedAt` / `updatedAt` / `finishedAt`。核对中途应用重启，该次核对标为 `INTERRUPTED`；已核对的结果都已保存，再发起一次增量核对即从断点继续。
- 连续 50 次 HEAD 失败时核对中止（`FAILED`），以免凭据或网络出错时继续产生无效请求。
- 设置越界返回 `400 VALIDATION_ERROR`。`POST /runs` 与 `PUT /settings` 写审计日志（资源类型 `OSS-CONSISTENCY`），设置修改的详情里记录每一项的旧值和新值（分钟）。
- 运行参数（配置文件 / 环境变量）：`OSS_CONSISTENCY_CONCURRENCY`（同时在途的 HEAD 数，1～64，默认 8）、`OSS_CONSISTENCY_EVICTION_ENABLED`、`OSS_CONSISTENCY_EVICTION_CRON`、`STARTUP_MISSING_OBJECT_CLEANUP_USE_CHECK_CACHE`（启动清理是否使用核对缓存，默认开）。

#### 16.7.1 迁移学号修正

仅 A（需两步验证复核）。从旧系统迁移来的图片里，找不到上传人的拍摄者学号被写成 `legacy-photo-<旧图片 id>`（`scripts/migrate_photowarehouse.py`）。工资计算、统计、清算单都按学号归并成员，这些图片每张都会被算成一个单独的人。管理员面板「OSS 文件核对 → 迁移学号修正」页签（`/admin/oss-consistency?tab=legacy-student-ids`）用下面的接口把它们改回真实学号。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/oss-consistency/legacy-student-ids/summary` | `photoCount`（学号以 `legacy-photo` 开头、未删除的图片数）、`photographerCount`、`adoptionCount`（这些图片未撤销的被引记录数）、`photographers`（`[{ name, count }]`，按张数倒序；没有姓名的一组 `name` 为空串） |
| GET | `/oss-consistency/legacy-student-ids?keyword&photographerName&page=1&pageSize=20` | 分页列出这些图片，按拍摄者姓名、再按 id 排。`keyword` 模糊匹配标题 / 姓名 / 占位学号，或等于图片 id；`photographerName` 精确匹配姓名（空串 = 没有姓名）。每项带 `thumbnailUrl`（短期签名缩略图地址）、尺寸、大小、拍摄时间、所属选题、上传账号、`adoptionCount`；`pageSize` 1～100 |
| GET | `/oss-consistency/legacy-student-ids/ids?keyword&photographerName` | 按同样的筛选返回图片 id（最多 5000 个），供「选中全部筛选结果」 |
| POST | `/oss-consistency/legacy-student-ids/reassign` | 见下 |

`reassign` 请求体：`{ "photoIds": [1, 2], "contactId": 12 }`（从通讯录选人，学号和姓名都用通讯录成员的；成员须启用）或 `{ "photoIds": [1, 2], "studentId": "20260001", "photographerName": "张三" }`（手动输入；`photographerName` 可省略，省略时每张图保留原来的姓名）。

- 一次 1～200 张；新学号不能为空、不超过 64 个字符、不能再以 `legacy-photo` 开头（不分大小写），否则 `400`。
- 请求里的每张图都必须仍是占位学号，否则整批 `409`（不覆盖别人刚改过的图）；不存在或已删除的图片 `404`。
- 走与 `POST /photos/batch-metadata` 相同的逻辑（乐观锁、上传 / 处理中的图片不能改），并**总是同步这些图片未撤销的被引记录**上的拍摄者快照——工资计算按被引记录算。已生成的工资计算是快照，不会自动变化，需要重新计算。
- 返回 `{ photoCount, changedCount, adoptionsUpdated, studentId, photographerName, source }`（`source`：`CONTACT` / `MANUAL`）。写审计日志（资源类型 `OSS-CONSISTENCY`），详情里记录新学号、来源和每张图改之前的拍摄者姓名与学号。

### 16.8 ECI 调度

仅系统管理员可访问，按账号配置复核两步验证。写操作记入审计日志。所有接口都返回主站当前调度快照。查看状态不会触发云端调用。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/admin/eci` | 查询队列和实例状态 |
| POST | `/admin/eci/pause` | 暂停新申请和领取，等待在途任务回传后释放 |
| POST | `/admin/eci/resume` | 恢复按积压量调度，仍遵守创建保护期 |
| POST | `/admin/eci/release` | 请求体 `{"instanceId":"eci-…"}` 必填。核对当前实例，暂停调度并撤销租约，安排强制释放。实例已变更时返回 409 |

快照包含 `enabled`、`paused`、`state`、待领取数 `waiting`、`instanceId`、并发数 `workers`、待回传数 `inFlight`、`startedAt`、`lastContact`、最近一次成品通过校验的时间 `lastResult`、`retryAt`、`error` 及 JPEG 目标字节数 `targetBytes`。时间使用 ISO 8601。未取得的计数、时间、实例 ID 及无错误时的错误消息可为 `null`。

`state` 可为 `DISABLED`、`IDLE`、`PREPARING`、`STARTING`、`RUNNING`、`DRAINING`、`RELEASING`、`UNKNOWN`、`COOLDOWN` 或 `PAUSED`。服务端未启用 ECI 时所有写操作返回 409。释放是异步操作，`RELEASING` 表示正在处理。创建结果未知时，`UNKNOWN` 表示主站正在核对旧实例且不会重复申请。

## 17. 好图精选

部长发布征集要求，被指派的校区负责人从图库选图并补充拍摄思路与地点；到达截止时间（或部长手动截止）后，服务端生成一份按校区分章的 Word 文档。

**权限分三层**：发布、编辑、删除、手动截止、重新生成文档需要 `FEATURED_MANAGE`（默认 A、M）；查看与下载只要求登录，不对应任何权限码；填报条目不看权限码，只看这份精选有没有指派到当前用户（`assignedToMe`）。

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| GET | `/featured-collections?page&pageSize&keyword&status` | 登录 | 列表，按创建时间倒序 |
| GET | `/featured-collections/{id}` | 登录 | 详情 |
| GET | `/featured-collections/{id}/entries` | 登录 | 全部条目，已按校区、填报顺序排好 |
| GET | `/featured-collections/{id}/document` | 登录 | 取 Word 文档的短期签名下载地址 |
| GET | `/featured-collections/assignable-managers` | `FEATURED_MANAGE` | 可指派的校区负责人 |
| POST | `/featured-collections` | `FEATURED_MANAGE` | 新建，落到 `DRAFT` |
| PUT | `/featured-collections/{id}` | `FEATURED_MANAGE` | 编辑（`DRAFT` 全字段；`PUBLISHED` 不能改开始时间） |
| POST | `/featured-collections/{id}/publish` | `FEATURED_MANAGE` | 发布并通知被指派的负责人 |
| POST | `/featured-collections/{id}/close` | `FEATURED_MANAGE` | 手动截止并开始生成文档 |
| POST | `/featured-collections/{id}/document` | `FEATURED_MANAGE` | 重新生成文档（仅 `CLOSED` 且当前不在生成中） |
| DELETE | `/featured-collections/{id}?version` | `FEATURED_MANAGE` | 逻辑删除 |
| POST | `/featured-collections/{id}/entries` | 被指派 | 新增条目 |
| PUT | `/featured-collections/{id}/entries/{entryId}` | 条目提交人 | 改拍摄思路与地点 |
| DELETE | `/featured-collections/{id}/entries/{entryId}` | 条目提交人 | 撤下条目（物理删除） |

枚举：

```ts
type FeaturedCollectionStatus = 'DRAFT' | 'PUBLISHED' | 'CLOSED'
type FeaturedDocumentStatus = 'PENDING' | 'GENERATING' | 'READY' | 'FAILED'
type FeaturedCloseReason = 'MANUAL' | 'DEADLINE'
```

创建/编辑请求体（编辑时额外带 `version`）：

```json
{
  "title": "2026 年春季好图精选",
  "requirementHtml": "<p>要求正文</p>",
  "startsAt": "2026-05-01T09:00:00",
  "endsAt": "2026-05-10T18:00:00",
  "assignAll": false,
  "entryLimit": 5,
  "campusIds": [1, 2],
  "userIds": [17]
}
```

- `assignAll=true` 表示全部校区负责人，此时忽略 `campusIds` / `userIds`；为 `false` 时两者至少填一个。`campusIds` 指该校区的全部负责人，`userIds` 是单独点名。"负责人"= 权限组数据范围为 `CAMPUS` 的启用账号。
- `requirementHtml` 是受控富文本，服务端会再清洗一次，并且**只保留 `src` 形如 `/api/v1/description-images/{26 位 id}` 的图片**。配图请上传到 `POST /description-images`（见 §14），不要用消息图片接口——那类图片只对消息收件人可读。
- `entryLimit` 是**每人**的提交上限，范围 1～50。

条目请求体：`{ "photoId": 12, "idea": "拍摄思路", "location": "拍摄地点" }`（`PUT` 额外带 `version`，且 `photoId` 必须与原条目一致，换图请撤下后重选）。**拍摄人和拍摄时间不接受输入**，服务端从图库记录快照写入。选图沿用图库可见范围：校区范围账号只能选自己上传、且在授权校区内的 `AVAILABLE`/`ARCHIVED` 图片。

精选实体的客户端相关字段：

```json
{
  "id": 3, "title": "…", "requirementHtml": "<p>…</p>", "requirementText": "…",
  "startsAt": "2026-05-01T09:00:00", "endsAt": "2026-05-10T18:00:00",
  "status": "PUBLISHED", "assignAll": false, "entryLimit": 5,
  "campusIds": [1], "userIds": [17],
  "documentStatus": "PENDING", "documentGeneratedAt": null, "documentSize": null,
  "documentError": null, "createdBy": 2, "creatorDisplayName": "部长",
  "publishedAt": "2026-04-28T10:00:00", "closedAt": null, "closedReason": null,
  "entryCount": 12, "assignedToMe": true, "submissionOpen": true,
  "myEntryCount": 2, "canManage": false, "createdAt": "…", "version": 3
}
```

- `submissionOpen` 已经综合了状态、指派关系和时间窗口，客户端直接用它决定要不要显示填报入口，不要自己再算一遍。
- 时间边界：**开始时间含，截止时间不含**。到点后即使定时任务还没扫到（`status` 仍是 `PUBLISHED`），写接口也会返回 `409`，界面此时应显示"待生成文档"而不是"征集中"。
- 条目实体带 `campusId`/`campusName`（图片所属校区，决定它进文档的哪一章，不是填报人的校区）、`previewUrl`（短期签名地址，可能为空）、`photoAvailable`（图片是否还在图库里；为 `false` 时条目只剩提交时的文字快照）、`mine`。
- 条目返回顺序已经按"校区编码 → 填报顺序 → id"排好，与 Word 文档章节一致，**客户端不要再排序**。
- 文档在截止后异步生成，`documentStatus` 从 `GENERATING` 变为 `READY` 或 `FAILED`；界面应轮询或提供刷新。`READY` 之前调用下载接口返回 `409`。下载响应是 `{ "downloadUrl", "expiresAt", "fileName" }`，`downloadUrl` 是短期签名地址，直接下载，不要加 Bearer 头；`fileName` 含中文。

## 18. 文档中心

管理员和部长写文档，读者在登录页前面就能读。结构是一棵 Obsidian 式的树：`FOLDER` 只是容器，`DOCUMENT`（Markdown 正文）和 `PDF`（直接上传的 PDF 文件）都是叶子。正文、插图和 PDF 都存在对象存储里；Markdown 接口返回正文文本本身，PDF 则给一个仍需鉴权的接口地址，两者都不是签名地址。

**读文档不需要任何权限码，也不需要已分配权限组**：只要账号登录成功（初始密码已改），它读到的就是"已登录成员"能看到的那份目录，包括 `MEMBERS` 文档。还没被管理员分配权限组的账号进不了系统的其他部分，但文档中心照常可读——要求登录才能看的入部材料正是给这类账号准备的。

**两条访问路径，授权模型不同**：`/docs/**` 是编辑接口，整组要 `DOC_MANAGE`（默认 A、M）；`/public/docs/**` 是阅读接口，不带令牌也能调用。注意路径里的 `public` 指的是"不需要登录就能调用"，**不是"返回的都是公开内容"**——同一个接口带令牌调用会多返回仅限成员的文档。

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| GET | `/public/docs` | 无 | 读者目录树；未登录只含公开文档，带令牌则含仅成员文档 |
| GET | `/public/docs/{publicId}` | 无 | 打开一篇已发布文档；Markdown 给正文，PDF 给 `fileUrl` |
| GET | `/public/docs/{publicId}/file` | 无 | PDF 文档的二进制，可见范围与正文接口完全一致 |
| GET | `/public/docs/assets/{assetId}` | 无 | 正文插图的二进制，可见范围跟随所属文档 |
| GET | `/docs/tree` | `DOC_MANAGE` | 编辑视角的整棵树，含草稿 |
| GET | `/docs/{id}` | `DOC_MANAGE` | 单个节点的元数据 + 正文 + 面包屑 |
| POST | `/docs` | `DOC_MANAGE` | 新建文件夹或文档 |
| PUT | `/docs/{id}/title` | `DOC_MANAGE` | 重命名 |
| PUT | `/docs/{id}/content` | `DOC_MANAGE` | 保存 Markdown 正文 |
| POST | `/docs/{id}/publication` | `DOC_MANAGE` | 发布 / 退回草稿 |
| POST | `/docs/{id}/visibility` | `DOC_MANAGE` | 设定是否需要登录才能查看 |
| POST | `/docs/{id}/move` | `DOC_MANAGE` | 拖拽移动 + 同级排序 |
| DELETE | `/docs/{id}?version` | `DOC_MANAGE` | 逻辑删除，连同整棵子树 |
| POST | `/docs/{id}/assets` | `DOC_MANAGE` | 上传正文插图（multipart，字段名 `file`） |
| POST | `/docs/pdf` | `DOC_MANAGE` | 上传一份 PDF 作为新文档（multipart：`file`、`title`、可选 `parentId`） |
| PUT | `/docs/{id}/pdf?version` | `DOC_MANAGE` | 换掉这份 PDF 的文件（multipart，字段名 `file`） |
| GET | `/docs/{id}/file` | `DOC_MANAGE` | 编辑器预览 PDF，草稿也给 |

枚举：

```ts
type DocNodeType = 'FOLDER' | 'DOCUMENT' | 'PDF'
type DocVisibility = 'PUBLIC' | 'MEMBERS'   // PUBLIC=未登录可读，MEMBERS=必须登录
```

### 18.1 可见性

一篇文档要被读者看到，`published` 和 `visibility` **两个条件都要满足**，它们是正交的两个开关，各有独立接口：

- `published=false`：草稿。对所有读者（包括已登录的普通成员）都是 `404`。
- `published=true` + `visibility='PUBLIC'`：任何人都能读。
- `published=true` + `visibility='MEMBERS'`：**未登录看不到**。目录里整条隐藏（连标题都不返回），直链打开返回 `403`，正文里的插图匿名请求同样被拒。

新建文档默认 `MEMBERS`，需要一次显式的"设为公开"才会对匿名访客可见。

**未登录直链打开仅成员文档返回 `403` 而不是 `404`**，这是刻意的：成员把链接分享给还没登录的同学时，客户端应据此提示"请先登录"。区分 `403`（要登录）与 `404`（不存在或未发布）来决定提示语。文件夹没有这两个开关——它在子树里有读者可见的文档时自动出现，否则整个不返回。

### 18.2 请求与响应

新建：`{ "parentId": null, "nodeType": "DOCUMENT", "title": "快速上手" }`（`parentId=null` 表示根目录，非空时必须是文件夹）。**`nodeType` 只能是 `FOLDER` 或 `DOCUMENT`**：PDF 必须带着文件走 `POST /docs/pdf`，一个没有文件的 PDF 节点既发布不了也预览不了。同一目录下两个叶子不能重名（Markdown 和 PDF 之间也算），但文件夹可以和叶子同名。

保存正文：`{ "content": "# 标题\n正文", "version": 3 }`，正文上限 100,000 字符。

发布：`{ "published": true, "version": 3 }`；可见范围：`{ "visibility": "PUBLIC", "version": 3 }`。**没有正文的文档不能发布**，会返回 `409`。

移动：`{ "parentId": 7, "index": 2, "version": 3 }`。`index` 是在目标父节点下的落点，**语义是"把被移动的节点从兄弟列表里摘掉之后的序号"**。同层往后拖时如果按摘除前的序号发，落点会整体偏一位——这个偏差不会报错，只会让文档悄悄排到别处。

写操作统一返回整棵新树，客户端直接替换即可，不要逐节点打补丁：

```json
{ "tree": [ /* ManageNode[] */ ], "focusId": 12 }
```

编辑视角的节点（`ManageNode`，`children` 递归嵌套）：

```json
{
  "id": 12, "publicId": "XK54YN0XKN1E657AHQZZ3TQDQ9", "parentId": 7,
  "nodeType": "DOCUMENT", "title": "快速上手", "sortOrder": 0,
  "published": true, "visibility": "MEMBERS", "hasContent": true,
  "contentSize": 480, "summary": "目录里显示的一句话摘要",
  "updaterDisplayName": "部长", "updatedAt": "2026-08-30T10:00:00",
  "version": 3, "children": []
}
```

读者视角的节点（`ReaderNode`）只有 `publicId`、`nodeType`、`title`、`summary`、`requiresLogin`、`updatedAt`、`children`——**没有数字 id**，读者路径一律用 `publicId` 寻址。`requiresLogin` 只对已登录读者有意义（未登录时这类文档根本不返回），用来显示一把锁。

打开文档返回 `{ "publicId", "nodeType", "title", "content", "fileUrl", "fileSize", "requiresLogin", "updatedAt", "updaterDisplayName", "breadcrumb" }`，`breadcrumb` 是从根到本篇的名称链（含自身）。两种叶子共用这一个结构：`DOCUMENT` 带 `content`、`fileUrl` 为 `null`；`PDF` 的 `content` 是空串，`fileUrl` 形如 `/api/v1/public/docs/{publicId}/file`。按 `nodeType` 决定渲染方式，不要靠 `content` 是否为空来猜。

### 18.3 PDF 文档

`POST /docs/pdf` 只接受 `application/pdf`，单份最大 50 MiB，文件头必须真的是 `%PDF-`（声明的 `Content-Type` 一律不可信）。上传后的节点**仍然是草稿、仍然默认仅成员可见**——发布和可见范围走的还是原来那两个开关，和 Markdown 文档完全一致。

替换文件用 `PUT /docs/{id}/pdf?version=3`，对象键跟着 `publicId` 走，所以读者手上的链接在替换后继续有效。

**客户端不要把 `fileUrl` 直接塞给 `<iframe src>`**：和插图同理，仅成员的 PDF 需要 Bearer 头，`<iframe>` 不会带令牌，只会显示一个 403 白框；编辑器预览草稿用的 `/docs/{id}/file` 更是要 `DOC_MANAGE`。统一用带鉴权头的请求取 Blob 再渲染，并在切换文档和卸载时 `URL.revokeObjectURL`——一份几十 MiB 的 PDF 留在内存里，点几篇就能把标签页撑爆。

### 18.4 插图

`POST /docs/{id}/assets` 接受 JPEG / PNG / WebP，单张最大 5 MiB，声明的 `Content-Type` 必须与文件魔数一致。返回 `{ "id", "url" }`，`url` 形如 `/api/v1/public/docs/assets/{assetId}`，把它写进 Markdown 的 `![](...)` 即可。

插图必须挂在一篇已存在的文档上（所以是 `POST /docs/{id}/assets` 而不是一个全局上传接口）：图片的可见范围完全跟随所属文档，没有归属就无从判定。

**客户端不要用 `<img src>` 直接加载插图**：仅限成员的文档里的插图需要带 Bearer 头，`<img>` 标签不会带上令牌，会显示成一片碎图。统一用带鉴权头的请求取 Blob 再渲染，并在卸载时 `URL.revokeObjectURL`。

### 18.5 限速

四个公开阅读接口按客户端地址分别计数，**只对未登录请求生效**（带有效令牌的请求直接放行）：目录 60 次 / 10 分钟，正文 120 次 / 10 分钟，插图 600 次 / 10 分钟，PDF 文件 60 次 / 10 分钟。超出返回 `429 RATE_LIMITED`。

正常阅读不会触碰到这些额度；会撞上的是遍历式抓取。限速基于服务端进程内的固定窗口，反向代理后面无法区分真实客户端时会放行，由网关限流负责。

### 18.6 文件库预览与分享

文件库列表 `GET /public/doc-files` 的 `previewType` 按文件名后缀判定，忽略大小写。MP4、MP3、PDF 分别对应 `video/mp4`、`audio/mpeg`、`application/pdf`，其他格式为 `null`。预览与下载使用相同的文件库读者范围。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/public/doc-files/{publicId}/preview` | 签发预览票据，返回 `{token, expiresAtMs}` |
| GET / HEAD | `/public/doc-files/previews/{ticket}` | 用预览票据取内联内容，支持单段 Range 请求 |
| POST | `/public/doc-files/{publicId}/download` | 返回短期附件下载地址 `downloadUrl` |
| GET / POST | `/doc-files/{id}/shares` | 列出或创建本文件的分享链接。需要 `FILE_UPLOAD`，他人文件另需 `FILE_MANAGE` |
| PUT | `/doc-files/{id}/shares/{shareId}` | 沿用创建权限，更新指定链接的访问设置及有效期，返回同一链接及新版本号 |
| DELETE | `/doc-files/{id}/shares/{shareId}` | 沿用创建权限。撤销后，密码会话、预览和下载票据同时失效 |
| GET | `/public/doc-file-shares/{token}` | 返回 `{version, expiresAt, membersEnabled, hasPassword, byMember, file}`。未验证时 `file` 为空。已过期返回 404 |
| GET | `/public/doc-file-shares/{token}/changes?version=…` | 等待权限变更或链接撤销。返回 `true` 时重新获取分享信息并鉴权，25 秒无变化返回 `false`，可继续等待 |
| POST | `/public/doc-file-shares/{token}/session` | 提交 `{"password":"…"}`，验证后返回最长两小时的 `{token, expiresAtMs}` |
| POST | `/public/doc-file-shares/{token}/preview` | 重新校验分享授权，签发预览票据 |
| POST | `/public/doc-file-shares/{token}/download` | 重新校验分享授权和下载开关，允许时签发附件下载地址 |
| GET / HEAD | `/public/doc-files/downloads/{ticket}` | 使用分享下载票据下载附件，支持单段 Range 请求 |

创建和编辑时可传 `memberVisibility`（`MEMBERS`、`RESTRICTED` 或 `null`）、`groupIds`、`userIds`、`excludedUserIds`、`password`、`allowDownload` 和 `expiresAt`。

- `MEMBERS` 允许所有登录成员，包括将来新增的账号。`RESTRICTED` 至少指定一个权限组或账号。`null` 关闭账号验证。
- 「指定成员」从 `GET /doc-audience` 取得启用账号。按姓名、账号或权限组筛选后，可批量勾选或取消筛选结果，其他勾选保持不变。单独勾选和全选当前账号按 `userIds` 保存。
- 整组授权按 `groupIds` 保存，成员变动随组生效。取消勾选组内的某个账号时，将其加入 `excludedUserIds`。排除项优先于组授权，同一账号不能同时列在单独授权与排除名单中。
- 成员验证与密码至少启用一项，同时启用时任选一种验证。被排除的账号仍可凭密码查看。密码长度为 6 至 64 个字符，UTF-8 编码不超过 72 字节。不可预览的文件强制允许下载。
- `expiresAt` 是北京时间（如 `2027-06-01T18:00:00`），必须晚于当前时间。新链接默认永久有效，升级前的链接保持永久有效。编辑时提交完整有效期，传 `null` 改为永久有效。管理列表返回 `expiresAt` 和 `expired`，已过期的链接仍可修改有效期或撤销。
- 到达截止时间后，成员和密码都不能再访问，已签发的预览、下载地址也不能再读取文件或请求分段。延长已过期链接的有效期不改变地址，原有密码会话不会恢复。

编辑时提交完整成员范围、下载开关及列表中该链接的 `version`。列表用 `readerGroupIds`、`readerUserIds`、`excludedUserIds` 回显名单，用 `hasPassword` 表示是否已设密码。省略 `password` 或传 `null` 保留原密码，传新密码可替换，传 `removePassword: true` 可移除。更换和移除密码都会使旧密码会话失效。保存成功后版本递增，提交过时版本返回 409，需要重新读取再编辑。

分享地址为 `/#/docs/files/share/{token}`，编辑后地址不变。账号沿用 Bearer 令牌。密码验证后，浏览器按链接将临时凭证存入 localStorage，后续通过 `X-File-Session` 请求头提交。到期时间为毫秒时间戳，访问不会续期。

保存后，该链接先前签发的预览和下载票据立即失效，后续请求按新权限处理。其他链接和文件库原有权限不受影响。已传输的文件内容无法收回，禁用下载也无法阻止保存已加载的预览内容。

预览和下载共用文件库的限频、匿名流量与短链有效期设置。每次预览按整个文件大小记一次用量，分段读取不重复计费，预览不增加文件的下载次数。

## 19. 选题项目对外分享链接

部长和管理员可以为一个选题项目生成任意多条"链接 + 密码"，把项目相册交给没有账号的人查看。每条链接单独决定访客是否能**下载图片**和**标记被引**，两个开关随时可改，改完对已经打开页面的访客立即生效。

**访客看到的图片和被引状态与项目内完全同步**：图片来自项目相册（`photo_project`，仅 `AVAILABLE`），被引来自该项目的 `adoption` 记录，访客的标记写进的就是同一张表。服务端不为任何链接保存图片列表或被引快照，所以同一个项目的多条链接彼此一致，站内和站外也一致。

### 19.1 管理端

路由见 §7.1。整组要 `PROJECT_SHARE`（内置发给 A 和 M），并且**数据范围为 CAMPUS 的账号一律拒绝**——一条链接会把整个项目相册（含其他校区的图片）交给站外的人。

创建请求：

```json
{
  "name": "校报编辑部",
  "password": "至少 6 位，最多 64 位；留空则自动生成 10 位随机密码",
  "allowDownload": true,
  "allowAdoption": false,
  "expiresAt": "2026-12-31T23:59:59"
}
```

`expiresAt` 留空表示长期有效，给值必须晚于当前时间。一个项目最多同时保留 20 条链接。

`ProjectShareLink`：

```ts
interface ProjectShareLink {
  id: EntityId
  token: string          // 26 位随机串，拼进分享地址
  projectId: EntityId
  name?: string | null
  purpose: 'BROWSE' | 'UPLOAD'   // 建立后不可改，两种用途的能力互斥
  allowDownload: boolean         // UPLOAD 恒为 false
  allowAdoption: boolean         // UPLOAD 恒为 false
  expiresAt?: string | null
  expired: boolean
  viewCount: number
  lastViewedAt?: string | null
  uploadCount: number            // 通过这条上传链接传进来的张数；BROWSE 恒为 0
  createdBy: EntityId
  createdAt: string
  version: number
}
```

创建时 `purpose` 省略等同 `BROWSE`（与 V48 之前的请求体兼容）。**`UPLOAD` 只能开在进行中的选题上**（`status=ACTIVE`，创作选题和活动选题都可以），否则 `409 RESOURCE_STATE_CONFLICT`；请求里带的 `allowDownload` / `allowAdoption` 对它一律按 `false` 落库。用途不提供修改接口——把上传链接改成浏览链接，等于把整个相册交给一批只被授权上传的人。

**明文密码只在创建和重置密码的响应里出现一次**（`{ link, password }`），数据库里只有 BCrypt 哈希；此后没有任何接口能读回明文，想换只能重置。**重置密码会作废该链接已经发出的全部会话**。删除是软删，等同"撤销"：已经发出的会话下一次请求即被拒。

更新用 `PUT`，带 `version` 走乐观锁；冲突返回 `409 RESOURCE_STATE_CONFLICT`。

地址由客户端按用途拼：浏览链接 `{站点地址}/#/share/{token}`，上传链接 `{站点地址}/#/upload/{token}`。

### 19.2 访客端（不需要登录）

`/public/shares/**` 全部 permitAll。这里的 `public` 和文档中心一样，指"不带令牌也能调用"，**不是"返回的都是公开内容"**——除了第一个打招呼的接口，其余每个都要一个用密码换来的分享会话。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/public/shares/{token}` | 链接是否可用 + `purpose` + `publicPhotosOnly`（上传链接的选题只收公共照片，密码页不用报姓名学号）；刻意不返回项目标题等任何项目信息 |
| POST | `/public/shares/{token}/sessions` | `{ password, uploaderName?, uploaderStudentId?, publicPhoto? }` → `{ sessionToken, expiresAt, access }`；上传链接必须带姓名学号，或 `publicPhoto: true`（选题只收公共照片时一律按公共照片记） |
| GET | `/public/shares/{token}/access` | 重新读取这条链接当下授予的能力 |
| GET | `/public/shares/{token}/photos` | `page`、`pageSize`、`keyword?` → `PageData<SharePhoto>` |
| POST | `/public/shares/{token}/photos/{photoId}/download-url` | 需要 `allowDownload` |
| POST | `/public/shares/{token}/batch-downloads` | `{ photoIds }`（1～200），需要 `allowDownload` |
| GET | `/public/shares/{token}/batch-downloads/{jobId}` | 打包任务状态，结构同 §12 的导出任务 |
| POST | `/public/shares/{token}/photos/{photoId}/adoption` | 需要 `allowAdoption` |
| DELETE | `/public/shares/{token}/photos/{photoId}/adoption` | 需要 `allowAdoption` |
| POST | `/public/shares/{token}/upload-tickets` | 仅 `UPLOAD`：`{ fileName, contentType, size, sha256, takenAt? }` → `{ photoId, uploadUrl, method, contentType, expiresAt }` |
| POST | `/public/shares/{token}/uploads/{photoId}/complete` | 仅 `UPLOAD`：`{ title?, description? }`，确认对象已就位并交给压缩管线 |
| GET | `/public/shares/{token}/uploads/{photoId}` | 仅 `UPLOAD`：`{ photoId, title, status, failureReason }`，轮询处理结果 |
| GET | `/public/shares/{token}/my-uploads` | 仅 `UPLOAD`。按链接与当前拍摄者学号分页查询已处理好的图片，公共照片身份返回空页。支持 `page`、`pageSize`、`keyword`、`tags`（全部匹配）、`takenFrom`、`takenTo`。条目中 `previewPending=true` 表示尚无可用缩略图，`thumbnailUrl` 暂用成品地址。 |
| GET | `/public/shares/{token}/my-uploads/filter-options` | 仅 `UPLOAD`。返回上述范围内的标签候选 `{ tags: string[] }`，排除保留标签。 |
| POST | `/public/shares/{token}/upload-batches` | 仅 `UPLOAD`：`{ archiveFileName, archiveSize }` → `{ batchId, tickets: [ZIP 的上传地址] }` |
| POST | `/public/shares/{token}/upload-batches/{batchId}/complete` | 压缩包已传完，交给后台解包 |
| GET | `/public/shares/{token}/upload-batches/{batchId}` | `{ batchId, status, totalCount, successCount, failureCount, failureReason }` |
| POST | `/public/shares/{token}/upload-batches/{batchId}/finish` | 解包完成后把这一批落成照片，`{ takenAt? }` |
| POST | `/public/shares/{token}/worklogs` | 仅 `UPLOAD`：`{ workDate, shootingMinutes, retouchingMinutes, remark? }` → `ShareGuestWorklog`，直接落成 `SUBMITTED` |
| GET | `/public/shares/{token}/worklogs` | 仅 `UPLOAD`：本人（这条链接 + 会话上的学号）申报过的 `ShareGuestWorklog[]`，新的在前 |

**用途互斥**：上传链接调浏览侧的任何接口（含 `/photos`）一律 `403`，浏览链接调上传侧同样 `403`。客户端拿到 `purpose` 后应把访客领到对应的页面，而不是先发一次注定被拒的请求——那会被当成会话失效。

上传通道与站内单张上传是同一条流水线（签票据 → PUT 预签名地址 → complete），差别只在凭据和身份：

- 拍摄者取自**会话**上的 `uploaderName` / `uploaderStudentId`（进门时填一次，整场会话共用），而不是通讯录——拿着链接的人按定义在通讯录之外，把通讯录摆给站外的人挑也会泄露姓名和学号。
- 公共照片：进门或 `PUT /session/uploader` 时传 `publicPhoto: true`，会话身份变成「公共照片」（学号空串），`access.uploaderPublic = true`、`access.allowWorklog = false`，申报工时 `409`、列出工时为空。「公共照片」是保留姓名，自报成它会 `400`。选题 `publicPhotosOnly`（`access.publicPhotosOnly`）时不论报什么都按公共照片记。
- 照片的 `uploadedBy` 记链接创建者（站内唯一可追责的成员），`shareLinkId` 记是哪条链接放进来的；`complete` 的归属判定只认后者。
- 每次请求都重判选题是否仍在收图：选题一旦完成，已经拿着会话的人立刻传不进来（`access.allowUpload` 同步变 `false`）。
- 创作选题和活动选题走的是同一条路：图片只进选题相册（`photo_project`），`requestId` 和 `campusId` 为空，不挂需求、不替任何人接单——与站内持 `PROJECT_ADOPT` 直接传进选题相册是同一种形态。

**申报工时**（传完图之后的最后一步）：

```ts
interface ShareGuestWorklog {
  id: EntityId
  workDate: string            // YYYY-MM-DD
  shootingMinutes: number
  retouchingMinutes: number
  remark?: string | null
  status: 'SUBMITTED' | 'CONFIRMED' | 'REJECTED'   // 没有草稿，交上来就是待确认
  rejectReason?: string | null
  createdAt: string
}
```

- 字段约束与站内 `WorklogRequest` 一致：`workDate` 不能晚于今天，两类分钟各 `0..1440` 且不能同时为 0，`remark` 最多 1000；不满足返回 `400`。
- **姓名学号不在请求体里**，取会话上进门时那一份——与这场会话上传的照片上的拍摄者是同一个人。
- 必须先通过这条链接交过图（这条链接 + 这个学号至少有一张不再是 `UPLOADING` 的照片），否则 `409`。按学号现查而不是按会话，所以隔天换设备重新进门的人照样能报。
- 同一条链接上同一个学号同一天只能有一条 `SUBMITTED` / `CONFIRMED` 的申报，重复返回 `409`；被退回的不算，退回后重新申报一条。
- 选题完成或取消后不再收（`409`，`access.allowWorklog` 同步变 `false`），与站内填报同一条规则；已经交上来的照常审核。
- 申报直接出现在 `GET /worklogs`（部长和管理员的工时面板）里，形态见 §4.6。退回原因经 `GET .../worklogs` 回到申报人手上——通知发给的是开链接的成员，申报人没有账号。
- 传了一半就走留下的临时对象由 `AbandonedUploadCleanupJob` 回收（站内同一套）：直传地址过期一小时后才删，处理失败的照片不碰，解包后 24 小时没人整理的条目连本地文件一起收。启动、定时、以及每次签发上传票据时各触发一次（后者节流 5 分钟且异步）。

ZIP 批量走的是**站内需求批量上传的同一条通道**（`photo_upload_batch` / `photo_upload_item` +
`SafeImageZipExtractor`），限额与站内是同一份（管理员在「上传限额」里设的 `PHOTO_*` 各项，见 16.5；下表为默认值）：

| 限制 | 默认值 |
| --- | --- |
| 压缩包大小 | ≤ 1.5 GB（签票据按客户端自报的 size 判一次，`complete` 再按对象存储上的真实大小判一次） |
| 包内图片张数 | ≤ 100 |
| 包内单张大小 | ≤ 100 MiB |
| 解压总大小 | ≤ 10 GiB（zip bomb 的闸） |
| 包内文件类型 | 只取 JPG / PNG，其余条目静默跳过；带路径穿越的条目直接判包失败 |

访客这一侧的差别只有两处：批次归属认 `share_link_id`（`created_by` 记的是链接创建者，对访客
不是凭据），以及最后一步不填元数据——拍摄者取会话身份、标题取包内原文件名、标签留空由选片人
后续按预设打，所以前端轮到 `WAITING_METADATA` 就直接调 `finish`。一批的张数要能装进这条链接
剩下的额度，装不下时整批拒绝而不是传一半。

除前两个外，每个请求都要带会话头：

```http
X-Share-Session: {sessionToken}
```

会话有效期 6 小时。它只证明"这个人过了这条链接的密码"，**不携带权限**：服务端每次请求都重新读链接行判开关，所以客户端不要缓存 `access` 当授权依据，隐藏按钮只是体验。

```ts
interface ShareGuestAccess {
  purpose: 'BROWSE' | 'UPLOAD'
  allowUpload: boolean           // UPLOAD 且选题仍在收图
  allowWorklog: boolean          // UPLOAD 且选题仍在收工时申报（完成或取消后为 false）
  uploaderName?: string | null   // 上传链接：访客进门时自报的姓名，回显用
  projectTitle: string
  projectStatus: ProjectStatus
  linkName?: string | null
  allowDownload: boolean
  allowAdoption: boolean
  expiresAt?: string | null
}

// 比 PhotoView 少几列：没有学号、上传者和校区——站外的人没有理由拿到这些。
interface SharePhoto {
  id: EntityId
  title: string
  description?: string
  photographerName: string
  takenAt: string
  width?: number
  height?: number
  size: number
  storedFileName: string
  thumbnailUrl?: string   // 短期签名地址，与站内同一套（约 10 分钟）
  imageUrl?: string | null // 成品图的内联签名地址（选图台看大图用），仅 allowDownload 的链接签发，否则为 null
  adopted: boolean        // 与项目内的被引记录是同一份数据
}
```

标记被引要求项目处于 `ACTIVE`，且图片仍在项目相册里；重复标记返回 `409 DUPLICATE_RESOURCE`。

**选图台**（访客页的「选图」）：站内活动选题选片页的访客版——逐张 / 网格两种视角、小图 / 原图开关、弹窗选图、方向键翻图、空格选中。「选中」只是把图片放进打包下载的勾选集合（与相册页共用，单次上限 200），不写库、不改图片上的任何东西。只对 `allowDownload` 的链接开放：原图地址 `imageUrl` 也只签给这种链接——能看到原图就能另存原图，对只许浏览的链接等于绕过下载开关。

### 19.3 错误与限速

- 链接不存在、已撤销、已过期：一律 `404 RESOURCE_NOT_FOUND`，文案相同。客户端不能从错误里推断 token 是否曾经存在。
- 密码错误、会话缺失或失效、开关未开放：`403 FORBIDDEN`。**刻意不是 401**——401 会触发客户端的令牌刷新逻辑，给一个从没登录过的访客发一次注定失败的 `/auth/refresh`。收到 403 就退回密码页重新换会话。
- 限速：每个动作按"链接"和"链接 + 客户端地址"两个维度计数（10 分钟窗口），密码校验最紧、浏览最宽，超出返回 `429 RATE_LIMITED`。反向代理后面无法区分真实客户端时按地址的那一路放行，由网关限流负责。

## 20. 客户端实现检查清单

### 20.1 登录与会话

- 请求实例开启 Cookie credentials，并在业务请求中添加 Bearer token。
- 并发 `401` 只触发一次 refresh；刷新失败清理本地和内存登录状态。
- `mustChangePassword=true` 立即进入首次改密页，不提前请求其他业务接口。
- 修改密码、停用、删除或密码重置后，旧会话可能立即失效。

### 20.2 数据解析

- 所有 Long ID 在进入状态管理前执行 `String(id)`。
- 不把业务 `LocalDateTime` 当 UTC；签名 URL 的 `Instant` 则按标准 UTC 解析。
- 把 `PhotoView.tagsJson` 解析成客户端 `tags`，解析失败回退为空数组。
- 忽略实体中的 `deleted` 和批次中的对象存储 key，不据此构造 URL。
- 只使用服务端返回的 `thumbnailUrl`、`downloadUrl`、图片 `url`。

### 20.3 上传与异步任务

- 客户端计算 64 位小写 SHA-256，创建票据后再直传。
- 直传的 `Content-Type` 与票据完全一致，不使用 API 客户端的 base URL 或 Bearer 拦截器改写签名请求。
- `complete-upload` 后轮询图片，批量 metadata 后轮询批次。
- 需求批量上传显式同时传 `requestId` 和需求的 `projectId`。
- 导出任务从 `data.id` 取 job ID，从查询响应的 `data.job.status` 取状态，从 `data.downloadUrl` 取下载地址。
- Blob URL 用完后释放。

### 20.4 业务状态与并发

- 更新项目、需求、图片元数据、校区、用户、通讯录成员、工时等时提交最近响应的 `version`。
- 收到 `409 RESOURCE_STATE_CONFLICT` 后重新拉取资源，不在客户端盲目增加 version 重试。
- 项目相册归属和采用分别调用，不把“加入项目”当成“已采用”。
- 取消采用后保留图片在项目相册中。
- 允许需求零图片提交，`requiredCount` 可空。
- 工时拍摄者和照片拍摄者都提交通讯录 contact ID，不提交自由文本姓名/学号。

### 20.5 权限界面

- A：全部后台和业务能力。
- M：项目/需求创建与审核、图库管理、采用、工时审核、统计导出、消息发送；部分写操作仍受“资源创建者”约束。
- C：本人校区接单、本人图片、本人填报工时；可把本人图片加入本人可见项目并采用。
- 对 `403` 做正常权限反馈，不把它统一当成登录过期；只有 `401` 才进入 refresh 流程。

## 21. 当前契约中容易误读的点

1. 所有普通业务成功目前是 HTTP 200，不是创建 201/删除 204。
2. ID 可能是 JSON 字符串，也可能是小整数；统一按字符串处理。
3. `PhotoView` 返回 `tagsJson` 和 `uploadedAt`，不是 `tags` 和 `createdAt`。
4. `GET /projects/{id}` 返回带计数的详情结构，与列表中的项目实体字段不完全相同。
5. C 可在需求列表看到同校区未接受需求，但详情接口要求已经参与。
6. `POST /requests/{id}/accept` 没有请求体和版本号。
7. 需求提交不要求存在图片。
8. 工时更新的 version 位于 query 参数，更新后状态固定回到 `DRAFT`。
9. 单张上传会由 `requestId` 推导项目；批量上传不会，批量需求上传必须显式传正确 `projectId`。
10. 单张上传和批量上传都会做全库 SHA-256 查重；批量重复项会标记失败并跳过，不新增 photo。
11. 单张下载 URL 接口没有 body；批量下载虽然接受 `purpose`，当前没有使用。
12. 导出任务查询响应是 `{ job, downloadUrl, expiresAt }`，不是扁平结构；任务当前不会显式进入 `PROCESSING` 或 `EXPIRED`。
13. 统计总览中的资源数量不受日期过滤，日期只影响工时统计。
14. 通知、邮件日志、管理员告警均为固定上限数组，不是分页接口。
15. 说明图片和消息图片读取需要认证；在 HTML `<img>` 中直接使用路径不会自动携带 Bearer header，跨客户端应使用认证 Blob 加载器。

## 22. 问卷与「上传文件」题

问卷发给系统内的成员填写（招募面向匿名访客，两者题目结构相同，共用 `formSchema` 和校验）。三个权限相互独立：

| 权限 | 能做什么 |
| --- | --- |
| `SURVEY_CREATE` | 新建、编辑、发布、结束问卷；删除草稿；选择发放对象 |
| `SURVEY_ACCESS` | 作为发放对象查看和填写问卷；每人每份一份答卷，问卷结束前可以修改 |
| `SURVEY_RESULT_VIEW` | 查看答卷、选择题统计，导出 Excel |

默认 A/M 三个都有，C 只有 `SURVEY_ACCESS`。校区范围（`dataScope=CAMPUS`）的发起人只能选与自己有共同授权校区的人；校区范围的结果查看人只看得到授权校区成员的答卷（列表、详情、统计、导出同一口径）。

### 22.1 发起人

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/surveys/audience` | 可选的发放对象：`{ candidates[], permissionGroups[], campuses[] }`，只含启用且持有 `SURVEY_ACCESS` 的账号 |
| POST | `/surveys` | 新建草稿 |
| PUT | `/surveys/{id}` | 编辑，请求体多一个 `version`；发布后 `formSchema` 不能再变，改名单时新增的人会收到站内通知 |
| POST | `/surveys/{id}/publish` | `{ version }`，至少一道题、至少一个发放对象；给名单上每个人发站内通知（跳转 `/surveys/{id}/fill`） |
| POST | `/surveys/{id}/close` | `{ version }`；结束后不能再提交，也不能再修改答卷 |
| DELETE | `/surveys/{id}?version=` | 只能删草稿 |

新建 / 编辑请求体：

```json
{
  "title": "秋季活动满意度调查",
  "description": "一句话描述，纯文本，≤1000",
  "introMarkdown": "## 简介，Markdown，可插 description-images",
  "formSchema": { "fields": [ { "id": "q1", "type": "SINGLE_CHOICE", "label": "满意度", "required": true, "options": ["满意", "一般"] } ] },
  "endsAt": "2026-10-05T23:59:59",
  "targetUserIds": ["2104506240687181825"]
}
```

`endsAt` 可为 `null`（一直开放到手动结束）。`targetUserIds` 里不在候选名单上的人会被拒绝。

### 22.2 管理与结果

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| GET | `/surveys?page&pageSize&keyword&status` | CREATE 或 RESULT_VIEW | 分页；只有 RESULT_VIEW 时看不到草稿 |
| GET | `/surveys/{id}` | CREATE 或 RESULT_VIEW | 带 `targetUserIds`、`targetCount`、`responseCount`、`open` |
| GET | `/surveys/{id}/targets` | CREATE 或 RESULT_VIEW | 发放名单和每人的提交情况 |
| GET | `/surveys/{id}/responses?page&pageSize&keyword` | RESULT_VIEW | 答卷列表，`keyword` 匹配姓名或账号；每项带 `submittedAt` 和 `modifiedAt` |
| GET | `/surveys/responses/{responseId}` | RESULT_VIEW | 单份答卷：冻结的 `formSchema`、`answers`、`files`（带临时下载地址）、`submittedAt`、`modifiedAt` |
| GET | `/surveys/{id}/summary` | RESULT_VIEW | 单选 / 多选题按选项计数 |
| GET | `/surveys/{id}/responses/export` | RESULT_VIEW | XLSX 二进制：「答卷」「未提交」「选择题统计」三个工作表；「答卷」里有「提交时间」「修改时间」两列 |

### 22.3 填写人（`SURVEY_ACCESS`）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/surveys/assigned` | 发给我的、已发布过的问卷，带 `submittedAt` |
| GET | `/surveys/{id}/fill` | 问卷内容、`uploadLimits`；交过的话带 `myResponse` |
| POST | `/surveys/{id}/files` | 「上传文件」题的直传票据，见 22.4 |
| POST | `/surveys/{id}/responses` | `{ answers }`，重复提交返回 `DUPLICATE_RESOURCE`（要改请用下面的 PUT） |
| PUT | `/surveys/{id}/responses/mine` | `{ answers }`，修改自己已经交过的答卷；没交过返回 `404` |

草稿、以及没发给自己的问卷一律返回 `404`。

**修改答卷只在问卷还开着的时候可以**，条件和第一次提交完全相同：问卷是 `PUBLISHED` 且没过 `endsAt`（响应里的 `open=true`）。过了截止时间或者被手动结束之后，`PUT` 和申请文件票据都返回 `RESOURCE_STATE_CONFLICT`，答卷就此定下来。没设 `endsAt` 的问卷可以一直改到发起人结束它。

修改是整份替换：请求体和提交时一样带全部题目的答案，走同一套校验。`submittedAt` 保持第一次提交的时间，最后一次修改的时间记在 `modifiedAt`（没改过为 `null`）。「上传文件」题带回原来的 `fileId` 表示留用，带新申请的 `fileId` 表示新增，没带回来的旧文件会从答卷里拿掉并由后台清理。

### 22.4 「上传文件」题（招募和问卷通用）

题型 `FILE_UPLOAD`，不能有 `options`。每题最多 10 个文件，单个 ≤ 50 MiB，任意格式，原样保存。

1. 申请票据：`POST /surveys/{id}/files`，或匿名招募 `POST /public/recruitments/{publicId}/drafts/{draftId}/files`（带 `X-Recruitment-Draft-Token`，有匿名限速）。请求体 `{ fieldId, fileName, contentType, size }`，响应 `{ fileId, fileName, uploadUrl, method, contentType, expiresAt }`。
2. 按票据 `PUT` 到 `uploadUrl`，`Content-Type` 必须用票据里的 `contentType`（服务端已规整过）。
3. 提交时该题答案传 `fileId` 数组。服务端核对文件属于这份答卷的这道题、对象确实存在且大小一致，再把答案存成 `[{ id, fileName, contentType, size }]`。同一个文件不能被第二份答卷引用。

签名过期后仍未被提交引用的文件，由定时任务连对象带记录一起清掉（`photolib.form-files.cleanup-enabled`，默认开启）。

## 23. 开放项目上传

持有 `PROJECT_OPEN_UPLOAD`（「向开放的项目上传图片和申报工时」，Flyway V86 只发给管理员组，其他权限组由管理员按需分配）的登录成员，向进行中的选题上传**本人**拍的照片、申报**本人**的工时。整组接口挂在这个权限上，没有的一律 `403`。

**只能传自己的。** 请求里没有、也不接受任何拍摄者 / 申报人字段（多传的字段被忽略）。拍摄者和申报人一律是当前账号：姓名取账号的显示姓名，学号取统一认证中心（PhotolibIdp）登记的学号。每次写操作都重新解析一遍身份；图片只认「上传账号是本人、拍摄者学号是本人、不是上传链接进来的」，批次只认「本人在这一页开的」，其他的一律当作不存在（`404`）。

**学号只存在统一认证中心。** PhotoLib 不存学号，按账号的 `idp_sub` 调认证中心的 `GET /api/v1/oauth/users/{id}`（客户端凭证），内存缓存 5 分钟，`GET /me` 总是重新读。认证中心还没有学号时，页面先让本人填一次，`PUT /me/student-id` 写回认证中心；认证中心只接受「还没有学号」的账号，已登记的、被别人占用的返回 `409`。认证中心要为 PhotoLib 勾选下发学号并允许补录，见 `backend/.env.example`。照片和工时行上照旧落一份姓名学号快照。

**同时进相册和总库。** 每张图写 `photo.project_id` 和一行 `photo_project`；校区按站内图库上传的规则取本人的校区。上传通道、大小和张数限额与站内一致（§9、§16.5）。

**标签与上传链接同一套规则**：预设和相册里已有的标签只是候选，可以自己造，保留标签 `deprecated` 不收（`400`）；改标签时保留标签原样留着，只在 `AVAILABLE` 时可改。ZIP 里的文件夹名可以识别成逐张标签（`itemTags`）。

| 方法 | 路径 | 请求 | 返回 |
| --- | --- | --- | --- |
| GET | `/open-project-uploads/me` | — | `{ displayName, studentId, needsStudentId, studentIdProblem }` |
| PUT | `/open-project-uploads/me/student-id` | `{ studentId }` | 同上 |
| GET | `/open-project-uploads/projects` | — | `[{ id, title, description, type }]`，进行中、不是「仅收公共照片」的选题 |
| GET | `/open-project-uploads/projects/{id}/tags` | — | `{ projectId, presetTags, existingTags }` |
| GET | `/open-project-uploads/projects/{id}/photos?page&pageSize` | — | `PageData<{ id, title, thumbnailUrl, status, takenAt, createdAt, tags }>`，本人在这个选题传的、处理中或已入库的图 |
| POST | `/open-project-uploads/projects/{id}/upload-tickets` | `{ fileName, contentType, size, sha256, takenAt? }` | `{ photoId, uploadUrl, method, contentType, expiresAt, status }` |
| POST | `/open-project-uploads/uploads/{photoId}/complete` | `{ title?, description?, tags? }` | `{ photoId, title, status, failureReason }` |
| GET | `/open-project-uploads/uploads/{photoId}` | — | 同上，轮询处理结果 |
| PUT | `/open-project-uploads/uploads/{photoId}/tags` | `{ tags }` | `{ photoId, tags }` |
| POST | `/open-project-uploads/projects/{id}/upload-batches` | `{ archiveFileName, archiveSize }` | `{ batchId, tickets[1] }` |
| POST | `/open-project-uploads/upload-batches/{batchId}/complete` | — | `{ batchId, status, totalCount, successCount, failureCount, failureReason, items }` |
| GET | `/open-project-uploads/upload-batches/{batchId}` | — | 同上；`WAITING_METADATA` 时 `items` 带 `{ itemId, originalFileName, folderPath }` |
| POST | `/open-project-uploads/upload-batches/{batchId}/finish` | `{ takenAt?, tags?, itemTags? }` | 同上 |
| POST | `/open-project-uploads/projects/{id}/worklogs` | `{ workDate, shootingMinutes, retouchingMinutes, remark? }` | `{ id, projectId, projectTitle, memberName, memberStudentId, workDate, shootingMinutes, retouchingMinutes, remark, status, rejectReason, createdAt }` |
| GET | `/open-project-uploads/worklogs?projectId=` | — | 本人在这一页申报过的工时 |

- 单张流程与上传链接相同：签票据 → `PUT` 到 `uploadUrl` → `complete` → 轮询。同一个文件重签：本人在同一选题没传完的续签新地址，已经交上去的直接回它的状态；与别人的图重复返回 `409 DUPLICATE_RESOURCE`，不透露是谁的。
- 开放项目上传开的批次标记为 `open_project_upload`，站内批量上传接口（§9.3、§9.4）对它一律 `403`，管理员也不例外——那边可以从通讯录任选拍摄者。
- 申报工时前要先在这个选题交过本人的图（不再是 `UPLOADING`），否则 `409`。工时直接落成 `SUBMITTED`，进部长和管理员的审核面板，`source=OPEN_PROJECT`（§11）。校验与站内填报相同：日期不晚于今天、两类分钟 `0..1440` 且不同时为 0、说明最多 1000。
- 选题不在进行中时，签票据、提交、改标签、整理批次和申报工时都返回 `409`。

## 24. 相机直传

下列路径相对 `/api/v1`，仅供 `photolib_ftp` 调用。使用 `X-PhotoLib-FTP-Token` 传入两端共享的 `PHOTOLIB_FTP_TOKEN`（最少 32 字符，留空禁用），`X-PhotoLib-Subject` 传入已通过 IdP 验证的成员 ID。普通登录令牌没有相机服务权限。服务凭据仅适用于这些接口。禁止把请求头转发到存储服务、浏览器或写入日志。

主站以 `app_user.idp_sub` 精确匹配启用的用户，沿用开放项目上传权限及身份校验。仅限公共照片的选题自动使用公共照片身份。选题与照片编号应按 64 位整数或十进制字符串处理，超出 JavaScript 安全整数范围时会返回字符串。

| 方法 | 路径 | 请求 | 响应 data |
| --- | --- | --- | --- |
| GET | `/ftp/projects` | 无 | `[{id,title,publicPhotosOnly}]`，仅进行中的选题 |
| POST | `/ftp/projects/{projectId}/tickets` | `{fileName,size,sha256,takenAt?}` | `{photoId,status,uploadUrl,method,contentType,expiresAt}` |
| POST | `/ftp/photos/{photoId}/complete` | 无 | `{id,status,failureReason}` |
| GET | `/ftp/photos/{photoId}` | 无 | `{id,status,failureReason}` |

1. 用原件文件名、字节数、64 位十六进制 SHA-256 申请票据。可传本地拍摄时间，如 `2026-10-01T09:30:00`。相机 RAW 的有效 EXIF 拍摄时间由服务端读出，缺失或在未来时保留票据时间。
2. 仅当状态为 `UPLOADING` 时，以返回的 `contentType` 将原始字节 PUT 到签名地址，然后调用提交接口。只有本人经相机路径创建的待上传票据可以从这里提交。已处理或处理中的重复请求可直接返回原状态。
3. 首次提交成功后，主站在同一事务内记录 `PROCESSING` 和相机队列待办，后台从对象存储拉取处理。已知 PUT 成功但提交回包丢失时，按 `photoId` 查状态。仅当仍为 `UPLOADING` 且没有 `failureReason` 时补调提交接口，无需重传原件。
4. `PROCESSING` 表示已排队或正在处理，可间隔数秒轮询，积压时适当延长间隔。以 `AVAILABLE` 或 `ARCHIVED` 确认入库。处理失败时可能回到 `UPLOADING` 并携带 `failureReason`。接口不下发图片预览和下载地址。

