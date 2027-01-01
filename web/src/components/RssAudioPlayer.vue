<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { NDropdown, NIcon } from 'naive-ui'
import {
  MusicalNotesOutline, Pause, Play, PlaySkipBack, PlaySkipForward,
  RefreshOutline, SpeedometerOutline, VolumeHighOutline, VolumeMuteOutline,
} from '@vicons/ionicons5'
import type { RssAudioTrack } from '@/api/rss'
import {
  claimMediaSession, releaseMediaSession, updateMediaSessionPosition, updateMediaSessionState,
} from '@/utils/mediaSession'
import { attachMedia } from '@/utils/mediaSource'
import { useAudioPlayerStore } from '@/stores/audioPlayer'
import { t } from '@/i18n'

/**
 * 订阅源音频播放器：
 * 统一原生自研风格，支持封面展示、带缓冲轨可访问进度条、±15s 快退/快进、0.5x–3x 倍速记忆、
 * 多曲目连续播放、直连/转发切换与锁屏 Media Session 控制。
 */
const props = defineProps<{
  tracks: RssAudioTrack[]
  title?: string
  poster?: string
}>()

const RATE_KEY = 'legado_rss_audio_rate'
const rates = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3]
const rate = ref(Number(localStorage.getItem(RATE_KEY)) || 1)
const rateOptions = computed(() => rates.map((r) => ({ label: `${r}x${r === rate.value ? '  ✓' : ''}`, key: r })))

const audioRef = ref<HTMLAudioElement | null>(null)
const currentIndex = ref(0)
const direct = ref(false)
const playing = ref(false)
const buffering = ref(false)
const error = ref('')
const position = ref(0)
const duration = ref(0)
const bufferedEnd = ref(0)
const muted = ref(false)
const reloadNonce = ref(0)
const mediaOwner = Symbol('rss-audio')
let detachMedia: (() => void) | undefined
let pendingAutoPlay = false

const isHlsAudioUrl = (url?: string | null) =>
  !!url && /\.(?:m3u8|m3u)(?:$|[?#])|\/(?:m3u8|hls)(?:\/|$)/i.test(url)

const currentTrack = computed(() => props.tracks[currentIndex.value] ?? props.tracks[0] ?? null)
const activeSrc = computed(() => {
  const tr = currentTrack.value
  if (!tr) return ''
  const base = direct.value ? tr.directUrl : tr.src
  if (!reloadNonce.value) return base
  return `${base}${base.includes('?') ? '&' : '?'}_r=${reloadNonce.value}`
})

const progressPct = computed(() => (duration.value > 0 ? Math.min(100, (position.value / duration.value) * 100) : 0))
const bufferedPct = computed(() => (duration.value > 0 ? Math.min(100, (bufferedEnd.value / duration.value) * 100) : 0))

function fmt(sec: number) {
  if (!Number.isFinite(sec) || sec < 0) sec = 0
  const s = Math.floor(sec % 60)
  const m = Math.floor(sec / 60) % 60
  const h = Math.floor(sec / 3600)
  return `${h ? `${h}:` : ''}${String(m).padStart(h ? 2 : 1, '0')}:${String(s).padStart(2, '0')}`
}

function syncBuffered() {
  const el = audioRef.value
  if (!el || !el.buffered.length) {
    bufferedEnd.value = 0
    return
  }
  const tNow = el.currentTime
  let end = el.buffered.end(el.buffered.length - 1)
  for (let i = 0; i < el.buffered.length; i++) {
    if (el.buffered.start(i) <= tNow + 0.5 && el.buffered.end(i) >= tNow) {
      end = el.buffered.end(i)
      break
    }
  }
  bufferedEnd.value = end
}

function syncMediaSession() {
  if (!('mediaSession' in navigator) || !currentTrack.value) return
  claimMediaSession(
    mediaOwner,
    new MediaMetadata({
      title: currentTrack.value.title || props.title || t('订阅音频'),
      album: props.title || '',
      artwork: props.poster ? [{ src: new URL(props.poster, location.href).href }] : [],
    }),
    {
      play: () => void play(),
      pause: () => audioRef.value?.pause(),
      previoustrack: props.tracks.length > 1 ? () => stepTrack(-1) : null,
      nexttrack: props.tracks.length > 1 ? () => stepTrack(1) : null,
      seekbackward: () => seekBy(-15),
      seekforward: () => seekBy(15),
      seekto: (d) => d.seekTime !== undefined && seekTo(d.seekTime),
    },
    playing.value ? 'playing' : 'paused',
  )
}

async function play() {
  const el = audioRef.value
  if (!el) return
  useAudioPlayerStore().pauseIfPlaying()
  error.value = ''
  try {
    await el.play()
  } catch (e: any) {
    if (e?.name !== 'NotAllowedError' && e?.name !== 'AbortError') {
      error.value = e?.message || t('音频播放失败')
    }
  }
}

function toggle() {
  const el = audioRef.value
  if (!el) return
  if (error.value) {
    reloadTrack()
    return
  }
  if (el.paused) void play()
  else el.pause()
}

function seekTo(sec: number) {
  const el = audioRef.value
  if (!el) return
  const clamped = Math.max(0, Math.min(duration.value || Infinity, sec))
  el.currentTime = clamped
  position.value = clamped
  updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: rate.value, position: clamped })
}

