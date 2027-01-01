<script setup lang="ts">
import { computed, nextTick, onActivated, onBeforeUnmount, onDeactivated, onMounted, reactive, ref, watch } from 'vue'
import { NButton, NIcon } from 'naive-ui'
import {
  ChevronBackOutline, ChevronForwardOutline, ExpandOutline, GridOutline,
  ImageOutline, ListOutline, RefreshOutline, ShieldCheckmarkOutline,
} from '@vicons/ionicons5'
import { proxyImage } from '@/api/http'
import { acquireImageSlot, appendRefreshParam, getImageAspect, isImageWarmed, preloadImageUrls, rememberImageAspect } from '@/utils/imageQueue'
import ImageViewer from '@/components/ImageViewer.vue'
import { t } from '@/i18n'

/**
 * 订阅源图片集 / 漫画浏览组件：
 * 取代固定高度内嵌滚动 iframe，提供沉浸竖滑、响应式图集网格、单页幻灯片三种原生模式，
 * 具备并发队列控制、骨架占位、直连失败自动回退服务端图片代理、单张失败重试与全屏灯箱缩放。
 */
type GalleryMode = 'vertical' | 'grid' | 'single'
type GalleryWidth = 'compact' | 'wide' | 'full'

const props = defineProps<{
  images: string[]
  title?: string
  origin?: string
  rssSourceId?: number | null
}>()

const MODE_KEY = 'legado_rss_gallery_mode'
const WIDTH_KEY = 'legado_rss_gallery_width'

const savedMode = localStorage.getItem(MODE_KEY)
const mode = ref<GalleryMode>(savedMode === 'grid' || savedMode === 'single' ? savedMode : 'vertical')
const savedWidth = localStorage.getItem(WIDTH_KEY)
const widthPreset = ref<GalleryWidth>(savedWidth === 'wide' || savedWidth === 'full' ? savedWidth : 'compact')
// 携带订阅源 ID 时默认走受控并发服务端代理，自动继承订阅源 User-Agent / Referer，避免防盗链占位图与混合内容问题
const preferProxy = ref(Boolean(props.rssSourceId))
const userForcedDirect = ref(false)
const currentIndex = ref(0)

watch(mode, (v) => {
  try { localStorage.setItem(MODE_KEY, v) } catch {}
})
watch(widthPreset, (v) => {
  try { localStorage.setItem(WIDTH_KEY, v) } catch {}
})

interface ImageItemState {
  status: 'queued' | 'loading' | 'loaded' | 'error'
  useProxy: boolean
  attempt: number
  activeSrc: string
  aspect?: { w: number; h: number }
}

const states = reactive<Record<number, ImageItemState>>({})
const slots = new Map<number, { abort: AbortController; release: (() => void) | null }>()
const itemRefs = new Map<number, HTMLElement>()
let observer: IntersectionObserver | null = null
let activeObserver: IntersectionObserver | null = null
let singlePreloadAbort: AbortController | null = null
let layoutSeq = 0
let unmounted = false

function buildUrl(raw: string, useProxy: boolean, attempt: number): string {
  const base = useProxy ? proxyImage(raw, { rssSourceId: props.rssSourceId, origin: props.origin }) : raw
  return useProxy ? appendRefreshParam(base, attempt) : attempt > 0 ? `${base}${base.includes('?') ? '&' : '?'}_r=${attempt}` : base
}

function getState(idx: number): ImageItemState {
  let st = states[idx]
  if (!st) {
    const raw = props.images[idx] ?? ''
    const url = buildUrl(raw, preferProxy.value, 0)
    st = reactive({
      status: 'queued',
      useProxy: preferProxy.value,
      attempt: 0,
      activeSrc: '',
      aspect: getImageAspect(url) ?? getImageAspect(raw),
    })
    states[idx] = st
  }
  return st
}

function releaseItemSlot(idx: number) {
  const entry = slots.get(idx)
  if (!entry) return
  slots.delete(idx)
  entry.abort.abort()
  entry.release?.()
}

function clearAllSlots() {
  for (const idx of [...slots.keys()]) releaseItemSlot(idx)
  singlePreloadAbort?.abort()
  singlePreloadAbort = null
}

