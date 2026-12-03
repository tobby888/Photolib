import type {
  SalaryCalculationDetail, SalaryLine, SalaryProjectFormula, SalaryProjectGroup, SalaryProjectOption,
} from './types'

/**
 * 统计面板「工资计算」的展示辅助。金额由后端按公式算好、存成快照（见 SalaryCalculationService），
 * 公式的解析和校验也只在后端做（SalaryFormula）；前端只负责格式化、编辑框插入和明细筛选。
 */

/** 和后端 `SalaryFormula.DEFAULT` 一致；接口没取到时的兜底。 */
export const DEFAULT_SALARY_FORMULA = 'max(工时 * 20, 被引张数 * 10)'
/** 和后端 `SalaryFormula.MAX_LENGTH` 一致。 */
export const SALARY_FORMULA_MAX_LENGTH = 500

const yuanFormat = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

/** 金额：千分位、两位小数，例如 `1,234.50`。 */
export function formatYuan(value: number | null | undefined): string {
  return yuanFormat.format(Number(value) || 0)
}

/** 分钟换成小时，最多两位小数、去掉末尾的 0，例如 90 → `1.5`。 */
export function minutesToHours(minutes: number | null | undefined): string {
  return String(Number(((Number(minutes) || 0) / 60).toFixed(2)))
}

/** 计算规则的一句话说明。 */
export function salaryRule(formula: string): string {
  return `每位成员在每个选题的工资 = ${formula}（单位元，小于 0 按 0 计，四舍五入到分）`
}

/**
 * 在编辑框的选区 `[start, end)` 处插入一段字段名或函数，返回新文本和光标位置。
 * 函数片段（以 `()` 结尾）把光标放进括号里，接着就能写参数；插入点紧挨着前面的字段 / 数字时补一个空格。
 */
export function insertSnippet(text: string, start: number, end: number, snippet: string): { text: string; cursor: number } {
  const from = Math.max(0, Math.min(start, text.length))
  const to = Math.max(from, Math.min(end, text.length))
  const before = text.slice(0, from)
  const after = text.slice(to)
  const needsSpace = /[\p{L}\p{N}_)]$/u.test(before)
  const piece = (needsSpace ? ' ' : '') + snippet
  const cursor = before.length + piece.length - (snippet.endsWith('()') ? 1 : 0)
  return { text: before + piece + after, cursor }
}

const normalize = (value: string) => value.trim().toLowerCase()

function lineMatches(line: SalaryLine, keyword: string) {
  return normalize(line.memberName).includes(keyword) || normalize(line.studentId ?? '').includes(keyword)
}

/**
 * 按选题看时的筛选：关键词同时匹配选题标题和成员（姓名、学号）。标题命中的选题整组保留；
 * 只命中成员的选题只留下命中的那几行。没有关键词时原样返回。
 */
export function filterProjects(projects: SalaryProjectGroup[], keyword: string): SalaryProjectGroup[] {
  const key = normalize(keyword)
  if (!key) return projects
  const result: SalaryProjectGroup[] = []
  for (const project of projects) {
    if (normalize(project.projectTitle).includes(key)) {
      result.push(project)
      continue
    }
    const lines = project.lines.filter(line => lineMatches(line, key))
    if (lines.length) result.push({ ...project, lines })
  }
  return result
}

// ---- 按选题设置公式 ----

/**
 * 各选题单独设置的公式：选题分组键（`p:<id>` / `c:<名字>`）→ 公式。不在里面的选题沿用统一公式。
 * 只存「和统一公式不同」的那些：设成和统一公式一样、或者留空，都等于恢复统一公式。
 */
export type ProjectFormulaMap = Readonly<Record<string, string>>

const hasOwn = (map: ProjectFormulaMap, key: string) => Object.prototype.hasOwnProperty.call(map, key)

/** 两条公式写的是不是同一条（后端按去掉首尾空白后的原文存）。 */
export function sameFormula(a: string, b: string): boolean {
  return a.trim() === b.trim()
}

/** 这个选题单独设置的公式；没有单独设置、或者和统一公式相同时为 `null`。 */
export function ownFormula(key: string, overrides: ProjectFormulaMap, unified: string): string | null {
  if (!hasOwn(overrides, key)) return null
  const formula = overrides[key]
  return formula.trim() && !sameFormula(formula, unified) ? formula : null
}