function seekBy(delta: number) {
  seekTo((audioRef.value?.currentTime ?? position.value) + delta)
}

function onRangeInput(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  if (Number.isFinite(v)) seekTo(v)
}

function stepTrack(delta: -1 | 1) {
  const next = currentIndex.value + delta
  if (next < 0 || next >= props.tracks.length) return
  selectTrack(next, true)
}

function selectTrack(idx: number, autoplay = true) {
  currentIndex.value = idx
  error.value = ''
  position.value = 0
  duration.value = 0
  bufferedEnd.value = 0
  pendingAutoPlay = autoplay
}

function reloadTrack() {
  error.value = ''
  buffering.value = true
  pendingAutoPlay = true
  reloadNonce.value += 1
}

function toggleDirect() {
  pendingAutoPlay = playing.value
  direct.value = !direct.value
  error.value = ''
  position.value = 0
  bufferedEnd.value = 0
}

function toggleMute() {
  const el = audioRef.value
  if (!el) return
  if (muted.value || el.muted || el.volume <= 0) {
    el.volume = 1
    el.muted = false
    muted.value = false
  } else {
    el.muted = true
    muted.value = true
  }
}

function onLoadedMetadata() {
  const el = audioRef.value
  if (!el) return
  el.playbackRate = rate.value
  el.volume = 1
  el.muted = muted.value
  duration.value = Number.isFinite(el.duration) ? el.duration : 0
  syncBuffered()
  syncMediaSession()
  updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: rate.value, position: el.currentTime })
}

let lastPosSync = 0
function onTimeUpdate() {
  const el = audioRef.value
  if (!el) return
  position.value = el.currentTime
  if (Number.isFinite(el.duration) && el.duration > 0) duration.value = el.duration
  syncBuffered()
  if (Date.now() - lastPosSync > 2000) {
    lastPosSync = Date.now()
    updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: rate.value, position: el.currentTime })
  }
}

function onEnded() {
  playing.value = false
  updateMediaSessionState(mediaOwner, 'paused')
  if (currentIndex.value < props.tracks.length - 1) {
    selectTrack(currentIndex.value + 1, true)
  }
}

function onError() {
  playing.value = false
  buffering.value = false
  error.value = direct.value ? t('直连音频播放失败，可关闭直连改为服务端转发重试') : t('音频加载失败，请点击重试')
}

watch(rate, (r) => {
  if (audioRef.value) audioRef.value.playbackRate = r
  try { localStorage.setItem(RATE_KEY, String(r)) } catch {}
  updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: r, position: position.value })
})

watch(() => props.tracks, () => {
  currentIndex.value = 0
  error.value = ''
  position.value = 0
  duration.value = 0
  bufferedEnd.value = 0
})

watch([activeSrc, audioRef], async ([src, el], _, onCleanup) => {
  detachMedia?.()
  detachMedia = undefined
  if (!el || !src) return
  const controller = new AbortController()
  const { signal } = controller
  onCleanup(() => {
    controller.abort()
    detachMedia?.()
    detachMedia = undefined
  })
  const useHls = isHlsAudioUrl(currentTrack.value?.directUrl) || isHlsAudioUrl(src)
  const shouldPlay = pendingAutoPlay
  pendingAutoPlay = false
  try {
    const resolved = new URL(src, location.href).href
    const release = await attachMedia(el, resolved, {
      hls: useHls,
      onFatalError: () => { if (!signal.aborted) onError() },
      onReady: () => {
        if (signal.aborted) return
        el.playbackRate = rate.value
        el.volume = 1
        el.muted = muted.value
        if (shouldPlay) void play()
      },
      signal,
    })
    if (signal.aborted) {
      release()
      return
    }
    detachMedia = release
  } catch {
    if (!signal.aborted) onError()
  }
}, { flush: 'post', immediate: true })

