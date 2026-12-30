<script setup lang="ts">
import { goBack } from '@/utils/navigation'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NDrawer, NDrawerContent, NDropdown, NIcon, NInput, NInputNumber, NModal, NSlider, NSpace, NSpin, NAlert, useMessage } from 'naive-ui'
import {
  ArrowBackOutline, ListOutline, PlayCircle, PauseCircle, PlaySkipBack, PlaySkipForward, TimerOutline, SpeedometerOutline,
  MusicalNotesOutline, ExtensionPuzzleOutline, OptionsOutline,
} from '@vicons/ionicons5'
import BookCover from '@/components/BookCover.vue'
import { audioApi, shelfApi } from '@/api'
import { getToken, proxyImage } from '@/api/http'
import type { Book, Chapter } from '@/api/types'
import {
  attachChapterMedia,
  classifyLoadError,
  classifyMediaElementError,
  type ChapterPlayback,
  type PlaybackError,
} from '@/utils/mediaSource'
import { activeLyricIndex, parseLrc, type LyricLine } from '@/utils/mediaSubtitles'
import { useScriptEffects } from '@/utils/effects'
import { useAuthStore } from '@/stores/auth'
import { claimMediaSession, releaseMediaSession, updateMediaSessionState } from '@/utils/mediaSession'
import { t } from '@/i18n'

defineOptions({ name: 'AudioView' })

const route = useRoute()
const router = useRouter()
const message = useMessage()
const effects = useScriptEffects()
const auth = useAuthStore()
const bookId = computed(() => Number(route.params.id))

const book = ref<Book | null>(null)
const chapters = ref<Chapter[]>([])
const cur = ref(0)
const loading = ref(true)
const buffering = ref(false)
const error = ref('')
const playing = ref(false)
const position = ref(0)
const duration = ref(0)
/** 同步歌词（来自章节副文 / ruleContent） */
const lyrics = ref<LyricLine[]>([])
const showLyrics = ref(false)
const lyricsRef = ref<HTMLElement | null>(null)
const activeLyric = computed(() => activeLyricIndex(lyrics.value, position.value))
const runningCallback = ref(false)
/** 拖动进度条时暂停界面更新 */
const seeking = ref(false)
const audio = ref<HTMLAudioElement | null>(null)
const mediaOwner = Symbol('audio-player')
let media: ChapterPlayback | undefined
let mediaLoad: AbortController | undefined
let initLoad: AbortController | undefined
/** 本集是否已经用刷新后的地址重试过 */
let retried = false
let unmounted = false
let initialized = false
let mediaReady = false
let redirecting = false
/** 锁定当前已装载的书籍 ID，避免切页或卸载时 route.params.id 已变导致进度写错书籍 */
let activeBookId = 0

const RATE_KEY = 'legado_audio_rate'
const rate = ref(Number(localStorage.getItem(RATE_KEY)) || 1)
const rates = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3]
const rateOptions = computed(() => rates.map((r) => ({ label: `${r}x${r === rate.value ? '  ✓' : ''}`, key: r })))

// ---------------- 跳过片头 / 片尾（按书籍、按账号保存在本机） ----------------
interface SkipEntry {
  intro: number
  outro: number
  updatedAt: number
}
const skipIntro = ref(0)
const skipOutro = ref(0)
const showSkipModal = ref(false)
const skipIntroDraft = ref(0)
const skipOutroDraft = ref(0)
let outroSkipped = false

const skipStorageKey = () => `legado_audio_skip_${auth.user?.id ?? 0}`
const clampSkip = (v: number | null | undefined) => {
  const n = Math.round(Number(v) || 0)
  return Math.max(0, Math.min(180, n))
}

function loadSkipConfig(id: number) {
  skipIntro.value = 0
  skipOutro.value = 0
  if (!Number.isFinite(id) || id <= 0) return
  try {
    const raw = localStorage.getItem(skipStorageKey())
    if (!raw) return
    const map = JSON.parse(raw) as Record<string, SkipEntry>
    const item = map?.[String(id)]
    if (!item) return
    skipIntro.value = clampSkip(item.intro)
    skipOutro.value = clampSkip(item.outro)
  } catch {
    /* ignore */
  }
}

