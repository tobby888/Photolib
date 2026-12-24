import { useLayoutEffect, useRef } from 'react'
import { animateButterfly } from './flight'
import wing from './wing.txt?raw'
import './butterfly.css'

// 沿原图第 30 列拆分，保留每行的前导空格，让翅尖能够独立弯折。
const rows = wing.trimEnd().split(/\r?\n/)
const base = rows.map(row => row.slice(0, 30)).join('\n')
const tip = rows.map(row => row.slice(30)).join('\n')
const body = `°               °
   ·         ·
    ·       ·
     :     :
      :   :
       : :
       @@@
      8@@@8
       @@@
       @@@
       8@8
       x@x
       o8o
        8
        o
        :`

export default function Butterfly() {
  const path = useRef<HTMLDivElement>(null)

  useLayoutEffect(() => {
    const element = path.current
    if (!element?.animate || !window.matchMedia) return
    return animateButterfly(element, window.matchMedia('(prefers-reduced-motion: reduce)'))
  }, [])

  return <div className="idp-butterfly-path" aria-hidden="true" ref={path}>
    <div className="idp-butterfly">
      <div className="idp-butterfly-flight">
        {['left', 'right'].map(side =>
          <div key={side} className={side === 'left' ? 'idp-butterfly-wing idp-butterfly-left' : 'idp-butterfly-wing'}>
            <span>{base}</span><span className="idp-butterfly-tip">{tip}</span>
          </div>)}
        <span className="idp-butterfly-body">{body}</span>
      </div>
    </div>
  </div>
}