onBeforeUnmount(() => {
  detachMedia?.()
  detachMedia = undefined
  audioRef.value?.pause()
  releaseMediaSession(mediaOwner)
})
</script>

<template>
  <div class="rss-audio card" role="region" :aria-label="t('订阅音频播放器')">
    <div class="ra-head">
      <div class="ra-cover">
        <img v-if="poster" :src="poster" alt="" referrerpolicy="no-referrer" />
        <n-icon v-else :component="MusicalNotesOutline" size="28" />
      </div>
      <div class="ra-meta">
        <div class="ra-title ellipsis">{{ currentTrack?.title || title || t('订阅音频') }}</div>
        <div class="ra-sub muted ellipsis">
          <template v-if="title && currentTrack?.title && currentTrack.title !== title">{{ title }} · </template>
          <template v-if="tracks.length > 1">{{ t('第 {0} / {1} 首', [currentIndex + 1, tracks.length]) }}</template>
          <template v-else>{{ direct ? t('浏览器直连') : t('服务端转发') }}</template>
        </div>
      </div>
    </div>

    <div v-if="error" class="ra-error" role="alert">
      <span>{{ error }}</span>
      <button type="button" class="ra-pill" @click="reloadTrack">{{ t('重试') }}</button>
    </div>

    <div class="ra-seek-wrap">
      <div class="ra-track-bg">
        <div class="ra-track-buf" :style="{ width: `${bufferedPct}%` }" />
        <div class="ra-track-fill" :style="{ width: `${progressPct}%` }" />
      </div>
      <input
        type="range"
        class="ra-range"
        :min="0"
        :max="Math.max(duration, 1)"
        :step="0.5"
        :value="position"
        :disabled="!duration"
        :aria-label="t('音频播放进度')"
        :aria-valuetext="`${fmt(position)} / ${fmt(duration)}`"
        @input="onRangeInput"
      />
      <div class="ra-times">
        <span>{{ fmt(position) }}</span>
        <span v-if="buffering">{{ t('缓冲中…') }}</span>
        <span>{{ duration ? fmt(duration) : '--:--' }}</span>
      </div>
    </div>

    <div class="ra-controls">
      <div class="ra-main-btns">
        <button
          v-if="tracks.length > 1"
          type="button"
          class="ra-icon-btn"
          :disabled="currentIndex <= 0"
          :title="t('上一首')"
          :aria-label="t('上一首')"
          @click="stepTrack(-1)"
        >
          <n-icon :component="PlaySkipBack" size="20" />
        </button>
        <button type="button" class="ra-text-btn" :title="t('后退 15 秒')" :aria-label="t('后退 15 秒')" @click="seekBy(-15)">-15s</button>
        <button
          type="button"
          class="ra-play-btn"
          :title="playing ? t('暂停') : t('播放')"
          :aria-label="playing ? t('暂停') : t('播放')"
          @click="toggle"
        >
          <n-icon :component="playing ? Pause : Play" size="24" />
        </button>
        <button type="button" class="ra-text-btn" :title="t('前进 15 秒')" :aria-label="t('前进 15 秒')" @click="seekBy(15)">+15s</button>
        <button
          v-if="tracks.length > 1"
          type="button"
          class="ra-icon-btn"
          :disabled="currentIndex >= tracks.length - 1"
          :title="t('下一首')"
          :aria-label="t('下一首')"
          @click="stepTrack(1)"
        >
          <n-icon :component="PlaySkipForward" size="20" />
        </button>
      </div>

      <div class="ra-extra-btns">
        <button type="button" class="ra-icon-btn" :title="muted ? t('取消静音') : t('静音')" :aria-label="muted ? t('取消静音') : t('静音')" @click="toggleMute">
          <n-icon :component="muted ? VolumeMuteOutline : VolumeHighOutline" size="18" />
        </button>
        <n-dropdown :options="rateOptions" trigger="click" @select="(k: number) => (rate = k)">
          <button type="button" class="ra-pill" :title="t('倍速')">
            <n-icon :component="SpeedometerOutline" size="15" /> {{ rate }}x
          </button>
        </n-dropdown>
        <button
          type="button"
          class="ra-pill"
          :class="{ active: direct }"
          :aria-pressed="direct"
          :title="t('切换浏览器直连')"
          @click="toggleDirect"
        >
          {{ t('直连') }}
        </button>
        <button type="button" class="ra-icon-btn" :title="t('重新加载')" :aria-label="t('重新加载')" @click="reloadTrack">
          <n-icon :component="RefreshOutline" size="17" />
        </button>
      </div>
    </div>

    <div v-if="tracks.length > 1" class="ra-playlist">
      <button
        v-for="(tr, idx) in tracks"
        :key="`${idx}:${tr.directUrl}`"
        type="button"
        class="ra-track-chip"
        :class="{ active: idx === currentIndex }"
        @click="selectTrack(idx, true)"
      >
        {{ idx + 1 }}. {{ tr.title || t('音频 {0}', [idx + 1]) }}
      </button>
    </div>

    <audio
      ref="audioRef"
      preload="metadata"
      @loadedmetadata="onLoadedMetadata"
      @timeupdate="onTimeUpdate"
      @progress="syncBuffered"
      @play="() => { playing = true; updateMediaSessionState(mediaOwner, 'playing') }"
      @playing="buffering = false"
      @pause="() => { playing = false; updateMediaSessionState(mediaOwner, 'paused') }"
      @waiting="buffering = true"
      @canplay="buffering = false"
      @ended="onEnded"
      @error="onError"
    />
  </div>
