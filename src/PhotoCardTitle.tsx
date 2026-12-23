import { Tooltip } from 'antd'
import { useEffect, useRef, useState } from 'react'
import { splitPhotoTitle } from './photoBrowse'
import './photoBrowse.css'

let lastHintClosed = 0

function clipped(node: HTMLElement) {
  return Array.from(node.children).some(part => part.scrollWidth > part.clientWidth)
}

export default function PhotoCardTitle({ title }: { title?: string }) {
  const label = title || '未命名图片'
  const [start, end] = splitPhotoTitle(label)
  const [open, setOpen] = useState(false)
  const heading = useRef<HTMLHeadingElement>(null)
  const timer = useRef<number | undefined>(undefined)
  // 借用封面的键盘焦点，不给每张图片增加一次 Tab。挂载只绑定事件，焦点到达才量宽。
  useEffect(() => {
    const node = heading.current
    const card = node?.closest('.photo-card, .delivery-gallery article')
    const cover = card?.querySelector<HTMLElement>('.photo-cover, .delivery-gallery article > div')
    const focus = (event: FocusEvent) => {
      const target = event.target
      if (node && target instanceof HTMLElement && (target === cover || target.matches('.ant-image'))
        && target.matches(':focus-visible') && clipped(node)) setOpen(true)
    }
    const close = () => setOpen(false)
    cover?.addEventListener('focusin', focus)
    cover?.addEventListener('focusout', close)
    return () => {
      window.clearTimeout(timer.current)
      cover?.removeEventListener('focusin', focus)
      cover?.removeEventListener('focusout', close)
    }
  }, [])
  useEffect(() => {
    if (!open) return
    const escape = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setOpen(false)
    }
    document.addEventListener('keydown', escape)
    return () => document.removeEventListener('keydown', escape)
  }, [open])

  function hide() {
    window.clearTimeout(timer.current)
    if (open) lastHintClosed = Date.now()
    setOpen(false)
  }

  // 只在用户停留时测量一张卡片；整墙渲染不做同步测量、不挂载 Tooltip。
  return <h5 ref={heading} className="ant-typography photo-card-line photo-card-title" aria-label={label}
    onPointerEnter={event => {
      if (event.pointerType !== 'mouse') return
      const node = event.currentTarget
      timer.current = window.setTimeout(() => {
        if (clipped(node)) setOpen(true)
      }, Date.now() - lastHintClosed < 400 ? 0 : 500)
    }}
    onPointerLeave={hide}>
    <span>{start}</span>{end && <span>{end}</span>}
    {open && <Tooltip title={label} open trigger={[]}>
      <span className="photo-title-anchor" aria-hidden />
    </Tooltip>}
  </h5>
}