function saveSkipConfig(id: number, intro: number, outro: number) {
  if (!Number.isFinite(id) || id <= 0) return
  try {
    const raw = localStorage.getItem(skipStorageKey())
    const map: Record<string, SkipEntry> = raw ? JSON.parse(raw) : {}
    if (intro === 0 && outro === 0) {
      delete map[String(id)]
    } else {
      map[String(id)] = { intro, outro, updatedAt: Date.now() }
    }
    const entries = Object.entries(map)
      .sort((a, b) => (b[1]?.updatedAt ?? 0) - (a[1]?.updatedAt ?? 0))
      .slice(0, 200)
    localStorage.setItem(skipStorageKey(), JSON.stringify(Object.fromEntries(entries)))
  } catch {
    /* ignore */
  }
}

function openSkipModal() {
  skipIntroDraft.value = skipIntro.value
  skipOutroDraft.value = skipOutro.value
  showSkipModal.value = true
}

function applySkipModal() {
  skipIntro.value = clampSkip(skipIntroDraft.value)
  skipOutro.value = clampSkip(skipOutroDraft.value)
  saveSkipConfig(activeBookId || bookId.value, skipIntro.value, skipOutro.value)
  showSkipModal.value = false
  message.success(t('已保存跳过设置'))
}

function clearSkipModal() {
  skipIntroDraft.value = 0
  skipOutroDraft.value = 0
  skipIntro.value = 0
  skipOutro.value = 0
  saveSkipConfig(activeBookId || bookId.value, 0, 0)
  showSkipModal.value = false
  message.success(t('已清除跳过设置'))
}

const chapter = computed(() => chapters.value[cur.value])
const coverUrl = computed(() => book.value?.customCoverUrl || book.value?.coverUrl || '')

function fmt(sec: number) {
  if (!isFinite(sec) || sec < 0) sec = 0
  const s = Math.floor(sec % 60)
  const m = Math.floor(sec / 60) % 60
  const h = Math.floor(sec / 3600)
  const mm = String(m).padStart(h ? 2 : 1, '0')
  return `${h ? h + ':' : ''}${mm}:${String(s).padStart(2, '0')}`
}

// ---------------- 加载 ----------------

async function initBook() {
  initLoad?.abort()
  const controller = new AbortController()
  initLoad = controller
  const id = bookId.value
  activeBookId = id
  loading.value = true
  error.value = ''
  try {
    const [b, c] = await Promise.all([
      shelfApi.get(id, controller.signal),
      shelfApi.chapters(id, controller.signal),
    ])
    if (unmounted || controller.signal.aborted) return
    book.value = b
    chapters.value = c
    loadSkipConfig(id)
    document.title = t('{0} - 听书', [b.name])
    if (!c.length) {
      error.value = t('目录为空，请在书籍详情中更新目录')
      return
    }
    const rawQ = route.query.index !== undefined ? Number(route.query.index) : null
    const q = rawQ !== null && Number.isFinite(rawQ) ? Math.trunc(rawQ) : null
    const index = Math.min(c.length - 1, Math.max(0, q ?? b.durChapterIndex))
    // 同一集接着上次的位置（毫秒）播放
    const startMs = q === null || q === b.durChapterIndex ? b.durChapterPos : 0
    await load(index, startMs, false)
  } catch (e: any) {
    if (!unmounted && !controller.signal.aborted) error.value = e.message
  } finally {
    if (!unmounted) loading.value = false
  }
}

function resetPlayerState() {
  initLoad?.abort()
  mediaLoad?.abort()
  const prev = media
  media = undefined
  prev?.release()
  audio.value?.pause()
  activeBookId = 0
  book.value = null
  chapters.value = []
  cur.value = 0
  error.value = ''
  buffering.value = false
  playing.value = false
  position.value = 0
  duration.value = 0
  pendingSeek = 0
  resumeTarget = 0
  pendingPlay = false
  initialized = false
  mediaReady = false
  redirecting = false
  retried = false
  showToc.value = false
  lyrics.value = []
  showLyrics.value = false
  outroSkipped = false
  stopSleep()
}

onMounted(async () => {
  window.addEventListener('keydown', onKey)
  window.addEventListener('beforeunload', onBeforeUnload)
  await initBook()
})

watch(
  () => `${String(route.name)}:${String(route.params.id ?? '')}`,
  async (nextKey, prevKey) => {
    if (!prevKey || nextKey === prevKey || unmounted || route.name !== 'listen') return
    saveProgress(true)
    resetPlayerState()
    await initBook()
  },
)

