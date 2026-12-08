/**
 * Controlled-timing race regression suite for:
 *   1. stores/auth.ts (fetchMe account switch & logout delayed success/failure fallback)
 *   2. components/SourceConfigModal.vue (in-flight save serialization before v1 login/action,
 *      reopen saving/running reset, and v1/v2 ownership isolation across source switch)
 *
 * Usage:
 *   node scripts/verify-auth-source-config.mjs
 */
import assert from 'node:assert/strict'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const webDir = path.resolve(__dirname, '..')

// Minimal DOM + browser API harness before loading Vue runtime-dom
globalThis.Node = class {}
globalThis.Element = class extends globalThis.Node {}
globalThis.HTMLElement = class extends globalThis.Element {}
globalThis.SVGElement = class extends globalThis.Element {}
globalThis.MathMLElement = class extends globalThis.Element {}

const storage = new Map()
globalThis.localStorage = {
  getItem: (k) => (storage.has(k) ? storage.get(k) : null),
  setItem: (k, v) => storage.set(k, String(v)),
  removeItem: (k) => storage.delete(k),
  clear: () => storage.clear(),
}
globalThis.sessionStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} }
globalThis.location = new URL('http://localhost/')
globalThis.history = { state: {} }
Object.defineProperty(globalThis, 'navigator', {
  configurable: true,
  value: { onLine: true, language: 'zh-CN', userAgent: 'Mozilla/5.0' },
})
globalThis.window = globalThis
window.innerWidth = 1280
window.innerHeight = 800
window.addEventListener = () => {}
window.removeEventListener = () => {}
window.matchMedia = () => ({ matches: false, addEventListener() {}, removeEventListener() {} })

// In-memory CacheStorage stub for covers-meta / covers-v2 verification
const cacheMap = new Map()
globalThis.caches = {
  async open(name) {
    if (!cacheMap.has(name)) cacheMap.set(name, new Map())
    const store = cacheMap.get(name)
    return {
      async put(req, res) {
        const key = typeof req === 'string' ? req : req.url
        store.set(key, res.clone())
      },
      async match(req) {
        const key = typeof req === 'string' ? req : req.url
        const hit = store.get(key)
        return hit ? hit.clone() : undefined
      },
      async keys() {
        return [...store.keys()].map((u) => new Request(u))
      },
    }
  },
  async delete(name) {
    return cacheMap.delete(name)
  },
  async has(name) {
    return cacheMap.has(name)
  },
}

function createFakeNode(extra = {}) {
  return {
    parentNode: null,
    nextSibling: null,
    style: {},
    children: [],
    setAttribute() {},
    removeAttribute() {},
    appendChild(c) { c.parentNode = this; this.children.push(c); return c },
    removeChild(c) { const i = this.children.indexOf(c); if (i >= 0) this.children.splice(i, 1); c.parentNode = null; return c },
    insertBefore(c) { c.parentNode = this; this.children.push(c); return c },
    addEventListener() {},
    removeEventListener() {},
    getBoundingClientRect: () => ({ left: 0, top: 0, width: 400, height: 800 }),
    ...extra,
  }
}

globalThis.document = {
  title: '',
  visibilityState: 'visible',
  body: createFakeNode({ tagName: 'BODY' }),
  head: createFakeNode({ tagName: 'HEAD' }),
  documentElement: { dataset: {}, style: { setProperty() {} } },
  querySelector: () => null,
  addEventListener() {},
  removeEventListener() {},
  createElement(tag) { return createFakeNode({ tagName: tag.toUpperCase() }) },
  createElementNS(_ns, tag) { return this.createElement(tag) },
  createTextNode(t) { return createFakeNode({ textContent: t }) },
  createComment(t) { return createFakeNode({ textContent: t }) },
}

const Vue = await import('vue')
const Pinia = await import('pinia')

const msgLog = { error: [], success: [], warning: [] }
globalThis.__msgLog = msgLog

