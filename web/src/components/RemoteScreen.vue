<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { NButton, NIcon, NSpin, useMessage } from 'naive-ui'
import { ArrowBackOutline, ArrowForwardOutline, RefreshOutline, KeypadOutline, DesktopOutline, PhonePortraitOutline } from '@vicons/ionicons5'
import { getToken } from '@/api/http'
import { t } from '@/i18n'

/**
 * 远程浏览器：网页在服务器上的浏览器里打开，这里显示实时画面，
 * 并把点击、滚动、输入转发给浏览器（坐标按网页视口的 CSS 像素换算）
 */
const props = defineProps<{ token: string; closing?: boolean }>()
/** 切换手机版 / 电脑版（电脑版时弹窗加宽） */
const emit = defineEmits<{ (e: 'mode', desktop: boolean): void; (e: 'challenge', active: boolean): void }>()
const message = useMessage()

interface Frame {
  data: string
  width: number
  height: number
}

const ZOOM_PRESETS = [1, 1.5, 2, 3] as const
const MIN_ZOOM = 1
const MAX_ZOOM = 3.5

const stageWrap = ref<HTMLElement | null>(null)
const stage = ref<HTMLElement | null>(null)
const kb = ref<HTMLTextAreaElement | null>(null)
const frame = ref<Frame | null>(null)
const url = ref('')
const error = ref('')
const engine = ref<'cloak' | 'chromium' | ''>('')
const verified = ref(false)
const zoom = ref(1)
const stageSize = ref({ w: 0, h: 0 })
/** 排队中：排在第几位（同一时间只打开一个网页），0 表示没有排队 */
const queue = ref(0)
/** 电脑版：网页按电脑屏幕排版（识别到电脑版网页时服务器自动切换，也可以手动切换） */
const desktop = ref(false)
const touch = typeof window !== 'undefined' && matchMedia('(pointer: coarse)').matches

const zoomLabel = computed(() => {
  const rounded = Math.round(zoom.value * 10) / 10
  return `${Number.isInteger(rounded) ? rounded.toFixed(0) : rounded.toFixed(1)}×`
})

const fittedBase = computed(() => {
  const f = frame.value
  const { w: sw, h: sh } = stageSize.value
  if (!f || !f.width || !f.height || !sw || !sh) return null
  const s = Math.min(sw / f.width, sh / f.height)
  return { w: f.width * s, h: f.height * s }
})

const stageInnerStyle = computed(() => {
  if (zoom.value <= 1) return undefined
  const base = fittedBase.value
  if (!base) return { width: `${zoom.value * 100}%`, height: `${zoom.value * 100}%` }
  return {
    width: `${Math.max(stageSize.value.w, Math.round(base.w * zoom.value))}px`,
    height: `${Math.max(Math.round(base.h * zoom.value), 1)}px`,
  }
})

let ws: WebSocket | null = null
let unmounted = false
let closingByUs = false

