<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { NButton, NIcon, NSpin } from 'naive-ui'
import { ChevronBackOutline, ChevronForwardOutline, ScanOutline } from '@vicons/ionicons5'
import type { ComicFit, ComicMode } from '@/stores/reader'
import type { ContentImage } from '@/utils/content'
import { getImageAspect, preloadImageUrls } from '@/utils/imageQueue'
import { pdfPageOf } from '@/utils/pdf'
import ComicImage from './ComicImage.vue'
import PdfPage from './PdfPage.vue'
import { t } from '@/i18n'

/**
 * 漫画翻页阅读器：支持单页左开（LTR）、单页右开（RTL 日漫）、宽屏双页（LTR / RTL），
 * 自动识别横向跨页图单页居中展示，支持双指/滚轮/双击缩放与平移、方向感知点击/滑动翻页与预加载。
 */
const props = withDefaults(
  defineProps<{
    title: string
    loading: boolean
    error?: string
    images: ContentImage[]
    imgSrc: (src: string) => string
    comicMode: Exclude<ComicMode, 'scroll'>
    fit: ComicFit
    coverOffset: boolean
    preloadCount: number
    tapNextOnLeft: boolean
    initialImageIndex?: number
    pdfBookId?: number
  }>(),
  {
    error: '',
    initialImageIndex: 0,
    pdfBookId: undefined,
  },
)

const emit = defineEmits<{
  toggleMenu: []
  nextChapter: []
  prevChapter: []
  reload: []
  changeSource: []
  pageChange: [payload: { imageIndex: number; total: number }]
  nearEnd: []
  imgClick: [img: ContentImage]
  openViewer: [index: number]
}>()

const isRtl = computed(() => props.comicMode === 'rtl' || props.comicMode === 'double-rtl')
const isDoubleMode = computed(() => props.comicMode === 'double-ltr' || props.comicMode === 'double-rtl')

/** 窗口宽度不足 760px 时双页自动回落为单页，避免移动端两页挤成一团 */
const winWidth = ref(typeof window !== 'undefined' ? window.innerWidth : 1200)
const effectiveDouble = computed(() => isDoubleMode.value && winWidth.value >= 760)
const onResize = () => {
  winWidth.value = window.innerWidth
}
const clearPointers = () => {
  pointers.clear()
  pinch = null
  swipeStart = null
}
window.addEventListener('resize', onResize)
window.addEventListener('blur', clearPointers)

/** 已测得的图片宽高比（用于双页模式下识别横向跨页图） */
const measuredAspects = reactive<Record<number, number>>({})
const resolvedUrls = computed(() => props.images.map((img) => props.imgSrc(img.display)))

function isWidePage(idx: number): boolean {
  const ratio = measuredAspects[idx]
  if (ratio !== undefined) return ratio > 1.15
  const cached = getImageAspect(resolvedUrls.value[idx] ?? '')
  return cached ? cached.w / cached.h > 1.15 : false
}

/**
 * 将图片序号分组为“屏 / 跨页”：
 * - 单页模式：每张一屏
 * - 双页模式：coverOffset 为真时第 0 张单独展示；横向跨页图单独居中展示；其余两张一组
 */
const spreads = computed<number[][]>(() => {
  const n = props.images.length
  if (n === 0) return []
  if (!effectiveDouble.value) {
    return Array.from({ length: n }, (_, i) => [i])
  }
  const out: number[][] = []
  let i = 0
  if (props.coverOffset && n > 0) {
    out.push([0])
    i = 1
  }
  while (i < n) {
    if (isWidePage(i) || i + 1 >= n || isWidePage(i + 1)) {
      out.push([i])
      i += 1
    } else {
      out.push([i, i + 1])
      i += 2
    }
  }
  return out
})

const curImageIdx = ref(0)
const spreadIdx = computed(() => {
  if (!spreads.value.length) return 0
  const found = spreads.value.findIndex((g) => g.includes(curImageIdx.value))
  return found >= 0 ? found : 0
})
const currentSpread = computed(() => spreads.value[spreadIdx.value] ?? [])
/** 视觉渲染顺序：右开双页时右侧显示较早页、左侧显示较晚页 */
const visualSpread = computed(() =>
  isRtl.value && currentSpread.value.length === 2
    ? [currentSpread.value[1], currentSpread.value[0]]
    : currentSpread.value,
)