const server = await createServer({
  configFile: false,
  root: webDir,
  logLevel: 'error',
  ssr: { noExternal: ['naive-ui'] },
  resolve: { alias: { '@': path.join(webDir, 'src') } },
  plugins: [
    {
      name: 'virtual-naive',
      enforce: 'pre',
      resolveId(id) {
        if (id.includes('type=style') || id.endsWith('.css')) return '\0empty.js'
        if (id === 'naive-ui') return '\0naive.js'
      },
      load(id) {
        if (id === '\0empty.js') return 'export default ""'
        if (id === '\0naive.js') {
          return `import { defineComponent, h } from 'vue'
          const comp = (n) => defineComponent({ name: n, setup(_p, { slots }) { return () => h('div', slots.default?.()) } })
          export const useMessage = () => ({
            error(m) { globalThis.__msgLog.error.push(m) },
            warning(m) { globalThis.__msgLog.warning.push(m) },
            success(m) { globalThis.__msgLog.success.push(m) },
            info() {},
          })
          export const NAlert = comp('NAlert'); export const NButton = comp('NButton'); export const NEmpty = comp('NEmpty')
          export const NInput = comp('NInput'); export const NModal = comp('NModal'); export const NSelect = comp('NSelect')
          export const NSpace = comp('NSpace'); export const NSpin = comp('NSpin'); export const NSwitch = comp('NSwitch')
          export const NTabs = comp('NTabs'); export const NTabPane = comp('NTabPane')`
        }
      },
    },
    (await import('@vitejs/plugin-vue')).default(),
  ],
})

const flush = async (n = 6) => {
  for (let i = 0; i < n; i++) await new Promise((r) => setTimeout(r, 0))
}
const makeJwt = (sub, jti = 't') =>
  `h.${Buffer.from(JSON.stringify({ sub: String(sub), jti })).toString('base64url')}.s`

async function readCoverMeta() {
  const c = await caches.open('covers-meta')
  const r = await c.match('https://legado.local/__cover_auth__')
  return r ? r.json() : null
}

function makeApp(root) {
  const app = Vue.createApp(root)
  app.provide(Vue.ssrContextKey, { modules: new Set() })
  return app
}