async function enqueueLoad(idx: number, force = false) {
  if (unmounted) return
  const raw = props.images[idx]
  if (!raw) return
  const st = getState(idx)
  if (!force && st.status !== 'queued') return
  releaseItemSlot(idx)
  const url = buildUrl(raw, st.useProxy, st.attempt)
  if (!force && (raw.startsWith('data:') || isImageWarmed(url))) {
    st.status = 'loading'
    st.activeSrc = url
    return
  }
  st.status = 'loading'
  const abort = new AbortController()
  const slotEntry: { abort: AbortController; release: (() => void) | null } = { abort, release: null }
  slots.set(idx, slotEntry)
  try {
    const priority = idx <= 1 || (mode.value === 'single' && idx === currentIndex.value) ? 'high' : 'normal'
    const release = await acquireImageSlot(priority, abort.signal)
    if (unmounted || abort.signal.aborted) {
      release()
      return
    }
    slotEntry.release = release
    st.activeSrc = url
  } catch {
    // aborted
  }
}

function onImgLoad(idx: number, e: Event) {
  releaseItemSlot(idx)
  if (unmounted) return
  const st = getState(idx)
  const el = e.target as HTMLImageElement | null
  if (el && el.naturalWidth > 0 && el.naturalHeight > 0) {
    st.aspect = { w: el.naturalWidth, h: el.naturalHeight }
    rememberImageAspect(st.activeSrc || props.images[idx], el.naturalWidth, el.naturalHeight)
  }
  st.status = 'loaded'
}

function onImgError(idx: number) {
  releaseItemSlot(idx)
  if (unmounted) return
  const st = getState(idx)
  // 直连失败（如防盗链 403/CORS）时自动切到服务端图片代理重试一次（若用户未主动强制切换为直连）
  if (!st.useProxy && !userForcedDirect.value && !props.images[idx]?.startsWith('data:')) {
    st.useProxy = true
    st.attempt = 0
    void enqueueLoad(idx, true)
    return
  }
  st.status = 'error'
}

function retryOne(idx: number) {
  const st = getState(idx)
  st.attempt += 1
  void enqueueLoad(idx, true)
}

function resetInflightStates() {
  clearAllSlots()
  for (let i = 0; i < props.images.length; i++) {
    const st = states[i]
    if (st && st.status === 'loading') {
      st.status = 'queued'
      st.activeSrc = ''
    }
  }
}

function toggleProxyMode() {
  preferProxy.value = !preferProxy.value
  userForcedDirect.value = !preferProxy.value
  clearAllSlots()
  for (let i = 0; i < props.images.length; i++) {
    const st = getState(i)
    st.useProxy = preferProxy.value
    st.attempt += 1
    st.status = 'queued'
    st.activeSrc = ''
  }
  if (mode.value === 'single') {
    void enqueueLoad(currentIndex.value, true)
  } else {
    setupObservers()
    for (let i = 0; i < Math.min(3, props.images.length); i++) void enqueueLoad(i, true)
  }
}

function setItemRef(idx: number, el: unknown) {
  if (el instanceof HTMLElement) {
    itemRefs.set(idx, el)
    observer?.observe(el)
    activeObserver?.observe(el)
  } else {
    const prev = itemRefs.get(idx)
    if (prev) {
      observer?.unobserve(prev)
      activeObserver?.unobserve(prev)
    }
    itemRefs.delete(idx)
  }
}

function setupObservers() {
  observer?.disconnect()
  activeObserver?.disconnect()
  observer = null
  activeObserver = null
  if (mode.value === 'single' || typeof IntersectionObserver === 'undefined') return
  observer = new IntersectionObserver(
    (entries) => {
      for (const entry of entries) {
        if (!entry.isIntersecting) continue
        const idx = Number((entry.target as HTMLElement).dataset.gidx)
        if (Number.isInteger(idx)) {
          observer?.unobserve(entry.target)
          void enqueueLoad(idx)
        }
      }
    },
    { rootMargin: '900px 0px' },
  )
  activeObserver = new IntersectionObserver(
    (entries) => {
      let bestIdx = -1
      let bestRatio = 0
      for (const entry of entries) {
        if (entry.isIntersecting && entry.intersectionRatio >= bestRatio) {
          const idx = Number((entry.target as HTMLElement).dataset.gidx)
          if (Number.isInteger(idx)) {
            bestIdx = idx
            bestRatio = entry.intersectionRatio
          }
        }
      }
      if (bestIdx >= 0) currentIndex.value = bestIdx
    },
    { threshold: [0.15, 0.5] },
  )
  for (const el of itemRefs.values()) {
    observer.observe(el)
    activeObserver.observe(el)
  }
}