onBeforeUnmount(() => {
  saveProgress(true)
  unmounted = true
  mediaReady = false
  window.removeEventListener('keydown', onKey)
  window.removeEventListener('beforeunload', onBeforeUnload)
  if (sleepTimer) clearInterval(sleepTimer)
  initLoad?.abort()
  mediaLoad?.abort()
  const prev = media
  media = undefined
  prev?.release()
  audio.value?.pause()
  releaseMediaSession(mediaOwner)
})

/** 加载第 index 集，从 startMs 开始；autoplay 为 true 时加载后自动播放 */
async function load(index: number, startMs = 0, autoplay = true, refresh = false) {
  const el = audio.value
  if (unmounted || !el || !chapters.value[index]) return
  const switching = initialized && index !== cur.value
  if (switching) saveProgress()
  initialized = true
  mediaReady = false
  outroSkipped = false
  const effectiveStartMs = startMs === 0 && !refresh && skipIntro.value > 0 ? skipIntro.value * 1000 : startMs
  const nextResumeSec = switching
    ? Math.max(0, effectiveStartMs / 1000)
    : effectiveStartMs > 0
      ? effectiveStartMs / 1000
      : refresh
        ? Math.max(resumeTarget, position.value)
        : 0
  cur.value = index
  error.value = ''
  retried = refresh
  buffering.value = true
  resumeTarget = nextResumeSec
  position.value = nextResumeSec
  duration.value = 0
  mediaLoad?.abort()
  const controller = new AbortController()
  mediaLoad = controller
  const prev = media
  media = undefined
  prev?.release()
  el.pause()
  pendingSeek = nextResumeSec
  pendingPlay = autoplay
  updateMediaSession()
  try {
    const targetBookId = activeBookId || bookId.value
    const result = await attachChapterMedia(el, {
      bookId: targetBookId,
      index,
      refresh,
      expectedMode: 'audio',
      startPosition: pendingSeek,
      onFatalError: onAudioError,
      signal: controller.signal,
    })
    if (result.redirected) {
      if (unmounted || controller.signal.aborted) return
      redirecting = true
      buffering.value = false
      const target = result.chapterType === 'video' ? 'watch' : 'read'
      void router.replace({ name: target, params: { id: targetBookId }, query: { index: String(index) } })
      return
    }
    if (unmounted || controller.signal.aborted) return result.release()
    media = result
    if (result.hasLyric) {
      audioApi.sub(targetBookId, index, controller.signal)
        .then((sub) => {
          if (unmounted || controller.signal.aborted) return
          lyrics.value = sub.lyric ? parseLrc(sub.lyric) : []
        })
        .catch(() => {
          if (!unmounted && !controller.signal.aborted) lyrics.value = []
        })
    } else {
      lyrics.value = []
    }
  } catch (cause) {
    if (unmounted || controller.signal.aborted) return
    buffering.value = false
    error.value = classifyLoadError(cause)
  }
}

let pendingSeek = 0
let resumeTarget = 0
let pendingPlay = false

function applyPendingSeek(el: HTMLAudioElement, allowResetAtEnd = false) {
  if (pendingSeek <= 0) return
  const dur = el.duration
  if (!Number.isFinite(dur) || dur <= 0) {
    if (el.readyState >= 1) {
      try {
        el.currentTime = pendingSeek
      } catch {}
      if (Math.abs(el.currentTime - pendingSeek) <= 2) pendingSeek = 0
    }
    return
  }
  if (pendingSeek < dur - 1) {
    el.currentTime = pendingSeek
    if (Math.abs(el.currentTime - pendingSeek) <= 2) pendingSeek = 0
  } else if (allowResetAtEnd && !retried) {
    pendingSeek = 0
    resumeTarget = 0
    position.value = 0
  } else {
    el.currentTime = Math.max(0, dur - 1)
  }
}

function onLoadedMetadata() {
  const el = audio.value
  if (unmounted || !el || mediaLoad?.signal.aborted) return
  el.playbackRate = rate.value
  duration.value = Number.isFinite(el.duration) ? el.duration : 0
  applyPendingSeek(el, true)
  mediaReady = true
  const shouldPlay = pendingPlay
  pendingPlay = false
  if (shouldPlay) play()
  buffering.value = false
}