let preloadAbort: AbortController | null = null

function triggerPreload() {
  preloadAbort?.abort()
  const controller = new AbortController()
  preloadAbort = controller
  const list = resolvedUrls.value
  const start = (currentSpread.value[currentSpread.value.length - 1] ?? curImageIdx.value) + 1
  const count = Math.max(1, Math.min(8, props.preloadCount || 4))
  const upcoming: string[] = []
  for (let i = start; i < Math.min(list.length, start + count); i++) {
    if (list[i]) upcoming.push(list[i])
  }
  if (upcoming.length) preloadImageUrls(upcoming, controller.signal)
  if (spreads.value.length > 0 && spreadIdx.value >= spreads.value.length - 2) {
    emit('nearEnd')
  }
}

function goToImage(idx: number) {
  const n = props.images.length
  if (!n) return
  const clamped = Math.min(n - 1, Math.max(0, idx))
  curImageIdx.value = clamped
  resetZoom()
  emit('pageChange', { imageIndex: clamped, total: n })
  triggerPreload()
}

function next() {
  if (!spreads.value.length) {
    emit('nextChapter')
    return
  }
  if (spreadIdx.value < spreads.value.length - 1) {
    const nextGroup = spreads.value[spreadIdx.value + 1]
    goToImage(nextGroup[0])
  } else {
    emit('nextChapter')
  }
}

function prev() {
  if (!spreads.value.length) {
    emit('prevChapter')
    return
  }
  if (spreadIdx.value > 0) {
    const prevGroup = spreads.value[spreadIdx.value - 1]
    goToImage(prevGroup[0])
  } else {
    emit('prevChapter')
  }
}

function onPageImageLoad(idx: number, dim: { w: number; h: number }) {
  if (dim.w > 0 && dim.h > 0) {
    measuredAspects[idx] = dim.w / dim.h
  }
}

// ---------------- 页内缩放与平移（双击 / 双指 / Ctrl+滚轮） ----------------
const MIN_SCALE = 1
const MAX_SCALE = 4
const view = reactive({ scale: 1, x: 0, y: 0 })
const stageRef = ref<HTMLElement | null>(null)
const zoomStyle = computed(() =>
  view.scale <= 1.001 && view.x === 0 && view.y === 0
    ? {}
    : { transform: `translate3d(${view.x}px, ${view.y}px, 0) scale(${view.scale})` },
)

function resetZoom() {
  view.scale = 1
  view.x = 0
  view.y = 0
}

watch(
  () => [props.images, props.initialImageIndex] as const,
  ([imgs, initIdx]) => {
    for (const k of Object.keys(measuredAspects)) delete measuredAspects[Number(k)]
    const n = imgs.length
    const clamped = n > 0 ? Math.min(n - 1, Math.max(0, initIdx ?? 0)) : 0
    curImageIdx.value = clamped
    resetZoom()
    if (n > 0) {
      emit('pageChange', { imageIndex: clamped, total: n })
      triggerPreload()
    }
  },
  { immediate: true },
)

function zoomTo(nextScale: number, cx = 0, cy = 0) {
  const s = Math.min(MAX_SCALE, Math.max(MIN_SCALE, nextScale))
  const k = s / view.scale
  view.x = cx - (cx - view.x) * k
  view.y = cy - (cy - view.y) * k
  view.scale = s
  if (s <= 1.01) resetZoom()
}

function centerOffset(e: { clientX: number; clientY: number }) {
  const rect = stageRef.value?.getBoundingClientRect()
  if (!rect) return { cx: 0, cy: 0 }
  return { cx: e.clientX - (rect.left + rect.width / 2), cy: e.clientY - (rect.top + rect.height / 2) }
}

const pointers = new Map<number, { x: number; y: number }>()
let pinch: { dist: number; scale: number } | null = null
let swipeStart: { x: number; y: number; t: number } | null = null
let pointerMoved = false
let lastTapTime = 0
let tapTimer: ReturnType<typeof setTimeout> | null = null

