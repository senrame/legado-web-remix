<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { NIcon } from 'naive-ui'
import { ExpandOutline, RefreshOutline } from '@vicons/ionicons5'
import {
  acquireImageSlot,
  appendRefreshParam,
  getImageAspect,
  isImageWarmed,
  rememberImageAspect,
  type ImagePriority,
} from '@/utils/imageQueue'
import { t } from '@/i18n'

/**
 * 漫画图片单元：
 * - 受控并发加载（不一次性打满代理和书源并发限制）
 * - 加载骨架与尺寸比例记忆（减少长图撑开导致的滚动跳动）
 * - 首次失败自动轻量退避重试一次，持续失败显示单图重试卡片（无需整章重载）
 * - 支持放大查看按钮 / 双击放大回调
 */
const props = withDefaults(
  defineProps<{
    src: string
    /** 本章内第几张图（0-based） */
    pageIndex: number
    totalPages?: number
    /** 立即入队（翻页模式或首屏图）；false 时靠近可视区再入队 */
    eager?: boolean
    priority?: ImagePriority
    fit?: 'scroll' | 'contain' | 'width' | 'height' | 'original'
    clickable?: boolean
    showZoomBtn?: boolean
  }>(),
  {
    totalPages: 0,
    eager: false,
    priority: 'normal',
    fit: 'scroll',
    clickable: false,
    showZoomBtn: true,
  },
)

const emit = defineEmits<{
  load: [dim: { w: number; h: number }]
  error: []
  tap: [e: MouseEvent]
  zoom: []
}>()

const rootRef = ref<HTMLElement | null>(null)
const state = ref<'queued' | 'loading' | 'loaded' | 'error'>('queued')
const activeSrc = ref('')
const attempt = ref(0)
const aspect = ref<{ w: number; h: number } | undefined>(getImageAspect(props.src))

let observer: IntersectionObserver | null = null
let slotAbort: AbortController | null = null
let releaseSlot: (() => void) | null = null
let retryTimer: ReturnType<typeof setTimeout> | null = null
let autoRetried = false
let visible = false
let unmounted = false

const isScroll = computed(() => props.fit === 'scroll')
const boxStyle = computed(() => {
  if (!isScroll.value) return {}
  if (state.value === 'loaded') return {}
  if (aspect.value) return { aspectRatio: `${aspect.value.w} / ${aspect.value.h}` }
  return { minHeight: 'min(62vh, 520px)' }
})

function cleanupSlot() {
  if (retryTimer) {
    clearTimeout(retryTimer)
    retryTimer = null
  }
  slotAbort?.abort()
  slotAbort = null
  if (releaseSlot) {
    const fn = releaseSlot
    releaseSlot = null
    fn()
  }
}

async function startLoad(forceRefresh = false) {
  if (unmounted || !props.src) return
  cleanupSlot()
  if (forceRefresh) attempt.value += 1
  const url = appendRefreshParam(props.src, attempt.value)
  // 已预热在浏览器缓存中的图片直接渲染，避免白等队列
  if (!forceRefresh && (props.src.startsWith('data:') || isImageWarmed(props.src))) {
    state.value = 'loading'
    activeSrc.value = url
    return
  }
  state.value = 'loading'
  const controller = new AbortController()
  slotAbort = controller
  try {
    const release = await acquireImageSlot(props.priority, controller.signal)
    if (unmounted || controller.signal.aborted) {
      release()
      return
    }
    releaseSlot = release
    activeSrc.value = url
  } catch {
    // 取消加载（切章或卸载）
  }
}

function onImgLoad(e: Event) {
  cleanupSlot()
  if (unmounted) return
  const el = e.target as HTMLImageElement | null
  const w = el?.naturalWidth || 0
  const h = el?.naturalHeight || 0
  if (w > 0 && h > 0) {
    aspect.value = { w, h }
    rememberImageAspect(props.src, w, h)
    emit('load', { w, h })
  }
  state.value = 'loaded'
}

