<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { NIcon, useMessage } from 'naive-ui'
import {
  AddOutline, ChevronBackOutline, ChevronForwardOutline, Close, DownloadOutline,
  RefreshOutline, RemoveOutline, ScanOutline,
} from '@vicons/ionicons5'
import { appendRefreshParam } from '@/utils/imageQueue'
import { t } from '@/i18n'

/**
 * 图片查看灯箱：全屏显示，支持单图或章节多图画廊切换、滚轮 / 双指缩放、双击放大还原、拖动平移、失败重试与保存图片。
 * Esc 或点空白处关闭。
 */
const props = defineProps<{
  src: string
  /** 可选多图列表（漫画章节等），提供时允许左右翻页查看 */
  images?: string[]
}>()
const show = defineModel<boolean>('show', { default: false })
const currentIndex = defineModel<number>('index', { default: 0 })
const message = useMessage()

const MIN = 1
const MAX = 6
const view = reactive({ scale: 1, x: 0, y: 0 })
const imgEl = ref<HTMLImageElement | null>(null)
const failed = ref(false)
const retryAttempt = ref(0)

const gallery = computed(() => (props.images && props.images.length > 0 ? props.images : props.src ? [props.src] : []))
const hasGallery = computed(() => gallery.value.length > 1)
const safeIndex = computed(() => Math.min(Math.max(0, currentIndex.value), Math.max(0, gallery.value.length - 1)))
const rawSrc = computed(() => (props.images && props.images.length > 0 ? gallery.value[safeIndex.value] ?? props.src : props.src))
const displaySrc = computed(() => appendRefreshParam(rawSrc.value, retryAttempt.value))

function reset() {
  view.scale = 1
  view.x = 0
  view.y = 0
}
watch(() => [show.value, rawSrc.value], () => {
  reset()
  failed.value = false
  retryAttempt.value = 0
})

const transform = computed(() => `translate(${view.x}px, ${view.y}px) scale(${view.scale})`)

/** 以 (cx, cy)（相对画面中心）为中心缩放到 next */
function zoomTo(next: number, cx = 0, cy = 0) {
  const s = Math.min(MAX, Math.max(MIN, next))
  const k = s / view.scale
  view.x = cx - (cx - view.x) * k
  view.y = cy - (cy - view.y) * k
  view.scale = s
  if (s === MIN) reset()
}

function center(e: { clientX: number; clientY: number }) {
  return { cx: e.clientX - window.innerWidth / 2, cy: e.clientY - window.innerHeight / 2 }
}

function onWheel(e: WheelEvent) {
  const { cx, cy } = center(e)
  zoomTo(view.scale * (e.deltaY < 0 ? 1.15 : 1 / 1.15), cx, cy)
}

function onDblClick(e: MouseEvent) {
  const { cx, cy } = center(e)
  zoomTo(view.scale > 1 ? 1 : 2.5, cx, cy)
}

function stepGallery(delta: -1 | 1) {
  if (!hasGallery.value) return
  const next = safeIndex.value + delta
  if (next < 0 || next >= gallery.value.length) return
  currentIndex.value = next
}

function retryLoad() {
  failed.value = false
  retryAttempt.value += 1
}

// ---------- 拖动、双指缩放、未缩放左右滑动切图 ----------
const pointers = new Map<number, { x: number; y: number }>()
let pinch: { dist: number; scale: number } | null = null
let swipeOrigin: { x: number; y: number } | null = null
let moved = false
let lastTap = 0

function onPointerDown(e: PointerEvent) {
  ;(e.currentTarget as HTMLElement).setPointerCapture(e.pointerId)
  pointers.set(e.pointerId, { x: e.clientX, y: e.clientY })
  moved = false
  if (pointers.size === 1) {
    swipeOrigin = { x: e.clientX, y: e.clientY }
  } else if (pointers.size === 2) {
    swipeOrigin = null
    const [a, b] = [...pointers.values()]
    pinch = { dist: Math.hypot(a.x - b.x, a.y - b.y), scale: view.scale }
  }
}

