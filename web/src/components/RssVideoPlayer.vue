<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { NButton, NDropdown, NIcon, NSelect, NSpin } from 'naive-ui'
import {
  AlbumsOutline,
  ContractOutline,
  CopyOutline,
  ExpandOutline,
  GlobeOutline,
  Pause,
  Play,
  PlayBackOutline,
  PlayForward,
  PlayForwardOutline,
  PlaySkipBack,
  PlaySkipForward,
  RefreshOutline,
  RepeatOutline,
  SpeedometerOutline,
  VolumeHighOutline,
  VolumeMuteOutline,
} from '@vicons/ionicons5'
import { rssApi } from '@/api/rss'
import { useAudioPlayerStore } from '@/stores/audioPlayer'
import { t } from '@/i18n'
import { useAuthStore } from '@/stores/auth'
import { attachMedia, type PlaybackError } from '@/utils/mediaSource'

const props = defineProps<{ sourceId: number; url: string; access: string; title?: string; poster?: string }>()
const auth = useAuthStore()

const RATE_KEY = 'legado_rss_video_rate'
const AUTO_NEXT_KEY = 'legado_rss_video_autonext'
const RATES = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3]

interface SavedProgress {
  episode: number
  route: number
  season: number
  pos: number
  updatedAt: number
}

const progressStorageKey = () => `legado_rss_video_progress_${auth.user?.id ?? 0}`
const articleProgressKey = () => `${props.sourceId}:${props.url}`

function readSavedProgress(): SavedProgress | null {
  try {
    const raw = localStorage.getItem(progressStorageKey())
    if (!raw) return null
    const map = JSON.parse(raw) as Record<string, SavedProgress>
    const item = map?.[articleProgressKey()]
    if (!item || typeof item !== 'object') return null
    return {
      episode: Math.max(1, Math.trunc(Number(item.episode) || 1)),
      route: Math.max(1, Math.trunc(Number(item.route) || 1)),
      season: Math.max(1, Math.trunc(Number(item.season) || 1)),
      pos: Number.isFinite(Number(item.pos)) && Number(item.pos) > 1 ? Number(item.pos) : 0,
      updatedAt: Number(item.updatedAt) || 0,
    }
  } catch {
    return null
  }
}

function writeSavedProgress(ep: number, rt: number, sn: number, sec: number) {
  if (!Number.isFinite(sec) || sec < 0) return
  try {
    const raw = localStorage.getItem(progressStorageKey())
    const map: Record<string, SavedProgress> = raw ? JSON.parse(raw) : {}
    map[articleProgressKey()] = {
      episode: ep,
      route: rt,
      season: sn,
      pos: Math.round(sec),
      updatedAt: Date.now(),
    }
    const entries = Object.entries(map)
      .sort((a, b) => (b[1]?.updatedAt ?? 0) - (a[1]?.updatedAt ?? 0))
      .slice(0, 60)
    localStorage.setItem(progressStorageKey(), JSON.stringify(Object.fromEntries(entries)))
  } catch {
    // 忽略受限存储环境错误
  }
}

const savedInit = readSavedProgress()
const stageEl = ref<HTMLElement | null>(null)
const player = ref<HTMLVideoElement | null>(null)
const seekInput = ref<HTMLInputElement | null>(null)
const epGridEl = ref<HTMLElement | null>(null)

const episode = ref(savedInit?.episode ?? 1)
const episodes = ref(0)
const episodeLabels = ref<string[]>([])
const routeIdx = ref(savedInit?.route ?? 1)
const routes = ref<string[]>([])
const seasonIdx = ref(savedInit?.season ?? 1)
const seasons = ref<string[]>([])

const attempts = ref(0)
const loadNonce = ref(0)
const reparse = ref(false)
const loading = ref(false)
const buffering = ref(false)
const error = ref('')
const direct = ref(false)
const mediaFailed = ref(false)

const playing = ref(false)
const muted = ref(false)
const autoMuted = ref(false)
const hasFrame = ref(false)
const position = ref(0)
const duration = ref(0)
const buffered = ref(0)
const seeking = ref(false)
const isFullscreen = ref(false)
const isPip = ref(false)
const showEpGrid = ref(false)
const controlsVisible = ref(true)
const hudHint = ref('')
const boosting = ref(false)

const savedRate = Number(localStorage.getItem(RATE_KEY))
const rate = ref(RATES.includes(savedRate) ? savedRate : 1)
const autoNext = ref(localStorage.getItem(AUTO_NEXT_KEY) !== '0')
const boostRate = () => (rate.value < 2 ? 2 : 3)

let pendingSeek = savedInit?.pos ?? 0
let lastProgressSave = 0
let hideTimer: ReturnType<typeof setTimeout> | null = null
let hintTimer: ReturnType<typeof setTimeout> | null = null
let pressTimer: ReturnType<typeof setTimeout> | null = null
let tapClickTimer: ReturnType<typeof setTimeout> | null = null
let suppressClickTimer: ReturnType<typeof setTimeout> | null = null
let pressX = 0
let pressY = 0
let suppressClick = false
let lastTap = { t: 0, x: 0, y: 0 }
let mediaReady = false
let unmounted = false

const pipSupported = computed(() => {
  const el = player.value as (HTMLVideoElement & { disablePictureInPicture?: boolean }) | null
  return typeof document !== 'undefined' &&
    Boolean((document as Document & { pictureInPictureEnabled?: boolean }).pictureInPictureEnabled) &&
    !el?.disablePictureInPicture
})

