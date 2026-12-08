declare module 'liquid-gl' {
  export interface LiquidGLDragInfo {
    clientX?: number
    clientY?: number
    x: number
    y: number
  }

  export interface LiquidGLRendererLike {
    snapshotTarget?: HTMLElement | null
    canvas?: HTMLCanvasElement | null
    lenses?: LiquidGLLens[]
    captureSnapshot?: () => Promise<boolean> | boolean
    render?: () => void
    _destroyed?: boolean
  }

  export interface LiquidGLLens {
    el: HTMLElement
    renderer: LiquidGLRendererLike | null
    setTint: (color: string | null) => void
    setDraggable: (enabled: boolean) => void
    updateMetrics: () => void
    destroy: () => void
  }

  export interface LiquidGLInitOptions {
    engine?: 'auto' | 'webgpu' | 'webgl2' | 'webgl'
    snapshot?: string
    target: string
    resolution?: number
    zIndex?: number
    content?: string | boolean
    refraction?: number
    aberration?: number
    bevelDepth?: number
    bevelWidth?: number
    frost?: number
    shadow?: boolean
    specular?: boolean
    reveal?: 'none' | 'fade'
    tilt?: boolean
    tiltFactor?: number
    tiltEase?: number
    draggable?: boolean
    interaction?: 'none' | 'fluid'
    interactionStrength?: number
    interactionRadius?: number
    interactionViscosity?: number
    magnify?: number
    tint?: string | null
    helper?: boolean
    on?: {
      init?: (instance: LiquidGLLens) => void
      dragstart?: (instance: LiquidGLLens, info: LiquidGLDragInfo) => void
      drag?: (instance: LiquidGLLens, info: LiquidGLDragInfo) => void
      dragend?: (instance: LiquidGLLens, info: LiquidGLDragInfo) => void
    }
  }

  export interface LiquidGLFactory {
    (options: LiquidGLInitOptions): LiquidGLLens | LiquidGLLens[] | undefined
    registerDynamic: (elements: string | Element | Element[]) => void
    syncWith: (config?: Record<string, unknown>) => { lenis?: unknown; locomotiveScroll?: unknown } | undefined
  }

  const liquidGL: LiquidGLFactory
  export default liquidGL
}