/** 这个选题实际会用的公式。 */
export function effectiveFormula(key: string, overrides: ProjectFormulaMap, unified: string): string {
  return ownFormula(key, overrides, unified) ?? unified
}

/**
 * 给 `keys` 这几个选题设置同一条公式（单个修改、批量修改都走这里），返回新的对照表，**别的选题原样不动**。
 * 公式留空或和统一公式相同，等于让这几个选题恢复统一公式。
 */
export function setProjectFormulas(overrides: ProjectFormulaMap, keys: readonly string[], formula: string,
  unified: string): ProjectFormulaMap {
  const next: Record<string, string> = { ...overrides }
  const value = formula.trim()
  for (const key of keys) {
    if (!value || sameFormula(value, unified)) delete next[key]
    else next[key] = value
  }
  return next
}

/** 让 `keys` 这几个选题恢复统一公式，别的选题不动。 */
export function clearProjectFormulas(overrides: ProjectFormulaMap, keys: readonly string[]): ProjectFormulaMap {
  const next: Record<string, string> = { ...overrides }
  for (const key of keys) delete next[key]
  return next
}

/** 在 `projects` 里单独设置了公式的选题数（只数和统一公式不同的）。 */
export function countOwnFormulas(projects: readonly SalaryProjectOption[], overrides: ProjectFormulaMap,
  unified: string): number {
  return projects.filter(project => ownFormula(project.key, overrides, unified) !== null).length
}

/** 接口给的列表转成对照表（后面的覆盖前面的）。 */
export function projectFormulaMap(list: readonly SalaryProjectFormula[] | null | undefined): ProjectFormulaMap {
  const map: Record<string, string> = {}
  for (const item of list ?? []) if (item.key && item.formula?.trim()) map[item.key] = item.formula.trim()
  return map
}

/** 提交计算时带上的单独公式：只带和统一公式不同的。不在本期的选题后端会忽略。 */
export function projectFormulaPayload(overrides: ProjectFormulaMap, unified: string): SalaryProjectFormula[] {
  return Object.keys(overrides)
    .filter(key => ownFormula(key, overrides, unified) !== null)
    .map(key => ({ key, formula: overrides[key].trim() }))
}

/** 选题的结束日期（`YYYY-MM-DD`），自定义选题为空串。 */
export function projectDate(project: Pick<SalaryProjectOption, 'completedAt'>): string {
  return project.completedAt ? project.completedAt.slice(0, 10) : ''
}

/**
 * 选题清单的搜索：关键词匹配选题名称、结束日期（例如 `2026-10`），输入「自定义」可以找出全部自定义选题，
 * 输入「单独」可以找出单独设置了公式的选题。没有关键词时原样返回。
 */
export function filterProjectOptions(projects: readonly SalaryProjectOption[], keyword: string,
  overrides: ProjectFormulaMap = {}, unified = ''): readonly SalaryProjectOption[] {
  const key = normalize(keyword)
  if (!key) return projects
  return projects.filter(project => normalize(project.projectTitle).includes(key)
    || projectDate(project).includes(key)
    || (!project.projectId && tagMatches('自定义选题', key))
    || (ownFormula(project.key, overrides, unified) !== null && tagMatches('单独设置公式', key)))
}

/** 「自定义」「单独」这类标签词：至少打两个字、从开头匹配，免得打一个「选」字就把它们全带出来。 */
function tagMatches(tag: string, keyword: string) {
  return keyword.length >= 2 && tag.startsWith(keyword)
}

/**
 * 勾选 / 取消勾选一批选题（例如「选中全部筛选结果」），**不动这批以外已经勾着的**——
 * 先搜一个关键词勾几个、再换个关键词接着勾，前面勾的还在。顺序保持先勾的在前。
 */
export function toggleKeys(selected: readonly string[], keys: readonly string[], checked: boolean): string[] {
  if (checked) {
    const present = new Set(selected)
    return [...selected, ...keys.filter(key => !present.has(key))]
  }
  const removing = new Set(keys)
  return selected.filter(key => !removing.has(key))
}

/** 某位成员在各个选题里的明细行（按成员看时展开用），顺序沿用选题顺序。 */
export function linesOfMember(detail: SalaryCalculationDetail, memberKey: string): SalaryLine[] {
  return detail.projects.flatMap(project => project.lines.filter(line => line.memberKey === memberKey))
}