const rateOptions = computed(() =>
  RATES.map((r) => ({ label: `${r}x${r === rate.value ? '  ✓' : ''}`, key: r })),
)

const episodeLabelAt = (oneBased: number) => {
  const raw = episodeLabels.value[oneBased - 1]?.trim()
  return raw || t('第 {0} 集', [oneBased])
}

const episodeOptions = computed(() =>
  Array.from({ length: episodes.value }, (_, i) => ({
    label: episodeLabelAt(i + 1),
    value: i + 1,
  })),
)

const routeOptions = computed(() =>
  routes.value.map((label, i) => ({ label, value: i + 1 })),
)

const seasonOptions = computed(() =>
  seasons.value.map((label, i) => ({ label, value: i + 1 })),
)

const seekMax = computed(() => (Number.isFinite(duration.value) && duration.value > 0 ? duration.value : 0))
const seekValue = computed(() => Math.min(seekMax.value, Math.max(0, position.value)))
const bufferedPercent = computed(() => (seekMax.value > 0 ? Math.min(100, Math.max(0, (buffered.value / seekMax.value) * 100)) : 0))

function fmt(sec: number): string {
  if (!Number.isFinite(sec) || sec < 0) sec = 0
  const total = Math.floor(sec)
  const s = total % 60
  const m = Math.floor(total / 60) % 60
  const h = Math.floor(total / 3600)
  const mm = String(m).padStart(h ? 2 : 1, '0')
  return `${h ? `${h}:` : ''}${mm}:${String(s).padStart(2, '0')}`
}

function flashHint(text: string) {
  hudHint.value = text
  if (hintTimer) clearTimeout(hintTimer)
  hintTimer = setTimeout(() => {
    hudHint.value = ''
    hintTimer = null
  }, 1200)
}

function syncSliderVars() {
  const slider = seekInput.value
  if (!slider) return
  const max = seekMax.value || 1
  const val = Math.min(max, Math.max(0, seekValue.value))
  slider.style.setProperty('--attr-min', '0')
  slider.style.setProperty('--attr-max', String(max))
  slider.style.setProperty('--control-value', String(val))
  slider.style.setProperty('--slider-buffered', `${bufferedPercent.value.toFixed(2)}%`)
}

watch([seekValue, seekMax, bufferedPercent], () => syncSliderVars(), { flush: 'post' })

watch(rate, (r) => {
  localStorage.setItem(RATE_KEY, String(r))
  if (player.value) player.value.playbackRate = r
  flashHint(`${r}x`)
})

watch(autoNext, (v) => {
  localStorage.setItem(AUTO_NEXT_KEY, v ? '1' : '0')
})

function revealControls(autoHide = true) {
  controlsVisible.value = true
  if (hideTimer) clearTimeout(hideTimer)
  hideTimer = null
  if (autoHide && playing.value && !loading.value && !error.value) {
    hideTimer = setTimeout(() => {
      if (playing.value && !seeking.value) controlsVisible.value = false
      hideTimer = null
    }, 3200)
  }
}

function triggerLoad(resetReparse = true) {
  if (resetReparse) reparse.value = false
  if (attempts.value === 0) attempts.value = 1
  loadNonce.value++
}

function start() {
  if (attempts.value > 0 && position.value > 1) {
    pendingSeek = position.value
  }
  attempts.value++
  triggerLoad(true)
}

function selectEpisode(nextEp: number) {
  const clamped = Math.max(1, Math.min(Math.max(1, episodes.value), nextEp))
  if (clamped === episode.value && attempts.value > 0 && !error.value) return
  pendingSeek = 0
  position.value = 0
  duration.value = 0
  buffered.value = 0
  episode.value = clamped
  triggerLoad(true)
}

function selectRoute(nextRoute: number) {
  if (nextRoute === routeIdx.value) return
  pendingSeek = 0
  position.value = 0
  duration.value = 0
  buffered.value = 0
  episode.value = 1
  routeIdx.value = nextRoute
  triggerLoad(true)
}

function selectSeason(nextSeason: number) {
  if (nextSeason === seasonIdx.value) return
  pendingSeek = 0
  position.value = 0
  duration.value = 0
  buffered.value = 0
  episode.value = 1
  routeIdx.value = 1
  seasonIdx.value = nextSeason
  triggerLoad(true)
}

function restoreAudible(el: HTMLVideoElement) {
  el.volume = 1
  el.muted = false
  muted.value = false
  autoMuted.value = false
}

function togglePlay() {
  const el = player.value
  if (!el) return
  if (attempts.value === 0) {
    start()
    return
  }
  if (error.value) {
    start()
    return
  }
  if (autoMuted.value && !el.paused) {
    restoreAudible(el)
    revealControls()
    return
  }
  if (el.paused) {
    if (autoMuted.value || el.volume <= 0) restoreAudible(el)
    el.play().catch(() => {})
  } else {
    el.pause()
  }
  revealControls()
}

function toggleDirect() {
  direct.value = !direct.value
  flashHint(direct.value ? t('浏览器直连') : t('服务端转发'))
  revealControls()
}

function toggleMute() {
  const el = player.value
  if (!el) return
  if (muted.value || el.muted || el.volume <= 0) {
    restoreAudible(el)
  } else {
    el.muted = true
    muted.value = true
    autoMuted.value = false
  }
  revealControls()
}