function connect() {
  if (unmounted) return
  const el = stageWrap.value || stage.value
  const w = Math.round(el?.clientWidth || 400)
  const h = Math.round(el?.clientHeight || 600)
  // 网页视口跟着画面区域的大小；令牌经 ?token= 传（WebSocket 不能自定义请求头）
  const q = new URLSearchParams({ token: getToken(), w: String(w), h: String(h) })
  const proto = location.protocol === 'https:' ? 'wss' : 'ws'
  const sock = new WebSocket(`${proto}://${location.host}/api/browser/${encodeURIComponent(props.token)}/screen?${q}`)
  ws = sock
  closingByUs = false
  sock.onmessage = (e) => {
    if (unmounted || ws !== sock) return
    let d: Record<string, string>
    try {
      d = JSON.parse(e.data)
    } catch {
      return
    }
    if (d.k === 'f') {
      // 画面帧
      frame.value = { data: d.data, width: Number(d.width), height: Number(d.height) }
      error.value = ''
    } else if (d.k === 'i') {
      // 通知
      if (d.type === 'url') url.value = d.value
      else if (d.type === 'engine') engine.value = d.value === 'cloak' ? 'cloak' : 'chromium'
      else if (d.type === 'verified') verified.value = d.value === '1'
      else if (d.type === 'mode') {
        desktop.value = d.value === 'desktop'
        emit('mode', desktop.value)
      } else if (d.type === 'auto') message.info(t('这是电脑版网页，已切换到电脑版'))
      else if (d.type === 'queue') queue.value = Number(d.value) || 0
      else if (d.type === 'ready') queue.value = 0
      else if (d.type === 'challenge') {
        if (d.value) verified.value = false
        emit('challenge', !!d.value)
      } else if (d.type === 'error') {
        error.value = d.value
        closingByUs = true
        sock.close()
      } else if (d.type === 'dialog' && d.value) message.info(t('网页提示：{0}', [d.value]))
      else if (d.type === 'blocked') message.warning(t('只能打开书源自己网站的网页，已阻止跳转到 {0}', [d.value]))
      else if (d.type === 'app') message.warning(t('网页想打开手机 App（{0}），远程浏览器中无法打开，已忽略', [d.value]))
    }
  }
  let sawError = false
  const setDisconnectError = () => {
    if (unmounted || ws !== sock || closingByUs || props.closing) return
    if (!error.value) error.value = frame.value ? t('远程浏览器连接已断开') : t('无法连接到服务器上的浏览器')
  }
  sock.onerror = () => {
    if (unmounted || ws !== sock || closingByUs || props.closing) return
    sawError = true
    setDisconnectError()
  }
  sock.onclose = (e: CloseEvent) => {
    if (unmounted || ws !== sock || closingByUs || props.closing) return
    // 正常结束（1000 干净关闭且未发生错误）不报错；异常断开才显示断连遮罩
    if (sawError || !e.wasClean || e.code !== 1000) {
      setDisconnectError()
    }
  }
}

/** 画面区域大小变化（调整窗口、旋转屏幕）时，网页视口跟着变 */
let resizeTimer: ReturnType<typeof setTimeout> | null = null
let lastSize = ''

function syncStageSize() {
  const el = stageWrap.value || stage.value
  if (!el || !el.clientWidth || !el.clientHeight) return
  stageSize.value = { w: el.clientWidth, h: el.clientHeight }
}

const ro = typeof ResizeObserver !== 'undefined'
  ? new ResizeObserver(() => {
      syncStageSize()
      if (resizeTimer) clearTimeout(resizeTimer)
      resizeTimer = setTimeout(() => {
        const el = stageWrap.value || stage.value
        if (!el || !el.clientWidth || !el.clientHeight) return
        const size = `${el.clientWidth}x${el.clientHeight}`
        if (size === lastSize) return
        lastSize = size
        send({ type: 'resize', width: el.clientWidth, height: el.clientHeight })
      }, 300)
    })
  : null

onMounted(() =>
  nextTick(() => {
    if (unmounted) return
    syncStageSize()
    connect()
    const target = stageWrap.value || stage.value
    if (target) {
      lastSize = `${target.clientWidth}x${target.clientHeight}`
      ro?.observe(target)
    }
  }),
)
onBeforeUnmount(() => {
  unmounted = true
  closingByUs = true
  ws?.close()
  ws = null
  ro?.disconnect()
  if (resizeTimer) clearTimeout(resizeTimer)
  if (tapTimer) clearTimeout(tapTimer)
})

// ---------------- 转发操作（和画面走同一条 WebSocket） ----------------

function send(input: Record<string, unknown>) {
  if (ws?.readyState === WebSocket.OPEN) ws.send(JSON.stringify(input))
}