function preloadSingleNeighbors(idx: number) {
  singlePreloadAbort?.abort()
  const controller = new AbortController()
  singlePreloadAbort = controller
  const urls: string[] = []
  for (let i = idx + 1; i <= Math.min(props.images.length - 1, idx + 3); i++) {
    const st = getState(i)
    urls.push(buildUrl(props.images[i], st.useProxy, 0))
  }
  if (urls.length) preloadImageUrls(urls, controller.signal)
}

function stepSingle(delta: -1 | 1) {
  const next = currentIndex.value + delta
  if (next < 0 || next >= props.images.length) return
  currentIndex.value = next
}

// ---------------- 灯箱放大查看 ----------------
const viewerOpen = ref(false)
const viewerIndex = ref(0)
const viewerUrls = computed(() =>
  props.images.map((raw, i) => {
    const st = states[i]
    return buildUrl(raw, st?.useProxy ?? preferProxy.value, st?.attempt ?? 0)
  }),
)

function openViewer(idx: number) {
  viewerIndex.value = Math.min(Math.max(0, idx), Math.max(0, props.images.length - 1))
  viewerOpen.value = true
}

function onKey(e: KeyboardEvent) {
  if (mode.value !== 'single' || viewerOpen.value) return
  const target = e.target as HTMLElement | null
  if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable)) return
  if (e.key === 'ArrowLeft') {
    e.preventDefault()
    stepSingle(-1)
  } else if (e.key === 'ArrowRight') {
    e.preventDefault()
    stepSingle(1)
  }
}

watch(
  () => props.images,
  async () => {
    const seq = ++layoutSeq
    clearAllSlots()
    for (const k of Object.keys(states)) delete states[Number(k)]
    currentIndex.value = 0
    await nextTick()
    if (unmounted || seq !== layoutSeq) return
    if (mode.value === 'single') {
      void enqueueLoad(0, true)
      preloadSingleNeighbors(0)
    } else {
      setupObservers()
      for (let i = 0; i < Math.min(3, props.images.length); i++) void enqueueLoad(i)
    }
  },
  { immediate: true },
)

watch(mode, async (nextMode) => {
  const seq = ++layoutSeq
  // 切换浏览模式时卸载旧视图中的 <img>，必须同步释放仍在途的队列槽位，防止槽位泄漏或图片永久卡在加载态
  resetInflightStates()
  await nextTick()
  if (unmounted || seq !== layoutSeq) return
  if (nextMode === 'single') {
    observer?.disconnect()
    activeObserver?.disconnect()
    void enqueueLoad(currentIndex.value, false)
    preloadSingleNeighbors(currentIndex.value)
  } else {
    setupObservers()
    for (let i = 0; i < Math.min(4, props.images.length); i++) void enqueueLoad(i)
  }
})

watch(currentIndex, (idx) => {
  if (mode.value === 'single') {
    void enqueueLoad(idx, false)
    preloadSingleNeighbors(idx)
  }
})

onMounted(() => {
  window.addEventListener('keydown', onKey)
})

onActivated(async () => {
  await nextTick()
  if (mode.value === 'single') {
    void enqueueLoad(currentIndex.value, false)
    preloadSingleNeighbors(currentIndex.value)
  } else {
    setupObservers()
    for (let i = 0; i < Math.min(3, props.images.length); i++) void enqueueLoad(i)
  }
})

onDeactivated(() => {
  observer?.disconnect()
  activeObserver?.disconnect()
  resetInflightStates()
})

onBeforeUnmount(() => {
  unmounted = true
  window.removeEventListener('keydown', onKey)
  observer?.disconnect()
  activeObserver?.disconnect()
  clearAllSlots()
})

const verticalStyle = computed(() => ({
  '--rg-max-w': widthPreset.value === 'full' ? '100%' : widthPreset.value === 'wide' ? '1280px' : '900px',
}))
</script>