function onAudioError(err?: PlaybackError) {
  if (unmounted || !media || mediaLoad?.signal.aborted) return
  const el = audio.value
  const ticketExpired = media.expiresAt <= Date.now()
  const currentSec = mediaReady && el && pendingSeek <= 0 && el.currentTime > 0 ? el.currentTime : 0
  const resumeSec = Math.max(currentSec, pendingSeek, position.value, resumeTarget)
  position.value = resumeSec
  resumeTarget = resumeSec
  const playbackErr = err ?? classifyMediaElementError(el, media)
  // 复用单次自动恢复：票据过期仅换票据，其余可恢复错误（且服务端尚未刷新过）重新向书源解析一次并保留进度。
  if (ticketExpired || (!retried && playbackErr.recoverable && !playbackErr.refreshed)) {
    load(cur.value, Math.round(resumeSec * 1000), playing.value || pendingPlay, !ticketExpired)
    return
  }
  const prev = media
  media = undefined
  prev.release()
  buffering.value = false
  playing.value = false
  error.value = playbackErr.message
}

function onPlay() {
  playing.value = true
  updateMediaSessionState(mediaOwner, 'playing')
}

function onPause() {
  playing.value = false
  updateMediaSessionState(mediaOwner, 'paused')
  if (!unmounted && mediaReady) saveProgress()
}

async function play() {
  try {
    await audio.value?.play()
  } catch (e: any) {
    // 浏览器禁止未经点击的自动播放：等用户点击播放
    if (e?.name !== 'NotAllowedError' && e?.name !== 'AbortError') error.value = e.message
  }
}

function toggle() {
  const el = audio.value
  if (!el) return
  if (error.value) return load(cur.value, Math.round(Math.max(position.value, resumeTarget) * 1000), true, true)
  if (el.paused) play()
  else el.pause()
}

function seekBy(sec: number) {
  const el = audio.value
  if (!el) return
  if (!mediaReady) {
    const nextPos = Math.max(0, position.value + sec)
    position.value = nextPos
    pendingSeek = nextPos
    resumeTarget = nextPos
    return
  }
  const nextPos = Math.max(0, Math.min((el.duration || Infinity) - 0.5, el.currentTime + sec))
  pendingSeek = 0
  el.currentTime = nextPos
  position.value = nextPos
  resumeTarget = nextPos
}

function onSeek(v: number) {
  position.value = v
  resumeTarget = v
  if (mediaReady && audio.value) {
    pendingSeek = 0
    audio.value.currentTime = v
  } else {
    pendingSeek = v
  }
}

function nextIndex(from: number, dir: 1 | -1) {
  let i = from + dir
  while (chapters.value[i]?.isVolume) i += dir
  return i >= 0 && i < chapters.value.length ? i : -1
}

function prev() {
  const i = nextIndex(cur.value, -1)
  if (i < 0) return message.info(t('已经是第一集了'))
  load(i, 0, true)
}

function next(auto = false) {
  const i = nextIndex(cur.value, 1)
  if (i < 0) {
    if (!auto) message.info(t('已经是最后一集了'))
    return
  }
  load(i, 0, true)
}

function onEnded() {
  playing.value = false
  if (sleepMode.value === 'chapter') {
    stopSleep()
    saveProgress()
    return
  }
  next(true)
}

function onTimeUpdate() {
  const el = audio.value
  if (unmounted || !mediaReady || !el) return
  if (pendingSeek > 0) {
    if (Math.abs(el.currentTime - pendingSeek) <= 2) {
      pendingSeek = 0
    } else if (el.currentTime < 2 && pendingSeek > 5) {
      applyPendingSeek(el, false)
      return
    }
  }
  if (!seeking.value) {
    position.value = el.currentTime
    if (el.currentTime > 0) resumeTarget = el.currentTime
  }
  if (Number.isFinite(el.duration) && el.duration && el.duration !== duration.value) duration.value = el.duration
  if (
    skipOutro.value > 0 &&
    !outroSkipped &&
    playing.value &&
    !seeking.value &&
    duration.value > skipIntro.value + skipOutro.value + 5 &&
    el.currentTime >= duration.value - skipOutro.value
  ) {
    outroSkipped = true
    if (sleepMode.value === 'chapter') {
      audio.value?.pause()
      stopSleep()
      saveProgress()
    } else if (nextIndex(cur.value, 1) >= 0) {
      next(true)
    }
    return
  }
  if (Date.now() - lastSave > 10_000 && playing.value) saveProgress()
}