function seekBy(deltaSec: number) {
  const el = player.value
  if (!el || !seekMax.value) return
  const target = Math.max(0, Math.min(seekMax.value, (el.currentTime || position.value) + deltaSec))
  el.currentTime = target
  position.value = target
  syncSliderVars()
  flashHint(deltaSec > 0 ? `+${deltaSec}s` : `${deltaSec}s`)
  revealControls()
}

function cancelPress() {
  if (pressTimer) clearTimeout(pressTimer)
  pressTimer = null
}

function onPressStart(event: PointerEvent) {
  if (event.pointerType === 'mouse' && event.button !== 0) return
  if (attempts.value === 0 || loading.value || error.value) return
  cancelPress()
  pressX = event.clientX
  pressY = event.clientY
  pressTimer = setTimeout(() => {
    pressTimer = null
    const el = player.value
    if (!el || error.value || !mediaReady) return
    boosting.value = true
    el.playbackRate = boostRate()
    if (el.paused) el.play().catch(() => {})
  }, 450)
}

function onPressMove(event: PointerEvent) {
  if (pressTimer && Math.hypot(event.clientX - pressX, event.clientY - pressY) > 10) {
    cancelPress()
  }
}

function onPressEnd() {
  cancelPress()
  if (!boosting.value) return
  boosting.value = false
  suppressClick = true
  if (suppressClickTimer) clearTimeout(suppressClickTimer)
  suppressClickTimer = setTimeout(() => {
    suppressClickTimer = null
    suppressClick = false
  }, 400)
  if (player.value) player.value.playbackRate = rate.value
}

function onVideoClick(event: MouseEvent) {
  if (suppressClick) {
    suppressClick = false
    return
  }
  if (attempts.value === 0 || error.value || autoMuted.value) {
    togglePlay()
    return
  }
  const now = Date.now()
  if (now - lastTap.t < 260 && Math.hypot(event.clientX - lastTap.x, event.clientY - lastTap.y) < 48) {
    if (tapClickTimer) {
      clearTimeout(tapClickTimer)
      tapClickTimer = null
    }
    lastTap.t = 0
    const rect = (player.value || stageEl.value)?.getBoundingClientRect()
    const ratio = rect && rect.width > 0 ? (event.clientX - rect.left) / rect.width : 0.5
    if (ratio < 0.3) seekBy(-10)
    else if (ratio > 0.7) seekBy(10)
    else void toggleFullscreen()
    return
  }
  lastTap = { t: now, x: event.clientX, y: event.clientY }
  if (tapClickTimer) clearTimeout(tapClickTimer)
  tapClickTimer = setTimeout(() => {
    tapClickTimer = null
    if (!unmounted) togglePlay()
  }, 220)
}

function onSeekInput(event: Event) {
  const input = event.target as HTMLInputElement
  const nextVal = Number(input.value)
  if (!Number.isFinite(nextVal)) return
  seeking.value = true
  position.value = nextVal
  syncSliderVars()
  revealControls(false)
}

function onSeekCommit(event: Event) {
  const input = event.target as HTMLInputElement
  const nextVal = Number(input.value)
  seeking.value = false
  if (player.value && Number.isFinite(nextVal) && seekMax.value > 0) {
    player.value.currentTime = Math.max(0, Math.min(seekMax.value, nextVal))
    position.value = player.value.currentTime
    writeSavedProgress(episode.value, routeIdx.value, seasonIdx.value, position.value)
  }
  syncSliderVars()
  revealControls()
}

async function togglePip() {
  const el = player.value
  if (!el || !pipSupported.value) return
  try {
    if (document.pictureInPictureElement) {
      await document.exitPictureInPicture()
    } else {
      await el.requestPictureInPicture()
    }
  } catch {
    // 浏览器限制画中画时静默忽略
  }
}

async function toggleFullscreen() {
  const container = stageEl.value
  const el = player.value as (HTMLVideoElement & { webkitEnterFullscreen?: () => void }) | null
  if (!container) return
  try {
    if (document.fullscreenElement) {
      await document.exitFullscreen()
      return
    }
    if (container.requestFullscreen) {
      await container.requestFullscreen()
      return
    }
    el?.webkitEnterFullscreen?.()
  } catch {
    el?.webkitEnterFullscreen?.()
  }
}

function onKeydown(event: KeyboardEvent) {
  const target = event.target as HTMLElement | null
  if (target && (target.tagName === 'TEXTAREA' || target.tagName === 'SELECT' || target.isContentEditable)) return
  if (target && target.tagName === 'INPUT' && (target as HTMLInputElement).type !== 'range') return
  if (event.key === ' ' || event.key === 'k' || event.key === 'K') {
    if (target?.tagName === 'BUTTON') return
    event.preventDefault()
    togglePlay()
  } else if (event.key === 'ArrowLeft' && target !== seekInput.value) {
    event.preventDefault()
    seekBy(-5)
  } else if (event.key === 'ArrowRight' && target !== seekInput.value) {
    event.preventDefault()
    seekBy(5)
  } else if (event.key === 'm' || event.key === 'M') {
    event.preventDefault()
    toggleMute()
  } else if (event.key === 'f' || event.key === 'F') {
    event.preventDefault()
    void toggleFullscreen()
  }
}