/** 屏幕坐标换算成网页视口的坐标 */
function pos(e: { clientX: number; clientY: number }, clamp = false) {
  const img = stage.value?.querySelector('img')
  const f = frame.value
  if (!img || !f || !f.width || !f.height) return null
  // 画面按比例缩放、水平居中靠上显示（object-fit: contain），减去左右留白后按缩放比例换算
  const r = img.getBoundingClientRect()
  const s = viewScale()
  const offsetX = (r.width - f.width * s) / 2
  const rawX = (e.clientX - r.left - offsetX) / s
  const rawY = (e.clientY - r.top) / s
  if (!clamp && (rawX < 0 || rawY < 0 || rawX > f.width || rawY > f.height)) return null
  return {
    x: Math.min(Math.max(rawX, 0), f.width),
    y: Math.min(Math.max(rawY, 0), f.height),
  }
}

/** 屏幕像素 / 网页 CSS 像素 */
function viewScale() {
  const img = stage.value?.querySelector('img')
  const f = frame.value
  if (!img || !f || !f.width || !f.height) return 1
  const r = img.getBoundingClientRect()
  return Math.min(r.width / f.width, r.height / f.height) || 1
}

interface PinchState {
  startDist: number
  startZoom: number
  focalFrame: { x: number; y: number } | null
}

let lastMove = 0
let tapTimer: ReturnType<typeof setTimeout> | null = null
/** 触摸：没有移动就是点击，移动了就是滚动 */
let touchStart: { x: number; y: number; cx: number; cy: number; moved: boolean } | null = null
let pinchState: PinchState | null = null
let pinchCooldownUntil = 0

function alignFocalPoint(focalFrame: { x: number; y: number } | null, stageX: number, stageY: number) {
  const el = stage.value
  const f = frame.value
  if (!el) return
  if (zoom.value <= 1) {
    el.scrollLeft = 0
    el.scrollTop = 0
    return
  }
  if (!focalFrame || !f || !f.width || !f.height) return
  const img = el.querySelector('img')
  if (!img) return
  const r = img.getBoundingClientRect()
  const s = Math.min(r.width / f.width, r.height / f.height) || 1
  const offsetX = (r.width - f.width * s) / 2
  el.scrollLeft = Math.max(0, offsetX + focalFrame.x * s - stageX)
  el.scrollTop = Math.max(0, focalFrame.y * s - stageY)
}

function setZoom(next: number, focalFrame?: { x: number; y: number } | null, stageAnchor?: { x: number; y: number }) {
  const clamped = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, Math.round(next * 20) / 20))
  const finalZoom = clamped < 1.06 ? 1 : clamped
  const stageEl = stage.value
  let resolvedFocal = focalFrame ?? null
  let resolvedAnchor = stageAnchor ?? null
  if (stageEl && finalZoom > 1 && (!resolvedFocal || !resolvedAnchor)) {
    const sr = stageEl.getBoundingClientRect()
    const cx = sr.left + sr.width / 2
    const cy = sr.top + sr.height / 2
    resolvedFocal = resolvedFocal ?? pos({ clientX: cx, clientY: cy }, true)
    resolvedAnchor = resolvedAnchor ?? { x: sr.width / 2, y: sr.height / 2 }
  }
  zoom.value = finalZoom
  nextTick(() => {
    if (finalZoom <= 1) {
      if (stage.value) {
        stage.value.scrollLeft = 0
        stage.value.scrollTop = 0
      }
      return
    }
    if (resolvedAnchor) alignFocalPoint(resolvedFocal, resolvedAnchor.x, resolvedAnchor.y)
  })
}

function onTouchStart(e: TouchEvent) {
  if (e.touches.length < 2 || !frame.value) return
  touchStart = null
  const t0 = e.touches[0]
  const t1 = e.touches[1]
  const startDist = Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY)
  if (startDist < 10) return
  const midX = (t0.clientX + t1.clientX) / 2
  const midY = (t0.clientY + t1.clientY) / 2
  pinchState = {
    startDist,
    startZoom: zoom.value,
    focalFrame: pos({ clientX: midX, clientY: midY }, true),
  }
}

