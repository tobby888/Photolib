import dayjs from 'dayjs'
import { statSync } from 'node:fs'
import { join } from 'node:path'
import type { Notification, Photo, PhotoRequest, Project, User } from '../src/types'

export const user: User = {
  id: '11', username: 'demo', displayName: '林一舟', role: 'MINISTER', dataScope: 'GLOBAL',
  permissionGroupId: '2', permissionGroupCode: 'MINISTER', permissionGroupName: '摄影部',
  avatarUrl: '/api/v1/users/me/avatar', enabled: true,
  permissions: ['PROJECT_VIEW_ALL', 'PROJECT_CREATE', 'PROJECT_ADOPT', 'REQUEST_VIEW', 'REQUEST_CREATE',
    'PHOTO_VIEW', 'PHOTO_UPLOAD', 'PHOTO_DOWNLOAD', 'PROJECT_DOWNLOAD', 'WORKLOG_SUBMIT', 'WORKLOG_CONFIRM', 'DIRECTORY_VIEW'],
}

const date = (offset = 0, hour = 12) => dayjs().add(offset, 'day').startOf('day').hour(hour).format('YYYY-MM-DDTHH:mm:ss')
const base = { createdAt: date(-8), updatedAt: date(-1), createdBy: user.id, version: 1 }
export const campuses = ['东校区', '西校区', '南校区'].map((name, i) => ({
  ...base, name, id: String(i + 1), code: 'C' + i, enabled: true,
}))
export const members = ['林一舟', '江南', '吴可', '陈知夏', '陆遥', '许宁'].map((name, i) => ({
  ...base, name, id: String(i + 11), studentId: String(20260001 + i), enabled: true,
  campusId: campuses[i % 3].id, campusNames: [campuses[i % 3].name],
}))

const topics = [
  ['校园建筑图鉴', '收录新馆、教学楼与公共空间的光影变化。', '建筑', '校园'],
  ['冬季运动会', '赛场特写、比赛全景与场边花絮。', '运动', '纪实'],
  ['毕业季人物志', '记录毕业生的日常与集体记忆。', '人物', '毕业季'],
  ['山野观察计划', '摄影社户外采风作品选。', '自然', '风光'],
  ['冬日音乐节', '收录舞台表演与观众互动。', '演出', '社团'],
  ['开放实验室', '记录学生科研与实验室开放日。', '科研', '校园'],
]
export const projects: Project[] = topics.map(([title, description, ...tags], i) => ({
  ...base, id: String(i + 1), title, description, tags, type: i === 1 ? 'EVENT' : 'CREATION',
  status: i === 5 ? 'COMPLETED' : 'ACTIVE', createdAt: date(-5 - i * 3), pinned: i === 0,
}))
export const requests: PhotoRequest[] = ([
  ['图书馆新馆外景', '1', 0, 18, 'ACCEPTED'],
  ['游泳决赛现场', '2', 1, 12, 'PUBLISHED'],
  ['毕业生小组肖像', '3', 2, 17, 'SUBMITTED'],
  ['社团专场彩排', '5', 4, 16, 'ACCEPTED'],
  ['冬日山湖采风', '4', 5, 20, 'PUBLISHED'],
  ['实验室开放日', '6', -2, 17, 'COMPLETED'],
] as const).map(([title, projectId, days, hour, status], i) => ({
  ...base, id: String(i + 101), title, projectId, status, campusId: campuses[i % 3].id,
  deadline: date(days, hour), description: projects[Number(projectId) - 1].description, requiredCount: 5,
}))

