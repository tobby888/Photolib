import { Spin } from 'antd'
import { lazy, Suspense, type ComponentProps } from 'react'
import type MarkdownEditorType from './MarkdownEditor'

const MarkdownEditor = lazy(() => import('./MarkdownEditor'))

/**
 * 弹窗里的按需加载 Markdown 编辑器。
 * 保持与 Form.Item 兼容：由本组件直接接收 Form.Item 注入的 value/onChange 再透传给内部懒加载编辑器，
 * 避免列表页在用户未打开新建/编辑弹窗前就下载 150KB+ 的 react-markdown 与 remark-gfm。
 */
export default function LazyMarkdownEditor(props: ComponentProps<typeof MarkdownEditorType>) {
  return (
    <Suspense fallback={<div style={{ padding: '24px 0', textAlign: 'center' }}><Spin size="small" /></div>}>
      <MarkdownEditor {...props} />
    </Suspense>
  )
}
