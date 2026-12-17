import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join } from 'node:path'
import type { Plugin } from 'vite'

// The loader starts native ES-module pthread workers at its own URL. Preserve the
// upstream relative filenames and fingerprint the entire directory as a unit.
export function vipsAssets(): Plugin {
  const require = createRequire(import.meta.url)
  const lib = dirname(require.resolve('wasm-vips/vips.wasm'))
  const files = new Map<string, Buffer>()
  for (const name of ['vips-es6.js', 'vips.wasm', 'vips-heif.wasm', 'vips-jxl.wasm', 'vips-resvg.wasm']) {
    files.set(name, readFileSync(join(lib, name)))
  }
  for (const name of ['LICENSE', 'THIRD-PARTY-NOTICES.md', 'versions.json']) {
    files.set(name, readFileSync(join(lib, '..', name)))
  }
  const digest = createHash('sha256')
  for (const [name, bytes] of files) digest.update(name).update(bytes)
  const dir = 'assets/vips-' + digest.digest('hex').slice(0, 16) + '/'
  // Signed OSS thumbnails are intentionally no-cors. credentialless, unlike
  // require-corp, still allows them without requiring bucket-wide CORP headers.
  const headers = {
    'Cross-Origin-Opener-Policy': 'same-origin',
    'Cross-Origin-Embedder-Policy': 'credentialless',
  }
  return {
    name: 'photolib:vips',
    config() {
      return {
        define: { __PHOTO_VIPS_URL__: JSON.stringify('/' + dir + 'vips-es6.js') },
        server: { headers }, preview: { headers },
      }
    },
    configureServer(server) {
      server.middlewares.use('/' + dir, (req, res, next) => {
        const name = req.url?.split('?')[0].slice(1) || ''
        const file = files.get(name)
        if (!file) return next()
        for (const [key, value] of Object.entries(headers)) res.setHeader(key, value)
        res.setHeader('Content-Type', name.endsWith('.wasm') ? 'application/wasm'
          : name.endsWith('.js') ? 'text/javascript' : 'text/plain')
        res.end(file)
      })
    },
    generateBundle() {
      for (const [name, source] of files) this.emitFile({ type: 'asset', fileName: dir + name, source })
    },
  }
}
