import './loadingMark.css'

/** 对应 PhotolibIdp 的 LoadingMark。按钮内只显示图形，保留原按钮的无障碍名称。 */
export default function LoadingMark({ label }: { label?: string }) {
  return <span className="idp-loading-mark" aria-hidden={!label} role={label ? 'status' : undefined} aria-label={label}>
    {Array.from({ length: 13 }, (_, i) => <i key={i} />)}
  </span>
}
