/**
 * Real-browser production Service Worker verification for cover cache isolation & hit behavior.
 *
 * Usage (after `npm run build`):
 *   node scripts/verify-cover-cache-sw.mjs
 *
 * Optional env:
 *   CHROME_PATH=/path/to/chrome-or-chromium
 */
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const webDir = path.resolve(__dirname, '..')
const distDir = path.join(webDir, 'dist')

if (!fs.existsSync(path.join(distDir, 'sw.js'))) {
  throw new Error(`Missing ${path.join(distDir, 'sw.js')}. Run "npm run build" first.`)
}

const PNG_1X1 = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8/5+hHgAHggJ/PchI7wAAAABJRU5ErkJggg==',
  'base64',
)

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.wasm': 'application/wasm',
}

function makeJwt(sub, jti) {
  const h = Buffer.from(JSON.stringify({ alg: 'HS256', typ: 'JWT' })).toString('base64url')
  const p = Buffer.from(JSON.stringify({ sub: String(sub), jti })).toString('base64url')
  return `${h}.${p}.sig`
}

function parseJwtSub(token) {
  if (!token) return null
  const parts = token.split('.')
  if (parts.length !== 3 || !parts[1]) return null
  try {
    const payload = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8'))
    return payload?.sub != null ? String(payload.sub) : null
  } catch {
    return null
  }
}

function findBrowser() {
  if (process.env.CHROME_PATH && fs.existsSync(process.env.CHROME_PATH)) return process.env.CHROME_PATH
  const candidates = [
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
    'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium',
    '/usr/bin/chromium-browser',
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  ]
  for (const p of candidates) {
    if (fs.existsSync(p)) return p
  }
  // Fallback: Playwright cached Chromium if present
  const pwRoots = [
    path.join(process.env.LOCALAPPDATA || '', 'ms-playwright'),
    path.join(os.homedir(), '.cache', 'ms-playwright'),
    path.join(os.homedir(), 'Library', 'Caches', 'ms-playwright'),
  ]
  for (const root of pwRoots) {
    if (!root || !fs.existsSync(root)) continue
    for (const entry of fs.readdirSync(root)) {
      if (!entry.startsWith('chromium-')) continue
      for (const rel of [
        path.join(entry, 'chrome-win', 'chrome.exe'),
        path.join(entry, 'chrome-win64', 'chrome.exe'),
        path.join(entry, 'chrome-linux', 'chrome'),
        path.join(entry, 'chrome-mac', 'Chromium.app', 'Contents', 'MacOS', 'Chromium'),
      ]) {
        const full = path.join(root, rel)
        if (fs.existsSync(full)) return full
      }
    }
  }
  throw new Error('No Chrome/Chromium/Edge binary found. Set CHROME_PATH to run real-browser SW verification.')
}

class CdpClient {
  constructor(wsUrl) {
    this.ws = new WebSocket(wsUrl)
    this.seq = 0
    this.pending = new Map()
    this.ready = new Promise((resolve, reject) => {
      this.ws.addEventListener('open', resolve)
      this.ws.addEventListener('error', reject)
    })
    this.ws.addEventListener('message', (ev) => {
      const msg = JSON.parse(String(ev.data))
      if (msg.id && this.pending.has(msg.id)) {
        const { resolve, reject } = this.pending.get(msg.id)
        this.pending.delete(msg.id)
        if (msg.error) reject(new Error(msg.error.message || JSON.stringify(msg.error)))
        else resolve(msg.result)
      }
    })
  }
  async send(method, params = {}) {
    await this.ready
    const id = ++this.seq
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ id, method, params }))
    })
  }
  async evalAsync(expression) {
    const res = await this.send('Runtime.evaluate', {
      expression,
      awaitPromise: true,
      returnByValue: true,
    })
    if (res.exceptionDetails) {
      throw new Error(res.exceptionDetails.exception?.description || res.exceptionDetails.text || 'Runtime.evaluate error')
    }
    return res.result?.value
  }
  close() {
    try { this.ws.close() } catch { /* ignore */ }
  }
}