function onLoadedMetadata() {
  const el = player.value
  if (!el) return
  mediaReady = true
  if (el.readyState >= 2) hasFrame.value = true
  el.playbackRate = rate.value
  el.volume = 1
  el.muted = muted.value
  duration.value = Number.isFinite(el.duration) && el.duration > 0 ? el.duration : 0
  if (pendingSeek > 1 && duration.value > 5 && pendingSeek < duration.value - 3) {
    try {
      el.currentTime = pendingSeek
      position.value = pendingSeek
    } catch {
      // 忽略尚不可 seek 的瞬态
    }
  }
  pendingSeek = 0
  syncSliderVars()
}

function onTimeUpdate() {
  const el = player.value
  if (!el || seeking.value) return
  position.value = el.currentTime || 0
  if (Number.isFinite(el.duration) && el.duration > 0) duration.value = el.duration
  updateBuffered(el)
  const now = Date.now()
  if (now - lastProgressSave >= 5000 && position.value > 1) {
    lastProgressSave = now
    writeSavedProgress(episode.value, routeIdx.value, seasonIdx.value, position.value)
  }
}

function updateBuffered(el: HTMLVideoElement) {
  try {
    if (el.buffered.length > 0) {
      buffered.value = el.buffered.end(el.buffered.length - 1)
    }
  } catch {
    // 忽略异常
  }
}

function onEnded() {
  playing.value = false
  revealControls(false)
  writeSavedProgress(episode.value, routeIdx.value, seasonIdx.value, 0)
  if (autoNext.value && episode.value < episodes.value) {
    selectEpisode(episode.value + 1)
  }
}

function onStageLeave() {
  if (playing.value && !seeking.value) controlsVisible.value = false
}

function onVideoPlay() {
  useAudioPlayerStore().pauseIfPlaying()
  playing.value = true
  buffering.value = false
  hasFrame.value = true
  revealControls()
}

function onVideoPause() {
  playing.value = false
  revealControls(false)
}

function onFullscreenChange() {
  isFullscreen.value = Boolean(document.fullscreenElement)
  revealControls()
}

watch(showEpGrid, async (open) => {
  if (!open) return
  await nextTick()
  epGridEl.value?.querySelector<HTMLElement>('.ep-chip.active')?.scrollIntoView({ block: 'nearest', inline: 'center' })
})

watch(direct, () => {
  if (attempts.value > 0) triggerLoad(true)
})

watch(loadNonce, async (nonce, _, onCleanup) => {
  const el = player.value
  if (!el || nonce === 0) return
  const currentEp = episode.value
  const currentRoute = routeIdx.value
  const currentSeason = seasonIdx.value
  const useDirect = direct.value
  const retrying = reparse.value
  const controller = new AbortController()
  const { signal } = controller
  let release: (() => void) | undefined
  let failed = false
  mediaReady = false
  hasFrame.value = false

  function playbackError(err?: PlaybackError | Event) {
    if (signal.aborted || failed) return
    failed = true
    const detail = err && !(err instanceof Event) ? err : undefined
    if (!retrying && detail?.recoverable !== false) {
      if (el && el.currentTime > 1) pendingSeek = el.currentTime
      reparse.value = true
      loadNonce.value++
      return
    }
    mediaFailed.value = true
    error.value = detail?.message || (useDirect
      ? t('浏览器无法直接播放此视频，可重试或改用服务端转发。')
      : t('视频加载失败，可能是书源失效或地址已过期'))
    loading.value = false
    buffering.value = false
    playing.value = false
    revealControls(false)
  }

  el.addEventListener('error', playbackError)
  onCleanup(() => {
    controller.abort()
    el.removeEventListener('error', playbackError)
    if (mediaReady && el.currentTime > 1) {
      writeSavedProgress(currentEp, currentRoute, currentSeason, el.currentTime)
    }
    el.pause()
    release?.()
  })

  error.value = ''
  mediaFailed.value = false
  loading.value = true
  buffering.value = false
  playing.value = false
  revealControls(false)

  try {
    const res = await rssApi.video(props.sourceId, {
      url: props.url,
      access: props.access,
      episode: currentEp,
      route: currentRoute,
      season: currentSeason,
      direct: useDirect,
    }, signal)
    signal.throwIfAborted()

    episodes.value = res.episodes
    episodeLabels.value = res.episodeLabels ?? []
    routes.value = res.routes ?? []
    seasons.value = res.seasons ?? []
    if (res.route && res.route !== routeIdx.value && routes.value.length > 1) {
      routeIdx.value = res.route
    }
    if (res.season && res.season !== seasonIdx.value && seasons.value.length > 1) {
      seasonIdx.value = res.season
    }

    const target = new URL(res.src, location.href)
    if (autoMuted.value) {
      autoMuted.value = false
      muted.value = false
    }
    let playAttempted = false
    const tryAutoPlay = async () => {
      if (signal.aborted || failed || playAttempted) return
      playAttempted = true
      el.playbackRate = rate.value
      el.volume = 1
      el.muted = muted.value
      try {
        await el.play()
      } catch (cause: unknown) {
        if (signal.aborted || failed) return
        if (cause instanceof DOMException && cause.name === 'NotAllowedError') {
          el.muted = true
          muted.value = true
          autoMuted.value = true
          await el.play().catch(() => {})
          return
        }
        // hls.js 尚未完成 MSE 挂载时过早 play() 可能触发 NotSupportedError，交由 onReady / hls 错误回调处理
        if (cause instanceof DOMException && (cause.name === 'AbortError' || (res.hls && cause.name === 'NotSupportedError'))) {
          playAttempted = false
          return
        }
        playbackError()
      }
    }
    const detach = await attachMedia(el, target.href, {
      hls: res.hls,
      startPosition: pendingSeek > 1 ? pendingSeek : undefined,
      onFatalError: playbackError,
      onReady: () => { void tryAutoPlay() },
      signal,
    })
    if (signal.aborted) return detach()
    release = detach
    el.playbackRate = rate.value
    el.volume = 1
    el.muted = muted.value
    // 所有引擎路径（hls.js MANIFEST_PARSED / iOS 原生 HLS / MP4）均通过 onReady 触发起播；
    // 若同步路径触发 onReady 时尚未赋值 release，这里兜底确保已经执行过一次起播。
    if (!playAttempted && el.readyState >= 1) {
      await tryAutoPlay()
    }
  } catch (cause) {
    if (!signal.aborted) {
      error.value = cause instanceof Error ? cause.message : t('执行失败')
      mediaFailed.value = retrying
      revealControls(false)
    }
  } finally {
    if (!signal.aborted) loading.value = false
  }
}, { flush: 'post' })