<template>
  <div class="rss-gallery" :style="verticalStyle">
    <div class="rg-bar">
      <div class="rg-meta">
        <span class="rg-count">{{ t('{0} / {1} 张', [Math.min(images.length, currentIndex + 1), images.length]) }}</span>
      </div>
      <div class="rg-controls">
        <div class="rg-seg" role="group" :aria-label="t('浏览模式')">
          <button
            type="button"
            class="rg-btn"
            :class="{ active: mode === 'vertical' }"
            :title="t('沉浸竖滑')"
            :aria-pressed="mode === 'vertical'"
            @click="mode = 'vertical'"
          >
            <n-icon :component="ListOutline" size="16" /><span>{{ t('竖滑') }}</span>
          </button>
          <button
            type="button"
            class="rg-btn"
            :class="{ active: mode === 'grid' }"
            :title="t('图集网格')"
            :aria-pressed="mode === 'grid'"
            @click="mode = 'grid'"
          >
            <n-icon :component="GridOutline" size="16" /><span>{{ t('网格') }}</span>
          </button>
          <button
            type="button"
            class="rg-btn"
            :class="{ active: mode === 'single' }"
            :title="t('单页浏览')"
            :aria-pressed="mode === 'single'"
            @click="mode = 'single'"
          >
            <n-icon :component="ImageOutline" size="16" /><span>{{ t('单页') }}</span>
          </button>
        </div>

        <div v-if="mode === 'vertical'" class="rg-seg" role="group" :aria-label="t('图片宽度')">
          <button type="button" class="rg-btn" :class="{ active: widthPreset === 'compact' }" @click="widthPreset = 'compact'">{{ t('适中') }}</button>
          <button type="button" class="rg-btn" :class="{ active: widthPreset === 'wide' }" @click="widthPreset = 'wide'">{{ t('宽幅') }}</button>
          <button type="button" class="rg-btn" :class="{ active: widthPreset === 'full' }" @click="widthPreset = 'full'">{{ t('铺满') }}</button>
        </div>

        <button
          type="button"
          class="rg-btn solo"
          :class="{ active: preferProxy }"
          :title="t('通过服务端代理加载防盗链图片')"
          :aria-pressed="preferProxy"
          @click="toggleProxyMode"
        >
          <n-icon :component="ShieldCheckmarkOutline" size="15" /><span>{{ t('代理') }}</span>
        </button>

        <button
          type="button"
          class="rg-btn solo"
          :title="t('全屏查看大图')"
          :aria-label="t('全屏查看大图')"
          @click="openViewer(currentIndex)"
        >
          <n-icon :component="ExpandOutline" size="15" /><span>{{ t('大图') }}</span>
        </button>
      </div>
    </div>

    <!-- 模式一：沉浸竖滑（居中无内层滚动条） -->
    <div v-if="mode === 'vertical'" class="rg-vertical">
      <figure
        v-for="(raw, idx) in images"
        :key="`${idx}:${raw}`"
        :ref="(el) => setItemRef(idx, el)"
        :data-gidx="idx"
        class="rg-v-item"
        :style="getState(idx).status !== 'loaded' ? (getState(idx).aspect ? { aspectRatio: `${getState(idx).aspect!.w} / ${getState(idx).aspect!.h}` } : { minHeight: 'min(58vh, 460px)' }) : undefined"
        :aria-busy="getState(idx).status === 'loading' || getState(idx).status === 'queued' ? 'true' : undefined"
      >
        <div v-if="getState(idx).status === 'queued' || getState(idx).status === 'loading'" class="rg-skeleton">
          <span>{{ idx + 1 }} / {{ images.length }}</span>
        </div>
        <div v-else-if="getState(idx).status === 'error'" class="rg-err" role="alert">
          <span>{{ t('第 {0} 张加载失败', [idx + 1]) }}</span>
          <n-button size="small" @click="retryOne(idx)">
            <template #icon><n-icon :component="RefreshOutline" /></template>
            {{ t('重试') }}
          </n-button>
        </div>
        <img
          v-if="getState(idx).activeSrc && getState(idx).status !== 'error'"
          :src="getState(idx).activeSrc"
          :class="{ ready: getState(idx).status === 'loaded' }"
          :fetchpriority="idx < 2 ? 'high' : undefined"
          referrerpolicy="no-referrer"
          decoding="async"
          alt=""
          @load="onImgLoad(idx, $event)"
          @error="onImgError(idx)"
          @click="openViewer(idx)"
        />
        <span v-if="getState(idx).status === 'loaded'" class="rg-badge">{{ idx + 1 }} / {{ images.length }}</span>
      </figure>
    </div>

    <!-- 模式二：响应式图集网格 -->
    <div v-else-if="mode === 'grid'" class="rg-grid">
      <button
        v-for="(raw, idx) in images"
        :key="`${idx}:${raw}`"
        :ref="(el) => setItemRef(idx, el)"
        :data-gidx="idx"
        type="button"
        class="rg-card"
        :aria-label="t('查看第 {0} 张图片', [idx + 1])"
        @click="getState(idx).status === 'error' ? retryOne(idx) : openViewer(idx)"
      >
        <div v-if="getState(idx).status === 'queued' || getState(idx).status === 'loading'" class="rg-skeleton">
          <span>{{ idx + 1 }}</span>
        </div>
        <div v-else-if="getState(idx).status === 'error'" class="rg-err compact">
          <n-icon :component="RefreshOutline" size="22" />
          <span>{{ t('点击重试') }}</span>
        </div>
        <img
          v-if="getState(idx).activeSrc && getState(idx).status !== 'error'"
          :src="getState(idx).activeSrc"
          :class="{ ready: getState(idx).status === 'loaded' }"
          referrerpolicy="no-referrer"
          decoding="async"
          alt=""
          @load="onImgLoad(idx, $event)"
          @error="onImgError(idx)"
        />
        <span class="rg-badge">{{ idx + 1 }}</span>
      </button>
    </div>

    <!-- 模式三：单页居中翻页 -->
    <div v-else class="rg-single">
      <div class="rg-stage">
        <button
          type="button"
          class="rg-stage-nav prev"
          :disabled="currentIndex <= 0"
          :title="t('上一张')"
          :aria-label="t('上一张')"
          @click="stepSingle(-1)"
        >
          <n-icon :component="ChevronBackOutline" size="24" />
        </button>

        <div class="rg-stage-box">
          <div v-if="getState(currentIndex).status === 'queued' || getState(currentIndex).status === 'loading'" class="rg-skeleton">
            <span>{{ currentIndex + 1 }} / {{ images.length }}</span>
          </div>
          <div v-else-if="getState(currentIndex).status === 'error'" class="rg-err">
            <span>{{ t('第 {0} 张加载失败', [currentIndex + 1]) }}</span>
            <n-button size="small" @click="retryOne(currentIndex)">
              <template #icon><n-icon :component="RefreshOutline" /></template>
              {{ t('重试') }}
            </n-button>
          </div>
          <img
            v-if="getState(currentIndex).activeSrc && getState(currentIndex).status !== 'error'"
            :src="getState(currentIndex).activeSrc"
            :class="{ ready: getState(currentIndex).status === 'loaded' }"
            referrerpolicy="no-referrer"
            decoding="async"
            alt=""
            @load="onImgLoad(currentIndex, $event)"
            @error="onImgError(currentIndex)"
            @click="openViewer(currentIndex)"
          />
        </div>

        <button
          type="button"
          class="rg-stage-nav next"
          :disabled="currentIndex >= images.length - 1"
          :title="t('下一张')"
          :aria-label="t('下一张')"
          @click="stepSingle(1)"
        >
          <n-icon :component="ChevronForwardOutline" size="24" />
        </button>
      </div>

      <div v-if="images.length > 1" class="rg-thumbs" role="tablist" :aria-label="t('图片缩略图')">
        <button
          v-for="(raw, idx) in images"
          :key="`${idx}:${raw}`"
          type="button"
          class="rg-thumb"
          :class="{ active: idx === currentIndex }"
          :aria-selected="idx === currentIndex"
          @click="currentIndex = idx"
        >
          {{ idx + 1 }}
        </button>
      </div>
    </div>

    <image-viewer v-model:show="viewerOpen" :src="viewerUrls[viewerIndex] ?? ''" :images="viewerUrls" v-model:index="viewerIndex" />
  </div>
