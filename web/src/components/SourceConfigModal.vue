<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue'
import {
  NAlert, NButton, NEmpty, NInput, NModal, NSelect, NSpace, NSpin, NSwitch, NTabs, NTabPane, useMessage,
} from 'naive-ui'
import { sourceApi, sourceLoginApi } from '@/api'
import type { LoginConfig, LoginV2Render, RowUi } from '@/api/types'
import { onAuthLogout, useAuthStore } from '@/stores/auth'
import { useScriptEffects } from '@/utils/effects'
import CookieHelp from '@/components/CookieHelp.vue'
import { flexItemStyle } from '@/utils/flex'
import { safeHref } from '@/utils/safeUrl'
import { t } from '@/i18n'

const props = defineProps<{ show: boolean; sourceId: number | null; rss?: boolean }>()
const rssLogin = sourceLoginApi('/api/rss')
const api = computed(() => props.rss ? rssLogin : sourceApi)
const emit = defineEmits<{ (e: 'update:show', v: boolean): void }>()
const auth = useAuthStore()
const message = useMessage()
const effects = useScriptEffects()

const loading = ref(false)
const saving = ref(false)
const config = ref<LoginConfig | null>(null)
/** 表单值：v1 以 name 为键，v2 以 key 为键 */
const form = reactive<Record<string, string>>({})
const variable = ref('')
const tab = ref('login')
const running = ref<string | null>(null)
const cookieUrl = ref('')
const cookieText = ref('')
const cookieInfo = ref<{ url: string; domain: string; cookie: string } | null>(null)
const cookieSaving = ref(false)
const webLogging = ref(false)

// v2 状态
const v2 = ref<LoginV2Render | null>(null)
const v2Errors = ref<Record<string, string>>({})
const countdowns = reactive<Record<string, number>>({})
type LoginApi = ReturnType<typeof sourceLoginApi>

interface PendingV1Save {
  uid: number | null
  sourceId: number
  rss: boolean
  api: LoginApi
  data: Record<string, string>
}

let timer: ReturnType<typeof setInterval> | null = null
let saveTimer: ReturnType<typeof setTimeout> | null = null
let pendingSave: PendingV1Save | null = null
const sourceOpQueue = new Map<string, Promise<void>>()
let loadSeq = 0
let cookieSeq = 0
let fillingDepth = 0

function withFillingForm(fn: () => void) {
  fillingDepth++
  try {
    fn()
  } finally {
    void nextTick(() => {
      if (fillingDepth > 0) fillingDepth--
    })
  }
}

const saveKey = (uid: number | null, rss: boolean, sourceId: number) => `${uid ?? 'anon'}:${rss ? 'rss' : 'src'}:${sourceId}`

function enqueueSourceOp<T>(key: string, fn: () => Promise<T>): Promise<T> {
  const prev = sourceOpQueue.get(key)
  const run = (prev ? prev.catch(() => {}) : Promise.resolve()).then(fn)
  const tail = run.then(() => {}, () => {})
  sourceOpQueue.set(key, tail)
  void tail.finally(() => {
    if (sourceOpQueue.get(key) === tail) sourceOpQueue.delete(key)
  })
  return run
}

function isCurrentSession(seq: number, ownerUid: number | null, sourceId: number, isRss: boolean) {
  return (
    seq === loadSeq &&
    props.show &&
    props.sourceId === sourceId &&
    !!props.rss === isRss &&
    auth.loggedIn &&
    (auth.user?.id ?? null) === ownerUid
  )
}

function resetTransientState() {
  saving.value = false
  running.value = null
  webLogging.value = false
  cookieSaving.value = false
}

function clearCountdowns() {
  if (timer) clearInterval(timer)
  timer = null
  Object.keys(countdowns).forEach((k) => delete countdowns[k])
}

function discardPendingSave() {
  if (saveTimer) clearTimeout(saveTimer)
  saveTimer = null
  pendingSave = null
}

