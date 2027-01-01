import { defineConfig, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'
import { VitePWA } from 'vite-plugin-pwa'
import { fileURLToPath, URL } from 'node:url'
import { cpSync, createReadStream, existsSync, statSync } from 'node:fs'
import { join, normalize, resolve } from 'node:path'

/**
 * PDF 阅读用到的 pdf.js 资源（中文 PDF 的字符映射表、标准字体、图像解码 wasm）：
 * 开发时直接从 node_modules 提供，构建时复制到 dist/pdfjs/。
 */
function pdfjsAssets(): Plugin {
  const src = fileURLToPath(new URL('./node_modules/pdfjs-dist', import.meta.url))
  const dirs = ['cmaps', 'standard_fonts', 'wasm', 'iccs']
  let outDir = 'dist'
  return {
    name: 'pdfjs-assets',
    configResolved(c) {
      outDir = resolve(c.root, c.build.outDir)
    },
    configureServer(server) {
      server.middlewares.use('/pdfjs/', (req, res, next) => {
        const rel = normalize(decodeURIComponent((req.url ?? '').split('?')[0])).replace(/^[\\/]+/, '')
        const file = join(src, rel)
        if (!dirs.includes(rel.split(/[\\/]/)[0]) || !file.startsWith(src) || !existsSync(file) || !statSync(file).isFile()) return next()
        if (file.endsWith('.wasm')) res.setHeader('Content-Type', 'application/wasm')
        createReadStream(file).pipe(res)
      })
    },
    closeBundle() {
      for (const d of dirs) cpSync(join(src, d), join(outDir, 'pdfjs', d), { recursive: true })
    },
  }
}

// 开发时把 /api 代理到后端（默认 18080，可用 LEGADO_API 覆盖）
const api = process.env.LEGADO_API || 'http://127.0.0.1:18080'

export default defineConfig({
  plugins: [
    vue({
      // Cap 人机验证的 <cap-widget> 是原生 Web Component
      template: { compilerOptions: { isCustomElement: (tag) => tag === 'cap-widget' } },
    }),
    pdfjsAssets(),
    VitePWA({
      // 有新版本时由页面提示用户刷新，避免阅读中被强制刷新
      registerType: 'prompt',
      includeAssets: ['favicon.svg', 'favicon.ico', 'apple-touch-icon-180x180.png', 'wakelock.mp4'],
      manifest: {
        id: '/',
        name: '阅读 Web',
        short_name: '阅读',
        description: '网页版阅读：书源、书架与离线阅读',
        lang: 'zh-CN',
        start_url: '/',
        scope: '/',
        display: 'standalone',
        background_color: '#f6f1e7',
        theme_color: '#f6f1e7',
        icons: [
          { src: 'pwa-64x64.png', sizes: '64x64', type: 'image/png' },
          { src: 'pwa-192x192.png', sizes: '192x192', type: 'image/png' },
          { src: 'pwa-512x512.png', sizes: '512x512', type: 'image/png' },
          { src: 'maskable-icon-512x512.png', sizes: '512x512', type: 'image/png', purpose: 'maskable' },
        ],
      },
      workbox: {
        globPatterns: ['**/*.{js,mjs,css,html,svg,png,ico,woff2,webmanifest}'],
        // m3u8 播放库只在听书时按需加载（离线时本来就无法播放在线音频），不预缓存
        globIgnores: ['**/hls-*.js', '**/dash.all.min-*.js', '**/mpegts-*.js', 'pdfjs/**'],
        maximumFileSizeToCacheInBytes: 5 * 1024 * 1024,
        // 页面路由离线时回退到 index.html；接口、OPDS（含带查询参数的根路径与子路径）与开放接口文档不走回退
        navigateFallback: '/index.html',
        navigateFallbackDenylist: [/^\/api\//, /^\/openapi\//, /^\/opds(?:\/|\?|$)/],
        cleanupOutdatedCaches: true,
        runtimeCaching: [
          {
            // pdf.js 的字符映射表、字体：用到时缓存，离线读 PDF 也能用
            urlPattern: ({ url }) => url.pathname.startsWith('/pdfjs/'),
            handler: 'CacheFirst',
            options: { cacheName: 'pdfjs', expiration: { maxEntries: 300 }, cacheableResponse: { statuses: [200] } },
          },
          {
            // 书架封面图片：按已确认的可信账号上下文隔离缓存键、剥离 JWT，并拦截登出在途响应回写；
            // 订阅源列表缩略图（rssSourceId）不进离线封面缓存，避免慢图源被 SW 留住连接。
            urlPattern: ({ url }) =>
              url.pathname === '/api/proxy/image' &&
              url.searchParams.get('cover') === 'true' &&
              !url.searchParams.has('rssSourceId'),
            handler: 'CacheFirst',
            options: {
              cacheName: 'covers-v2',
              expiration: { maxEntries: 500, maxAgeSeconds: 60 * 60 * 24 * 60 },
              cacheableResponse: { statuses: [200] },
              plugins: [
                {
                  cacheKeyWillBeUsed: async ({ request, mode, state }: { request: Request; mode?: string; state?: Record<string, unknown> }) => {
                    const u = new URL(request.url)
                    const token = u.searchParams.get('token')
                    u.searchParams.delete('token')
                    let tokenSub: string | null = null
                    if (token) {
                      try {
                        const parts = token.split('.')
                        if (parts.length === 3 && parts[1]) {
                          const b64 = parts[1].replace(/-/g, '+').replace(/_/g, '/')
                          const pad = b64 + '='.repeat((4 - (b64.length % 4)) % 4)
                          const payload = JSON.parse(atob(pad))
                          if (payload && payload.sub != null) tokenSub = String(payload.sub)
                        }
                      } catch {
                        tokenSub = null
                      }
                    }
                    let trustedUid: string | null = null
                    let trustedEpoch: number | null = null
                    try {
                      const metaCache = await caches.open('covers-meta')
                      const metaRes = await metaCache.match('https://legado.local/__cover_auth__')
                      if (metaRes) {
                        const meta = await metaRes.json()
                        if (meta && typeof meta.uid === 'string' && meta.uid) trustedUid = meta.uid
                        if (meta && typeof meta.epoch === 'number') trustedEpoch = meta.epoch
                      }
                    } catch {
                      trustedUid = null
                      trustedEpoch = null
                    }
                    const verified = !!trustedUid && trustedEpoch !== null && tokenSub === trustedUid
                    if (verified) {
                      u.searchParams.set('_u', trustedUid!)
                      if (state) {
                        if (mode === 'write') {
                          state.writeVerified = true
                          state.writeUid = trustedUid
                          state.writeEpoch = trustedEpoch
                        } else {
                          state.readVerified = true
                          state.readUid = trustedUid
                          state.readEpoch = trustedEpoch
                        }
                      }
                    } else {
                      u.searchParams.set('_untrusted', `${Date.now()}-${Math.random()}`)
                      if (state) {
                        if (mode === 'write') state.writeVerified = false
                        else state.readVerified = false
                      }
                    }
                    return u.href
                  },
                  cachedResponseWillBeUsed: async ({ request, cachedResponse, state }: { request: Request; cachedResponse?: Response; state?: Record<string, unknown> }) => {
                    if (!cachedResponse) return null
                    try {
                      // Workbox passes the transformed cache key request (token stripped, _u set) here.
                      const u = new URL(request.url)
                      if (u.searchParams.has('_untrusted')) return null
                      const keyUid = u.searchParams.get('_u')
                      if (!keyUid) return null
                      if (!state || state.readVerified !== true || state.readUid !== keyUid || typeof state.readEpoch !== 'number') return null
                      const metaCache = await caches.open('covers-meta')
                      const metaRes = await metaCache.match('https://legado.local/__cover_auth__')
                      if (!metaRes) return null
                      const meta = await metaRes.json()
                      if (!meta || typeof meta.uid !== 'string' || meta.uid !== keyUid || meta.epoch !== state.readEpoch) return null
                      return cachedResponse
                    } catch {
                      return null
                    }
                  },
                  requestWillFetch: async ({ request, event, state }: { request: Request; event?: Event; state?: Record<string, unknown> }) => {
                    if (state) {
                      let tokenSub: string | null = null
                      try {
                        const u = new URL(request.url)
                        const token = u.searchParams.get('token')
                        if (token) {
                          const parts = token.split('.')
                          if (parts.length === 3 && parts[1]) {
                            const b64 = parts[1].replace(/-/g, '+').replace(/_/g, '/')
                            const pad = b64 + '='.repeat((4 - (b64.length % 4)) % 4)
                            const payload = JSON.parse(atob(pad))
                            if (payload && payload.sub != null) tokenSub = String(payload.sub)
                          }
                        }
                      } catch {
                        tokenSub = null
                      }
                      state.fetchTokenSub = tokenSub
                      try {
                        const metaCache = await caches.open('covers-meta')
                        const metaRes = await metaCache.match('https://legado.local/__cover_auth__')
                        if (metaRes) {
                          const meta = await metaRes.json()
                          state.fetchUid = typeof meta?.uid === 'string' && meta.uid ? meta.uid : null
                          state.fetchEpoch = typeof meta?.epoch === 'number' ? meta.epoch : null
                        }
                      } catch {
                        state.fetchUid = null
                        state.fetchEpoch = null
                      }
                    }
                    // 透传客户端取消信号并加 9s 兜底超时，防止离开书架后 SW 留住慢封面连接占满 HTTP/1.1 并发槽
                    const reqSignal = (event as { request?: Request } | undefined)?.request?.signal ?? request.signal
                    const timeoutSignal = typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function'
                      ? AbortSignal.timeout(9000)
                      : undefined
                    const signal = reqSignal && timeoutSignal && typeof AbortSignal.any === 'function'
                      ? AbortSignal.any([reqSignal, timeoutSignal])
                      : (reqSignal ?? timeoutSignal)
                    const init = { priority: 'low' } as RequestInit
                    if (signal) init.signal = signal
                    return new Request(request, init)
                  },
                  cacheWillUpdate: async ({ request, response, state }: { request: Request; response: Response; state?: Record<string, unknown> }) => {
                    if (!response || response.status !== 200) return null
                    const startUid = state?.fetchUid
                    const startEpoch = state?.fetchEpoch
                    if (typeof startUid !== 'string' || !startUid || typeof startEpoch !== 'number') return null
                    if (state?.fetchTokenSub !== startUid) return null
                    if (state?.writeVerified !== true || state.writeUid !== startUid || state.writeEpoch !== startEpoch) return null
                    try {
                      const u = new URL(request.url)
                      const token = u.searchParams.get('token')
                      if (!token) return null
                      const parts = token.split('.')
                      if (parts.length !== 3 || !parts[1]) return null
                      const b64 = parts[1].replace(/-/g, '+').replace(/_/g, '/')
                      const pad = b64 + '='.repeat((4 - (b64.length % 4)) % 4)
                      const payload = JSON.parse(atob(pad))
                      if (!payload || String(payload.sub ?? '') !== startUid) return null
                      const metaCache = await caches.open('covers-meta')
                      const metaRes = await metaCache.match('https://legado.local/__cover_auth__')
                      if (!metaRes) return null
                      const meta = await metaRes.json()
                      if (!meta || meta.uid !== startUid || meta.epoch !== startEpoch) return null
                      return response
                    } catch {
                      return null
                    }
                  },
                },
              ],
            },
          },
        ],
      },
    }),
  ],
  resolve: {
    alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
  },
  server: {
    port: 15173,
    proxy: {
      // ws: true —— 远程浏览器的画面走 WebSocket
      '/api': { target: api, changeOrigin: true, ws: true },
      '/openapi': { target: api, changeOrigin: true },
    },
  },
  build: {
    chunkSizeWarningLimit: 1500,
  },
})
