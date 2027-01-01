<script setup lang="ts">
import { onActivated, onBeforeUnmount, onDeactivated, onMounted, ref, watch } from 'vue'
import { acquireImageSlot, isImageWarmed, markImageWarmed } from '@/utils/imageQueue'

/**
 * 列表缩略图受控加载组件：
 * 通过全局 imageQueue 低优先级槽位（最多 2 并发）+ IntersectionObserver 加载，
 * 并在组件卸载或切换数据源时立即释放槽位与中断未完成请求，防止缩略图占满浏览器 HTTP/1.1 连接阻塞其它接口。
 */
const props = defineProps<{
  src: string
  alt?: string
}>()

const boxRef = ref<HTMLElement | null>(null)
const imgRef = ref<HTMLImageElement | null>(null)
const activeSrc = ref('')
const loaded = ref(false)
const failed = ref(false)

let observer: IntersectionObserver | null = null
let abort: AbortController | null = null
let releaseSlot: (() => void) | null = null
let blobUrl: string | null = null
let unmounted = false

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

async function start() {
  const src = props.src
  if (unmounted || !src || activeSrc.value) return
  if (src.startsWith('data:') || !src.startsWith('/api/proxy/image')) {
    activeSrc.value = src
    return
  }
  cleanup()
  const controller = new AbortController()
  abort = controller
  const warmed = isImageWarmed(src)
  try {
    if (!warmed) {
      const release = await acquireImageSlot('low', controller.signal)
      if (unmounted || controller.signal.aborted) {
        release()
        return
      }
      releaseSlot = release
    }
    // 使用低优先级可中止 fetch，切换订阅源或切走标签时立刻中止网络请求、归还 HTTP/1.1 连接
    const res = await fetch(src, { signal: controller.signal, priority: 'low' } as RequestInit)
    if (!res.ok) throw new Error(`HTTP ${res.status}`)
    const blob = await res.blob()
    if (unmounted || controller.signal.aborted) return
    if (!blob.size) throw new Error('empty image')
    revokeBlob()
    blobUrl = URL.createObjectURL(blob)
    activeSrc.value = blobUrl
    markImageWarmed(src)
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

function onLoad() {
  if (unmounted) return
  loaded.value = true
  markImageWarmed(props.src)
}

function onError() {
  if (unmounted) return
  failed.value = true
  activeSrc.value = ''
  revokeBlob()
}

function observe() {
  observer?.disconnect()
  observer = null
  if (!props.src) return
  if (typeof IntersectionObserver === 'undefined') {
    void start()
    return
  }
  const el = boxRef.value
  if (!el) return
  observer = new IntersectionObserver(
    (entries) => {
      if (entries.some((e) => e.isIntersecting)) {
        observer?.disconnect()
        observer = null
        void start()
      }
    },
    { rootMargin: '200px 0px' },
  )
  observer.observe(el)
}

watch(
  () => props.src,
  () => {
    cleanup()
    revokeBlob()
    activeSrc.value = ''
    loaded.value = false
    failed.value = false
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
</script>

<template>
  <span ref="boxRef" class="q-thumb" :class="{ loaded, failed }">
    <img
      v-if="activeSrc && !failed"
      ref="imgRef"
      :src="activeSrc"
      :alt="alt ?? ''"
      decoding="async"
      @load="onLoad"
      @error="onError"
    />
  </span>
</template>

<style scoped>
.q-thumb {
  display: inline-block;
  width: 48px;
  height: 48px;
  flex-shrink: 0;
  border-radius: 6px;
  overflow: hidden;
  background: color-mix(in srgb, var(--app-text, #888) 10%, transparent);
}

.q-thumb img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
  opacity: 0;
  transition: opacity 0.16s ease;
}

.q-thumb.loaded img {
  opacity: 1;
}
</style>