function onPointerDown(e: PointerEvent) {
  if (e.pointerType === 'mouse' && e.button !== 0) return
  if ((e.target as HTMLElement).closest('button,a')) return
  pointers.set(e.pointerId, { x: e.clientX, y: e.clientY })
  pointerMoved = false
  if (pointers.size === 1) {
    swipeStart = { x: e.clientX, y: e.clientY, t: Date.now() }
  } else if (pointers.size === 2) {
    swipeStart = null
    const [a, b] = [...pointers.values()]
    pinch = { dist: Math.hypot(a.x - b.x, a.y - b.y), scale: view.scale }
  }
}

function onPointerMove(e: PointerEvent) {
  const prevPt = pointers.get(e.pointerId)
  if (!prevPt) return
  const curPt = { x: e.clientX, y: e.clientY }
  pointers.set(e.pointerId, curPt)
  if (pointers.size === 2 && pinch) {
    const [a, b] = [...pointers.values()]
    const { cx, cy } = centerOffset({ clientX: (a.x + b.x) / 2, clientY: (a.y + b.y) / 2 })
    zoomTo(pinch.scale * (Math.hypot(a.x - b.x, a.y - b.y) / Math.max(1, pinch.dist)), cx, cy)
    pointerMoved = true
  } else if (pointers.size === 1 && view.scale > 1.01) {
    view.x += curPt.x - prevPt.x
    view.y += curPt.y - prevPt.y
    if (Math.abs(curPt.x - prevPt.x) + Math.abs(curPt.y - prevPt.y) > 2) pointerMoved = true
  } else if (pointers.size === 1 && swipeStart) {
    if (Math.hypot(curPt.x - swipeStart.x, curPt.y - swipeStart.y) > 12) pointerMoved = true
  }
}

function onPointerUp(e: PointerEvent) {
  const start = swipeStart
  pointers.delete(e.pointerId)
  if (pointers.size < 2) pinch = null
  if (pointers.size === 0) swipeStart = null

  // 未缩放时水平滑动翻页（尊重左开 / 右开方向）
  if (view.scale <= 1.01 && start && pointers.size === 0) {
    const dx = e.clientX - start.x
    const dy = e.clientY - start.y
    if (Math.abs(dx) > 52 && Math.abs(dx) > Math.abs(dy) * 1.25) {
      const swipedLeft = dx < 0
      if (isRtl.value) swipedLeft ? prev() : next()
      else swipedLeft ? next() : prev()
      return
    }
  }
}

function onStageClick(e: MouseEvent) {
  if ((e.target as HTMLElement).closest('button,a')) return
  if (pointerMoved) {
    pointerMoved = false
    return
  }
  const now = Date.now()
  if (now - lastTapTime < 260) {
    if (tapTimer) {
      clearTimeout(tapTimer)
      tapTimer = null
    }
    lastTapTime = 0
    const { cx, cy } = centerOffset(e)
    zoomTo(view.scale > 1.05 ? 1 : 2.2, cx, cy)
    return
  }
  lastTapTime = now
  if (tapTimer) clearTimeout(tapTimer)
  tapTimer = setTimeout(() => {
    tapTimer = null
    if (view.scale > 1.05) {
      emit('toggleMenu')
      return
    }
    const rect = stageRef.value?.getBoundingClientRect()
    const width = rect?.width || window.innerWidth
    const relX = rect ? (e.clientX - rect.left) / width : e.clientX / window.innerWidth
    if (relX > 0.32 && relX < 0.68) {
      emit('toggleMenu')
      return
    }
    if (props.tapNextOnLeft) {
      next()
      return
    }
    const tappedRight = relX >= 0.68
    if (isRtl.value) tappedRight ? prev() : next()
    else tappedRight ? next() : prev()
  }, 220)
}