function onPointerMove(e: PointerEvent) {
  const prev = pointers.get(e.pointerId)
  if (!prev) return
  const cur = { x: e.clientX, y: e.clientY }
  pointers.set(e.pointerId, cur)
  if (pointers.size === 2 && pinch) {
    const [a, b] = [...pointers.values()]
    const { cx, cy } = center({ clientX: (a.x + b.x) / 2, clientY: (a.y + b.y) / 2 })
    zoomTo(pinch.scale * (Math.hypot(a.x - b.x, a.y - b.y) / pinch.dist), cx, cy)
    moved = true
  } else if (pointers.size === 1 && view.scale > 1) {
    view.x += cur.x - prev.x
    view.y += cur.y - prev.y
    if (Math.abs(cur.x - prev.x) + Math.abs(cur.y - prev.y) > 1) moved = true
  } else if (pointers.size === 1 && swipeOrigin && hasGallery.value) {
    if (Math.abs(cur.x - swipeOrigin.x) > 12) moved = true
  }
}

function onPointerUp(e: PointerEvent) {
  const start = swipeOrigin
  pointers.delete(e.pointerId)
  if (pointers.size < 2) pinch = null
  if (pointers.size === 0) swipeOrigin = null
  if (hasGallery.value && view.scale <= 1.01 && start && pointers.size === 0) {
    const dx = e.clientX - start.x
    const dy = e.clientY - start.y
    if (Math.abs(dx) > 56 && Math.abs(dx) > Math.abs(dy) * 1.4) {
      stepGallery(dx < 0 ? 1 : -1)
      return
    }
  }
  // 触摸屏双击放大（鼠标的双击由 dblclick 处理）
  if (e.pointerType === 'touch' && !moved && pointers.size === 0) {
    const now = Date.now()
    if (now - lastTap < 300) {
      onDblClick(e)
      lastTap = 0
    } else lastTap = now
  }
}

/**
 * 点图片外的空白处关闭（拖动、缩放后松手不算）。
 */
function onBackdropClick(e: MouseEvent) {
  if (moved) return
  const r = imgEl.value?.getBoundingClientRect()
  const inside = r && e.clientX >= r.left && e.clientX <= r.right && e.clientY >= r.top && e.clientY <= r.bottom
  if (!inside) show.value = false
}

async function save() {
  try {
    const res = await fetch(displaySrc.value)
    if (!res.ok) throw new Error(String(res.status))
    const blob = await res.blob()
    const ext = (blob.type.split('/')[1] || 'jpg').replace('jpeg', 'jpg').replace(/\+.*/, '')
    const a = document.createElement('a')
    a.href = URL.createObjectURL(blob)
    a.download = `image-${Date.now()}.${ext}`
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1000)
  } catch {
    message.error(t('保存图片失败'))
  }
}

function onKey(e: KeyboardEvent) {
  if (!show.value) return
  if (e.key === 'Escape') show.value = false
  else if (e.key === '+' || e.key === '=') zoomTo(view.scale * 1.25)
  else if (e.key === '-') zoomTo(view.scale / 1.25)
  else if (e.key === '0') reset()
  else if (e.key === 'ArrowLeft' && hasGallery.value) stepGallery(-1)
  else if (e.key === 'ArrowRight' && hasGallery.value) stepGallery(1)
  else return
  e.preventDefault()
  e.stopPropagation()
}
// 捕获阶段处理，避免按键同时触发阅读页的翻页快捷键
window.addEventListener('keydown', onKey, true)
onBeforeUnmount(() => window.removeEventListener('keydown', onKey, true))
</script>

