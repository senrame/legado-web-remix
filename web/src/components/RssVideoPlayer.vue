<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { NButton, NCheckbox, NSelect } from 'naive-ui'
import { rssApi } from '@/api/rss'
import { getToken } from '@/api/http'
import { t } from '@/i18n'
import { attachMedia } from '@/utils/mediaSource'

const props = defineProps<{ sourceId: number; url: string; access: string }>()
const player = ref<HTMLVideoElement>()
const episode = ref(1)
const episodes = ref(0)
const attempts = ref(0)
const reparse = ref(false)
const loading = ref(false)
const error = ref('')
const direct = ref(false)
const mediaFailed = ref(false)
const options = computed(() => Array.from({ length: episodes.value }, (_, i) => ({
  label: t('第 {0} 集', [i + 1]), value: i + 1,
})))

function start() {
  reparse.value = false
  attempts.value++
}

watch([episode, direct], () => { reparse.value = false }, { flush: 'sync' })

watch([episode, attempts, direct, reparse], async ([current, attempt, useDirect, retrying], _, onCleanup) => {
  const el = player.value
  if (!el || attempt === 0) return
  const controller = new AbortController()
  const { signal } = controller
  let release: (() => void) | undefined
  let failed = false
  function playbackError() {
    if (signal.aborted || failed) return
    failed = true
    if (!retrying) {
      reparse.value = true
      return
    }
    mediaFailed.value = true
    error.value = useDirect ? t('浏览器无法直接播放此视频，可重试或改用服务端转发。')
      : t('视频加载失败，可能是书源失效或地址已过期')
    loading.value = false
  }
  el.addEventListener('error', playbackError)
  onCleanup(() => {
    controller.abort()
    el.removeEventListener('error', playbackError)
    el.pause()
    release?.()
  })
  error.value = ''
  mediaFailed.value = false
  loading.value = true
  try {
    const { src, episodes: count, hls } = await rssApi.video(props.sourceId, {
      url: props.url, access: props.access, episode: current, direct: useDirect,
    }, signal)
    signal.throwIfAborted()
    episodes.value = count
    const target = new URL(src, location.href)
    if (!useDirect && target.origin === location.origin && (!hls || el.canPlayType('application/vnd.apple.mpegurl'))) {
      target.searchParams.set('token', getToken())
    }
    const detach = await attachMedia(el, target.href, { hls, onFatalError: playbackError, signal, direct: useDirect })
    if (signal.aborted) return detach()
    release = detach
    await el.play().catch((cause: unknown) => {
      if (!(cause instanceof DOMException && ['NotAllowedError', 'AbortError'].includes(cause.name))) playbackError()
    })
  } catch (cause) {
    if (!signal.aborted) {
      error.value = cause instanceof Error ? cause.message : t('执行失败')
      mediaFailed.value = retrying
    }
  } finally {
    if (!signal.aborted) loading.value = false
  }
}, { flush: 'post' })
</script>

<template>
  <section class="rss-video">
    <video ref="player" controls playsinline preload="none" :crossorigin="direct ? 'anonymous' : undefined" :aria-label="t('订阅视频')" />
    <div class="rss-video-actions">
      <n-select v-if="episodes > 1" v-model:value="episode" :options="options" :aria-label="t('选择剧集')" />
      <n-button v-if="attempts === 0 || error" type="primary" :loading="loading" @click="start">
        {{ error ? t('重新解析并播放') : t('解析并播放') }}
      </n-button>
      <n-button v-if="episode < episodes && attempts > 0" @click="episode++">{{ t('下一集') }}</n-button>
      <n-checkbox v-model:checked="direct">{{ t('浏览器直连') }}</n-checkbox>
      <span v-if="loading" role="status">{{ reparse ? t('正在重新解析播放地址') : t('正在加载订阅视频') }}</span>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <div v-if="direct && mediaFailed" class="rss-video-actions">
      <n-button @click="direct = false">{{ t('改用服务端转发') }}</n-button>
    </div>
  </section>
</template>

<style scoped>
.rss-video { display: grid; gap: 8px; margin-block: 8px; }
.rss-video video { display: block; width: 100%; max-height: 65dvh; aspect-ratio: 16 / 9; border-radius: 8px; background: #111; }
.rss-video-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.rss-video-actions .n-select { flex: 1 1 120px; min-width: 0; max-width: 220px; }
@media (pointer: coarse) { .rss-video-actions .n-checkbox { min-height: 44px; align-items: center; } }
</style>