const upstreamLog = []
let failUpstream = false
let holdNextTarget = null
let heldArrivedResolve = null
let heldReleasePromise = null
let heldReleaseResolve = null

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url || '/', 'http://127.0.0.1')
  if (url.pathname === '/api/proxy/image') {
    const sub = parseJwtSub(url.searchParams.get('token'))
    const target = url.searchParams.get('url')
    upstreamLog.push({
      path: url.pathname,
      cover: url.searchParams.get('cover'),
      target,
      tokenSub: sub,
      hasToken: url.searchParams.has('token'),
    })
    if (holdNextTarget && target === holdNextTarget) {
      holdNextTarget = null
      heldArrivedResolve?.()
      await heldReleasePromise
    }
    if (failUpstream) {
      req.destroy()
      return
    }
    res.writeHead(200, {
      'Content-Type': 'image/png',
      'Cache-Control': 'no-store',
      'X-Upstream-Sub': sub || 'none',
    })
    res.end(PNG_1X1)
    return
  }

  if (url.pathname === '/__sw_harness__.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    res.end('<!doctype html><html><body><p>SW Harness</p></body></html>')
    return
  }

  let filePath = path.join(distDir, url.pathname === '/' ? 'index.html' : url.pathname)
  if (!filePath.startsWith(distDir) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
    filePath = path.join(distDir, 'index.html')
  }
  const ext = path.extname(filePath)
  const headers = { 'Content-Type': MIME[ext] || 'application/octet-stream' }
  if (url.pathname === '/sw.js') headers['Service-Worker-Allowed'] = '/'
  res.writeHead(200, headers)
  fs.createReadStream(filePath).pipe(res)
})

const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'legado-sw-chrome-'))
let chromeProc = null
let cdp = null

