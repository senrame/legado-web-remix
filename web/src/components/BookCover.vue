<script setup lang="ts">
import { computed, onActivated, onBeforeUnmount, onDeactivated, onMounted, ref, watch } from 'vue'
import { proxyImage } from '@/api/http'
import { acquireImageSlot, isImageWarmed, markImageWarmed } from '@/utils/imageQueue'

const props = defineProps<{
  url?: string | null
  name?: string
  author?: string
  sourceId?: number | null
  origin?: string
  width?: number
}>()

const boxRef = ref<HTMLElement | null>(null)
const imgRef = ref<HTMLImageElement | null>(null)
const failed = ref(false)
const loaded = ref(false)
const activeSrc = ref('')

let observer: IntersectionObserver | null = null
let abort: AbortController | null = null
let releaseSlot: (() => void) | null = null
let blobUrl: string | null = null
let unmounted = false

const targetSrc = computed(() =>
  props.url && !failed.value ? proxyImage(props.url, { sourceId: props.sourceId, origin: props.origin, cover: true }) : '',
)

function revokeBlob() {
  if (blobUrl) {
    URL.revokeObjectURL(blobUrl)
    blobUrl = null
  }
}

function cleanup() {
  abort?.abort()
  abort = null
  if (releaseSlot) {
    const fn = releaseSlot
    releaseSlot = null
    fn()
  }
}

async function startLoad() {
  const url = targetSrc.value
  if (unmounted || !url || activeSrc.value) return
  if (url.startsWith('data:') || !url.startsWith('/api/proxy/image')) {
    activeSrc.value = url
    return
  }
  cleanup()
  const controller = new AbortController()
  abort = controller
  const warmed = isImageWarmed(url)
  try {
    if (!warmed) {
      const release = await acquireImageSlot('low', controller.signal)
      if (unmounted || controller.signal.aborted) {
        release()
        return
      }
      releaseSlot = release
    }
    // 用可中止低优先级 fetch 拉取（仍走 SW covers-v2 离线缓存），离开书架时能立即中止 SW 上游连接不占 HTTP/1.1 槽位
    const res = await fetch(url, { signal: controller.signal, priority: 'low' } as RequestInit)
    if (!res.ok) throw new Error(`HTTP ${res.status}`)
    const blob = await res.blob()
    if (unmounted || controller.signal.aborted) return
    if (!blob.size) throw new Error('empty image')
    revokeBlob()
    blobUrl = URL.createObjectURL(blob)
    activeSrc.value = blobUrl
    markImageWarmed(url)
  } catch (e: unknown) {
    if (unmounted || controller.signal.aborted || (e instanceof DOMException && e.name === 'AbortError')) return
    failed.value = true
    activeSrc.value = ''
  } finally {
    if (abort === controller) abort = null
    if (releaseSlot) {
      const fn = releaseSlot
      releaseSlot = null
      fn()
    }
  }
}

function observe() {
  observer?.disconnect()
  observer = null
  if (!targetSrc.value) return
  if (typeof IntersectionObserver === 'undefined' || isImageWarmed(targetSrc.value)) {
    void startLoad()
    return
  }
  const el = boxRef.value
  if (!el) return
  observer = new IntersectionObserver(
    (entries) => {
      if (entries.some((e) => e.isIntersecting)) {
        observer?.disconnect()
        observer = null
        void startLoad()
      }
    },
    { rootMargin: '240px 0px' },
  )
  observer.observe(el)
}

function onLoad() {
  if (unmounted) return
  loaded.value = true
  if (targetSrc.value) markImageWarmed(targetSrc.value)
}

function onError() {
  if (unmounted) return
  failed.value = true
  activeSrc.value = ''
  revokeBlob()
}

watch(
  () => [props.url, props.sourceId, props.origin],
  () => {
    cleanup()
    revokeBlob()
    failed.value = false
    loaded.value = false
    activeSrc.value = ''
    observe()
  },
)

onMounted(observe)

onActivated(() => {
  if (!loaded.value && !failed.value && !activeSrc.value) observe()
})

function abortImg() {
  if (imgRef.value) {
    imgRef.value.src = ''
    imgRef.value.removeAttribute('src')
  }
}

onDeactivated(() => {
  observer?.disconnect()
  observer = null
  if (!loaded.value && !blobUrl) {
    abortImg()
    activeSrc.value = ''
    cleanup()
  }
})

onBeforeUnmount(() => {
  unmounted = true
  observer?.disconnect()
  observer = null
  if (!loaded.value) abortImg()
  activeSrc.value = ''
  cleanup()
  revokeBlob()
})

/** 没有封面时根据书名生成一个稳定的底色 */
const hue = computed(() => {
  let h = 0
  for (const c of props.name || '') h = (h * 31 + c.charCodeAt(0)) % 360
  return h
})
</script>

<template>
  <div ref="boxRef" class="cover" :style="{ width: width ? width + 'px' : undefined }">
    <img v-if="activeSrc && !failed" ref="imgRef" :src="activeSrc" decoding="async" alt="" @load="onLoad" @error="onError" />
    <div v-if="!loaded || failed || !targetSrc" class="placeholder" :style="{ background: `linear-gradient(160deg, hsl(${hue} 32% 46%), hsl(${(hue + 30) % 360} 36% 30%))` }">
      <span class="title">{{ name }}</span>
      <span v-if="author" class="author">{{ author }}</span>
    </div>
    <slot />
  </div>
</template>

<style scoped>
.cover {
  position: relative;
  aspect-ratio: 3 / 4;
  border-radius: 6px;
  overflow: hidden;
  background: var(--app-border);
  box-shadow: 0 2px 6px rgba(0, 0, 0, 0.15);
  flex-shrink: 0;
}

img {
  position: relative;
  z-index: 1;
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
}

.placeholder {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: center;
  padding: 10px;
  color: #fff;
  text-align: center;
  gap: 6px;
  box-sizing: border-box;
}

.title {
  font-size: 14px;
  font-weight: 600;
  line-height: 1.3;
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
  word-break: break-all;
}

.author {
  font-size: 11px;
  opacity: 0.8;
}
</style>
