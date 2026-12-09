/**
 * 提取 Markdown 文本的纯文本摘要，供列表页卡片和表格行展示。
 * 独立为零依赖模块，避免列表页为了做摘要静态引入 150KB+ 的 react-markdown 渲染器。
 */
export function markdownExcerpt(value?: string | null) {
  if (!value) return ''
  return value
    .replace(/!\[[^\]]*]\([^)]*\)/g, '[图片]')
    .replace(/\[([^\]]+)]\([^)]*\)/g, '$1')
    .replace(/^#{1,6}\s+/gm, '')
    .replace(/[*_~`>|-]/g, '')
    .replace(/\s+/g, ' ')
    .trim()
}