<template>
  <Teleport to="body">
    <transition name="iv-fade">
      <div
        v-if="show"
        class="image-viewer"
        role="dialog"
        aria-modal="true"
        :aria-label="t('图片查看')"
        @click="onBackdropClick"
        @wheel.prevent="onWheel"
        @pointerdown="onPointerDown"
        @pointermove="onPointerMove"
        @pointerup="onPointerUp"
        @pointercancel="onPointerUp"
      >
        <img
          v-if="!failed"
          ref="imgEl"
          :src="displaySrc"
          alt=""
          draggable="false"
          :style="{ transform }"
          :class="{ zoomed: view.scale > 1 }"
          @dblclick.stop="onDblClick"
          @error="failed = true"
        />
        <div v-else class="iv-error" @click.stop @pointerdown.stop>
          <div>{{ t('图片加载失败') }}</div>
          <button type="button" class="iv-retry" @click="retryLoad">
            <n-icon :component="RefreshOutline" size="16" /> {{ t('重试') }}
          </button>
        </div>

        <button
          v-if="hasGallery && safeIndex > 0"
          type="button"
          class="iv-nav prev"
          :title="t('上一张')"
          :aria-label="t('上一张')"
          @click.stop="stepGallery(-1)"
          @pointerdown.stop
        >
          <n-icon :component="ChevronBackOutline" size="24" />
        </button>
        <button
          v-if="hasGallery && safeIndex < gallery.length - 1"
          type="button"
          class="iv-nav next"
          :title="t('下一张')"
          :aria-label="t('下一张')"
          @click.stop="stepGallery(1)"
          @pointerdown.stop
        >
          <n-icon :component="ChevronForwardOutline" size="24" />
        </button>

        <div class="iv-toolbar" @click.stop @pointerdown.stop>
          <span v-if="hasGallery" class="iv-counter">{{ safeIndex + 1 }} / {{ gallery.length }}</span>
          <button type="button" :title="t('缩小')" :aria-label="t('缩小')" @click="zoomTo(view.scale / 1.25)"><n-icon :component="RemoveOutline" size="20" /></button>
          <span class="iv-scale">{{ Math.round(view.scale * 100) }}%</span>
          <button type="button" :title="t('放大')" :aria-label="t('放大')" @click="zoomTo(view.scale * 1.25)"><n-icon :component="AddOutline" size="20" /></button>
          <button type="button" :title="t('还原')" :aria-label="t('还原')" @click="reset"><n-icon :component="ScanOutline" size="20" /></button>
          <button type="button" :title="t('保存图片')" :aria-label="t('保存图片')" @click="save"><n-icon :component="DownloadOutline" size="20" /></button>
          <button type="button" :title="t('关闭')" :aria-label="t('关闭')" @click="show = false"><n-icon :component="Close" size="20" /></button>
        </div>
      </div>
    </transition>
  </Teleport>
</template>

<style scoped>
.image-viewer {
  position: fixed;
  inset: 0;
  z-index: 3000;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.9);
  touch-action: none;
  user-select: none;
}

.image-viewer img {
  max-width: 100vw;
  max-height: 100vh;
  max-height: 100dvh;
  object-fit: contain;
  transition: transform 0.12s ease-out;
  cursor: zoom-in;
}

.image-viewer img.zoomed {
  cursor: grab;
}

.iv-error {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  color: #ddd;
  font-size: 14px;
}

.iv-retry {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 8px 16px;
  min-height: 36px;
  border-radius: 18px;
  border: 1px solid rgba(255, 255, 255, 0.25);
  background: rgba(255, 255, 255, 0.14);
  color: #fff;
  font-size: 13px;
  cursor: pointer;
}

.iv-nav {
  position: absolute;
  top: 50%;
  transform: translateY(-50%);
  width: 44px;
  height: 44px;
  border-radius: 50%;
  border: none;
  background: rgba(40, 40, 40, 0.72);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.iv-nav.prev {
  left: calc(14px + env(safe-area-inset-left));
}

.iv-nav.next {
  right: calc(14px + env(safe-area-inset-right));
}

.iv-nav:hover {
  background: rgba(60, 60, 60, 0.92);
}

.iv-toolbar {
  position: absolute;
  left: 50%;
  bottom: calc(20px + env(safe-area-inset-bottom));
  transform: translateX(-50%);
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 4px 8px;
  border-radius: 22px;
  background: rgba(36, 36, 36, 0.88);
  color: #eee;
  max-width: calc(100vw - 24px);
}

.iv-toolbar button {
  display: flex;
  align-items: center;
  justify-content: center;
  min-width: 36px;
  min-height: 36px;
  border: none;
  border-radius: 50%;
  background: none;
  color: inherit;
  cursor: pointer;
}

.iv-toolbar button:hover {
  background: rgba(255, 255, 255, 0.12);
}

.iv-toolbar button:focus-visible,
.iv-nav:focus-visible,
.iv-retry:focus-visible {
  outline: 2px solid #fff;
  outline-offset: 2px;
}

.iv-counter {
  font-size: 12px;
  padding: 0 8px 0 4px;
  opacity: 0.9;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.iv-scale {
  min-width: 44px;
  text-align: center;
  font-size: 12px;
  opacity: 0.8;
  font-variant-numeric: tabular-nums;
}

.iv-fade-enter-active,
.iv-fade-leave-active {
  transition: opacity 0.15s;
}

.iv-fade-enter-from,
.iv-fade-leave-to {
  opacity: 0;
}
</style>