</template>

<style scoped>
.rss-audio {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 14px 16px;
  margin: 8px 0;
  border-radius: 12px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
}

.ra-head {
  display: flex;
  align-items: center;
  gap: 12px;
}

.ra-cover {
  width: 56px;
  height: 56px;
  border-radius: 10px;
  overflow: hidden;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: color-mix(in srgb, var(--app-accent) 14%, transparent);
  color: var(--app-accent);
}

.ra-cover img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.ra-meta {
  flex: 1;
  min-width: 0;
}

.ra-title {
  font-size: 15px;
  font-weight: 600;
}

.ra-sub {
  font-size: 12.5px;
  margin-top: 2px;
}

.ra-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(208, 48, 80, 0.14);
  color: #e86b7e;
  font-size: 13px;
}

.ra-seek-wrap {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.ra-track-bg {
  position: relative;
  height: 5px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--app-text) 16%, transparent);
  overflow: hidden;
  margin-top: 12px;
  pointer-events: none;
}

.ra-track-buf {
  position: absolute;
  inset: 0 auto 0 0;
  background: color-mix(in srgb, var(--app-text) 32%, transparent);
}

.ra-track-fill {
  position: absolute;
  inset: 0 auto 0 0;
  background: var(--app-accent);
}

.ra-range {
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: 28px;
  margin: 0;
  appearance: none;
  background: transparent;
  cursor: pointer;
}

.ra-range::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  width: 14px;
  height: 14px;
  border-radius: 50%;
  background: var(--app-accent);
  border: 2px solid var(--app-surface);
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.35);
}

.ra-range::-moz-range-thumb {
  width: 14px;
  height: 14px;
  border-radius: 50%;
  background: var(--app-accent);
  border: 2px solid var(--app-surface);
}

.ra-range:focus-visible {
  outline: 2px solid var(--app-accent);
  outline-offset: 2px;
  border-radius: 4px;
}

.ra-times {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  color: var(--app-text-2);
  font-variant-numeric: tabular-nums;
  margin-top: 6px;
}

.ra-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.ra-main-btns,
.ra-extra-btns {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.ra-play-btn {
  width: 44px;
  height: 44px;
  border-radius: 50%;
  border: none;
  background: var(--app-accent);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.ra-icon-btn,
.ra-text-btn,
.ra-pill {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  min-width: 34px;
  min-height: 34px;
  padding: 0 8px;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--app-text);
  font-size: 12.5px;
  cursor: pointer;
}

.ra-pill {
  border-color: var(--app-border);
  padding: 0 10px;
}

.ra-pill.active {
  background: var(--app-accent);
  border-color: var(--app-accent);
  color: #fff;
}

.ra-icon-btn:hover,
.ra-text-btn:hover,
.ra-pill:hover {
  background: color-mix(in srgb, var(--app-text) 10%, transparent);
}

.ra-icon-btn:disabled {
  opacity: 0.35;
  cursor: default;
}

.ra-playlist {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding-top: 6px;
  border-top: 1px solid var(--app-border);
}

.ra-track-chip {
  max-width: 100%;
  padding: 5px 10px;
  border-radius: 8px;
  border: 1px solid var(--app-border);
  background: transparent;
  color: var(--app-text-2);
  font-size: 12px;
  cursor: pointer;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ra-track-chip.active {
  border-color: var(--app-accent);
  color: var(--app-accent);
  font-weight: 600;
}

@media (pointer: coarse) {
  .ra-icon-btn,
  .ra-text-btn,
  .ra-pill {
    min-height: 40px;
  }
}
</style>