function onImgError() {
  cleanupSlot()
  if (unmounted) return
  // 首次失败自动带 refresh=1 退避重试一次
  if (!autoRetried && !props.src.startsWith('data:')) {
    autoRetried = true
    retryTimer = setTimeout(() => {
      retryTimer = null
      if (!unmounted) void startLoad(true)
    }, 650)
    return
  }
  state.value = 'error'
  emit('error')
}

function manualRetry() {
  autoRetried = true
  void startLoad(true)
}

function setupObserver() {
  observer?.disconnect()
  observer = null
  if (props.eager || typeof IntersectionObserver === 'undefined') {
    visible = true
    void startLoad(false)
    return
  }
  const el = rootRef.value
  if (!el) return
  observer = new IntersectionObserver(
    (entries) => {
      if (entries.some((entry) => entry.isIntersecting)) {
        visible = true
        observer?.disconnect()
        observer = null
        if (state.value === 'queued') void startLoad(false)
      }
    },
    { rootMargin: '1100px 0px' },
  )
  observer.observe(el)
}

watch(
  () => props.src,
  (next) => {
    cleanupSlot()
    autoRetried = false
    attempt.value = 0
    activeSrc.value = ''
    state.value = 'queued'
    aspect.value = getImageAspect(next)
    if (visible || props.eager) void startLoad(false)
    else setupObserver()
  },
)

watch(
  () => props.eager,
  (eager) => {
    if (eager && state.value === 'queued') {
      visible = true
      observer?.disconnect()
      observer = null
      void startLoad(false)
    }
  },
)

onMounted(() => {
  setupObserver()
})

onBeforeUnmount(() => {
  unmounted = true
  observer?.disconnect()
  observer = null
  cleanupSlot()
})
</script>

<template>
  <div
    ref="rootRef"
    class="comic-frame"
    :class="[`fit-${fit}`, { loaded: state === 'loaded', error: state === 'error', clickable }]"
    :style="boxStyle"
    :aria-busy="state === 'queued' || state === 'loading' ? 'true' : undefined"
    :data-comic-page="pageIndex"
  >
    <div v-if="state === 'queued' || state === 'loading'" class="comic-skeleton">
      <span class="comic-page-num">{{ pageIndex + 1 }}<template v-if="totalPages"> / {{ totalPages }}</template></span>
    </div>

    <div v-if="state === 'error'" class="comic-error" role="alert" @click.stop>
      <div class="comic-err-title">{{ t('第 {0} 页图片加载失败', [pageIndex + 1]) }}</div>
      <button type="button" class="comic-retry-btn" @click.stop="manualRetry">
        <n-icon :component="RefreshOutline" size="16" />
        <span>{{ t('点击重试') }}</span>
      </button>
    </div>

    <img
      v-if="activeSrc && state !== 'error'"
      class="comic-img"
      :class="{ ready: state === 'loaded' }"
      :src="activeSrc"
      :fetchpriority="priority === 'high' ? 'high' : undefined"
      decoding="async"
      draggable="false"
      alt=""
      @load="onImgLoad"
      @error="onImgError"
      @click="$emit('tap', $event)"
      @dblclick.stop="$emit('zoom')"
    />

    <button
      v-if="showZoomBtn && state === 'loaded' && isScroll && !clickable"
      type="button"
      class="comic-zoom-btn"
      :title="t('放大查看')"
      :aria-label="t('放大查看第 {0} 页', [pageIndex + 1])"
      @click.stop="$emit('zoom')"
    >
      <n-icon :component="ExpandOutline" size="16" />
    </button>
  </div>
</template>