function onDurationChange() {
  const el = audio.value
  if (!unmounted && mediaReady && el) {
    duration.value = Number.isFinite(el.duration) ? el.duration : 0
    if (pendingSeek > 0) applyPendingSeek(el, false)
  }
}

function onCanPlay() {
  onBuffering(false)
  if (!unmounted && mediaReady && audio.value && pendingSeek > 0) applyPendingSeek(audio.value, false)
}

function onBuffering(v: boolean) {
  if (!unmounted && mediaReady) buffering.value = v
}

watch(rate, (r) => {
  if (audio.value) audio.value.playbackRate = r
  localStorage.setItem(RATE_KEY, String(r))
})

watch([activeLyric, showLyrics], async ([idx, shown]) => {
  if (!shown || idx < 0) return
  await nextTick()
  lyricsRef.value?.querySelector<HTMLElement>('.lyric-line.active')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
})

async function runCustomButton() {
  const b = book.value
  const id = activeBookId || bookId.value
  if (!b || !b.hasCustomButton || runningCallback.value || !Number.isFinite(id) || id <= 0) return
  runningCallback.value = true
  try {
    const r = await shelfApi.callback(id, 'clickCustomButton', cur.value)
    await effects.apply(r, b.origin)
    if (!r.ok && r.message) message.error(String(r.message).split(/\n| Source context/)[0])
  } catch (e: any) {
    message.error(e.message)
  } finally {
    runningCallback.value = false
  }
}

// ---------------- 进度 ----------------