onMounted(() => {
  document.addEventListener('fullscreenchange', onFullscreenChange)
  syncSliderVars()
})

onBeforeUnmount(() => {
  unmounted = true
  cancelPress()
  if (hideTimer) clearTimeout(hideTimer)
  if (hintTimer) clearTimeout(hintTimer)
  if (tapClickTimer) clearTimeout(tapClickTimer)
  if (suppressClickTimer) clearTimeout(suppressClickTimer)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  if (player.value && mediaReady && player.value.currentTime > 1) {
    writeSavedProgress(episode.value, routeIdx.value, seasonIdx.value, player.value.currentTime)
  }
  if (document.fullscreenElement && stageEl.value && document.fullscreenElement === stageEl.value) {
    document.exitFullscreen().catch(() => {})
  }
  void unmounted
})
</script>

<template>
  <section class="rss-video" @keydown="onKeydown">
    <div
      ref="stageEl"
      class="rss-stage"
      :class="{ fullscreen: isFullscreen }"
      @pointermove="revealControls()"
      @mouseleave="onStageLeave"
    >
      <video
        ref="player"
        class="rss-video-el"
        playsinline
        webkit-playsinline
        preload="metadata"
        :poster="poster || undefined"
        :aria-label="title ? `${t('订阅视频')}：${title}` : t('订阅视频')"
        @click="onVideoClick"
        @pointerdown="onPressStart"
        @pointermove="onPressMove"
        @pointerup="onPressEnd"
        @pointercancel="onPressEnd"
        @pointerleave="onPressEnd"
        @contextmenu.prevent
        @loadedmetadata="onLoadedMetadata"
        @loadeddata="hasFrame = true"
        @durationchange="onLoadedMetadata"
        @timeupdate="onTimeUpdate"
        @progress="player && updateBuffered(player)"
        @play="onVideoPlay"
        @playing="onVideoPlay"
        @pause="onVideoPause"
        @waiting="buffering = true"
        @canplay="buffering = false; hasFrame = true"
        @ended="onEnded"
        @enterpictureinpicture="isPip = true"
        @leavepictureinpicture="isPip = false"
      />

      <div v-if="poster && (!hasFrame || loading)" class="stage-poster" aria-hidden="true">
        <img class="stage-poster-bg" :src="poster" alt="">
        <img class="stage-poster-fg" :src="poster" alt="">
      </div>

      <div v-if="isFullscreen && title" class="stage-top" :class="{ hidden: !controlsVisible }">
        <span class="stage-title">{{ title }}</span>
        <span v-if="episodes > 1" class="stage-ep">{{ episodeLabelAt(episode) }}</span>
      </div>

      <div v-if="boosting" class="hud-hint boost-hint" role="status">
        <n-icon :component="PlayForward" size="15" aria-hidden="true" />
        <span>{{ t('{0}x 快速播放中', [boostRate()]) }}</span>
      </div>
      <div v-else-if="hudHint" class="hud-hint" aria-hidden="true">{{ hudHint }}</div>
      <button
        v-else-if="autoMuted && playing && !error"
        type="button"
        class="hud-hint unmute-btn"
        @click.stop="togglePlay"
      >
        <n-icon :component="VolumeMuteOutline" size="15" aria-hidden="true" />
        <span>{{ t('已静音，点击开启声音') }}</span>
      </button>

      <div v-if="loading || (buffering && !error)" class="stage-overlay status-overlay" role="progressbar" :aria-label="t('正在加载订阅视频')">
        <n-spin size="large" />
        <span>{{ loading ? (reparse ? t('正在重新解析播放地址') : t('正在加载订阅视频')) : t('缓冲中…') }}</span>
      </div>

      <div v-else-if="error" class="stage-overlay error-overlay" role="alert">
        <p class="error-text">{{ error }}</p>
        <div class="error-buttons">
          <n-button type="primary" size="small" @click="start">{{ t('重新解析并播放') }}</n-button>
          <n-button v-if="direct && mediaFailed" size="small" @click="direct = false">{{ t('改用服务端转发') }}</n-button>
        </div>
      </div>

      <button
        v-else-if="!playing"
        type="button"
        class="stage-center-play"
        :aria-label="attempts === 0 ? t('解析并播放') : t('播放')"
        @click="togglePlay"
      >
        <n-icon :component="Play" size="42" aria-hidden="true" />
      </button>

      <div class="stage-controls" :class="{ hidden: !controlsVisible && playing && !loading && !error }" @click.stop>
        <div class="seek-row">
          <input
            ref="seekInput"
            type="range"
            class="seek-slider"
            min="0"
            :max="seekMax || 1"
            step="0.25"
            :value="seekValue"
            :disabled="seekMax <= 0"
            :aria-label="t('播放进度')"
            :aria-valuetext="`${fmt(seekValue)} / ${fmt(seekMax)}`"
            @input="onSeekInput"
            @change="onSeekCommit"
          >
        </div>
        <div class="bar-row">
          <div class="bar-group">
            <button
              type="button"
              class="ctl-btn"
              :aria-label="attempts === 0 ? t('解析并播放') : (playing ? t('暂停') : t('播放'))"
              @click="togglePlay"
            >
              <n-icon :component="playing ? Pause : Play" size="20" aria-hidden="true" />
            </button>
            <button
              type="button"
              class="ctl-btn"
              :disabled="seekMax <= 0"
              :title="t('快退 10 秒')"
              :aria-label="t('快退 10 秒')"
              @click="seekBy(-10)"
            >
              <n-icon :component="PlayBackOutline" size="18" aria-hidden="true" />
            </button>
            <button
              type="button"
              class="ctl-btn"
              :disabled="seekMax <= 0"
              :title="t('快进 10 秒')"
              :aria-label="t('快进 10 秒')"
              @click="seekBy(10)"
            >
              <n-icon :component="PlayForwardOutline" size="18" aria-hidden="true" />
            </button>
            <button
              v-if="episodes > 1"
              type="button"
              class="ctl-btn hide-narrow"
              :disabled="episode <= 1"
              :aria-label="t('上一集')"
              @click="selectEpisode(episode - 1)"
            >
              <n-icon :component="PlaySkipBack" size="18" aria-hidden="true" />
            </button>
            <button
              v-if="episodes > 1"
              type="button"
              class="ctl-btn hide-narrow"
              :disabled="episode >= episodes"
              :aria-label="t('下一集')"
              @click="selectEpisode(episode + 1)"
            >
              <n-icon :component="PlaySkipForward" size="18" aria-hidden="true" />
            </button>
            <span class="time-text">{{ fmt(seekValue) }} / {{ fmt(seekMax) }}</span>
          </div>
          <div class="bar-group">
            <button
              type="button"
              class="ctl-btn"
              :aria-label="muted ? t('取消静音') : t('静音')"
              :aria-pressed="muted"
              @click="toggleMute"
            >
              <n-icon :component="muted ? VolumeMuteOutline : VolumeHighOutline" size="19" aria-hidden="true" />
            </button>
            <n-dropdown :options="rateOptions" trigger="click" placement="top" @select="(k: number) => (rate = k)">
              <button type="button" class="ctl-btn ctl-text" :aria-label="t('倍速')">
                <n-icon :component="SpeedometerOutline" size="16" aria-hidden="true" />
                <span>{{ rate }}x</span>
              </button>
            </n-dropdown>
            <button
              v-if="attempts > 0"
              type="button"
              class="ctl-btn"
              :disabled="loading"
              :title="t('重新解析并播放')"
              :aria-label="t('重新解析并播放')"
              @click="start"
            >
              <n-icon :component="RefreshOutline" size="18" aria-hidden="true" />
            </button>
            <button
              type="button"
              class="ctl-btn ctl-text"
              :class="{ active: direct }"
              :title="t('浏览器直连')"
              :aria-label="t('浏览器直连')"
              :aria-pressed="direct"
              @click="toggleDirect"
            >
              <n-icon :component="GlobeOutline" size="16" aria-hidden="true" />
              <span class="hide-narrow">{{ t('直连') }}</span>
            </button>
            <button
              v-if="episodes > 1"
              type="button"
              class="ctl-btn ctl-text"
              :class="{ active: autoNext }"
              :aria-label="t('自动连播')"
              :aria-pressed="autoNext"
              @click="autoNext = !autoNext"
            >
              <n-icon :component="RepeatOutline" size="16" aria-hidden="true" />
              <span class="hide-narrow">{{ t('连播') }}</span>
            </button>
            <button
              v-if="pipSupported"
              type="button"
              class="ctl-btn"
              :aria-label="isPip ? t('退出画中画') : t('画中画')"
              :aria-pressed="isPip"
              @click="togglePip"
            >
              <n-icon :component="CopyOutline" size="18" aria-hidden="true" />
            </button>
            <button
              type="button"
              class="ctl-btn"
              :aria-label="isFullscreen ? t('退出全屏') : t('全屏')"
              :aria-pressed="isFullscreen"
              @click="toggleFullscreen"
            >
              <n-icon :component="isFullscreen ? ContractOutline : ExpandOutline" size="19" aria-hidden="true" />
            </button>
          </div>
        </div>
      </div>
    </div>

    <div v-if="seasons.length > 1 || routes.length > 1 || episodes > 1" class="rss-toolbar">
      <n-select
        v-if="seasons.length > 1"
        size="small"
        class="toolbar-select"
        :value="seasonIdx"
        :options="seasonOptions"
        :aria-label="t('选择季数')"
        @update:value="selectSeason"
      />
      <n-select
        v-if="routes.length > 1"
        size="small"
        class="toolbar-select"
        :value="routeIdx"
        :options="routeOptions"
        :aria-label="t('选择线路')"
        @update:value="selectRoute"
      />
      <n-select
        v-if="episodes > 1"
        size="small"
        class="toolbar-select"
        :value="episode"
        :options="episodeOptions"
        :aria-label="t('选择剧集')"
        @update:value="selectEpisode"
      />
      <n-button
        v-if="episodes > 1"
        size="small"
        :type="showEpGrid ? 'primary' : 'default'"
        :aria-expanded="showEpGrid"
        @click="showEpGrid = !showEpGrid"
      >
        <template #icon><n-icon :component="AlbumsOutline" aria-hidden="true" /></template>
        {{ t('选集') }} ({{ episode }}/{{ episodes }})
      </n-button>
    </div>

    <div v-if="episodes > 1 && showEpGrid" ref="epGridEl" class="rss-ep-grid" role="group" :aria-label="t('选择剧集')">
      <button
        v-for="idx in episodes"
        :key="idx"
        type="button"
        class="ep-chip"
        :class="{ active: idx === episode }"
        :aria-pressed="idx === episode"
        @click="selectEpisode(idx)"
      >
        {{ episodeLabelAt(idx) }}
      </button>
    </div>
  </section>