const pictures = [
  ['lake', '湖畔晨雾', '4'], ['swimmer', '破水', '2'], ['gallery', '新馆的折线', '1'],
  ['team', '毕业这一天', '3'], ['sunset', '日落之前', '4'], ['forest', '林间小径', '4'],
  ['hoop', '终场一投', '2'], ['night', '星轨之下', '4'], ['study', '午后自习', '3'],
  ['field', '绿浪', '4'], ['courtyard', '球场几何', '2'], ['ocean', '潮汐', '4'],
  ['hall', '窗与廊', '1'], ['boat', '泛舟', '4'], ['lab', '器皿', '6'], ['library', '书架之间', '1'],
  ['event', '发布会现场', '6'], ['peak', '云涌山谷', '4'], ['mic', '开场之前', '5'], ['crowd', '热浪', '5'],
]
export const photos: Photo[] = pictures.map(([file, title, projectId], i) => {
  const member = members[(i + 1) % members.length]
  const project = projects.find(item => item.id === projectId)!
  const thumbnailUrl = '/mock/photos/' + file + '.webp'
  return {
    ...base, id: String(301 + i), title, projectId, description: '', uploadedBy: user.id, thumbnailUrl,
    requestId: requests.find(item => item.projectId === projectId)?.id,
    photographerName: member.name, photographerStudentId: member.studentId, campusId: member.campusId,
    takenAt: date(-i - 1, 8), createdAt: date(-i - 1), tags: project.tags ?? [], width: 1200, height: 800,
    size: statSync(join(process.cwd(), thumbnailUrl)).size, contentType: 'image/webp',
    storedFileName: file + '.webp', status: 'AVAILABLE', favorited: i % 3 === 0, adoptionCount: 0,
    relatedProjectIds: [projectId], relatedProjects: [{ id: projectId, title: project.title }],
  }
})
export const notifications: Notification[] = requests.slice(0, 3).map((item, i) => ({
  id: String(i + 1), eventType: 'REQUEST', title: item.title, content: item.description,
  actionUrl: '/requests/' + item.id, createdAt: date(-i, 8), readAt: i === 2 ? date(-1) : null,
}))
export const worklogs = requests.map((item, i) => ({
  ...base, id: item.id, requestId: item.id, requestTitle: item.title, projectId: item.projectId,
  projectTitle: projects.find(project => project.id === item.projectId)?.title,
  submittedAt: i === 0 ? null : date(-i, 9 + i), customProjectTitle: '',
  userId: i === 1 || i >= 4 ? members[1].id : user.id, userDisplayName: i === 1 || i >= 4 ? members[1].name : user.displayName,
  memberName: i >= 4 ? members[1].name : user.displayName, memberStudentId: members[i >= 4 ? 1 : 0].studentId,
  shareLinkId: i === 1 || i === 4 ? '21' : undefined, workDate: date(-i - 1).slice(0, 10),
  confirmedBy: i >= 4 ? user.id : undefined, rejectedAt: i === 4 ? date(-3, 10) : undefined,
  rejectReason: i === 4 ? '请核对拍摄时长' : undefined,
  resubmittedAt: i === 4 ? date(-3, 18) : undefined,
  shootingMinutes: 60 + i * 15, retouchingMinutes: 45, remark: '', status: i === 0 ? 'DRAFT' : i < 3 ? 'SUBMITTED' : 'CONFIRMED',
}))
export const featured = {
  ...base, id: '1', title: '冬季摄影展', requirementText: '每人选送三张校园纪实或自然风光作品。',
  requirementHtml: '<p>每人选送三张校园纪实或自然风光作品。</p>',
  startsAt: date(-15), endsAt: date(6), status: 'PUBLISHED', assignAll: true, entryLimit: 3,
  campusIds: [], userIds: [], documentStatus: 'PENDING', entryCount: 6, assignedToMe: false,
  submissionOpen: false, myEntryCount: 0, canManage: false, creatorDisplayName: user.displayName,
}
export const documents = [
  ['入库规范', '按选题整理照片，填写标题、拍摄时间与拍摄者。批量上传时，文件夹名可作为标签。'],
  ['需求交付', '在图片需求中打开对应任务，上传照片后核对张数与署名。'],
  ['工时填报', '按日期填写拍摄和修图用时，单位为分钟。'],
].map(([title, content], i) => ({
  ...base, title, content, publicId: String(i + 1), nodeType: 'DOCUMENT', children: [], breadcrumb: [title],
}))