function onTouchMove(e: TouchEvent) {
  if (!pinchState || e.touches.length < 2) return
  e.preventDefault()
  touchStart = null
  const t0 = e.touches[0]
  const t1 = e.touches[1]
  const dist = Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY)
  if (dist < 10) return
  const midX = (t0.clientX + t1.clientX) / 2
  const midY = (t0.clientY + t1.clientY) / 2
  const sr = stage.value?.getBoundingClientRect()
  const anchor = sr ? { x: midX - sr.left, y: midY - sr.top } : undefined
  setZoom(pinchState.startZoom * (dist / pinchState.startDist), pinchState.focalFrame, anchor)
}

function onTouchEnd(e: TouchEvent) {
  if (pinchState && e.touches.length < 2) {
    pinchState = null
    touchStart = null
    pinchCooldownUntil = Date.now() + 260
    if (zoom.value < 1.06) setZoom(1)
  }
}

function onPointerDown(e: PointerEvent) {
  if (e.pointerType === 'touch') {
    if (pinchState || Date.now() < pinchCooldownUntil) return
    const p = pos(e)
    if (!p) return
    if (zoom.value === 1) {
      e.preventDefault()
      ;(e.target as HTMLElement).setPointerCapture?.(e.pointerId)
    }
    touchStart = { ...p, cx: e.clientX, cy: e.clientY, moved: false }
    return
  }
  const p = pos(e)
  if (!p) return
  e.preventDefault()
  ;(e.target as HTMLElement).setPointerCapture?.(e.pointerId)
  send({ type: 'mouse', action: 'down', ...p })
  // 电脑上点击后，键盘输入发给网页
  if (!touch) kb.value?.focus({ preventScroll: true })
}

function onPointerMove(e: PointerEvent) {
  const now = Date.now()
  if (e.pointerType === 'touch') {
    if (pinchState) {
      touchStart = null
      return
    }
    const s = touchStart
    if (!s) return
    const dx = e.clientX - s.cx
    const dy = e.clientY - s.cy
    if (!s.moved && Math.hypot(dx, dy) < 8) return
    s.moved = true
    // 局部放大时交给容器原生拖动平移，不触发远端页面滚动
    if (zoom.value > 1) return
    if (now - lastMove < 40) return
    lastMove = now
    const scale = 1 / viewScale()
    send({ type: 'wheel', x: s.x, y: s.y, dx: -dx * scale, dy: -dy * scale })
    s.cx = e.clientX
    s.cy = e.clientY
    return
  }
  // 鼠标移动（悬停效果、拖动）：限制频率
  if (now - lastMove < 50) return
  lastMove = now
  const p = pos(e, true)
  if (p) send({ type: 'mouse', action: 'move', ...p })
}

function onPointerUp(e: PointerEvent) {
  if (e.pointerType === 'touch') {
    if (pinchState || Date.now() < pinchCooldownUntil) {
      touchStart = null
      return
    }
    const s = touchStart
    touchStart = null
    if (s && !s.moved) {
      send({ type: 'mouse', action: 'move', x: s.x, y: s.y })
      send({ type: 'mouse', action: 'down', x: s.x, y: s.y })
      if (tapTimer) clearTimeout(tapTimer)
      tapTimer = setTimeout(() => {
        tapTimer = null
        send({ type: 'mouse', action: 'up', x: s.x, y: s.y })
      }, 45)
    }
    return
  }
  const p = pos(e, true)
  if (p) send({ type: 'mouse', action: 'up', ...p })
}

function onWheel(e: WheelEvent) {
  if (zoom.value > 1) return
  e.preventDefault()
  const p = pos(e)
  if (!p) return
  send({ type: 'wheel', ...p, dx: e.deltaX, dy: e.deltaY })
}

// ---------------- 键盘（隐藏的输入框接收输入，支持中文输入法） ----------------

const keyCodes: Record<string, number> = {
  Enter: 13, Backspace: 8, Tab: 9, Escape: 27, Delete: 46,
  ArrowLeft: 37, ArrowUp: 38, ArrowRight: 39, ArrowDown: 40, Home: 36, End: 35, PageUp: 33, PageDown: 34,
}
let composing = false