try {
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const { port } = server.address()
  const baseUrl = `http://127.0.0.1:${port}`

  const browserBin = findBrowser()
  chromeProc = spawn(browserBin, [
    '--headless=new',
    '--disable-gpu',
    '--no-first-run',
    '--no-default-browser-check',
    '--remote-debugging-port=0',
    `--user-data-dir=${userDataDir}`,
    'about:blank',
  ], { stdio: ['ignore', 'pipe', 'pipe'] })

  const wsBrowserUrl = await new Promise((resolve, reject) => {
    let stderr = ''
    const timer = setTimeout(() => reject(new Error(`Timed out waiting for Chrome DevTools WS. stderr:\n${stderr}`)), 15_000)
    chromeProc.stderr.on('data', (chunk) => {
      stderr += chunk.toString()
      const m = stderr.match(/DevTools listening on (ws:\/\/[^\s]+)/)
      if (m) {
        clearTimeout(timer)
        resolve(m[1])
      }
    })
    chromeProc.once('exit', (code) => {
      clearTimeout(timer)
      reject(new Error(`Chrome exited early (${code}). stderr:\n${stderr}`))
    })
  })

  const dbgOrigin = new URL(wsBrowserUrl).origin.replace('ws://', 'http://')
  const targets = await (await fetch(`${dbgOrigin}/json/list`)).json()
  const pageTarget = targets.find((t) => t.type === 'page')
  assert.ok(pageTarget?.webSocketDebuggerUrl, 'No page target found in Chrome')

  cdp = new CdpClient(pageTarget.webSocketDebuggerUrl)
  await cdp.send('Page.enable')
  await cdp.send('Network.enable')
  await cdp.send('Runtime.enable')
  await cdp.send('Page.navigate', { url: `${baseUrl}/__sw_harness__.html` })

  // Wait for page load + register production /sw.js and take control
  await cdp.evalAsync(`(async () => {
    const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
    while (document.readyState !== 'complete') await sleep(20)
    const reg = await navigator.serviceWorker.register('/sw.js', { scope: '/' })
    await navigator.serviceWorker.ready
    if (!navigator.serviceWorker.controller) {
      const activated = reg.active || reg.waiting || reg.installing
      if (activated && activated.state !== 'activated') {
        await new Promise((resolve) => {
          activated.addEventListener('statechange', () => {
            if (activated.state === 'activated') resolve()
          })
        })
      }
    }
    return true
  })()`)

  // Reload once so the activated production SW controls the page
  await cdp.send('Page.reload', { ignoreCache: false })
  const controllerUrl = await cdp.evalAsync(`(async () => {
    const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
    for (let i = 0; i < 100; i++) {
      if (document.readyState === 'complete' && navigator.serviceWorker.controller) {
        return navigator.serviceWorker.controller.scriptURL
      }
      await sleep(50)
    }
    return null
  })()`)
  assert.equal(controllerUrl, `${baseUrl}/sw.js`, 'Production /sw.js must control the page')

  const setMeta = (uid, epoch, clearCovers = false) =>
    cdp.evalAsync(`(async () => {
      const c = await caches.open('covers-meta')
      await c.put('https://legado.local/__cover_auth__', new Response(JSON.stringify({ uid: ${JSON.stringify(uid)}, epoch: ${epoch} }), { headers: { 'Content-Type': 'application/json' } }))
      if (${clearCovers}) await caches.delete('covers-v2')
      return true
    })()`)

  const fetchCover = (token, targetUrl = 'https://cdn.example/book-1.png') =>
    cdp.evalAsync(`(async () => {
      const url = '/api/proxy/image?url=' + encodeURIComponent(${JSON.stringify(targetUrl)}) + '&cover=true&token=' + encodeURIComponent(${JSON.stringify(token)})
      try {
        const res = await fetch(url)
        const buf = await res.arrayBuffer()
        return { ok: res.ok, status: res.status, bytes: buf.byteLength, xSub: res.headers.get('X-Upstream-Sub') }
      } catch (e) {
        return { ok: false, status: 0, error: String(e) }
      }
    })()`)

  const listCoverKeys = () =>
    cdp.evalAsync(`(async () => {
      const has = await caches.has('covers-v2')
      if (!has) return []
      const c = await caches.open('covers-v2')
      return (await c.keys()).map((r) => r.url)
    })()`)

  const waitForCoverKeys = async (expectedCount, timeoutMs = 3000) => {
    const start = Date.now()
    while (Date.now() - start < timeoutMs) {
      const keys = await listCoverKeys()
      if (keys.length === expectedCount) return keys
      await new Promise((r) => setTimeout(r, 30))
    }
    return listCoverKeys()
  }

  const jwtA1 = makeJwt(101, 'a1')
  const jwtA2 = makeJwt(101, 'a2')
  const jwtB1 = makeJwt(202, 'b1')

  const report = []

  // Step 1: Account A initial fetch -> goes to upstream once and populates desensitized covers-v2
  await setMeta('101', 1, true)
  const r1 = await fetchCover(jwtA1)
  assert.equal(r1.status, 200)
  assert.equal(r1.bytes, PNG_1X1.length)
  assert.equal(upstreamLog.length, 1, 'First read must hit upstream once')
  const keysAfterR1 = await waitForCoverKeys(1)
  assert.equal(keysAfterR1.length, 1, 'covers-v2 must store 1 entry')
  assert.ok(keysAfterR1[0].includes('_u=101'), `Cache key must be scoped to _u=101, got ${keysAfterR1[0]}`)
  assert.ok(!keysAfterR1[0].includes('token=') && !keysAfterR1[0].includes(jwtA1), 'Cache key must strip JWT token')
  report.push({ step: '1. Account A first fetch', browserStatus: r1.status, upstreamTotal: upstreamLog.length, cacheKeys: keysAfterR1 })

  // Step 2: Account A second fetch with same token -> served from SW cache, 0 upstream hit
  const r2 = await fetchCover(jwtA1)
  assert.equal(r2.status, 200)
  assert.equal(r2.bytes, PNG_1X1.length)
  assert.equal(upstreamLog.length, 1, 'Second read must hit SW cache without reaching upstream')
  report.push({ step: '2. Account A second fetch (same token)', browserStatus: r2.status, upstreamTotal: upstreamLog.length })

  // Step 3: Account A fetch after token rotation (same sub=101, new token jwtA2) -> still SW cache hit
  const r3 = await fetchCover(jwtA2)
  assert.equal(r3.status, 200)
  assert.equal(r3.bytes, PNG_1X1.length)
  assert.equal(upstreamLog.length, 1, 'Same-account rotated token must still hit SW cache')
  report.push({ step: '3. Account A token rotation (jwtA2)', browserStatus: r3.status, upstreamTotal: upstreamLog.length })

  // Step 4: Offline read for Account A -> still readable from SW cache
  failUpstream = true
  await cdp.send('Network.emulateNetworkConditions', {
    offline: true, latency: 0, downloadThroughput: 0, uploadThroughput: 0,
  })
  const r4 = await fetchCover(jwtA2)
  assert.equal(r4.status, 200, 'Offline read for Account A must succeed from SW cache')
  assert.equal(r4.bytes, PNG_1X1.length)
  assert.equal(upstreamLog.length, 1, 'Offline read must not hit upstream')
  await cdp.send('Network.emulateNetworkConditions', {
    offline: false, latency: 0, downloadThroughput: -1, uploadThroughput: -1,
  })
  failUpstream = false
  report.push({ step: '4. Account A offline read', browserStatus: r4.status, upstreamTotal: upstreamLog.length })

  // Step 5: Mismatched/forged sub (jwtB1 while trusted context is A=101) -> cannot read or write cache
  const r5 = await fetchCover(jwtB1)
  assert.equal(r5.status, 200)
  assert.equal(upstreamLog.length, 2, 'Mismatched sub must bypass A cache and hit upstream')
  await new Promise((r) => setTimeout(r, 150))
  const keysAfterR5 = await listCoverKeys()
  assert.equal(keysAfterR5.length, 1, 'Untrusted sub must not write into covers-v2')
  report.push({ step: '5. Mismatched sub while trusted=101', browserStatus: r5.status, upstreamTotal: upstreamLog.length, cacheKeys: keysAfterR5 })

  // Step 6: Account switch A -> B (even before deleting covers-v2, B cannot reuse A's cached cover)
  await setMeta('202', 2, false)
  const r6b = await fetchCover(jwtB1)
  assert.equal(r6b.status, 200)
  assert.equal(upstreamLog.length, 3, 'Account B must not reuse Account A cached cover')
  // And stale Account A token under trusted context B must also not reuse A's cached cover
  const r6a = await fetchCover(jwtA1)
  assert.equal(r6a.status, 200)
  assert.equal(upstreamLog.length, 4, 'Stale Account A token under B context must not reuse A cache')
  report.push({ step: '6. Account switch A->B isolation (no cache delete)', browserStatusB: r6b.status, browserStatusOldA: r6a.status, upstreamTotal: upstreamLog.length })

  // Step 7: Logout (covers-meta uid=null, epoch=3, delete covers-v2) -> cannot reuse cached cover online or offline
  await setMeta(null, 3, true)
  const keysAfterLogout = await listCoverKeys()
  assert.equal(keysAfterLogout.length, 0, 'covers-v2 must be cleared on logout')
  // 7a. Online after logout: must hit upstream and must NOT re-populate covers-v2
  const r7Online = await fetchCover(jwtA1)
  assert.equal(r7Online.status, 200)
  assert.equal(upstreamLog.length, 5, 'Logged-out online fetch must not hit cache')
  await new Promise((r) => setTimeout(r, 150))
  assert.equal((await listCoverKeys()).length, 0, 'Logged-out fetch must not write into covers-v2')
  // 7b. Offline after logout (both CDP offline + upstream unreachable): must fail with no cache reuse
  failUpstream = true
  await cdp.send('Network.emulateNetworkConditions', {
    offline: true, latency: 0, downloadThroughput: 0, uploadThroughput: 0,
  })
  const r7a = await fetchCover(jwtA1)
  const r7b = await fetchCover(jwtB1)
  assert.equal(r7a.ok, false, 'Logged-out offline fetch with old A token must fail (no cache reuse)')
  assert.equal(r7b.ok, false, 'Logged-out offline fetch with old B token must fail (no cache reuse)')
  await cdp.send('Network.emulateNetworkConditions', {
    offline: false, latency: 0, downloadThroughput: -1, uploadThroughput: -1,
  })
  failUpstream = false
  report.push({ step: '7. Logout online & offline reuse check', onlineUpstreamTotal: 5, offlineOldAOk: r7a.ok, offlineOldBOk: r7b.ok, cacheKeysAfterLogout: await listCoverKeys() })

  // Step 8: In-flight cover request held on upstream -> logout -> release 200 OK -> cache must remain empty
  await setMeta('101', 10, true)
  const inflightTarget = 'https://cdn.example/book-inflight-logout.png'
  const arrived = new Promise((resolve) => { heldArrivedResolve = resolve })
  heldReleasePromise = new Promise((resolve) => { heldReleaseResolve = resolve })
  holdNextTarget = inflightTarget
  const inflightFetchPromise = fetchCover(jwtA1, inflightTarget)
  await arrived
  // Upstream request is now in-flight; execute logout (increment epoch, clear uid & covers-v2)
  await setMeta(null, 11, true)
  // Now release the held 200 OK cover response from upstream
  heldReleaseResolve()
  const r8 = await inflightFetchPromise
  assert.equal(r8.status, 200)
  // Give SW background waitUntil(cachePut) ample time to settle
  await new Promise((r) => setTimeout(r, 250))
  const keysAfterInflightLogout = await listCoverKeys()
  assert.equal(keysAfterInflightLogout.length, 0, 'In-flight cover response arriving after logout must NOT be written into covers-v2')
  report.push({ step: '8. In-flight cover held -> logout -> release 200', browserStatus: r8.status, cacheKeysAfterRelease: keysAfterInflightLogout })

  console.log('PASS [Real-Browser Production SW Cover Cache]')
  console.log(JSON.stringify({ browser: path.basename(browserBin), controllerUrl, report, upstreamRequests: upstreamLog.length }, null, 2))
} finally {
  cdp?.close()
  if (chromeProc && chromeProc.exitCode === null) {
    try { chromeProc.kill() } catch { /* ignore */ }
    await Promise.race([
      new Promise((resolve) => chromeProc.once('exit', resolve)),
      new Promise((resolve) => setTimeout(resolve, 2000)),
    ])
  }
  server.close()
  try {
    fs.rmSync(userDataDir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })
  } catch {
    /* ignore transient Windows file lock on temp profile */
  }
}