</template>

<style scoped>
.rss-video {
  display: grid;
  gap: 10px;
  margin-block: 8px;
}

.rss-stage {
  position: relative;
  width: 100%;
  aspect-ratio: 16 / 9;
  max-height: 68dvh;
  border-radius: 10px;
  overflow: hidden;
  background: #0d0d0d;
  color: #fff;
  user-select: none;
}

.rss-stage.fullscreen {
  max-height: none;
  height: 100%;
  border-radius: 0;
  aspect-ratio: auto;
}

.rss-video-el {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
  background: #000;
  cursor: pointer;
  touch-action: manipulation;
  -webkit-touch-callout: none;
}

.stage-poster {
  position: absolute;
  inset: 0;
  overflow: hidden;
  pointer-events: none;
  background: #0d0d0d;
  z-index: 1;
}

.stage-poster-bg {
  position: absolute;
  inset: -16px;
  width: calc(100% + 32px);
  height: calc(100% + 32px);
  object-fit: cover;
  filter: blur(22px) brightness(0.45);
  transform: scale(1.06);
}

.stage-poster-fg {
  position: relative;
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
}

.stage-top {
  position: absolute;
  inset-block-start: 0;
  inset-inline: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 16px 24px;
  background: linear-gradient(rgba(0, 0, 0, 0.72), transparent);
  pointer-events: none;
  transition: opacity 0.2s ease;
  z-index: 3;
}