function onKeyDown(e: KeyboardEvent) {
  if (composing || e.isComposing) return
  const code = keyCodes[e.key]
  if (code) {
    e.preventDefault()
    send({ type: 'key', key: e.key, code: e.code || e.key, keyCode: code })
  }
}

function onInput() {
  if (composing || !kb.value) return
  const text = kb.value.value
  kb.value.value = ''
  if (text) send({ type: 'text', text })
}

function onCompositionEnd(e: CompositionEvent) {
  composing = false
  if (kb.value) kb.value.value = ''
  if (e.data) send({ type: 'text', text: e.data })
}

function onPaste(e: ClipboardEvent) {
  const text = e.clipboardData?.getData('text')
  e.preventDefault()
  if (text) send({ type: 'text', text })
}

function toggleDesktop() {
  if (engine.value === 'cloak') return
  setZoom(1)
  send({ type: 'viewMode', action: desktop.value ? 'mobile' : 'desktop' })
}

function cycleZoom() {
  const next = ZOOM_PRESETS.find((z) => z > zoom.value + 0.05) ?? 1
  setZoom(next)
}

function reconnect() {
  if (unmounted) return
  closingByUs = true
  ws?.close()
  ws = null
  error.value = ''
  verified.value = false
  queue.value = 0
  connect()
}

function showKeyboard() {
  kb.value?.focus()
}
</script>

<template>
  <div class="remote">
    <div class="bar">
      <n-button size="tiny" quaternary :title="t('后退')" :aria-label="t('后退')" @click="send({ type: 'back' })">
        <template #icon><n-icon :component="ArrowBackOutline" /></template>
      </n-button>
      <n-button size="tiny" quaternary :title="t('前进')" :aria-label="t('前进')" @click="send({ type: 'forward' })">
        <template #icon><n-icon :component="ArrowForwardOutline" /></template>
      </n-button>
      <n-button size="tiny" quaternary :title="t('刷新')" :aria-label="t('刷新')" @click="send({ type: 'reload' })">
        <template #icon><n-icon :component="RefreshOutline" /></template>
      </n-button>
      <span v-if="engine" class="engine-badge" :class="engine">{{ engine === 'cloak' ? 'Cloak' : 'Chromium' }}</span>
      <span class="mono ellipsis url" :title="url">{{ url }}</span>
      <n-button
        v-if="frame"
        size="tiny"
        quaternary
        :type="zoom > 1 ? 'primary' : 'default'"
        :title="t('切换画面缩放')"
        :aria-label="t('切换画面缩放')"
        @click="cycleZoom"
      >{{ zoomLabel }}</n-button>
      <n-button
        v-if="engine === 'chromium'"
        size="tiny"
        quaternary
        :title="desktop ? t('切换到手机版') : t('切换到电脑版')"
        :aria-label="desktop ? t('切换到手机版') : t('切换到电脑版')"
        @click="toggleDesktop"
      >
        <template #icon><n-icon :component="desktop ? PhonePortraitOutline : DesktopOutline" /></template>
      </n-button>
      <n-button v-if="touch" size="tiny" quaternary :title="t('输入文字')" :aria-label="t('输入文字')" @click="showKeyboard">
        <template #icon><n-icon :component="KeypadOutline" /></template>
      </n-button>
    </div>
    <div v-if="verified && !error" class="verified-banner" role="status">
      {{ t('验证似乎已通过，确认页面正常后点击“完成”继续') }}
    </div>
    <div ref="stageWrap" class="stage-wrap">
      <div
        ref="stage"
        class="stage"
        :class="{ zoomed: zoom > 1 }"
        @touchstart.passive="onTouchStart"
        @touchmove="onTouchMove"
        @touchend="onTouchEnd"
        @touchcancel="onTouchEnd"
        @pointerdown="onPointerDown"
        @pointermove="onPointerMove"
        @pointerup="onPointerUp"
        @pointercancel="touchStart = null"
        @wheel="onWheel"
        @contextmenu.prevent
      >
        <div
          class="stage-inner"
          :style="stageInnerStyle"
        >
          <img v-if="frame" :src="`data:image/jpeg;base64,${frame.data}`" alt="" draggable="false" />
        </div>
      </div>
      <div v-if="error" class="center" :class="{ overlay: !!frame }" role="alert">
        <div class="err-box">
          <span class="err">{{ error }}</span>
          <n-button size="small" type="primary" @click="reconnect">{{ t('重新连接') }}</n-button>
        </div>
      </div>
      <div v-else-if="!frame" class="center">
        <div v-if="queue" class="queue">
          <n-spin size="small" />
          <span>{{ t('服务器上的浏览器正在被使用，排队中：前面还有 {0} 个网页', [queue]) }}</span>
        </div>
        <n-spin v-else size="small" />
      </div>
      <textarea
        ref="kb"
        class="kb"
        autocapitalize="off"
        autocomplete="off"
        spellcheck="false"
        @keydown="onKeyDown"
        @input="onInput"
        @compositionstart="composing = true"
        @compositionend="onCompositionEnd"
        @paste="onPaste"
      />
    </div>
    <p class="muted small tip">
      {{
        engine === 'cloak'
          ? t('Cloak 已锁定桌面指纹以提高验证通过率；手机上可双指缩放或点右上角倍率放大后点击，完成后点“完成”。')
          : t('网页在服务器上的浏览器中打开，可以直接点击、滚动和输入；完成验证或登录后点“完成”。')
      }}
    </p>
  </div>
