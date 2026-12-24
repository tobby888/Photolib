import { readFileSync } from 'node:fs'
import { defineConfig, type Connect } from 'vite'
import react from '@vitejs/plugin-react'
import { vipsAssets } from '../build/vipsAssets'
import { zipSync } from 'fflate'
import type { Adoption, AdoptionPhotographer, Photo, Project } from '../src/types'
import { planPhotoRemoval } from '../src/projectPhotoRemoval'
import { campuses, documents, featured, members, notifications, photos, projects, requests, user, worklogs } from './data'
import { adminReadModels, administrator, groups, layout, logs, metrics, users } from './admin'

// 图片只保存在当前预览进程，正式后端与对象存储均不参与。
const maxImageBytes = 20 * 1024 * 1024
const uploads = new Map<string, { photo: Photo; bytes?: Buffer }>()
const samples = new Map(photos.map(photo => [photo.id, readFileSync('.' + photo.thumbnailUrl)]))
const imageBytes = (id: string) => uploads.get(id)?.bytes ?? samples.get(id)
let nextPhotoId = 1000
let nextWorklogId = 1000 + worklogs.length
const adoptions: Adoption[] = []
let nextAdoptionId = 1

// 登录预览由当前标签页的查询参数选择，不切换整个 Mock 服务的模式。
const loginPreviews = new Map([
  ['sso', { enabled: true, idpOnly: true }],
  ['mixed', { enabled: true, idpOnly: false }],
  ['password', { enabled: false, idpOnly: false }],
])
const demoCallback = { code: 'mock-login', state: 'local-preview' }

