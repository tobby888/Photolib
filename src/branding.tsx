import { BulbOutlined, CameraOutlined, PictureOutlined, StarOutlined } from '@ant-design/icons'
import { cloneElement, createContext, useContext, useEffect, useState, type CSSProperties, type ReactElement, type ReactNode } from 'react'
import { api } from './api'
import type { BrandingSettings } from './types'

export const BRANDING_UPDATED_EVENT = 'branding-updated'

/** `public/favicon.svg`，打包后在站点根目录；与 index.html 里的 `<link rel="icon">` 同一个文件。 */
const DEFAULT_FAVICON = '/favicon.svg'

// Neutral placeholder used only until `/branding` answers, or when it fails: the
// product identity on every screen belongs to whatever the administrator set.
export const defaultBranding: BrandingSettings = {
  title: '摄影工作站', iconType: 'builtin', builtinIcon: 'camera', slogan: '影像协作平台',
}

interface GlyphProps { className?: string; style?: CSSProperties }

export const brandIcons: Record<BrandingSettings['builtinIcon'], ReactElement<GlyphProps>> = {
  camera: <CameraOutlined />, aperture: <svg viewBox="0 0 36 36" width="1em" height="1em" fill="currentColor" aria-hidden="true">
    {Array.from({ length: 6 }, (_, i) => <path key={i} transform={`rotate(${60 * i} 18 18)`}
      d="M2.5 11.65A16.75 16.75 0 0 1 14 1.73L19.76 11.65Z" />)}
  </svg>, picture: <PictureOutlined />,
  bulb: <BulbOutlined />, star: <StarOutlined />,
}

const BrandingContext = createContext<BrandingSettings>(defaultBranding)
const DetailTitleContext = createContext<((title: string) => void) | null>(null)

export function useBranding() {
  return useContext(BrandingContext)
}

/** 多个详情页并排时优先显示项目名或图片名，离开详情页后恢复站点标题。 */
export function useDetailTitle(title: string) {
  const setTitle = useContext(DetailTitleContext)
  useEffect(() => {
    setTitle?.(title)
    return () => setTitle?.('')
  }, [setTitle, title])
}

export function BrandingProvider({ children }: { children: ReactNode }) {
  const [branding, setBranding] = useState<BrandingSettings>(defaultBranding)
  const [detailTitle, setDetailTitle] = useState('')

  useEffect(() => {
    const loadBranding = () => void api<BrandingSettings>({ url: '/branding' })
      .then(setBranding).catch(() => setBranding(defaultBranding))
    loadBranding()
    window.addEventListener(BRANDING_UPDATED_EVENT, loadBranding)
    return () => window.removeEventListener(BRANDING_UPDATED_EVENT, loadBranding)
  }, [])

  useEffect(() => {
    if (!branding.nextIconRefreshAt) return
    const refreshAt = Date.parse(branding.nextIconRefreshAt)
    if (!Number.isFinite(refreshAt)) return
    const timer = window.setTimeout(() => {
      window.dispatchEvent(new Event(BRANDING_UPDATED_EVENT))
    }, Math.max(1000, refreshAt - Date.now() + 1000))
    return () => window.clearTimeout(timer)
  }, [branding.nextIconRefreshAt])

  useEffect(() => {
    document.title = [detailTitle, branding.title, branding.slogan].filter(Boolean).join(' · ')
  }, [detailTitle, branding.title, branding.slogan])

  // 浏览器标签页图标：上传了图片图标（含当天生效的定时图标）就用它，否则用 index.html 里的默认图标。
  const faviconType = branding.displayIconType ?? branding.iconType
  const faviconUrl = branding.displayIconUrl ?? branding.customIconUrl
  useEffect(() => {
    const link = document.querySelector<HTMLLinkElement>('link[rel="icon"]')
    if (!link) return
    link.href = faviconType === 'custom' && faviconUrl ? faviconUrl : DEFAULT_FAVICON
    link.type = faviconType === 'custom' && faviconUrl ? '' : 'image/svg+xml'
  }, [faviconType, faviconUrl])

  return <BrandingContext.Provider value={branding}>
    <DetailTitleContext value={setDetailTitle}>{children}</DetailTitleContext>
  </BrandingContext.Provider>
}

// The scheduled icon (`display*`) wins over the standing one whenever a rule is active today.
export function BrandGlyph({ branding, className, style }: {
  branding: BrandingSettings
  className?: string
  style?: CSSProperties
}) {
  const iconType = branding.displayIconType ?? branding.iconType
  const iconUrl = branding.displayIconUrl ?? branding.customIconUrl
  if (iconType === 'custom' && iconUrl) return <img className={className} style={style} src={iconUrl} alt="" />
  return cloneElement(brandIcons[branding.builtinIcon] || brandIcons.camera, { className, style })
}