</template>

<style scoped>
.rss-gallery {
  display: flex;
  flex-direction: column;
  gap: 12px;
  margin-top: 6px;
  --rg-sk-tone: color-mix(in oklab, var(--app-surface, #1d1d1f) 86%, var(--app-text, #eee) 14%);
  --rg-sk-hi: color-mix(in oklab, var(--app-surface, #1d1d1f) 74%, var(--app-text, #eee) 26%);
}

.rg-bar {
  position: sticky;
  top: 0;
  z-index: 5;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 12px;
  border-radius: 10px;
  border: 1px solid var(--app-border);
  background: color-mix(in srgb, var(--app-surface) 92%, transparent);
  backdrop-filter: blur(10px);
}

.rg-count {
  font-size: 13px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  color: var(--app-text-2);
}

.rg-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.rg-seg {
  display: inline-flex;
  border-radius: 8px;
  padding: 2px;
  background: color-mix(in srgb, var(--app-text) 7%, transparent);
  gap: 2px;
}

.rg-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  min-height: 30px;
  padding: 4px 10px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--app-text-2);
  font-size: 12.5px;
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.rg-btn.solo {
  border: 1px solid var(--app-border);
  border-radius: 8px;
}

.rg-btn:hover {
  color: var(--app-text);
  background: color-mix(in srgb, var(--app-text) 10%, transparent);
}

.rg-btn.active {
  background: var(--app-accent);
  color: #fff;
  border-color: transparent;
}

.rg-btn:focus-visible,
.rg-card:focus-visible,
.rg-stage-nav:focus-visible,
.rg-thumb:focus-visible {
  outline: 2px solid var(--app-accent);
  outline-offset: 2px;
}

.rg-vertical {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  width: 100%;
}

.rg-v-item {
  position: relative;
  margin: 0;
  width: 100%;
  max-width: min(100%, var(--rg-max-w, 900px));
  border-radius: 10px;
  overflow: hidden;
  background: var(--app-surface);
  box-shadow: 0 2px 12px rgba(0, 0, 0, 0.12);
}

.rg-v-item img {
  display: block;
  width: 100%;
  height: auto;
  cursor: zoom-in;
  opacity: 0;
  transition: opacity 0.18s ease;
}

.rg-v-item img.ready {
  opacity: 1;
}

.rg-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(200px, 1fr));
  gap: 10px;
}

@media (max-width: 600px) {
  .rg-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 8px;
  }
}