const mockApi: Connect.NextHandleFunction = async (req, res) => {
  const { pathname: path, searchParams: params } = new URL(req.url!, 'http://localhost')
  const method = req.method
  const get = method === 'GET'
  const send = (data: unknown, status = 200) => {
    res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
    res.end(JSON.stringify({ data, code: status === 200 ? 'OK' : 'MOCK_ONLY',
      message: status === 200 ? 'OK' : '本地预览暂不支持此操作' }))
  }
  const read = async () => {
    const parts = []
    for await (const chunk of req) parts.push(chunk)
    return JSON.parse(Buffer.concat(parts).toString())
  }
  const paginate = (rows: unknown[]) => {
    const number = Number(params.get('page')) || 1
    const pageSize = Number(params.get('pageSize')) || 24
    return { page: number, pageSize, total: rows.length, totalPages: Math.ceil(rows.length / pageSize),
      items: rows.slice((number - 1) * pageSize, number * pageSize) }
  }
  const page = (rows: unknown[]) => send(paginate(rows))
  const matches = (key: string, value?: string) => !params.get(key) || params.get(key) === value
  const keyword = params.get('keyword')?.trim().toLowerCase() || ''
  const search = (item: Project | Photo) => [item.title, item.description, ...item.tags ?? [],
    ...('photographerName' in item ? [item.storedFileName, item.photographerName, item.photographerStudentId] : [])]
    .some(text => text?.toLowerCase().includes(keyword))
  const [, resource, id, action, subAction] = path.split('/')
  const now = new Date().toISOString()

  const query = new URL(req.headers.referer || 'http://localhost').searchParams
  const admin = query.get('role') === 'admin'
  if (path === '/auth/me') return send(admin ? administrator : user)
  if (admin) {
    if (path === '/admin-dashboard/layout') {
      if (method === 'PUT') {
        const draft = await read()
        if (draft.version !== layout.version) return send(null, 409)
        layout.layout = draft.layout
        layout.version = (layout.version ?? 0) + 1
        layout.updatedAt = now
      }
      if (method === 'DELETE') Object.assign(layout, { version: null, layout: null, updatedAt: null })
      return send(layout)
    }
    if (get && path === '/admin-dashboard/metrics') return send(metrics())
    if (get && path === '/users') return page(users.filter(item =>
      matches('permissionGroupId', item.permissionGroupId) && [item.displayName, item.username, item.email]
        .some(value => value.toLowerCase().includes(keyword))))
    if (get && path === '/audit-logs') return page(logs.filter(row => matches('resourceType', row.resourceType)
      && matches('actionName', row.actionName) && matches('action', row.action) && matches('success', String(row.success))
      && JSON.stringify(row).toLowerCase().includes(keyword)))
    if (get && ['/database-backups', '/database-restores', '/performance/snapshots',
      '/oss-consistency/records', '/oss-consistency/legacy-student-ids'].includes(path)) return page([])
    if (get && resource === 'permission-groups' && groups.some(item => item.id === id)) return send(groups.find(item => item.id === id))
    if (get) {
      const models = adminReadModels()
      if (models.has(path)) return send(models.get(path))
    }
  }
  const idp = loginPreviews.get(query.get('preview') ?? '') ?? { enabled: admin, idpOnly: admin }
  if (path === '/auth/idp/config') return send({ ...idp, registerUrl: '' })
  if (method === 'POST' && idp.enabled && path === '/auth/idp/start') {
    // 仅进入本页的 Hash 路由，忽略请求中的跳转地址。
    await new Promise(resolve => setTimeout(resolve, 400))
    return send({ authorizeUrl: `#/auth/callback?${new URLSearchParams(demoCallback)}` })
  }
  if (method === 'POST' && idp.enabled && path === '/auth/idp/exchange') {
    const { code, state } = await read()
    if (code !== demoCallback.code || state !== demoCallback.state) return send(null, 400)
    await new Promise(resolve => setTimeout(resolve, 1400))
    return send({ user: admin ? administrator : user, accessToken: 'local-preview' })
  }
  if (admin && method === 'POST' && ['/auth/idp/sync', '/auth/idp/sync/refresh'].includes(path)) {
    return send({ enabled: true, lastAttemptAt: now, lastSyncedAt: now, synced: users.length, skipped: 0, problems: [],
      studentIdReleased: true, studentIds: Object.fromEntries(members.map(member => [member.id, member.studentId])) })
  }
  if (path === '/auth/logout') return send(null)
  if (path === '/auth/login') return send({ user, accessToken: 'local-preview' })
  if (path === '/users/me/avatar') {
    res.writeHead(200, { 'Content-Type': 'image/webp' })
    return res.end(readFileSync('mock/photos/avatar.webp'))
  }
  if (path === '/branding') return send({
    title: 'PhotoLib', slogan: '校园摄影工作站', iconType: 'builtin', builtinIcon: 'aperture',
    loginHeadline: '校园影像档案', loginNotice: '本地预览，请使用虚构信息。',
  })
  if (path === '/upload-limits') return send({ PHOTO_IMAGE_MAX_BYTES: maxImageBytes })
  if (path === '/preview-generation/status') return send({ status: 'IDLE' })
  if (get && path === '/campuses') return send(campuses)
  if (path === '/campus-members' || path === '/campus-members/deduped') {
    return send(members.filter(item => matches('campusId', item.campusId)))
  }
  if (resource === 'notifications') {
    if (!id) return send(notifications)
    if (id === 'unread-count') return send({ count: notifications.filter(item => !item.readAt).length })
    if (id === 'read-all' || action === 'read') {
      notifications.filter(item => id === 'read-all' || item.id === id).forEach(item => { item.readAt ??= now })
      return send(null)
    }
    return send(notifications.find(item => item.id === id))
  }
  if (resource === 'projects') {
    if (!id && method === 'POST') {
      const data = await read()
      const project: Project = { ...data, id: String(projects.length + 1), createdAt: now, updatedAt: now,
        createdBy: user.id, version: 1, description: data.description || '', tags: data.tags || [] }
      projects.unshift(project)
      return send(project)
    }
    const withCounts = projects.map(item => ({
      ...item, requestCount: requests.filter(request => request.projectId === item.id).length,
      photoCount: photos.filter(photo => photo.relatedProjectIds?.includes(item.id)).length,
      adoptionCount: adoptions.filter(adoption => adoption.projectId === item.id).length, selectors: [], canSelect: false,
    }))
    if (!id && get) return page(withCounts.filter(item => matches('status', item.status) && search(item))
      .sort((a, b) => Number(!!b.pinned) - Number(!!a.pinned)))
    if (get && id && !action) return send(withCounts.find(item => item.id === id))
    const project = projects.find(item => item.id === id)
    const adopted = adoptions.filter(item => item.projectId === id)
    if (project && action === 'adoptions') {
      if (get && subAction === 'photographers') {
        const authors = new Map<string, AdoptionPhotographer>()
        for (const { photographerStudentId, photographerName } of adopted) {
          if (!photographerStudentId) continue
          const count = authors.get(photographerStudentId)?.adoptedCount ?? 0
          authors.set(photographerStudentId, { photographerStudentId, photographerName, adoptedCount: count + 1 })
        }
        return send([...authors.values()])
      }
      if (get) return page(adopted)
      if (method === 'POST') {
        const { photoIds } = await read()
        const created = photos.filter(photo => photoIds.includes(photo.id) && photo.relatedProjectIds?.includes(id)
          && !adopted.some(item => item.photoId === photo.id)).map(photo => {
          photo.adoptionCount = (photo.adoptionCount ?? 0) + 1
          return { id: String(nextAdoptionId++), photoId: photo.id, projectId: id, adoptedBy: user.id,
            photographerStudentId: photo.photographerStudentId, photographerName: photo.photographerName,
            createdAt: now, adoptedAt: now }
        })
        adoptions.push(...created)
        return send(created)
      }
      if (method === 'DELETE') {
        const entry = adopted.find(item => item.id === subAction)
        if (entry) {
          adoptions.splice(adoptions.indexOf(entry), 1)
          const photo = photos.find(item => item.id === entry.photoId)
          if (photo) photo.adoptionCount = Math.max(0, (photo.adoptionCount ?? 0) - 1)
        }
        return send(null)
      }
    }
    if (project && !action && method === 'PUT') {
      const changes = await read()
      Object.assign(project, changes, { version: project.version + 1, updatedAt: now })
      return send(project)
    }
    if (project && action === 'status' && method === 'POST') {
      project.status = (await read()).status
      return send(project)
    }
    if (project && action === 'pin') {
      project.pinned = method === 'PUT'
      return send(null)
    }
    if (project && action === 'photos' && method === 'POST') {
      const { photoIds, targetProjectId, mode } = await read()
      if (subAction && !['remove', 'transfer'].includes(subAction)) return send(null, 501)
      const selected = photos.filter(photo => photoIds.includes(photo.id) && (!subAction || photo.relatedProjectIds?.includes(id)))
      const target = subAction === 'transfer' ? projects.find(item => item.id === targetProjectId) : project
      if (!target || (subAction === 'transfer' && target.id === id)) return send(null, 400)
      let copied = 0
      if (subAction !== 'remove') {
        for (const item of selected) {
          if (item.relatedProjectIds?.includes(target.id)) continue
          item.relatedProjectIds?.push(target.id)
          item.relatedProjects?.push({ id: target.id, title: target.title })
          copied++
        }
      }
      if (!subAction) return send(null)
      const plan = planPhotoRemoval(selected, id, new Set(adopted.map(item => item.photoId)))
      const removed = subAction === 'remove' || mode === 'MOVE' ? plan.removable : []
      for (const item of selected.filter(photo => removed.includes(photo.id))) {
        item.relatedProjectIds = item.relatedProjectIds?.filter(value => value !== id)
        item.relatedProjects = item.relatedProjects?.filter(value => value.id !== id)
      }
      return send(subAction === 'remove'
        ? { removed: removed.length, skippedAdopted: plan.adopted.length, skippedUploadedHere: plan.uploadedHere.length }
        : { copied, alreadyInTarget: selected.length - copied, skipped: photoIds.length - selected.length,
          removed: removed.length, keptAdopted: plan.adopted.length, keptUploadedHere: plan.uploadedHere.length })
    }
    if (project && action === 'requests' && method === 'POST') {
      const data = await read()
      const batchId = data.campusIds ? data.batchId ?? String(requests.length + 101) : undefined
      const results = (data.campusIds || [data.campusId]).map((campusId: string) => {
        const request = { ...data, id: String(requests.length + 101), projectId: id, campusId, batchId,
          createdAt: now, createdBy: user.id, status: data.campusIds ? 'PUBLISHED' : 'DRAFT', version: 1 }
        requests.unshift(request)
        return { campusId, request, success: true }
      })
      return send(data.campusIds ? results : results[0].request)
    }
  }
  if (resource === 'requests' && get) {
    if (!id) return page(requests.filter(item => matches('projectId', item.projectId) && matches('status', item.status)))
    if (id === 'assignable-users') return send([user])
    if (action === 'tag-options') return send({ restricted: false, tags: [] })
    return send(requests.find(item => item.id === id))
  }
  if (path === '/photos/upload-tickets' && method === 'POST') {
    const data = await read()
    if (!['image/jpeg', 'image/png', 'image/gif'].includes(data.contentType) || data.size > maxImageBytes) return send(null, 400)
    const photoId = String(nextPhotoId++)
    const url = '/api/v1/demo-images/' + photoId
    const author = members.find(member => member.id === data.photographerContactId)
    const project = projects.find(item => item.id === data.projectId)
    uploads.set(photoId, { photo: {
      id: photoId, title: data.fileName, description: '', storedFileName: data.fileName,
      createdAt: now, updatedAt: now, version: 1, size: data.size, tags: [], favorited: false,
      photographerName: author?.name ?? '公共照片', photographerStudentId: author?.studentId ?? '',
      status: 'AVAILABLE', thumbnailUrl: url, contentType: data.contentType, takenAt: data.takenAt,
      uploadedBy: user.id, projectId: project?.id, requestId: data.requestId, campusId: author?.campusId,
      relatedProjectIds: project ? [project.id] : [], relatedProjects: project ? [{ id: project.id, title: project.title }] : [],
    } })
    return send({ photoId, uploadUrl: url, contentType: data.contentType, method: 'PUT' })
  }
  if (resource === 'demo-images') {
    const file = uploads.get(id)
    if (!file) return send(null, 404)
    if (method === 'PUT') {
      const parts = []
      let size = 0
      for await (const chunk of req) {
        size += chunk.length
        if (size > maxImageBytes) return send(null, 413)
        parts.push(chunk)
      }
      file.bytes = Buffer.concat(parts)
      return send(null)
    }
    res.writeHead(200, { 'Content-Type': file.photo.contentType, 'Cache-Control': 'no-store' })
    return res.end(file.bytes)
  }
  if (resource === 'photos' && action === 'complete-upload' && method === 'POST') {
    const file = uploads.get(id)
    if (!file?.bytes) return send(null, 400)
    const { title, description, tags } = await read()
    Object.assign(file.photo, { title: title || file.photo.title, description: description || '', tags: tags ?? [] })
    if (!photos.includes(file.photo)) photos.unshift(file.photo)
    return send(file.photo)
  }
  if (path === '/photos/batch-download' && method === 'POST') {
    const { photoIds } = await read()
    return send({ id: photos.filter(item => photoIds.includes(item.id)).map(item => item.id).join('-') })
  }
  if (resource === 'export-jobs') {
    if (!action) return send({ job: { status: 'SUCCEEDED' }, downloadUrl: '/api/v1/export-jobs/' + id + '/archive' })
    const files: Record<string, Uint8Array> = {}
    for (const item of photos.filter(photo => id.split('-').includes(photo.id))) {
      const bytes = imageBytes(item.id)
      const name = item.id + '-' + item.storedFileName.replaceAll(/[\\/:*?"<>|]/g, '_')
      if (bytes) files[name] = bytes
    }
    res.writeHead(200, { 'Content-Type': 'application/zip', 'Content-Disposition': 'attachment; filename=photos.zip' })
    return res.end(zipSync(files, { level: 0 }))
  }
  if (resource === 'photos') {
    const available = photos.filter(item => params.get('favoritesOnly') !== 'true' || item.favorited)
    if (id === 'photographers') return send([...new Set(available.map(item => item.photographerName))])
    if (!id && get) {
      const tags = params.getAll('tags')
      const names = params.getAll('photographers')
      return page(available.filter(item =>
        search(item) && matches('status', item.status) && matches('requestId', item.requestId)
        && (!params.get('projectId') || item.relatedProjectIds?.includes(params.get('projectId')!))
        && matches('adopted', String(!!item.adoptionCount))
        && matches('inProject', String(!!item.relatedProjectIds?.length))
        && (!names.length || names.includes(item.photographerName))
        && (!tags.length || tags[params.get('tagMatch') === 'ANY' ? 'some' : 'every'](tag => item.tags.includes(tag)))
        && item.takenAt.slice(0, 10) >= (params.get('takenFrom') || '')
        && item.takenAt.slice(0, 10) <= (params.get('takenTo') || '9999-12-31')))
    }
    if (id === 'batch-tags' && method === 'POST') {
      const { photoIds, addTags, removeTags } = await read()
      return send(photos.filter(item => photoIds.includes(item.id)).map(item => {
        item.tags = [...new Set<string>([...item.tags, ...addTags])].filter(tag => !removeTags.includes(tag))
        return { id: item.id, tags: item.tags, version: ++item.version }
      }))
    }
    const photo = photos.find(item => item.id === id)
    if (admin && photo && action === 'admin-metadata' && method === 'PUT') {
      const { version, title, description, photographerName, photographerStudentId, takenAt, campusId, tags, syncAdoptions } = await read()
      if (version !== photo.version) return send(null, 409)
      Object.assign(photo, { title, description, photographerName, photographerStudentId, takenAt, campusId, tags,
        updatedAt: now, version: photo.version + 1 })
      if (syncAdoptions) {
        for (const adoption of adoptions) {
          if (adoption.photoId === id) Object.assign(adoption, { photographerName, photographerStudentId })
        }
      }
      return send(photo)
    }
    if (admin && photo && !action && method === 'DELETE') {
      // 预览只改内存中的列表，示例文件留在原处。
      photos.splice(photos.indexOf(photo), 1)
      uploads.delete(id)
      for (let i = adoptions.length - 1; i >= 0; i--) {
        if (adoptions[i].photoId === id) adoptions.splice(i, 1)
      }
      return send(null)
    }
    if (photo && action === 'technical-info' && get) return send({
      // 仅演示照片带模拟参数，上传的本地文件留空。
      capture: samples.has(photo.id) ? {
        make: 'SONY', model: 'ILCE-7M4', lens: 'FE 70–200mm F2.8 GM OSS II', aperture: 2.8,
        exposureSeconds: 1 / 1250, iso: 800, focalLength: 135, equivalent35mm: 135, exposureBias: -1 / 3,
        exposureProgram: 1, whiteBalance: 0, metering: 5, flash: 16, colorSpace: 'sRGB',
        dateTimeOriginal: photo.takenAt, software: '本地示例',
      } : null,
      indexed: false, bitDepth: samples.has(photo.id) ? 8 : null, hasAlpha: samples.has(photo.id) ? false : null,
    })
    if (photo && action === 'favorite') {
      photo.favorited = method === 'PUT'
      return send(null)
    }
    if (photo && action === 'download-url') return send({ downloadUrl: '/api/v1/photos/' + id + '/download' })
    if (photo && action === 'download' && get) {
      const bytes = imageBytes(id)
      if (!bytes) return send(null, 404)
      res.writeHead(200, { 'Content-Type': photo.contentType,
        'Content-Disposition': "attachment; filename*=UTF-8''" + encodeURIComponent(photo.storedFileName) })
      return res.end(bytes)
    }
    if (photo && get) return send(photo)
  }
  if (path === '/worklogs/members') return send(members.map(member => ({ ...member, displayName: member.name })))
  if (path === '/worklogs/mine/availability' && get) return send(true)
  if (path === '/worklogs/mine' && get) {
    const studentId = members[0].studentId
    const reviews = params.get('scope') === 'REVIEWED'
    const mine = worklogs.filter(item => reviews ? item.confirmedBy === user.id : item.memberStudentId === studentId).map(item => {
      const request = item.shareLinkId ? undefined : requests.find(r => r.id === item.requestId)
      const customProject = !!item.customProjectTitle
      const projectTitle = item.customProjectTitle || projects.find(p => p.id === item.projectId)?.title
      const submittedAt = item.submittedAt
      const reviewedAt = item.status === 'CONFIRMED' ? item.updatedAt : null
      const submission = { action: 'SUBMITTED', at: submittedAt, reviewedByMe: false, backfilled: false,
        shootingMinutes: item.shootingMinutes, retouchingMinutes: item.retouchingMinutes }
      const history = [
        ...submittedAt ? [submission] : [],
        ...item.rejectedAt ? [{ action: 'REJECTED', at: item.rejectedAt, backfilled: false, reviewedByMe: true,
          reason: item.rejectReason }] : [],
        ...item.resubmittedAt ? [{ ...submission, at: item.resubmittedAt }] : [],
        ...reviewedAt ? [{ action: 'CONFIRMED', at: reviewedAt, backfilled: false, reviewedByMe: item.confirmedBy === user.id }] : [],
      ]
      return { ...item, projectId: customProject ? null : item.projectId, projectTitle,
        source: item.shareLinkId ? 'SHARE_LINK' : 'IN_APP', requestTitle: request?.title, customProject, backfilled: false,
        campusName: campuses.find(c => c.id === request?.campusId)?.name,
        submittedAt: history.findLast(event => event.action === 'SUBMITTED')?.at, reviewedAt, history }
    })
    const inRange = (at: string) => (!params.get('from') || at.slice(0, 10) >= params.get('from')!)
      && (!params.get('to') || (at && at.slice(0, 10) <= params.get('to')!))
    const reviewDate = (item: typeof mine[number]) => item.history.findLast(event => event.reviewedByMe
      && matches('reviewAction', event.action) && (params.get('dateField') !== 'REVIEWED_AT' || inRange(event.at || '')))?.at
    const date = (item: typeof mine[number]) => params.get('dateField') === 'WORK_DATE'
      ? item.workDate : (params.get('dateField') === 'REVIEWED_AT' ? reviewDate(item) : item.submittedAt) || ''
    const rows = mine.filter(item => (!reviews || reviewDate(item)) && matches('projectId', item.projectId ?? undefined)
      && matches('customProjectTitle', item.customProjectTitle)
      && [item.memberName, item.memberStudentId, item.projectTitle, item.requestTitle, item.remark]
        .some(text => text?.toLowerCase().includes(keyword))
      && inRange(date(item)))
      .sort((a, b) => date(b).localeCompare(date(a)) || Number(b.id) - Number(a.id))
    const totals = [...new Set(rows.map(item => item.status))].map(status => {
      const selected = rows.filter(item => item.status === status)
      return { status, count: selected.length,
        minutes: selected.reduce((sum, item) => sum + item.shootingMinutes + item.retouchingMinutes, 0) }
    })
    const options = new Map(mine.map(item => [item.projectId ?? 'custom:' + item.projectTitle,
      { id: item.projectId, title: item.projectTitle }]))
    return send({ studentId, records: paginate(rows.filter(item => matches('status', item.status))), totals,
      projects: [...options.values()] })
  }
  if (method === 'POST' && (path === '/worklogs' || (resource === 'requests' && action === 'worklogs'))) {
    const values = await read()
    const member = members.find(item => item.id === values.memberContactId)
    const request = requests.find(item => item.id === id)
    worklogs.unshift({ ...values, id: String(nextWorklogId++), createdAt: now, updatedAt: now, version: 1,
      submittedAt: values.status === 'DRAFT' ? null : now,
      memberName: member?.name, memberStudentId: member?.studentId, userId: user.id,
      requestId: request?.id, requestTitle: request?.title, projectId: request?.projectId })
    return send(null)
  }
  if (resource === 'worklogs' && method === 'DELETE' && id && !action) {
    const index = worklogs.findIndex(item => item.id === id)
    if (index < 0) return send(null, 404)
    worklogs.splice(index, 1)
    return send(null)
  }
  if (resource === 'worklogs' && method === 'POST' && ['submit', 'confirm', 'reject'].includes(action)) {
    const item = worklogs.find(item => item.id === id)
    if (!item) return send(null, 404)
    const { version, reason } = await read()
    if (version !== item.version || (action !== 'submit' && item.status !== 'SUBMITTED')) return send(null, 409)
    if (action === 'submit') Object.assign(item, { status: 'SUBMITTED', [item.rejectedAt ? 'resubmittedAt' : 'submittedAt']: now })
    if (action === 'confirm') Object.assign(item, { status: 'CONFIRMED', confirmedBy: user.id })
    if (action === 'reject') Object.assign(item, { status: 'REJECTED', rejectedAt: now, rejectReason: reason, resubmittedAt: undefined })
    item.updatedAt = now
    item.version++
    return send(item)
  }
  if (path === '/worklogs' && get) return page(worklogs.filter(item => matches('status', item.status)
    && matches('projectId', item.projectId) && matches('requestId', item.requestId)
    && matches('source', item.shareLinkId ? 'SHARE_LINK' : 'IN_APP')
    && matches('campusId', requests.find(request => request.id === item.requestId)?.campusId)
    && item.workDate >= (params.get('from') || '') && item.workDate <= (params.get('to') || '9999-12-31')
    && [item.memberName, item.memberStudentId, item.requestTitle, item.remark, item.projectTitle]
      .some(value => value?.toLowerCase().includes(keyword))))
  if (path === '/featured-collections') return page(matches('status', featured.status)
    && featured.title.includes(keyword) ? [featured] : [])
  if (path === '/featured-collections/1') return send(featured)
  if (path === '/featured-collections/1/entries') return send(photos.slice(0, 6).sort((a, b) => Number(a.campusId) - Number(b.campusId)).map(item => ({
    ...item, photoId: item.id, photoAvailable: true, photoTitle: item.title, previewUrl: item.thumbnailUrl,
    collectionId: '1', campusName: campuses.find(campus => campus.id === item.campusId)?.name,
    idea: item.tags.join(' · '), location: item.title, submittedBy: user.id, submittedAt: item.createdAt,
  })))
  if (path === '/public/docs') return send(documents)
  if (path.startsWith('/public/docs/')) return send(documents.find(item => item.publicId === action))
  if (path === '/public/doc-files' || (get && path === '/feedback')) return page([])
  if (get && path.startsWith('/teaching/materials')) return send([])
  send(null, 501)
}

// 预览使用独立的 Vite 配置，无后端代理。只给预览页注入示例身份。
export default defineConfig({
  // 只预构建当前工作站入口，避免将后端构建产物、旧版站点和演示素材当作前端页面扫描。
  optimizeDeps: { entries: ['index.html'] },
  server: {
    host: '127.0.0.1', port: 5178, strictPort: true,
    watch: { ignored: ['**/backend/**', '**/photowarehouse/**', '**/video/**', '**/.shot-profile*/**'] },
  },
  define: { 'import.meta.env.VITE_API_BASE_URL': JSON.stringify('/api/v1') },
  plugins: [react(), vipsAssets(), {
    name: 'photolib-local-review',
    apply: 'serve',
    transformIndexHtml() {
      return [{ tag: 'script', injectTo: 'head-prepend', children: `
        {
          const query = new URLSearchParams(location.search)
          const preview = ${JSON.stringify([...loginPreviews.keys()])}.includes(query.get('preview'))
          if (!preview) {
            localStorage.setItem('photolib_access_token', 'local-preview')
            localStorage.setItem('photolib_user', JSON.stringify(query.get('role') === 'admin'
              ? ${JSON.stringify(administrator)} : ${JSON.stringify(user)}))
          } else if (['', '#/login', '#/auth/callback'].includes(location.hash.split('?')[0])) {
            localStorage.removeItem('photolib_access_token')
            localStorage.removeItem('photolib_user')
          }
        }
      ` }]
    },
    configureServer(server) {
      server.middlewares.use('/api/v1', (req, res, next) => {
        Promise.resolve(mockApi(req, res, next)).catch(next)
      })
    },
  }],
})