function flushPendingSave(): Promise<void> | undefined {
  if (saveTimer) clearTimeout(saveTimer)
  saveTimer = null
  const task = pendingSave
  pendingSave = null
  if (!task) return undefined
  if (!auth.loggedIn || (auth.user?.id ?? null) !== task.uid) return undefined
  const key = saveKey(task.uid, task.rss, task.sourceId)
  return enqueueSourceOp(key, async () => {
    if (!auth.loggedIn || (auth.user?.id ?? null) !== task.uid) return
    await task.api.saveLoginInfo(task.sourceId, task.data)
  }).catch((e: unknown) => {
    message.error(e instanceof Error ? e.message : t('执行失败'))
  })
}

function resetForm() {
  Object.keys(form).forEach((k) => delete form[k])
}

const stopAuthLogout = onAuthLogout(() => {
  loadSeq++
  cookieSeq++
  resetTransientState()
  discardPendingSave()
  clearCountdowns()
})

async function load() {
  void flushPendingSave()
  if (!props.sourceId || !auth.loggedIn) return
  const sourceId = props.sourceId
  const isRss = !!props.rss
  const targetApi = api.value
  const ownerUid = auth.user?.id ?? null
  const seq = ++loadSeq
  cookieSeq++
  resetTransientState()
  clearCountdowns()
  loading.value = true
  config.value = null
  v2.value = null
  v2Errors.value = {}
  effects.openLinks.value = []
  withFillingForm(resetForm)
  try {
    const pendingInFlight = sourceOpQueue.get(saveKey(ownerUid, isRss, sourceId))
    if (pendingInFlight) {
      await pendingInFlight
      if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    }
    const c = await targetApi.loginConfig(sourceId)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    config.value = c
    variable.value = c.variable
    cookieInfo.value = null
    cookieUrl.value = ''
    cookieText.value = ''
    if (c.mode === 'v1') fillV1(c.loginUi, c.loginInfo)
    if (c.mode === 'v2') await renderV2(null, seq, ownerUid, sourceId, targetApi, isRss)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    tab.value = c.mode === 'none' ? 'variable' : 'login'
    // 登录地址是网址（没有登录按钮）：显示已保存的 Cookie
    if (c.loginUrl && !c.loginUi.length) loadCookie(seq, ownerUid, sourceId, targetApi)
  } catch (e: any) {
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    message.error(e.message)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

watch(
  () => auth.user?.id,
  (next, prev) => {
    if (next === prev) return
    loadSeq++
    cookieSeq++
    resetTransientState()
    discardPendingSave()
    clearCountdowns()
    if (props.show && auth.loggedIn) load()
  },
)

watch(
  () => [props.show, props.sourceId, !!props.rss],
  () => {
    if (props.show) load()
    else {
      void flushPendingSave()
      loadSeq++
      cookieSeq++
      resetTransientState()
      clearCountdowns()
    }
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  void flushPendingSave()
  stopAuthLogout()
  loadSeq++
  cookieSeq++
  resetTransientState()
  clearCountdowns()
})

// ---------------- v1 ----------------

function chars(row: RowUi): string[] {
  return (row.chars || []).filter((c): c is string => c != null)
}

function fillV1(rows: RowUi[], stored: Record<string, string>) {
  withFillingForm(() => {
    for (const row of rows) {
      if (row.type === 'button' || row.type === 'label') continue
      const fallback = row.type === 'select' || row.type === 'toggle' ? chars(row)[0] ?? '' : ''
      form[row.name] = stored[row.name] ?? row.default ?? fallback
    }
  })
}

function label(row: RowUi) {
  const vn = row.viewName
  if (vn && vn.length >= 3 && vn.startsWith("'") && vn.endsWith("'")) return vn.slice(1, -1)
  return row.name
}

/** 按 App 的 FlexboxLayout 规则排版：输入框、下拉框默认独占一行，按钮默认按文字宽度 */
function rowStyle(row: RowUi) {
  return flexItemStyle(row.style, row.type === "text" || row.type === "password" || row.type === "select")
}

function v1Data(): Record<string, string> {
  const rows = config.value?.loginUi || []
  const data: Record<string, string> = {}
  rows.forEach((r) => {
    if (r.type !== 'button' && r.type !== 'label') data[r.name] = form[r.name] ?? r.default ?? ''
  })
  return data
}

/** 处理 v1 脚本返回的界面副作用 */
async function applyV1(r: any, seq: number, ownerUid: number | null, sourceId: number, isRss: boolean) {
  await effects.apply(r)
  if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
  if (r.uiData) {
    withFillingForm(() => {
      Object.entries(r.uiData as Record<string, string | null>).forEach(([k, v]) => (form[k] = v ?? ''))
    })
  }
  if (r.events?.includes('reLoginView')) {
    const keep = { ...form }
    await load()
    if (!props.show || props.sourceId !== sourceId || !!props.rss !== isRss || !auth.loggedIn || (auth.user?.id ?? null) !== ownerUid) return
    withFillingForm(() => {
      Object.assign(form, keep)
    })
  }
}

async function doLogin() {
  if (!props.sourceId || !auth.loggedIn || saving.value) return
  const seq = loadSeq
  const ownerUid = auth.user?.id ?? null
  const sourceId = props.sourceId
  const isRss = !!props.rss
  const targetApi = api.value
  const payload = v1Data()
  const key = saveKey(ownerUid, isRss, sourceId)
  discardPendingSave()
  saving.value = true
  try {
    const r = await enqueueSourceOp(key, async () => {
      if (!auth.loggedIn || (auth.user?.id ?? null) !== ownerUid) return null
      return targetApi.login(sourceId, payload)
    })
    if (!r || !isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    await applyV1(r, seq, ownerUid, sourceId, isRss)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    r.ok ? message.success(r.message || t('已保存')) : message.error(r.message || t('登录失败'))
  } catch (e: any) {
    if (isCurrentSession(seq, ownerUid, sourceId, isRss)) message.error(e.message)
  } finally {
    if (seq === loadSeq) saving.value = false
  }
}

async function runV1Action(row: RowUi, isLongClick = false) {
  if (!props.sourceId || !row.action || !auth.loggedIn || running.value) return
  const seq = loadSeq
  const ownerUid = auth.user?.id ?? null
  const sourceId = props.sourceId
  const isRss = !!props.rss
  const targetApi = api.value
  const payload = v1Data()
  const key = saveKey(ownerUid, isRss, sourceId)
  discardPendingSave()
  running.value = row.name
  try {
    const r = await enqueueSourceOp(key, async () => {
      if (!auth.loggedIn || (auth.user?.id ?? null) !== ownerUid) return null
      return targetApi.action(sourceId, row.action!, payload, isLongClick)
    })
    if (!r || !isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    await applyV1(r, seq, ownerUid, sourceId, isRss)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    // 与 App 相同：按钮函数的返回值不使用（提示由 java.toast 给出，打开网页用 java.openUrl / startBrowser）
    if (!r.ok) return message.error(r.message || t('执行失败'))
  } catch (e: any) {
    if (isCurrentSession(seq, ownerUid, sourceId, isRss)) message.error(e.message)
  } finally {
    if (seq === loadSeq && running.value === row.name) running.value = null
  }
}

function toggleV1(row: RowUi) {
  const list = chars(row).length ? chars(row) : ['false', 'true']
  const cur = form[row.name] ?? list[0]
  form[row.name] = list[(list.indexOf(cur) + 1) % list.length]
  if (row.action) runV1Action(row)
}

// 长按按钮（与 App 一致：按住超过 666ms 视为长按）
let pressAt = 0
function onPress() {
  pressAt = Date.now()
}
function onRelease(row: RowUi) {
  runV1Action(row, Date.now() - pressAt > 666)
}

// ---------------- v2 ----------------

async function renderV2(
  state: string | null,
  seq = loadSeq,
  ownerUid = auth.user?.id ?? null,
  sourceId = props.sourceId,
  targetApi = api.value,
  isRss = !!props.rss,
) {
  if (!sourceId) return
  const r = await targetApi.loginV2Render(sourceId, state)
  if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
  applyV2Render(r)
}

function applyV2Render(r: LoginV2Render) {
  v2.value = r
  withFillingForm(() => {
    for (const row of r.rows) {
      if (!row.key) continue
      // 与 App 一致：渲染值 > 本次输入 > 已保存值
      const value = row.value ?? form[row.key] ?? r.stored[row.key]
      const fallback = row.type === 'select' ? row.options?.[0] ?? '' : row.type === 'toggle' ? 'false' : ''
      form[row.key] = value ?? fallback
    }
  })
}

function v2Form(): Record<string, string> {
  const data: Record<string, string> = {}
  v2.value?.rows.forEach((r) => {
    if (r.key) data[r.key] = form[r.key] ?? ''
  })
  return data
}

async function dispatchV2(row: RowUi) {
  if (!props.sourceId || !row.action || !auth.loggedIn || running.value || (countdowns[row.action] ?? 0) > 0) return
  const seq = loadSeq
  const ownerUid = auth.user?.id ?? null
  const sourceId = props.sourceId
  const isRss = !!props.rss
  const targetApi = api.value
  const state = v2.value?.state ?? null
  const payload = v2Form()
  running.value = row.action
  v2Errors.value = {}
  try {
    const r = await targetApi.loginV2Action(sourceId, row.action, state, payload)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    await effects.apply(r.effects)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    if (!r.ok) return message.error(r.message || t('执行失败'))
    v2Errors.value = r.errors || {}
    if (r.close) {
      message.success(t('完成'))
      emit('update:show', false)
      return
    }
    if (!Object.keys(v2Errors.value).length && row.countdown && row.countdown > 0) {
      startCountdown(row.action, row.countdown)
    }
    if (r.render) applyV2Render(r.render)
  } catch (e: any) {
    if (isCurrentSession(seq, ownerUid, sourceId, isRss)) message.error(e.message)
  } finally {
    if (seq === loadSeq && running.value === row.action) running.value = null
  }
}

function toggleV2(row: RowUi, v: boolean) {
  if (!row.key) return
  form[row.key] = String(v)
  if (row.action) dispatchV2(row)
}

function startCountdown(action: string, seconds: number) {
  countdowns[action] = seconds
  if (timer) return
  timer = setInterval(() => {
    let active = false
    for (const k of Object.keys(countdowns)) {
      if (countdowns[k] > 0) {
        countdowns[k]--
        active = true
      }
    }
    if (!active && timer) {
      clearInterval(timer)
      timer = null
    }
  }, 1000)
}

// ---------------- 通用 ----------------

/**
 * 只有输入框、没有任何按钮，但书源有 login 函数时才显示“登录”按钮（否则无法执行登录）；
 * 其余情况下填写的内容会自动保存，由书源自己的按钮使用
 */
const showLoginButton = computed(() => {
  const c = config.value
  if (!c || c.mode !== 'v1' || !c.hasLoginUrl) return false
  const rows = c.loginUi
  return !rows.some((r) => r.type === 'button') && rows.some((r) => r.type === 'text' || r.type === 'password')
})

// v1 表单修改后自动保存（加载表单、脚本回填时不保存）
watch(form, () => {
  if (fillingDepth > 0 || loading.value || config.value?.mode !== 'v1' || !props.sourceId || !auth.loggedIn) return
  if (saveTimer) clearTimeout(saveTimer)
  pendingSave = {
    uid: auth.user?.id ?? null,
    sourceId: props.sourceId,
    rss: !!props.rss,
    api: api.value,
    data: v1Data(),
  }
  saveTimer = setTimeout(() => {
    void flushPendingSave()
  }, 600)
})

// ---------------- Cookie ----------------

async function loadCookie(
  activeLoad = loadSeq,
  ownerUid = auth.user?.id ?? null,
  sourceId = props.sourceId,
  targetApi = api.value,
) {
  if (sourceId == null) return
  const seq = ++cookieSeq
  try {
    const info = await targetApi.getCookie(sourceId, cookieUrl.value || undefined)
    if (seq !== cookieSeq || activeLoad !== loadSeq || props.sourceId !== sourceId || !auth.loggedIn || (auth.user?.id ?? null) !== ownerUid) return
    cookieInfo.value = info
    if (!cookieUrl.value) cookieUrl.value = info.url
  } catch (e: any) {
    if (seq !== cookieSeq || activeLoad !== loadSeq || !auth.loggedIn || (auth.user?.id ?? null) !== ownerUid) return
    message.error(e.message)
  }
}

/** 在远程浏览器中打开登录页，完成后刷新已保存的 Cookie */
async function webLogin() {
  if (!props.sourceId || !auth.loggedIn || webLogging.value) return
  const seq = loadSeq
  const ownerUid = auth.user?.id ?? null
  const sourceId = props.sourceId
  const isRss = !!props.rss
  const targetApi = api.value
  webLogging.value = true
  try {
    const before = cookieInfo.value?.cookie || ''
    const r = await targetApi.webLogin(sourceId)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    await effects.apply(r)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    if (!r.ok && r.message) message.error(r.message)
    await loadCookie(seq, ownerUid, sourceId, targetApi)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    // 告诉用户结果（有的书源不靠 Cookie 登录，如在请求头里带令牌）
    if (r.ok) {
      const after = cookieInfo.value?.cookie || ''
      if (after && after !== before) message.success(t('已保存 {0} 的 Cookie', [cookieInfo.value?.domain || '']))
      else if (!after) message.warning(t('登录页没有写入 Cookie'))
    }
  } catch (e: any) {
    if (isCurrentSession(seq, ownerUid, sourceId, isRss)) message.error(e.message)
  } finally {
    if (seq === loadSeq) webLogging.value = false
  }
}

async function saveCookie() {
  if (props.sourceId == null || !auth.loggedIn || cookieSaving.value) return
  if (!cookieText.value.trim()) return message.warning(t('请先粘贴 Cookie'))
  const seq = loadSeq
  const ownerUid = auth.user?.id ?? null
  const sourceId = props.sourceId
  const isRss = !!props.rss
  const targetApi = api.value
  const nextCookie = cookieText.value
  const targetUrl = cookieUrl.value || undefined
  cookieSaving.value = true
  try {
    const saved = await targetApi.setCookie(sourceId, nextCookie, targetUrl)
    if (!isCurrentSession(seq, ownerUid, sourceId, isRss)) return
    cookieInfo.value = saved
    cookieText.value = ''
    message.success(t('已保存到 {0}', [cookieInfo.value.domain]))
  } catch (e: any) {
    if (isCurrentSession(seq, ownerUid, sourceId, isRss)) message.error(e.message)
  } finally {
    if (seq === loadSeq) cookieSaving.value = false
  }
}

async function saveVariable() {
  if (!props.sourceId || !auth.loggedIn) return
  const seq = loadSeq
  const ownerUid = auth.user?.id ?? null
  const sourceId = props.sourceId
  const isRss = !!props.rss
  await api.value.setVariable(sourceId, variable.value)
  if (isCurrentSession(seq, ownerUid, sourceId, isRss)) message.success(t('变量已保存'))
}

</script>

<template>
  <n-modal
    :show="show"
    preset="card"
    :title="rss ? t('订阅源登录') : config ? t('书源设置 · {0}', [config.sourceName]) : t('书源设置')"
    style="max-width: 600px"
    @update:show="(v: boolean) => emit('update:show', v)"
  >
    <n-spin :show="loading">

      <div v-if="effects.openLinks.value.length" class="links">
        <div class="muted">{{ t('书源请求打开以下网页（若未自动弹出请点击）：') }}</div>
        <a v-for="u in effects.openLinks.value" :key="u" :href="safeHref(u)" target="_blank" rel="noopener" class="ellipsis">{{ u }}</a>
      </div>

      <n-tabs v-if="config" v-model:value="tab" type="line">
        <n-tab-pane name="login" :tab="t('登录 / 配置')">
          <n-empty v-if="config.mode === 'none'" :description="t('该书源没有登录配置')" />

          <!-- v1：静态 JSON 或脚本生成 -->
          <template v-else-if="config.mode === 'v1'">
            <n-alert v-if="config.renderError" type="error" :bordered="false" style="margin-bottom: 12px">
              {{ t('登录界面脚本出错：{0}', [config.renderError]) }}
            </n-alert>
            <!-- loginUrl 为网址：没有登录按钮，只能在网页中登录。
                 远程浏览器登录后 Cookie 由服务器取回；新标签页登录读不到 Cookie，由用户粘贴 -->
            <div v-if="config.loginUrl && !config.loginUi.length" class="web-login">
              <p class="web-login-tip">
                <template v-if="config.remoteBrowser">{{ t('此书源需要在网页中登录。在远程浏览器中登录，完成后 Cookie 自动保存；在新标签页登录的话，网页版读不到你浏览器里的 Cookie，请把该网站的 Cookie 粘贴到下方。') }}</template>
                <template v-else>{{ t('此书源需要在网页中登录。网页版读不到你浏览器里的 Cookie，请在新标签页登录后，把该网站的 Cookie 粘贴到下方。') }}</template>
              </p>
              <div class="login-actions">
                <n-button v-if="config.remoteBrowser" type="primary" size="small" :loading="webLogging" @click="webLogin">{{ t('在远程浏览器中登录') }}</n-button>
                <n-button
                  :type="config.remoteBrowser ? 'default' : 'primary'"
                  size="small"
                  tag="a"
                  :href="safeHref(config.loginUrl)"
                  target="_blank"
                  rel="noopener"
                >{{ t('在新标签页登录') }}</n-button>
              </div>
              <!-- Cookie 很长时省略（不撑出弹窗），完整内容悬停查看 -->
              <div class="muted small-note saved" :title="cookieInfo?.cookie || ''">
                {{ t('已保存：') }}<span class="mono">{{ cookieInfo?.cookie || t('无') }}</span>
              </div>
              <!-- 粘贴 Cookie（新标签页登录后，或已有 Cookie 时直接填写） -->
              <div class="cookie-form">
                <n-input
                  v-model:value="cookieText"
                  type="textarea"
                  :autosize="{ minRows: 2, maxRows: 6 }"
                  :placeholder="t('{0} 的 Cookie，如 sessionid=xxx; uid=yyy', [cookieInfo?.domain || t('该网站')])"
                  class="mono"
                />
                <cookie-help :site="cookieInfo?.domain" />
                <n-space justify="end" style="margin-top: 8px">
                  <n-button size="small" type="primary" :loading="cookieSaving" @click="saveCookie">{{ t('保存 Cookie') }}</n-button>
                </n-space>
              </div>
            </div>
            <div class="rows">
              <template v-for="row in config.loginUi" :key="row.name">
                <div v-if="row.style?.layout_wrapBefore" class="flex-break" />
                <div v-if="row.type === 'text' || row.type === 'password'" class="row field" :style="rowStyle(row)">
                  <label>{{ label(row) }}</label>
                  <n-input
                    v-model:value="form[row.name]"
                    :type="row.type === 'password' ? 'password' : 'text'"
                    show-password-on="click"
                    size="small"
                  />
                </div>
                <div v-else-if="row.type === 'select'" class="row field" :style="rowStyle(row)">
                  <label>{{ label(row) }}</label>
                  <n-select
                    v-model:value="form[row.name]"
                    size="small"
                    :options="chars(row).map((c) => ({ label: c, value: c }))"
                    @update:value="() => row.action && runV1Action(row)"
                  />
                </div>
                <n-button v-else-if="row.type === 'toggle'" class="row" :style="rowStyle(row)" size="small" @click="toggleV1(row)">
                  {{ label(row) }}：{{ form[row.name] }}
                </n-button>
                <div v-else-if="row.type === 'label'" class="row label" :style="rowStyle(row)">{{ label(row) }}</div>
                <n-button
                  v-else-if="row.type === 'button'"
                  class="row"
                  :style="rowStyle(row)"
                  size="small"
                  :loading="running === row.name"
                  @mousedown="onPress"
                  @touchstart.passive="onPress"
                  @mouseup="onRelease(row)"
                  @touchend.prevent="onRelease(row)"
                >{{ label(row) }}</n-button>
              </template>
            </div>
            <n-space v-if="showLoginButton" justify="end" style="margin-top: 12px">
              <n-button type="primary" :loading="saving" @click="doLogin">{{ t('登录') }}</n-button>
            </n-space>
          </template>

          <!-- v2：由书源脚本驱动 -->
          <template v-else-if="config.mode === 'v2'">
            <n-empty v-if="!v2" :description="t('登录界面加载失败')" />
            <div v-else class="rows">
              <template v-for="(row, i) in v2.rows" :key="row.key || row.action || i">
                <div v-if="row.type === 'text' || row.type === 'password'" class="row field full">
                  <label>{{ row.name }}</label>
                  <n-input
                    v-model:value="form[row.key!]"
                    :type="row.type === 'password' ? 'password' : 'text'"
                    :placeholder="row.hint || ''"
                    show-password-on="click"
                    size="small"
                    :status="v2Errors[row.key!] ? 'error' : undefined"
                  />
                  <span v-if="v2Errors[row.key!]" class="err">{{ v2Errors[row.key!] }}</span>
                </div>
                <div v-else-if="row.type === 'select'" class="row field full">
                  <label>{{ row.name }}</label>
                  <n-select
                    v-model:value="form[row.key!]"
                    size="small"
                    :options="(row.options || []).map((o) => ({ label: o, value: o }))"
                  />
                  <span v-if="v2Errors[row.key!]" class="err">{{ v2Errors[row.key!] }}</span>
                </div>
                <div v-else-if="row.type === 'toggle'" class="row field full inline">
                  <label>{{ row.name }}</label>
                  <n-switch :value="form[row.key!] === 'true'" @update:value="(v: boolean) => toggleV2(row, v)" />
                </div>
                <div v-else-if="row.type === 'label'" class="row label full">{{ row.name }}</div>
                <n-button
                  v-else-if="row.type === 'button'"
                  class="row full"
                  size="small"
                  :loading="running === row.action"
                  :disabled="(countdowns[row.action!] ?? 0) > 0"
                  @click="dispatchV2(row)"
                >
                  {{ (countdowns[row.action!] ?? 0) > 0 ? `${row.name}（${countdowns[row.action!]}s）` : row.name }}
                </n-button>
              </template>
            </div>
          </template>
        </n-tab-pane>

        <n-tab-pane name="variable" :tab="t('书源变量')">
          <p v-if="config.variableComment" class="muted comment">{{ config.variableComment }}</p>
          <n-input
            v-model:value="variable"
            type="textarea"
            :autosize="{ minRows: 4, maxRows: 12 }"
            :placeholder="t('source.getVariable() 读取的内容')"
            class="mono"
          />
          <n-space justify="end" style="margin-top: 12px">
            <n-button type="primary" @click="saveVariable">{{ t('保存变量') }}</n-button>
          </n-space>
        </n-tab-pane>
      </n-tabs>
    </n-spin>
  </n-modal>
</template>

<style scoped>
.web-login {
  margin-bottom: 12px;
  padding: 12px 14px;
  border-radius: 8px;
  background: rgba(240, 160, 32, 0.08);
}

.web-login-tip {
  margin: 0 0 10px;
  font-size: 13px;
  line-height: 1.6;
}

.small-note {
  font-size: 12px;
  margin-top: 8px;
  word-break: break-all;
}

.rows {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.row {
  min-width: 0;
}

/* layout_wrapBefore：在下一个控件前换行 */
.flex-break {
  flex: 0 0 100%;
  height: 0;
  margin-top: -8px;
}

.full {
  flex: 0 0 100%;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.field.inline {
  flex-direction: row;
  align-items: center;
  justify-content: space-between;
}

.field label {
  font-size: 13px;
  color: var(--app-text-2);
}

.label {
  font-size: 13px;
  color: var(--app-text-2);
  padding: 4px 0;
}

.err {
  font-size: 12px;
  color: #d03050;
}

.comment {
  white-space: pre-wrap;
  font-size: 13px;
}

.links {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 13px;
  margin-bottom: 12px;
}

.links a {
  color: var(--app-accent);
}
.login-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.web-login .saved {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cookie-form {
  margin-top: 10px;
}
</style>