.stage-title {
  font-weight: 600;
  font-size: 15px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stage-ep {
  font-size: 13px;
  opacity: 0.85;
  white-space: nowrap;
}

.hud-hint {
  position: absolute;
  inset-block-start: 14px;
  inset-inline-start: 50%;
  transform: translateX(-50%);
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 12px;
  border-radius: 999px;
  background: rgba(0, 0, 0, 0.72);
  color: #fff;
  font-size: 13px;
  font-weight: 600;
  pointer-events: none;
  white-space: nowrap;
  z-index: 4;
}

.unmute-btn {
  border: 1px solid rgba(255, 255, 255, 0.28);
  min-height: 36px;
  padding: 6px 14px;
  gap: 6px;
  pointer-events: auto;
  cursor: pointer;
}

.unmute-btn:focus-visible {
  outline: 2px solid #fff;
  outline-offset: 2px;
}

.stage-overlay {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 16px;
  text-align: center;
  background: rgba(0, 0, 0, 0.48);
  z-index: 3;
}

.status-overlay {
  pointer-events: none;
  font-size: 13px;
}

.error-overlay {
  z-index: 3;
}

.error-text {
  margin: 0;
  max-width: 440px;
  font-size: 14px;
  line-height: 1.5;
}

.error-buttons {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 8px;
}

.stage-center-play {
  position: absolute;
  inset-block-start: 50%;
  inset-inline-start: 50%;
  transform: translate(-50%, -50%);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 68px;
  height: 68px;
  border: 0;
  border-radius: 50%;
  background: rgba(0, 0, 0, 0.62);
  color: #fff;
  cursor: pointer;
  z-index: 3;
  transition: transform 0.15s ease, background-color 0.15s ease;
}

.stage-center-play:hover {
  background: rgba(0, 0, 0, 0.8);
  transform: translate(-50%, -50%) scale(1.05);
}

.stage-center-play:focus-visible {
  outline: 3px solid var(--app-accent, #d4a15c);
  outline-offset: 3px;
}

.stage-controls {
  position: absolute;
  inset-block-end: 0;
  inset-inline: 0;
  padding: 20px 10px 8px;
  background: linear-gradient(transparent, rgba(0, 0, 0, 0.82));
  display: grid;
  gap: 2px;
  z-index: 4;
  transition: opacity 0.2s ease;
}

.stage-top.hidden,
.stage-controls.hidden {
  opacity: 0;
  pointer-events: none;
}

.seek-row {
  display: flex;
  align-items: center;
}

/* Native <input type="range"> seek slider with separate WebKit & Firefox blocks */
.seek-slider {
  --slider-track-size: 5px;
  --slider-thumb-size: 14px;
  --slider-track-radius: 999px;
  --slider-thumb-radius: 50%;
  --slider-track-color: rgba(255, 255, 255, 0.28);
  --slider-buffer-color: rgba(255, 255, 255, 0.52);
  --slider-fill-color: var(--app-accent, #d4a15c);
  --slider-thumb-color: #fff;
  --slider-direction: to right;
  --attr-min: 0;
  --attr-max: 1;
  --control-value: 0;
  --slider-buffered: 0%;
  --slider-progress: calc(progress(var(--control-value), var(--attr-min), var(--attr-max)) * 100%);

  appearance: none;
  -webkit-appearance: none;
  inline-size: 100%;
  block-size: 28px;
  margin: 0;
  padding: 0;
  border: 0;
  background: transparent;
  cursor: pointer;
}

@supports not (opacity: progress(1, 0, 100)) {
  .seek-slider {
    --slider-progress: calc(
      (var(--control-value) - var(--attr-min)) /
      (var(--attr-max) - var(--attr-min)) * 100%
    );
  }
}

.seek-slider:disabled {
  cursor: default;
  opacity: 0.5;
}

.seek-slider:focus-visible {
  outline: 2px solid var(--slider-fill-color);
  outline-offset: 2px;
  border-radius: 4px;
}

/* WebKit / Blink */
.seek-slider::-webkit-slider-runnable-track {
  block-size: var(--slider-track-size);
  border: 0;
  border-radius: var(--slider-track-radius);
  background: linear-gradient(
    var(--slider-direction),
    var(--slider-fill-color) 0%,
    var(--slider-fill-color) var(--slider-progress),
    var(--slider-buffer-color) var(--slider-progress),
    var(--slider-buffer-color) max(var(--slider-progress), var(--slider-buffered)),
    var(--slider-track-color) max(var(--slider-progress), var(--slider-buffered)),
    var(--slider-track-color) 100%
  );
}

.seek-slider::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  inline-size: var(--slider-thumb-size);
  block-size: var(--slider-thumb-size);
  margin-block-start: calc((var(--slider-track-size) - var(--slider-thumb-size)) / 2);
  border: 2px solid var(--slider-fill-color);
  border-radius: var(--slider-thumb-radius);
  background: var(--slider-thumb-color);
}

/* Firefox */
.seek-slider::-moz-range-track {
  block-size: var(--slider-track-size);
  border: 0;
  border-radius: var(--slider-track-radius);
  background: var(--slider-track-color);
}

.seek-slider::-moz-range-progress {
  block-size: var(--slider-track-size);
  border-radius: var(--slider-track-radius);
  background: var(--slider-fill-color);
}

.seek-slider::-moz-range-thumb {
  inline-size: var(--slider-thumb-size);
  block-size: var(--slider-thumb-size);
  border: 2px solid var(--slider-fill-color);
  border-radius: var(--slider-thumb-radius);
  background: var(--slider-thumb-color);
}

.bar-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 2px 4px;
  min-width: 0;
}

.bar-group {
  display: flex;
  align-items: center;
  gap: 2px;
  min-width: 0;
}

.ctl-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  min-inline-size: 34px;
  min-block-size: 34px;
  padding: 0 6px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: #fff;
  font-size: 12.5px;
  cursor: pointer;
  white-space: nowrap;
}