<style scoped>
.comic-frame {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 100%;
  overflow: hidden;
  --sk-tone: color-mix(in oklab, var(--r-bg, #141414) 88%, var(--r-text, #ccc) 12%);
  --sk-hi: color-mix(in oklab, var(--r-bg, #141414) 76%, var(--r-text, #ccc) 24%);
}

.comic-frame.fit-scroll {
  display: block;
}

.comic-frame.fit-contain {
  width: auto;
  height: 100%;
  max-width: 100%;
  max-height: 100%;
}

.comic-frame.fit-width {
  width: 100%;
  height: auto;
}

.comic-frame.fit-height {
  width: auto;
  height: 100%;
}

.comic-frame.fit-original {
  width: auto;
  height: auto;
}

.comic-frame.error {
  min-height: 220px;
}

.comic-skeleton {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background-color: var(--sk-tone);
  pointer-events: none;
}

@media (prefers-reduced-motion: no-preference) {
  .comic-skeleton {
    background-image: linear-gradient(110deg, transparent 30%, var(--sk-hi) 50%, transparent 70%);
    background-size: 200% 100%;
    animation: comic-shimmer 1.6s linear infinite;
  }
}

@keyframes comic-shimmer {
  from {
    background-position: 150% 0;
  }
  to {
    background-position: -50% 0;
  }
}

@media (forced-colors: active) {
  .comic-skeleton {
    forced-color-adjust: none;
    background-color: GrayText;
    background-image: none;
  }
}

.comic-page-num {
  font-size: 20px;
  font-weight: 600;
  opacity: 0.45;
  font-variant-numeric: tabular-nums;
}

.comic-img {
  display: block;
  opacity: 0;
  transition: opacity 0.16s ease;
  user-select: none;
  -webkit-touch-callout: none;
}

.comic-img.ready {
  opacity: 1;
}

.comic-frame.fit-scroll .comic-img {
  width: 100%;
  height: auto;
  max-width: 100%;
}

.comic-frame.fit-contain .comic-img {
  max-width: 100%;
  max-height: 100%;
  width: auto;
  height: auto;
  object-fit: contain;
}

.comic-frame.fit-width .comic-img {
  width: 100%;
  height: auto;
}

.comic-frame.fit-height .comic-img {
  width: auto;
  height: 100%;
  max-height: 100%;
  object-fit: contain;
}

.comic-frame.fit-original .comic-img {
  max-width: none;
  max-height: none;
  width: auto;
  height: auto;
}

.comic-error {
  width: 100%;
  min-height: 220px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 24px 16px;
  box-sizing: border-box;
  background: var(--sk-tone);
  color: var(--r-text, #ccc);
  text-align: center;
}

.comic-err-title {
  font-size: 13.5px;
  opacity: 0.85;
}

.comic-retry-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 36px;
  padding: 6px 16px;
  border-radius: 18px;
  border: 1px solid color-mix(in srgb, currentColor 32%, transparent);
  background: color-mix(in srgb, currentColor 12%, transparent);
  color: inherit;
  font-size: 13px;
  cursor: pointer;
}

.comic-retry-btn:hover {
  background: color-mix(in srgb, currentColor 20%, transparent);
}

.comic-zoom-btn {
  position: absolute;
  right: 10px;
  bottom: 10px;
  width: 34px;
  height: 34px;
  border-radius: 50%;
  border: none;
  background: rgba(0, 0, 0, 0.52);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  opacity: 0;
  transition: opacity 0.18s ease, background 0.15s ease;
}

.comic-frame:hover .comic-zoom-btn,
.comic-zoom-btn:focus-visible {
  opacity: 0.92;
}

.comic-zoom-btn:hover {
  background: rgba(0, 0, 0, 0.78);
}

.comic-retry-btn:focus-visible,
.comic-zoom-btn:focus-visible {
  outline: 2px solid var(--app-accent, #18a058);
  outline-offset: 2px;
}

@media (pointer: coarse) {
  .comic-retry-btn {
    min-height: 44px;
    padding: 8px 20px;
  }
  .comic-zoom-btn {
    width: 38px;
    height: 38px;
    opacity: 0.55;
  }
}
</style>