</template>

<style scoped>
.remote {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.bar {
  display: flex;
  align-items: center;
  gap: 2px;
  font-size: 12px;
}

.engine-badge {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
  background: color-mix(in srgb, var(--app-text) 10%, transparent);
  color: var(--app-text-2);
}

.engine-badge.cloak {
  background: color-mix(in srgb, #18a058 16%, transparent);
  color: #18a058;
}

.verified-banner {
  padding: 6px 10px;
  border-radius: 6px;
  font-size: 12px;
  line-height: 1.45;
  color: #18a058;
  background: color-mix(in srgb, #18a058 12%, transparent);
  border: 1px solid color-mix(in srgb, #18a058 28%, transparent);
}

.url {
  flex: 1;
  min-width: 0;
  opacity: 0.7;
  padding: 0 6px;
}

.stage-wrap {
  position: relative;
  /* 网页是手机屏幕（412×860）：电脑上按高度缩放、居中显示，两侧留白 */
  height: min(76vh, 860px);
  border: 1px solid var(--app-border);
  border-radius: 6px;
  overflow: hidden;
  background: color-mix(in srgb, currentColor 5%, transparent);
}

.stage {
  width: 100%;
  height: 100%;
  overflow: hidden;
  touch-action: none;
  user-select: none;
  cursor: default;
}

.stage.zoomed {
  overflow: auto;
  touch-action: pan-x pan-y;
}

.stage-inner {
  width: 100%;
  height: 100%;
}

.stage img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
  object-position: top center;
  pointer-events: none;
}

.center {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
}

.center.overlay {
  background: rgba(0, 0, 0, 0.55);
}

.err-box {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
}

.err {
  color: #d03050;
  font-size: 13px;
  text-align: center;
  overflow-wrap: break-word;
}

.queue {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
  font-size: 13px;
  text-align: center;
  color: var(--app-text-2);
}

/* 接收键盘输入的输入框：不可见，但能获得焦点 */
.kb {
  position: absolute;
  left: 0;
  bottom: 0;
  width: 1px;
  height: 1px;
  opacity: 0;
  border: 0;
  padding: 0;
  resize: none;
  font-size: 16px;
}

.small {
  font-size: 12px;
}

.tip {
  margin: 0;
}

@media (max-width: 767px) {
  .stage-wrap {
    height: calc(100dvh - 230px);
  }
}
</style>