let lastWheel = 0
function onWheel(e: WheelEvent) {
  if (e.ctrlKey || e.metaKey) {
    e.preventDefault()
    const { cx, cy } = centerOffset(e)
    zoomTo(view.scale * (e.deltaY < 0 ? 1.15 : 1 / 1.15), cx, cy)
    return
  }
  // fit-width / fit-original 或放大状态下滚轮留给纵向滚动查看长图
  if (view.scale > 1.05 || props.fit === 'width' || props.fit === 'original') return
  if (Math.abs(e.deltaY) < 12 || Date.now() - lastWheel < 320) return
  lastWheel = Date.now()
  e.deltaY > 0 ? next() : prev()
}

function onComicImageTap(e: MouseEvent, img: ContentImage) {
  if (img.clickable) {
    e.stopPropagation()
    emit('imgClick', img)
  }
}

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  window.removeEventListener('blur', clearPointers)
  preloadAbort?.abort()
  if (tapTimer) clearTimeout(tapTimer)
})

defineExpose({
  next,
  prev,
  goToImage,
  resetZoom,
  isRtl,
  curImageIdx,
  spreadIdx,
})
</script>

<template>
  <div
    ref="stageRef"
    class="comic-pager"
    :class="[`fit-${fit}`, { zoomed: view.scale > 1.05, scrollable: fit === 'width' || fit === 'original' }]"
    @pointerdown="onPointerDown"
    @pointermove="onPointerMove"
    @pointerup="onPointerUp"
    @pointercancel="onPointerUp"
    @click="onStageClick"
    @wheel="onWheel"
  >
    <div v-if="loading" class="cp-center"><n-spin /></div>
    <div v-else-if="error" class="cp-error" @click.stop>
      <p>{{ t('加载失败：{0}', [error]) }}</p>
      <div class="cp-error-actions">
        <n-button size="small" @click="$emit('reload')">{{ t('重试') }}</n-button>
        <n-button size="small" @click="$emit('changeSource')">{{ t('换源') }}</n-button>
      </div>
    </div>
    <div v-else-if="!images.length" class="cp-center muted-r">{{ t('本章暂无图片') }}</div>
    <div v-else class="cp-canvas" :style="zoomStyle">
      <div class="cp-spread" :class="{ double: visualSpread.length === 2 }">
        <template v-for="idx in visualSpread" :key="`${idx}:${images[idx]?.display}`">
          <pdf-page
            v-if="pdfBookId && pdfPageOf(images[idx].display) !== null"
            :book-id="pdfBookId"
            :page="pdfPageOf(images[idx].display)!"
          />
          <comic-image
            v-else
            :src="imgSrc(images[idx].display)"
            :page-index="idx"
            :total-pages="images.length"
            eager
            priority="high"
            :fit="fit"
            :clickable="images[idx].clickable"
            :show-zoom-btn="false"
            @load="(dim) => onPageImageLoad(idx, dim)"
            @tap="(e) => onComicImageTap(e, images[idx])"
            @zoom="$emit('openViewer', idx)"
          />
        </template>
      </div>
    </div>

    <!-- 缩放中快捷还原提示 -->
    <button
      v-if="view.scale > 1.05"
      type="button"
      class="cp-zoom-pill"
      :aria-label="t('还原缩放')"
      @click.stop="resetZoom"
    >
      <n-icon :component="ScanOutline" size="14" />
      <span>{{ Math.round(view.scale * 100) }}%</span>
    </button>

    <!-- 桌面端左右翻页提示按钮（尊重左开 / 右开方向） -->
    <div class="cp-side-nav" @click.stop>
      <button
        type="button"
        class="cp-nav-btn left"
        :title="isRtl ? t('下一页') : t('上一页')"
        :aria-label="isRtl ? t('下一页') : t('上一页')"
        @click="isRtl ? next() : prev()"
      >
        <n-icon :component="ChevronBackOutline" size="22" />
      </button>
      <button
        type="button"
        class="cp-nav-btn right"
        :title="isRtl ? t('上一页') : t('下一页')"
        :aria-label="isRtl ? t('上一页') : t('下一页')"
        @click="isRtl ? prev() : next()"
      >
        <n-icon :component="ChevronForwardOutline" size="22" />
      </button>
    </div>

    <!-- 底部轻量化状态条（章节名 + 页码 + 方向标记） -->
    <div v-if="images.length && !loading" class="cp-foot" aria-live="off">
      <span class="ellipsis">{{ title }}</span>
      <span class="cp-foot-meta">
        <span class="cp-dir-tag">{{ isRtl ? t('右开') : t('左开') }}</span>
        <span>{{ currentSpread.length === 2 ? `${currentSpread[0] + 1}-${currentSpread[1] + 1}` : curImageIdx + 1 }} / {{ images.length }}</span>
      </span>
    </div>
  </div>