.rg-card {
  position: relative;
  padding: 0;
  border: 1px solid var(--app-border);
  border-radius: 10px;
  overflow: hidden;
  aspect-ratio: 3 / 4;
  background: var(--app-surface);
  cursor: pointer;
}

.rg-card img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
  opacity: 0;
  transition: opacity 0.18s ease, transform 0.22s ease;
}

.rg-card img.ready {
  opacity: 1;
}

.rg-card:hover img.ready {
  transform: scale(1.03);
}

.rg-badge {
  position: absolute;
  right: 8px;
  bottom: 8px;
  padding: 2px 8px;
  border-radius: 999px;
  background: rgba(0, 0, 0, 0.62);
  color: #fff;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  pointer-events: none;
}

.rg-single {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.rg-stage {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: min(72dvh, 760px);
  border-radius: 12px;
  border: 1px solid var(--app-border);
  background: #0c0c0e;
  overflow: hidden;
}

.rg-stage-box {
  position: relative;
  width: 100%;
  height: min(72dvh, 760px);
  display: flex;
  align-items: center;
  justify-content: center;
}

.rg-stage-box img {
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
  cursor: zoom-in;
  opacity: 0;
  transition: opacity 0.18s ease;
}

.rg-stage-box img.ready {
  opacity: 1;
}

.rg-stage-nav {
  position: absolute;
  top: 50%;
  transform: translateY(-50%);
  z-index: 3;
  width: 44px;
  height: 44px;
  border-radius: 50%;
  border: none;
  background: rgba(0, 0, 0, 0.56);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.rg-stage-nav.prev { left: 10px; }
.rg-stage-nav.next { right: 10px; }
.rg-stage-nav:disabled { opacity: 0.25; cursor: default; }

.rg-thumbs {
  display: flex;
  gap: 6px;
  overflow-x: auto;
  padding: 2px 0 4px;
}

.rg-thumb {
  flex: 0 0 auto;
  min-width: 36px;
  height: 32px;
  padding: 0 10px;
  border-radius: 8px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  color: var(--app-text-2);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  cursor: pointer;
}

.rg-thumb.active {
  background: var(--app-accent);
  border-color: var(--app-accent);
  color: #fff;
  font-weight: 600;
}

.rg-skeleton {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background-color: var(--rg-sk-tone);
  color: var(--app-text-2);
  font-size: 16px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

@media (prefers-reduced-motion: no-preference) {
  .rg-skeleton {
    background-image: linear-gradient(110deg, transparent 30%, var(--rg-sk-hi) 50%, transparent 70%);
    background-size: 200% 100%;
    animation: rg-shimmer 1.6s linear infinite;
  }
}

@keyframes rg-shimmer {
  from { background-position: 150% 0; }
  to { background-position: -50% 0; }
}

.rg-err {
  width: 100%;
  min-height: 180px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 16px;
  box-sizing: border-box;
  background: var(--rg-sk-tone);
  color: var(--app-text-2);
  font-size: 13px;
}

.rg-err.compact {
  min-height: 0;
  height: 100%;
}

@media (pointer: coarse) {
  .rg-btn { min-height: 38px; padding: 6px 11px; }
}
</style>