let lastSave = 0
function saveProgress(keepalive = false) {
  const id = activeBookId
  if (redirecting || !book.value || !chapter.value || !initialized || !Number.isFinite(id) || id <= 0) return
  lastSave = Date.now()
  const index = cur.value
  const sec = mediaReady && audio.value && pendingSeek <= 0 && audio.value.currentTime > 0
    ? audio.value.currentTime
    : Math.max(position.value, resumeTarget)
  const pos = Math.round(sec * 1000)
  const title = chapter.value.title
  if (keepalive) {
    fetch(`/api/shelf/${id}/progress`, {
      method: 'PUT',
      keepalive: true,
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${getToken()}` },
      body: JSON.stringify({ index, pos, title }),
    }).catch(() => {})
  } else {
    shelfApi.progress(id, index, pos, title).catch(() => {})
  }
}

function onBeforeUnload() {
  saveProgress(true)
}

// ---------------- 定时关闭 ----------------

const sleepMode = ref<'off' | 'timer' | 'chapter'>('off')
const sleepLeft = ref(0)
let sleepTimer: ReturnType<typeof setInterval> | null = null
const sleepOptions = [
  { label: t('不开启'), key: 'off' },
  { label: t('15 分钟'), key: 15 },
  { label: t('30 分钟'), key: 30 },
  { label: t('45 分钟'), key: 45 },
  { label: t('60 分钟'), key: 60 },
  { label: t('90 分钟'), key: 90 },
  { label: t('播完本集'), key: 'chapter' },
]
const sleepText = computed(() =>
  sleepMode.value === 'timer' ? fmt(sleepLeft.value) : sleepMode.value === 'chapter' ? t('本集结束') : t('定时'),
)

function stopSleep() {
  if (sleepTimer) clearInterval(sleepTimer)
  sleepTimer = null
  sleepMode.value = 'off'
}

function onSleep(key: string | number) {
  stopSleep()
  if (key === 'off') return
  if (key === 'chapter') {
    sleepMode.value = 'chapter'
    return
  }
  sleepMode.value = 'timer'
  sleepLeft.value = Number(key) * 60
  sleepTimer = setInterval(() => {
    if (!playing.value) return
    if (--sleepLeft.value <= 0) {
      audio.value?.pause()
      stopSleep()
      saveProgress()
    }
  }, 1000)
}

// ---------------- 目录 ----------------

const showToc = ref(false)
const tocFilter = ref('')
const tocRef = ref<HTMLElement | null>(null)
const shownChapters = computed(() => {
  const f = tocFilter.value.trim()
  return f ? chapters.value.filter((c) => c.title.includes(f)) : chapters.value
})
function scrollTocToCurrent() {
  const i = shownChapters.value.findIndex((c) => c.index === cur.value)
  if (i < 0 || !tocRef.value) return
  tocRef.value.scrollTo({ top: Math.max(0, i * 42 - tocRef.value.clientHeight / 2 + 21) })
}
function pick(c: Chapter) {
  if (c.isVolume) return
  showToc.value = false
  load(c.index, 0, true)
}
watch(tocFilter, (f) => !f.trim() && nextTick(scrollTocToCurrent))

// ---------------- 系统媒体控制（锁屏、耳机按键） ----------------

function updateMediaSession() {
  if (unmounted || !('mediaSession' in navigator) || !book.value) return
  const cover = coverUrl.value ? proxyImage(coverUrl.value, { origin: book.value.origin, cover: true }) : ''
  claimMediaSession(
    mediaOwner,
    new MediaMetadata({
      title: chapter.value?.title || book.value.name,
      artist: book.value.author,
      album: book.value.name,
      artwork: cover ? [{ src: new URL(cover, location.href).href }] : [],
    }),
    {
      play: () => play(),
      pause: () => audio.value?.pause(),
      previoustrack: () => prev(),
      nexttrack: () => next(),
      seekbackward: () => seekBy(-15),
      seekforward: () => seekBy(15),
      seekto: (d) => d.seekTime !== undefined && onSeek(d.seekTime),
    },
    playing.value ? 'playing' : 'paused',
  )
}

// ---------------- 快捷键 ----------------

function onKey(e: KeyboardEvent) {
  const t = e.target as HTMLElement
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
  if (e.key === ' ') {
    e.preventDefault()
    toggle()
  } else if (e.key === 'ArrowLeft') seekBy(-15)
  else if (e.key === 'ArrowRight') seekBy(15)
  else if (e.key === '[') prev()
  else if (e.key === ']') next()
}

function back() {
  goBack(router, { name: 'book', params: { id: activeBookId || bookId.value } })
}
</script>

<template>
  <div class="listen">
    <header class="bar">
      <n-button quaternary circle :title="t('返回')" :aria-label="t('返回')" @click="back">
        <template #icon><n-icon :component="ArrowBackOutline" /></template>
      </n-button>
      <div class="bar-title ellipsis">{{ book?.name }}</div>
      <n-button quaternary circle :title="t('目录')" :aria-label="t('目录')" :disabled="!chapters.length" @click="showToc = true">
        <template #icon><n-icon :component="ListOutline" /></template>
      </n-button>
    </header>

    <n-spin :show="loading" class="body-spin">
      <main v-if="book" class="body">
        <div v-if="showLyrics && lyrics.length" ref="lyricsRef" class="lyrics-box">
          <div
            v-for="(line, idx) in lyrics"
            :key="idx"
            class="lyric-line"
            :class="{ active: idx === activeLyric }"
            @click="onSeek(line.time)"
          >{{ line.text }}</div>
        </div>
        <book-cover
          v-else
          :url="coverUrl"
          :name="book.name"
          :author="book.author"
          :origin="book.origin"
          :width="210"
          class="cover"
          :class="{ clickable: lyrics.length > 0 }"
          @click="lyrics.length > 0 && (showLyrics = true)"
        />
        <div class="titles">
          <h1 class="ellipsis-2">{{ chapter?.title || book.name }}</h1>
          <div class="muted ellipsis">{{ book.name }}<template v-if="book.author"> · {{ book.author }}</template></div>
          <div class="muted small ellipsis">{{ t('第 {0} / {1} 集 · {2}', [cur + 1, chapters.length, book.originName]) }}</div>
        </div>

        <n-alert v-if="error" type="error" :bordered="false" class="err">
          {{ error }}
          <n-button size="tiny" style="margin-left: 8px" @click="load(cur, Math.round(Math.max(position, resumeTarget) * 1000), true, true)">{{ t('重试') }}</n-button>
        </n-alert>

        <div class="progress">
          <n-slider
            :value="position"
            :min="0"
            :max="Math.max(duration, 1)"
            :step="1"
            :tooltip="false"
            :disabled="!duration"
            @update:value="(v: number) => { seeking = true; position = v }"
            @dragend="() => { seeking = false; onSeek(position) }"
            @mouseup="() => { if (seeking) { seeking = false; onSeek(position) } }"
            @touchend="() => { if (seeking) { seeking = false; onSeek(position) } }"
          />
          <div class="times muted small">
            <span>{{ fmt(position) }}</span>
            <span v-if="buffering" class="buffering">{{ t('加载中…') }}</span>
            <span>{{ duration ? fmt(duration) : '--:--' }}</span>
          </div>
        </div>

        <div class="controls">
          <button type="button" class="ctl" :title="t('上一集 [')" :aria-label="t('上一集 [')" @click="prev"><n-icon :component="PlaySkipBack" size="26" /></button>
          <button type="button" class="ctl text" :title="t('后退 15 秒 ←')" :aria-label="t('后退 15 秒 ←')" @click="seekBy(-15)">-15s</button>
          <button type="button" class="ctl main" :title="playing ? t('暂停（空格）') : t('播放（空格）')" :aria-label="playing ? t('暂停（空格）') : t('播放（空格）')" @click="toggle">
            <n-icon :component="playing ? PauseCircle : PlayCircle" size="72" />
          </button>
          <button type="button" class="ctl text" :title="t('前进 15 秒 →')" :aria-label="t('前进 15 秒 →')" @click="seekBy(15)">+15s</button>
          <button type="button" class="ctl" :title="t('下一集 ]')" :aria-label="t('下一集 ]')" @click="next()"><n-icon :component="PlaySkipForward" size="26" /></button>
        </div>

        <div class="extras">
          <n-dropdown :options="rateOptions" trigger="click" @select="(k: number) => (rate = k)">
            <n-button quaternary size="small">
              <template #icon><n-icon :component="SpeedometerOutline" /></template>
              {{ rate }}x
            </n-button>
          </n-dropdown>
          <n-dropdown :options="sleepOptions" trigger="click" @select="onSleep">
            <n-button quaternary size="small" :type="sleepMode !== 'off' ? 'primary' : 'default'">
              <template #icon><n-icon :component="TimerOutline" /></template>
              {{ sleepText }}
            </n-button>
          </n-dropdown>
          <n-button quaternary size="small" :type="skipIntro > 0 || skipOutro > 0 ? 'primary' : 'default'" @click="openSkipModal">
            <template #icon><n-icon :component="OptionsOutline" /></template>
            {{ skipIntro > 0 || skipOutro > 0 ? t('跳过 {0}s/{1}s', [skipIntro, skipOutro]) : t('片头/尾') }}
          </n-button>
          <n-button v-if="lyrics.length" quaternary size="small" :type="showLyrics ? 'primary' : 'default'" @click="showLyrics = !showLyrics">
            <template #icon><n-icon :component="MusicalNotesOutline" /></template>
            {{ t('歌词') }}
          </n-button>
          <n-button v-if="book.hasCustomButton" quaternary size="small" :loading="runningCallback" @click="runCustomButton">
            <template #icon><n-icon :component="ExtensionPuzzleOutline" /></template>
            {{ t('书源功能') }}
          </n-button>
          <n-button quaternary size="small" @click="showToc = true">
            <template #icon><n-icon :component="ListOutline" /></template>
            {{ t('目录') }}
          </n-button>
        </div>
      </main>
    </n-spin>

    <audio
      ref="audio"
      preload="auto"
      @loadedmetadata="onLoadedMetadata"
      @durationchange="onDurationChange"
      @timeupdate="onTimeUpdate"
      @play="onPlay"
      @playing="onBuffering(false)"
      @pause="onPause"
      @waiting="onBuffering(true)"
      @canplay="onCanPlay"
      @ended="onEnded"
      @error="onAudioError()"
    />

    <n-modal v-model:show="showSkipModal" preset="card" :title="t('跳过片头 / 片尾')" style="width: 360px; max-width: calc(100vw - 24px)">
      <p class="muted small" style="margin: 0 0 12px">{{ t('仅对当前书籍生效；切换章节时自动跳过片头，接近结尾时自动切到下一集。') }}</p>
      <div class="skip-row">
        <span>{{ t('跳过片头（秒）') }}</span>
        <n-input-number v-model:value="skipIntroDraft" :min="0" :max="180" :step="5" size="small" style="width: 120px" />
      </div>
      <div class="skip-row">
        <span>{{ t('跳过片尾（秒）') }}</span>
        <n-input-number v-model:value="skipOutroDraft" :min="0" :max="180" :step="5" size="small" style="width: 120px" />
      </div>
      <template #footer>
        <n-space justify="space-between" align="center">
          <n-button size="small" quaternary :disabled="skipIntro === 0 && skipOutro === 0 && skipIntroDraft === 0 && skipOutroDraft === 0" @click="clearSkipModal">{{ t('清除') }}</n-button>
          <n-space>
            <n-button size="small" @click="showSkipModal = false">{{ t('取消') }}</n-button>
            <n-button size="small" type="primary" @click="applySkipModal">{{ t('保存') }}</n-button>
          </n-space>
        </n-space>
      </template>
    </n-modal>

    <n-drawer v-model:show="showToc" :width="360" placement="right" style="max-width: 88vw" :auto-focus="false" @after-enter="scrollTocToCurrent">
      <n-drawer-content :title="t('目录（{0} 集）', [chapters.length])" :native-scrollbar="false" body-content-style="padding: 0">
        <div class="toc-filter"><n-input v-model:value="tocFilter" size="small" :placeholder="t('搜索')" clearable /></div>
        <div ref="tocRef" class="toc">
          <div
            v-for="c in shownChapters"
            :key="c.index"
            class="toc-item ellipsis"
            :class="{ active: c.index === cur, volume: c.isVolume }"
            @click="pick(c)"
          >{{ c.title }}</div>
        </div>
      </n-drawer-content>
    </n-drawer>
  </div>
</template>

<style scoped>
.listen {
  min-height: 100vh;
  min-height: 100dvh;
  display: flex;
  flex-direction: column;
  background: var(--app-bg);
  color: var(--app-text);
}

.bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  padding: calc(8px + env(safe-area-inset-top)) calc(12px + env(safe-area-inset-right)) 8px calc(12px + env(safe-area-inset-left));
}

.bar-title {
  flex: 1;
  min-width: 0;
  font-weight: 600;
  text-align: center;
}

.body-spin {
  flex: 1;
}

.body {
  max-width: 520px;
  margin: 0 auto;
  padding: 12px 20px 32px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 18px;
}

.cover {
  margin-top: 12px;
  border-radius: 12px;
  box-shadow: 0 10px 30px rgba(0, 0, 0, 0.25);
}

.cover.clickable {
  cursor: pointer;
}

.lyrics-box {
  width: 100%;
  height: 280px;
  margin-top: 12px;
  padding: 16px 14px;
  border-radius: 12px;
  background: rgba(127, 127, 127, 0.08);
  overflow-y: auto;
  text-align: center;
  box-sizing: border-box;
}

.lyric-line {
  padding: 6px 4px;
  font-size: 14px;
  line-height: 1.6;
  color: var(--app-text-2);
  cursor: pointer;
  transition: color 0.15s, transform 0.15s;
}

.lyric-line.active {
  color: var(--app-accent);
  font-weight: 600;
  font-size: 15.5px;
}

.titles {
  width: 100%;
  text-align: center;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.titles h1 {
  margin: 0;
  font-size: 20px;
  line-height: 1.35;
}

.err {
  width: 100%;
}

.progress {
  width: 100%;
}

.times {
  display: flex;
  justify-content: space-between;
  margin-top: 2px;
}

.buffering {
  color: var(--app-text-2);
}

.controls {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
}

.ctl {
  border: none;
  background: none;
  color: inherit;
  cursor: pointer;
  padding: 6px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  -webkit-tap-highlight-color: transparent;
}

.ctl:hover {
  background: rgba(127, 127, 127, 0.12);
}

.ctl:focus-visible {
  outline: 2px solid var(--app-accent);
  outline-offset: 2px;
}

.skip-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 0;
  font-size: 13.5px;
}

.ctl.text {
  font-size: 13px;
  font-weight: 600;
  min-width: 44px;
  min-height: 44px;
}

.ctl.main {
  color: var(--app-accent);
  padding: 0;
}

.ctl.main:hover {
  background: none;
  transform: scale(1.04);
}

.extras {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  justify-content: center;
}

.small {
  font-size: 12.5px;
}

.toc-filter {
  padding: 10px 16px;
}

.toc {
  max-height: calc(100vh - 120px);
  max-height: calc(100dvh - 120px);
  overflow: auto;
}

.toc-item {
  height: 42px;
  line-height: 42px;
  padding: 0 16px;
  cursor: pointer;
  font-size: 14px;
}

.toc-item:hover {
  background: rgba(127, 127, 127, 0.1);
}

.toc-item.active {
  color: var(--app-accent);
  font-weight: 600;
}

.toc-item.volume {
  cursor: default;
  font-weight: 600;
  opacity: 0.7;
}
</style>
