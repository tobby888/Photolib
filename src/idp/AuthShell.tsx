import type { ReactNode } from 'react'
import { useBranding } from '../branding'
import Butterfly from './Butterfly'
import './authShell.css'

/** 与 PhotolibIdp 的 AuthShell 共用秋景和飞行构图。插画与表单分开，切换验证方式时不重播。 */
export default function AuthShell({ caption, children }: { caption?: ReactNode; children: ReactNode }) {
  const branding = useBranding()
  return <main className="idp-page">
    <div className="idp-sheet">
      <div className="idp-illustration">
        <div className="idp-flight-area" aria-hidden="true"><Butterfly /></div>
        <div className="idp-caption">
          <div className="idp-brand-title">{branding.title}</div>
          {caption}
        </div>
      </div>
      <section className="idp-form-area" aria-label={branding.title}>
        {children}
      </section>
    </div>
  </main>
}