.ctl-btn:hover:not(:disabled) {
  background: rgba(255, 255, 255, 0.16);
}

.ctl-btn.active {
  color: var(--app-accent, #d4a15c);
}

.ctl-btn:disabled {
  opacity: 0.38;
  cursor: default;
}

.ctl-btn:focus-visible {
  outline: 2px solid var(--app-accent, #d4a15c);
  outline-offset: 2px;
}

.time-text {
  margin-inline-start: 4px;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  opacity: 0.92;
  white-space: nowrap;
}

.rss-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.toolbar-select {
  flex: 1 1 130px;
  min-width: 0;
  max-width: 220px;
}

.rss-ep-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(76px, 1fr));
  gap: 6px;
  max-height: 220px;
  overflow-y: auto;
  padding: 8px;
  border: 1px solid var(--app-border);
  border-radius: 8px;
  background: var(--app-surface);
}

.ep-chip {
  min-block-size: 36px;
  padding: 4px 8px;
  border: 1px solid var(--app-border);
  border-radius: 6px;
  background: transparent;
  color: var(--app-text);
  font-size: 13px;
  cursor: pointer;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ep-chip:hover {
  border-color: var(--app-accent);
}

.ep-chip.active {
  border-color: var(--app-accent);
  background: color-mix(in srgb, var(--app-accent) 16%, transparent);
  color: var(--app-accent);
  font-weight: 600;
}

.ep-chip:focus-visible {
  outline: 2px solid var(--app-accent);
  outline-offset: 2px;
}

@media (max-width: 560px) {
  .hide-narrow {
    display: none;
  }
  .time-text {
    font-size: 11px;
  }
  .ctl-btn {
    min-inline-size: 32px;
    padding: 0 4px;
  }
}

@media (pointer: coarse) {
  .seek-slider {
    block-size: 40px;
    --slider-thumb-size: 18px;
  }
  .ctl-btn {
    min-inline-size: 36px;
    min-block-size: 40px;
  }
  .ep-chip {
    min-block-size: 44px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .stage-top,
  .stage-controls,
  .stage-center-play {
    transition: none;
  }
}
</style>