</template>

<style scoped>
.comic-pager {
  position: fixed;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
  background: var(--r-desk);
  color: var(--r-text);
  user-select: none;
  -webkit-user-select: none;
  touch-action: pan-y;
}

.comic-pager.zoomed {
  touch-action: none;
  cursor: grab;
}

.comic-pager.scrollable:not(.zoomed) {
  overflow-y: auto;
  align-items: flex-start;
}

.cp-canvas {
  width: 100%;
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: env(safe-area-inset-top) env(safe-area-inset-right) calc(28px + env(safe-area-inset-bottom)) env(safe-area-inset-left);
  box-sizing: border-box;
  transition: transform 0.1s ease-out;
  will-change: transform;
}

.comic-pager.scrollable .cp-canvas {
  height: auto;
  min-height: 100%;
  align-items: flex-start;
}

.cp-spread {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 2px;
  max-width: 100%;
  max-height: 100%;
  width: 100%;
  height: 100%;
}

.comic-pager.scrollable .cp-spread {
  height: auto;
  max-height: none;
}

.cp-spread.double > :deep(.comic-frame) {
  flex: 0 1 50%;
  max-width: 50%;
}

.cp-center,
.cp-error {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 24px;
  text-align: center;
}

.cp-error-actions {
  display: flex;
  gap: 8px;
}

.cp-zoom-pill {
  position: fixed;
  top: calc(14px + env(safe-area-inset-top));
  right: calc(14px + env(safe-area-inset-right));
  z-index: 10;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 12px;
  min-height: 32px;
  border-radius: 16px;
  border: none;
  background: rgba(0, 0, 0, 0.65);
  color: #fff;
  font-size: 12px;
  cursor: pointer;
  font-variant-numeric: tabular-nums;
}

.cp-side-nav {
  pointer-events: none;
}

.cp-nav-btn {
  pointer-events: auto;
  position: fixed;
  top: 50%;
  transform: translateY(-50%);
  width: 42px;
  height: 64px;
  border-radius: 10px;
  border: none;
  background: rgba(0, 0, 0, 0.35);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  opacity: 0;
  transition: opacity 0.2s ease, background 0.15s ease;
  z-index: 6;
}

.comic-pager:hover .cp-nav-btn,
.cp-nav-btn:focus-visible {
  opacity: 0.85;
}

.cp-nav-btn:hover {
  background: rgba(0, 0, 0, 0.65);
}

.cp-nav-btn.left {
  left: calc(12px + env(safe-area-inset-left));
}

.cp-nav-btn.right {
  right: calc(12px + env(safe-area-inset-right));
}

@media (max-width: 767px), (pointer: coarse) {
  .cp-nav-btn {
    display: none;
  }
}

.cp-foot {
  position: fixed;
  left: 0;
  right: 0;
  bottom: 0;
  height: calc(26px + env(safe-area-inset-bottom));
  padding: 0 calc(14px + env(safe-area-inset-right)) env(safe-area-inset-bottom) calc(14px + env(safe-area-inset-left));
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 11.5px;
  opacity: 0.68;
  pointer-events: none;
  font-variant-numeric: tabular-nums;
}

.cp-foot-meta {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.cp-dir-tag {
  padding: 1px 6px;
  border-radius: 4px;
  background: color-mix(in srgb, currentColor 14%, transparent);
  font-size: 10.5px;
}

.cp-zoom-pill:focus-visible,
.cp-nav-btn:focus-visible {
  outline: 2px solid var(--app-accent, #18a058);
  outline-offset: 2px;
}
</style>