try {
  const pinia = Pinia.createPinia()
  Pinia.setActivePinia(pinia)

  const authMod = await server.ssrLoadModule('/src/stores/auth.ts')
  const apiMod = await server.ssrLoadModule('/src/api/index.ts')
  const httpMod = await server.ssrLoadModule('/src/api/http.ts')
  const auth = authMod.useAuthStore()

  // =========================================================================
  // Suite 0: Real production HTTP wrapper + onUnauthorized callback (App.vue:20)
  //          controlling response ordering strictly at network (fetch / XHR) layer
  // =========================================================================
  const meA = { user: { id: 1, username: 'alice', role: 'user', enabled: true, canAddSource: true, createdAt: 0, invitedBy: null } }
  const meB = { user: { id: 2, username: 'bob', role: 'user', enabled: true, canAddSource: true, createdAt: 0, invitedBy: null } }
  const jsonRes = (status, body) =>
    new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

  const currentRoute = { name: 'shelf', fullPath: '/shelf', query: {} }
  const routeReplacements = []
  let unauthorizedCalls = 0
  httpMod.onUnauthorized(() => {
    unauthorizedCalls++
    auth.logout()
    if (currentRoute.name !== 'login') {
      const next = { name: 'login', fullPath: '/login', query: { redirect: currentRoute.fullPath } }
      routeReplacements.push(next)
      Object.assign(currentRoute, next)
    }
  })

  const origFetch = globalThis.fetch
  const pendingFetches = []
  globalThis.fetch = (url, init = {}) => new Promise((resolve, reject) => {
    pendingFetches.push({
      url: String(url),
      method: init.method || 'GET',
      authHeader: init.headers?.Authorization || '',
      resolve,
      reject,
    })
  })

  const pendingXhrs = []
  globalThis.XMLHttpRequest = class FakeXHR {
    constructor() {
      this.headers = {}
      this.upload = {}
      this.status = 0
      this.responseText = ''
    }
    open(method, url) { this.method = method; this.url = url }
    setRequestHeader(k, v) { this.headers[k] = v }
    send() {
      pendingXhrs.push({
        xhr: this,
        respond: (status, body) => {
          this.status = status
          this.responseText = JSON.stringify(body)
          this.onload?.()
        },
      })
    }
  }

  try {
    const jwtA1 = makeJwt(1, 'http-a1')
    const jwtB1 = makeJwt(2, 'http-b1')
    const jwtB2 = makeJwt(2, 'http-b2')

    // 0a. A starts real auth.fetchMe() + uploadLocal XHR -> switch to B & complete B's fetchMe() ->
    //     A's delayed network responses return 401 -> B must remain logged in on /shelf
    auth.applyToken(jwtA1, 1)
    const fetchMeA = auth.fetchMe()
    const uploadA = apiMod.shelfApi.uploadLocal(new File(['abc'], 'a.epub'), 0).catch((e) => e)
    await flush(2)
    assert.equal(pendingFetches.length, 1)
    assert.equal(pendingFetches[0].url, '/api/auth/me')
    assert.equal(pendingFetches[0].authHeader, `Bearer ${jwtA1}`)
    const netMeA = pendingFetches.shift()
    const netXhrA = pendingXhrs.shift()
    assert.equal(netXhrA.xhr.headers.Authorization, `Bearer ${jwtA1}`)

    auth.applyToken(jwtB1, 2)
    const fetchMeB = auth.fetchMe()
    await flush(2)
    assert.equal(pendingFetches.length, 1)
    assert.equal(pendingFetches[0].authHeader, `Bearer ${jwtB1}`)
    pendingFetches.shift().resolve(jsonRes(200, meB))
    await fetchMeB
    await auth.ensureCoverAuth()
    assert.equal(auth.user?.id, 2)
    assert.equal((await readCoverMeta())?.uid, '2')

    // Release A's delayed 401s through real http.ts parseError + XHR notifyUnauthorized
    netMeA.resolve(jsonRes(401, { error: 'Token expired' }))
    netXhrA.respond(401, { error: 'Token expired' })
    const [resA, uploadErrA] = await Promise.all([fetchMeA, uploadA])
    assert.equal(resA, null)
    assert.equal(uploadErrA instanceof httpMod.ApiError && uploadErrA.status, 401)
    await auth.ensureCoverAuth()
    assert.equal(unauthorizedCalls, 0, 'Stale account A 401 must NOT trigger global unauthorized logout')
    assert.equal(auth.loggedIn, true)
    assert.equal(auth.user?.id, 2)
    assert.equal(JSON.parse(localStorage.getItem('legado_me')).user.id, 2)
    assert.equal((await readCoverMeta())?.uid, '2')
    assert.equal(currentRoute.name, 'shelf')
    assert.equal(routeReplacements.length, 0)

    // 0b. Same account B rotates token (jwtB1 -> jwtB2) -> old-token http.get & streamNdjson return 401 ->
    //     new session jwtB2 must stay active and usable
    const oldGetB1 = httpMod.http.get('/api/shelf').catch((e) => e)
    const oldStreamB1 = httpMod.streamNdjson('POST', '/api/search', { key: 'k' }, () => {}).catch((e) => e)
    await flush(2)
    assert.equal(pendingFetches.length, 2)
    const netOldGetB1 = pendingFetches.shift()
    const netOldStreamB1 = pendingFetches.shift()
    assert.equal(netOldGetB1.authHeader, `Bearer ${jwtB1}`)
    assert.equal(netOldStreamB1.authHeader, `Bearer ${jwtB1}`)

    auth.applyToken(jwtB2, 2)
    netOldGetB1.resolve(jsonRes(401, { error: 'Old token revoked' }))
    netOldStreamB1.resolve(jsonRes(401, { error: 'Old token revoked' }))
    const [oldGetErr, oldStreamErr] = await Promise.all([oldGetB1, oldStreamB1])
    assert.equal(oldGetErr instanceof httpMod.ApiError && oldGetErr.status, 401)
    assert.equal(oldStreamErr instanceof httpMod.ApiError && oldStreamErr.status, 401)
    await auth.ensureCoverAuth()
    assert.equal(unauthorizedCalls, 0, 'Old rotated token 401 must NOT log out current session')
    assert.equal(auth.loggedIn, true)
    assert.equal(auth.token, jwtB2)
    assert.equal(auth.user?.id, 2)
    assert.equal((await readCoverMeta())?.uid, '2')
    assert.equal(currentRoute.name, 'shelf')

    // Confirm new session with jwtB2 works normally
    const freshGetB2 = httpMod.http.get('/api/shelf')
    await flush(2)
    assert.equal(pendingFetches[0].authHeader, `Bearer ${jwtB2}`)
    pendingFetches.shift().resolve(jsonRes(200, [{ id: 1 }]))
    assert.deepEqual(await freshGetB2, [{ id: 1 }])

    // 0c. Current token (jwtB2) request returns 401 -> must clear login state & enter login flow
    const currentGet401 = httpMod.http.get('/api/shelf').catch((e) => e)
    await flush(2)
    assert.equal(pendingFetches[0].authHeader, `Bearer ${jwtB2}`)
    pendingFetches.shift().resolve(jsonRes(401, { error: 'Unauthorized' }))
    const currentErr = await currentGet401
    assert.equal(currentErr instanceof httpMod.ApiError && currentErr.status, 401)
    await auth.ensureCoverAuth()
    assert.equal(unauthorizedCalls, 1, 'Current-token 401 must trigger unauthorized logout')
    assert.equal(auth.loggedIn, false)
    assert.equal(auth.token, '')
    assert.equal(auth.me, null)
    assert.equal(localStorage.getItem('legado_me'), null)
    assert.equal((await readCoverMeta())?.uid, null)
    assert.equal(currentRoute.name, 'login')
    assert.equal(routeReplacements.length, 1)
    assert.equal(routeReplacements[0].query.redirect, '/shelf')

    console.log('PASS [HTTP-401-SessionScope]: A->B stale 401, same-account rotated-token stale 401, and current-token 401 logout all verified through real http.ts + XHR + onUnauthorized')
  } finally {
    globalThis.fetch = origFetch
    httpMod.onUnauthorized(() => {})
  }

  // =========================================================================
  // Suite 1: auth.fetchMe() account switch & logout races (store-level delayed success / network fallback)
  // =========================================================================

  const pendingMe = []
  apiMod.authApi.me = () => new Promise((resolve, reject) => pendingMe.push({ resolve, reject }))

  // 1a. Switch A -> B while A's fetchMe() is in-flight; B completes, then A's stale response arrives
  auth.applyToken(makeJwt(1, 'a1'), 1)
  const fetchA = auth.fetchMe()
  await flush(2)
  assert.equal(pendingMe.length, 1)
  const reqA = pendingMe.shift()

  auth.applyToken(makeJwt(2, 'b1'), 2)
  const fetchB = auth.fetchMe()
  await flush(2)
  assert.equal(pendingMe.length, 1)
  const reqB = pendingMe.shift()
  reqB.resolve(meB)
  await fetchB
  assert.equal(auth.user?.id, 2)
  assert.equal(JSON.parse(localStorage.getItem('legado_me')).user.id, 2)
  assert.equal((await readCoverMeta())?.uid, '2')

  // Now release A's delayed response -> must NOT overwrite B
  reqA.resolve(meA)
  const lateARes = await fetchA
  assert.equal(lateARes, null)
  await auth.ensureCoverAuth()
  assert.equal(auth.user?.id, 2, 'Current identity must remain B')
  assert.equal(JSON.parse(localStorage.getItem('legado_me')).user.id, 2, 'legado_me must remain B')
  assert.equal((await readCoverMeta())?.uid, '2', 'covers-meta must remain B')

  // 1b. Logout while fetchMe() is in-flight -> delayed success must keep logged out
  const fetchBeforeLogoutSuccess = auth.fetchMe()
  await flush(2)
  const reqBeforeLogout1 = pendingMe.shift()
  auth.logout()
  await auth.ensureCoverAuth()
  reqBeforeLogout1.resolve(meB)
  const lateLogoutSuccess = await fetchBeforeLogoutSuccess
  assert.equal(lateLogoutSuccess, null)
  await auth.ensureCoverAuth()
  assert.equal(auth.loggedIn, false, 'Must remain logged out after delayed fetchMe success')
  assert.equal(auth.me, null)
  assert.equal(localStorage.getItem('legado_me'), null)
  assert.equal((await readCoverMeta())?.uid, null)

  // 1c. Logout while fetchMe() is in-flight -> delayed failure must NOT fall back to cached legado_me
  auth.applyToken(makeJwt(2, 'b2'), 2)
  localStorage.setItem('legado_me', JSON.stringify(meB))
  const fetchBeforeLogoutFail = auth.fetchMe()
  await flush(2)
  const reqBeforeLogout2 = pendingMe.shift()
  auth.logout()
  // Even if external storage somehow still had a cached record, delayed failure must ignore it
  localStorage.setItem('legado_me', JSON.stringify(meB))
  reqBeforeLogout2.reject(new httpMod.NetworkError('Offline'))
  const lateLogoutFail = await fetchBeforeLogoutFail
  assert.equal(lateLogoutFail, null)
  await auth.ensureCoverAuth()
  assert.equal(auth.loggedIn, false, 'Must remain logged out after delayed fetchMe failure')
  assert.equal(auth.me, null)
  assert.equal((await readCoverMeta())?.uid, null)

  console.log('PASS [Auth-fetchMe]: A->B delayed response, logout delayed success, and logout delayed failure fallback all verified')

  // =========================================================================
  // Suite 2: SourceConfigModal serialization, reset & v1/v2 ownership isolation
  // =========================================================================
  auth.applyToken(makeJwt(1, 'u1'), 1)
  auth.me = meA

  const SourceConfigModal = (await server.ssrLoadModule('/src/components/SourceConfigModal.vue')).default
  const storedV1 = new Map([[10, { user: 'init10' }], [20, { user: 'init20' }]])
  const opOrder = []
  let holdSave = null
  const pendingLogins = []
  const pendingActions = []
  const pendingV2Actions = []
  let modeBySource = new Map([[10, 'v1'], [20, 'v1']])

  apiMod.sourceApi.loginConfig = async (sid) => {
    const mode = modeBySource.get(sid) || 'v1'
    if (mode === 'v2') {
      return { mode: 'v2', loginUrl: null, loginUi: [], loginInfo: {}, header: null, variableComment: null, variable: '' }
    }
    return {
      mode: 'v1',
      loginUrl: 'http://ex',
      hasLoginUrl: true,
      loginUi: [
        { name: 'user', type: 'text' },
        { name: 'saveBtn', type: 'button', action: 'runSave' },
      ],
      loginInfo: { ...(storedV1.get(sid) || {}) },
      header: null,
      variableComment: null,
      variable: '',
    }
  }
  apiMod.sourceApi.getCookie = async () => ({ url: 'http://ex', cookie: '' })
  apiMod.sourceApi.saveLoginInfo = async (sid, data) => {
    if (holdSave) await holdSave
    opOrder.push(`save:${sid}:${data.user}`)
    storedV1.set(sid, { ...data })
    return {}
  }
  apiMod.sourceApi.login = (sid, data) => new Promise((resolve) => {
    pendingLogins.push({
      sid,
      data: { ...data },
      resolve: (override) => {
        opOrder.push(`login:${sid}:${data.user}`)
        storedV1.set(sid, { ...data })
        resolve(override ?? { ok: true, message: null, messages: [], openUrls: [], events: [], uiData: {} })
      },
    })
  })
  apiMod.sourceApi.action = (sid, action, data) => new Promise((resolve) => {
    pendingActions.push({
      sid,
      action,
      data: { ...data },
      resolve: (override) => {
        opOrder.push(`action:${sid}:${data.user}`)
        storedV1.set(sid, { ...data })
        resolve(override ?? { ok: true, message: null, messages: [], openUrls: [], events: [], uiData: {} })
      },
    })
  })
  apiMod.sourceApi.loginV2Render = async (sid) => ({
    state: `s_${sid}`,
    rows: [
      { key: 'code', name: 'Code', type: 'text', value: `init_v2_${sid}` },
      { name: 'Go', type: 'button', action: `act_${sid}`, countdown: 30 },
    ],
    stored: {},
  })
  apiMod.sourceApi.loginV2Action = (sid, action, state, form) => new Promise((resolve) => {
    pendingV2Actions.push({ sid, action, state, form: { ...form }, resolve })
  })

  let ctx
  const showUpdates = []
  const modalProps = Vue.reactive({ show: true, sourceId: 10, rss: false })
  const modalApp = makeApp({
    setup() {
      const orig = SourceConfigModal.setup
      SourceConfigModal.setup = (p, c) => { ctx = orig(p, c); return () => Vue.h('div') }
      return () => Vue.h(SourceConfigModal, {
        ...modalProps,
        'onUpdate:show': (v) => { showUpdates.push(v); modalProps.show = v },
      })
    },
  })
  modalApp.use(pinia)
  modalApp.mount(document.createElement('div'))
  await flush(8)
  assert.equal(ctx.form.user, 'init10')

  // 2a. Auto-save starts & hangs in-flight -> user updates value and calls doLogin() ->
  //     login MUST wait for in-flight save so old save never overwrites login; reopen reflects final login value
  let releaseSave1
  holdSave = new Promise((r) => { releaseSave1 = r })
  ctx.form.user = 'auto_old_1'
  await new Promise((r) => setTimeout(r, 650)) // debounce fires, saveLoginInfo is now in-flight & hung
  assert.equal(opOrder.length, 0, 'In-flight auto-save is still held')
  ctx.form.user = 'login_new_1'
  await flush(2)
  const loginP1 = ctx.doLogin()
  await flush(4)
  assert.equal(pendingLogins.length, 0, 'doLogin must wait for in-flight auto-save before sending')
  holdSave = null
  releaseSave1()
  await flush(6)
  assert.equal(pendingLogins.length, 1, 'doLogin issued strictly after auto-save finished')
  pendingLogins.shift().resolve()
  await loginP1
  assert.deepEqual(opOrder, ['save:10:auto_old_1', 'login:10:login_new_1'])
  // Close and reopen -> final value must be login_new_1
  modalProps.show = false
  await flush(3)
  modalProps.show = true
  await flush(6)
  assert.equal(ctx.form.user, 'login_new_1')

  // 2b. Same ordering guarantee for runV1Action() behind in-flight auto-save
  opOrder.length = 0
  let releaseSave2
  holdSave = new Promise((r) => { releaseSave2 = r })
  ctx.form.user = 'auto_old_2'
  await new Promise((r) => setTimeout(r, 650))
  ctx.form.user = 'action_new_2'
  await flush(2)
  const actP1 = ctx.runV1Action({ name: 'saveBtn', type: 'button', action: 'runSave' })
  await flush(4)
  assert.equal(pendingActions.length, 0, 'runV1Action must wait for in-flight auto-save before sending')
  holdSave = null
  releaseSave2()
  await flush(6)
  assert.equal(pendingActions.length, 1)
  pendingActions.shift().resolve()
  await actP1
  assert.deepEqual(opOrder, ['save:10:auto_old_2', 'action:10:action_new_2'])
  modalProps.show = false
  await flush(3)
  modalProps.show = true
  await flush(6)
  assert.equal(ctx.form.user, 'action_new_2')

  // 2c. Delayed v1 doLogin on Source A (10): close & reopen resets saving=false;
  //     switch A -> B (20), B starts its own doLogin; A's delayed result must NOT overwrite B or clear B's saving
  const delayedLoginA = ctx.doLogin()
  await flush(4)
  assert.equal(ctx.saving.value, true)
  const reqLoginA = pendingLogins.shift()
  assert.equal(reqLoginA.sid, 10)
  // Close and reopen -> new modal initializes saving=false immediately
  modalProps.show = false
  await flush(2)
  assert.equal(ctx.saving.value, false)
  modalProps.sourceId = 20
  modalProps.show = true
  await flush(6)
  assert.equal(ctx.saving.value, false, 'Reopened modal on B must initialize saving=false')
  assert.equal(ctx.form.user, 'init20')
  // Start B's own login while A is still in-flight
  ctx.form.user = 'fresh_B'
  await flush(2)
  const loginB = ctx.doLogin()
  await flush(4)
  assert.equal(ctx.saving.value, true)
  const reqLoginB = pendingLogins.shift()
  assert.equal(reqLoginB.sid, 20)
  // Resolve A's delayed login with poison uiData -> must NOT backfill B or clear B's saving!
  reqLoginA.resolve({ ok: true, message: 'A done', messages: [], openUrls: [], events: [], uiData: { user: 'poison_from_A' } })
  await delayedLoginA
  await flush(4)
  assert.equal(ctx.saving.value, true, 'Delayed A finally must NOT clear B saving state')
  assert.equal(ctx.form.user, 'fresh_B', 'Delayed A uiData must NOT overwrite B form')
  // Complete B cleanly
  reqLoginB.resolve({ ok: true, message: 'B done', messages: [], openUrls: [], events: [], uiData: { user: 'confirmed_B' } })
  await loginB
  assert.equal(ctx.saving.value, false)
  assert.equal(ctx.form.user, 'confirmed_B')

  // 2d. Delayed v2 dispatchV2 on Source A (10): switch A -> B (20); B is immediately operable,
  //     starts its own v2 action, and A's delayed close+render response must NOT close/backfill/reset B
  modeBySource.set(10, 'v2')
  modeBySource.set(20, 'v2')
  modalProps.sourceId = 10
  await flush(8)
  assert.equal(ctx.form.code, 'init_v2_10')
  const v2ActionA = ctx.dispatchV2({ name: 'Go', type: 'button', action: 'act_10', countdown: 30 })
  await flush(3)
  assert.equal(ctx.running.value, 'act_10')
  const reqV2A = pendingV2Actions.shift()
  // Switch to Source B (20) while A's v2 action is still pending
  showUpdates.length = 0
  modalProps.sourceId = 20
  await flush(8)
  assert.equal(ctx.running.value, null, 'Switching to v2 Source B must reset running=null')
  assert.equal(ctx.form.code, 'init_v2_20')
  // B is immediately operable and starts its own v2 action
  const v2ActionB = ctx.dispatchV2({ name: 'Go', type: 'button', action: 'act_20', countdown: 30 })
  await flush(3)
  assert.equal(ctx.running.value, 'act_20')
  const reqV2B = pendingV2Actions.shift()
  // Now A's delayed v2 response arrives with close: true and render backfill -> must be completely ignored!
  reqV2A.resolve({
    ok: true,
    message: null,
    errors: { code: 'err_from_A' },
    close: true,
    render: { state: 's_A_next', rows: [{ key: 'code', name: 'Code', type: 'text', value: 'poison_v2_A' }], stored: {} },
    effects: null,
  })
  await v2ActionA
  await flush(4)
  assert.equal(showUpdates.length, 0, 'Delayed v2 A close:true must NOT close Source B modal')
  assert.equal(modalProps.show, true)
  assert.equal(ctx.running.value, 'act_20', 'Delayed v2 A finally must NOT clear Source B running state')
  assert.equal(ctx.form.code, 'init_v2_20', 'Delayed v2 A render must NOT backfill Source B')
  assert.deepEqual(ctx.v2Errors.value, {}, 'Delayed v2 A errors must NOT leak into Source B')
  // Complete B cleanly
  reqV2B.resolve({
    ok: true,
    message: null,
    errors: {},
    close: false,
    render: { state: 's_20_next', rows: [{ key: 'code', name: 'Code', type: 'text', value: 'ok_v2_B' }], stored: {} },
    effects: null,
  })
  await v2ActionB
  assert.equal(ctx.running.value, null)
  assert.equal(ctx.form.code, 'ok_v2_B')

  modalApp.unmount()
  console.log('PASS [SourceConfigModal]: In-flight save->login/action serialization, reopen reset, and v1/v2 A->B isolation all verified')
} finally {
  await server.close()
}
