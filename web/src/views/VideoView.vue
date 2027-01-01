<script setup lang="ts">
import { goBack } from '@/utils/navigation'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NDrawer, NDrawerContent, NDropdown, NIcon, NInput, NInputNumber, NModal, NSpace, NSpin, useMessage } from 'naive-ui'
import {
  AlbumsOutline, ArrowBackOutline, ChatbubbleEllipsesOutline, ContractOutline, CopyOutline,
  ExpandOutline, ExtensionPuzzleOutline, GridOutline, ListOutline, LocateOutline, OptionsOutline,
  Pause, Play, PlayForward, PlaySkipBack, PlaySkipForward, RefreshOutline, RepeatOutline,
  ScanOutline, SpeedometerOutline, SwapVerticalOutline, TimerOutline, TvOutline,
  VolumeHighOutline, VolumeMuteOutline,
} from '@vicons/ionicons5'
import { audioApi, shelfApi } from '@/api'
import { getToken, proxyImage } from '@/api/http'
import type { Book, Chapter } from '@/api/types'
import {
  attachChapterMedia,
  attachDirectMedia,
  classifyLoadError,
  classifyMediaElementError,
  type ChapterPlayback,
  type MediaQualityLevel,
  type PlaybackError,
} from '@/utils/mediaSource'
import { parseDanmaku, type DanmakuItem } from '@/utils/mediaSubtitles'
import {
  claimMediaSession,
  releaseMediaSession,
  updateMediaSessionPosition,
  updateMediaSessionState,
} from '@/utils/mediaSession'
import { useScriptEffects } from '@/utils/effects'
import { useAuthStore } from '@/stores/auth'
import { useAudioPlayerStore } from '@/stores/audioPlayer'
import { t } from '@/i18n'

defineOptions({ name: 'VideoView' })

const route = useRoute()
const router = useRouter()
const message = useMessage()
const effects = useScriptEffects()
const auth = useAuthStore()
const audioPlayer = useAudioPlayerStore()
const isDirect = computed(() => route.name === 'watch-direct')
const directToken = computed(() => (isDirect.value ? String(route.params.token || '') : ''))
const bookId = computed(() => Number(route.params.id))

const book = ref<Book | null>(null)
const directTitle = ref('')
const directSourceName = ref('')
let directProgressKey = ''
/** 剧集（去掉分卷标题） */
const eps = ref<Chapter[]>([])
/** 当前是第几集（eps 中的下标） */
const cur = ref(0)
const loading = ref(true)
const buffering = ref(false)
const error = ref('')
const playing = ref(false)
const muted = ref(false)
const autoMuted = ref(false)
const volume = ref(1)
const position = ref(0)
const duration = ref(0)
const bufferedEnd = ref(0)
const video = ref<HTMLVideoElement | null>(null)
const mediaOwner = Symbol('video-player')
let media: ChapterPlayback | undefined
let mediaLoad: AbortController | undefined
let initLoad: AbortController | undefined
let retried = false
let pendingSeek = 0
let resumeTarget = 0
let unmounted = false
let initialized = false
let mediaReady = false
let redirecting = false
/** 锁定当前已装载的播放上下文，避免切页或卸载时 route 已变导致进度写错书籍或丢失 */
let activeMode: 'chapter' | 'direct' | null = null
let activeBookId = 0
let slideTimer: ReturnType<typeof setTimeout> | null = null
let suppressClickTimer: ReturnType<typeof setTimeout> | null = null
let episodesScrollTimer: ReturnType<typeof setTimeout> | null = null
let hideControlsTimer: ReturnType<typeof setTimeout> | null = null
let tapClickTimer: ReturnType<typeof setTimeout> | null = null
let seekHintTimer: ReturnType<typeof setTimeout> | null = null
let lastTap = { t: 0, x: 0, y: 0 }
let lastPosSync = 0
const controlsHidden = ref(false)
const seekHint = ref('')
const isPip = ref(false)

const RATE_KEY = 'legado_video_rate'
const DANMAKU_KEY = 'legado_video_danmaku'
const AUTONEXT_KEY = 'legado_video_autonext'
const FILL_KEY = 'legado_video_fill'
const VOL_KEY = 'legado_video_vol'
const DIRECT_PROGRESS_KEY = 'legado_direct_video_progress'

const rate = ref(Number(localStorage.getItem(RATE_KEY)) || 1)
const danmakuEnabled = ref(localStorage.getItem(DANMAKU_KEY) !== '0')
const autoNext = ref(localStorage.getItem(AUTONEXT_KEY) !== '0')
const fillCover = ref(localStorage.getItem(FILL_KEY) === 'cover')
const rawVol = localStorage.getItem(VOL_KEY)
if (rawVol !== null && rawVol !== '') {
  const storedVol = Number(rawVol)
  if (Number.isFinite(storedVol) && storedVol > 0 && storedVol <= 1) {
    volume.value = storedVol
  } else if (storedVol === 0) {
    try { localStorage.removeItem(VOL_KEY) } catch {}
  }
}

const qualityLevels = ref<MediaQualityLevel[]>([])
const selectedQuality = ref<number>(-1)
const qualityOptions = computed(() => [
  { label: `${t('自动')}${selectedQuality.value === -1 ? '  ✓' : ''}`, key: -1 },
  ...qualityLevels.value.map((lv) => ({
    label: `${lv.label}${selectedQuality.value === lv.index ? '  ✓' : ''}`,
    key: lv.index,
  })),
])
const qualityLabel = computed(() => {
  if (selectedQuality.value < 0) return t('画质')
  return qualityLevels.value.find((lv) => lv.index === selectedQuality.value)?.label ?? t('画质')
})

function onSelectQuality(key: number) {
  selectedQuality.value = key
  media?.setQualityLevel?.(key)
}

watch(autoNext, (v) => {
  try { localStorage.setItem(AUTONEXT_KEY, v ? '1' : '0') } catch {}
})
watch(fillCover, (v) => {
  try { localStorage.setItem(FILL_KEY, v ? 'cover' : 'contain') } catch {}
})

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

const skipStorageKey = () => `legado_video_skip_${auth.user?.id ?? 0}`
const clampSkip = (v: number | null | undefined) => {
  const n = Math.round(Number(v) || 0)
  return Math.max(0, Math.min(300, n))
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
    if (intro === 0 && outro === 0) delete map[String(id)]
    else map[String(id)] = { intro, outro, updatedAt: Date.now() }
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
      video.value?.pause()
      stopSleep()
      saveProgress()
    }
  }, 1000)
}

// ---------------- 弹幕 ----------------
const danmakuItems = ref<DanmakuItem[]>([])
const danmakuEpoch = ref(0)
const danmakuDelays = new Map<number, number>()
const runningCallback = ref(false)
const SCROLL_DM_SECONDS = 7
const STATIC_DM_SECONDS = 4
const MAX_VISIBLE_DANMAKU = 40

function resetDanmakuTiming() {
  danmakuDelays.clear()
  danmakuEpoch.value++
}

watch(danmakuEnabled, (enabled) => {
  localStorage.setItem(DANMAKU_KEY, enabled ? '1' : '0')
  if (enabled) resetDanmakuTiming()
})

interface ActiveDanmaku {
  readonly key: string
  readonly text: string
  readonly color: string
  readonly mode: DanmakuItem['mode']
  readonly style: Record<string, string>
}

const visibleDanmaku = computed<ActiveDanmaku[]>(() => {
  if (!danmakuEnabled.value || !danmakuItems.value.length) return []
  const items = danmakuItems.value
  const now = position.value
  const epoch = danmakuEpoch.value
  const minTime = now - SCROLL_DM_SECONDS
  let lo = 0
  let hi = items.length
  while (lo < hi) {
    const mid = (lo + hi) >> 1
    if (items[mid].time <= minTime) lo = mid + 1
    else hi = mid
  }
  const out: ActiveDanmaku[] = []
  for (let idx = lo; idx < items.length && out.length < MAX_VISIBLE_DANMAKU; idx++) {
    const item = items[idx]
    if (item.time > now + 0.15) break
    const dur = item.mode === 'scroll' ? SCROLL_DM_SECONDS : STATIC_DM_SECONDS
    const age = now - item.time
    if (age < -0.15 || age >= dur) continue
    let delay = danmakuDelays.get(idx)
    if (delay === undefined) {
      delay = -Math.max(0, age)
      danmakuDelays.set(idx, delay)
    }
    const style: Record<string, string> = {
      color: item.color,
      animationDelay: `${delay.toFixed(2)}s`,
    }
    if (item.mode === 'scroll') style.top = `${8 + (idx % 8) * 8}%`
    else if (item.mode === 'top') style.top = `${8 + (idx % 3) * 8}%`
    else style.bottom = `${22 + (idx % 3) * 8}%`
    out.push({ key: `${epoch}:${idx}`, text: item.text, color: item.color, mode: item.mode, style })
  }
  return out
})

async function runCustomButton() {
  const b = book.value
  const id = activeBookId || bookId.value
  if (isDirect.value || !b || !b.hasCustomButton || runningCallback.value || !Number.isFinite(id) || id <= 0) return
  runningCallback.value = true
  try {
    const r = await shelfApi.callback(id, 'clickCustomButton', episode.value?.index ?? null)
    await effects.apply(r, b.origin)
    if (!r.ok && r.message) message.error(String(r.message).split(/\n| Source context/)[0])
  } catch (e: any) {
    message.error(e.message)
  } finally {
    runningCallback.value = false
  }
}

const rateOptions = computed(() =>
  [0.5, 0.75, 1, 1.25, 1.5, 2, 3].map((r) => ({ label: `${r}x${r === rate.value ? '  ✓' : ''}`, key: r })),
)

function readDirectProgress(key: string): number {
  if (!key) return 0
  try {
    const raw = localStorage.getItem(DIRECT_PROGRESS_KEY)
    if (!raw) return 0
    const map = JSON.parse(raw) as Record<string, { pos?: number; updatedAt?: number }>
    const pos = Number(map?.[key]?.pos)
    return Number.isFinite(pos) && pos > 1 ? pos : 0
  } catch {
    return 0
  }
}

function writeDirectProgress(key: string, sec: number) {
  if (!key || !Number.isFinite(sec) || sec <= 1) return
  try {
    const raw = localStorage.getItem(DIRECT_PROGRESS_KEY)
    const map: Record<string, { pos: number; updatedAt: number }> = raw ? JSON.parse(raw) : {}
    map[key] = { pos: Math.round(sec), updatedAt: Date.now() }
    const entries = Object.entries(map).sort((a, b) => (b[1]?.updatedAt ?? 0) - (a[1]?.updatedAt ?? 0)).slice(0, 50)
    localStorage.setItem(DIRECT_PROGRESS_KEY, JSON.stringify(Object.fromEntries(entries)))
  } catch {
    /* ignore */
  }
}

const episode = computed(() => eps.value[cur.value])
const cover = computed(() => {
  if (isDirect.value) return ''
  const b = book.value
  const u = b?.customCoverUrl || b?.coverUrl
  return b && u ? proxyImage(u, { origin: b.origin, cover: true }) : ''
})

const progressPct = computed(() => (duration.value > 0 ? Math.min(100, (position.value / duration.value) * 100) : 0))
const bufferedPct = computed(() => (duration.value > 0 ? Math.min(100, (bufferedEnd.value / duration.value) * 100) : 0))

function fmt(sec: number) {
  if (!isFinite(sec) || sec < 0) sec = 0
  const s = Math.floor(sec % 60)
  const m = Math.floor(sec / 60) % 60
  const h = Math.floor(sec / 3600)
  return `${h ? `${h}:` : ''}${String(m).padStart(h ? 2 : 1, '0')}:${String(s).padStart(2, '0')}`
}

function syncBuffered() {
  const el = video.value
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

function updateMediaSession() {
  if (unmounted || !('mediaSession' in navigator)) return
  const title = isDirect.value
    ? (directTitle.value || t('视频播放'))
    : (episode.value?.title || book.value?.name || t('视频播放'))
  const album = isDirect.value ? directSourceName.value : (book.value?.name || '')
  const artist = isDirect.value ? '' : (book.value?.author || '')
  claimMediaSession(
    mediaOwner,
    new MediaMetadata({
      title,
      artist,
      album,
      artwork: cover.value ? [{ src: new URL(cover.value, location.href).href }] : [],
    }),
    {
      play: () => void play(),
      pause: () => video.value?.pause(),
      previoustrack: !isDirect.value && cur.value > 0 ? () => go(-1) : null,
      nexttrack: !isDirect.value && cur.value < eps.value.length - 1 ? () => go(1) : null,
      seekbackward: () => seekDelta(-10),
      seekforward: () => seekDelta(10),
      seekto: (d) => d.seekTime !== undefined && seekTo(d.seekTime),
    },
    playing.value ? 'playing' : 'paused',
  )
}

// ---------------- 加载 ----------------

async function initChapterMode() {
  initLoad?.abort()
  const controller = new AbortController()
  initLoad = controller
  const id = bookId.value
  activeMode = 'chapter'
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
    eps.value = c.filter((x) => !x.isVolume)
    loadSkipConfig(id)
    document.title = t('{0} - 短剧', [b.name])
    if (!eps.value.length) {
      error.value = t('没有剧集，请在详情页更新目录')
      return
    }
    const rawQ = route.query.index !== undefined ? Number(route.query.index) : null
    const q = rawQ !== null && Number.isFinite(rawQ) ? Math.trunc(rawQ) : null
    const target = q ?? b.durChapterIndex
    let i = eps.value.findIndex((e) => e.index >= target)
    if (i < 0) i = eps.value.length - 1
    const startMs = eps.value[i].index === b.durChapterIndex && (q === null || q === b.durChapterIndex) ? b.durChapterPos : 0
    loading.value = false
    await nextTick()
    if (unmounted || controller.signal.aborted) return
    await load(i, startMs)
  } catch (e: any) {
    if (!unmounted && !controller.signal.aborted) error.value = e.message
  } finally {
    if (!unmounted) loading.value = false
  }
}

async function initDirectMode(token: string) {
  initLoad?.abort()
  activeMode = 'direct'
  activeBookId = 0
  skipIntro.value = 0
  skipOutro.value = 0
  loading.value = false
  await nextTick()
  if (unmounted) return
  await loadDirect(token)
}

function resetPlayerState() {
  initLoad?.abort()
  mediaLoad?.abort()
  const prev = media
  media = undefined
  prev?.release()
  video.value?.pause()
  activeMode = null
  activeBookId = 0
  book.value = null
  eps.value = []
  cur.value = 0
  directTitle.value = ''
  directSourceName.value = ''
  directProgressKey = ''
  prefetched.clear()
  error.value = ''
  buffering.value = false
  playing.value = false
  if (autoMuted.value) {
    autoMuted.value = false
    muted.value = false
    if (video.value) video.value.muted = false
  }
  position.value = 0
  duration.value = 0
  bufferedEnd.value = 0
  pendingSeek = 0
  resumeTarget = 0
  initialized = false
  mediaReady = false
  redirecting = false
  retried = false
  outroSkipped = false
  qualityLevels.value = []
  selectedQuality.value = -1
  showEpisodes.value = false
  danmakuItems.value = []
  resetDanmakuTiming()
  stopSleep()
}

onMounted(async () => {
  window.addEventListener('keydown', onKey)
  window.addEventListener('beforeunload', onBeforeUnload)
  if (isDirect.value) await initDirectMode(directToken.value)
  else await initChapterMode()
})

watch(
  () => `${String(route.name)}:${String(route.params.id ?? '')}:${String(route.params.token ?? '')}`,
  async (nextKey, prevKey) => {
    if (!prevKey || nextKey === prevKey || unmounted) return
    if (route.name !== 'watch' && route.name !== 'watch-direct') return
    saveProgress(true)
    resetPlayerState()
    if (isDirect.value) await initDirectMode(directToken.value)
    else await initChapterMode()
  },
)

onBeforeUnmount(() => {
  saveProgress(true)
  unmounted = true
  mediaReady = false
  window.removeEventListener('keydown', onKey)
  window.removeEventListener('beforeunload', onBeforeUnload)
  cancelPress()
  stopSleep()
  if (slideTimer) clearTimeout(slideTimer)
  if (suppressClickTimer) clearTimeout(suppressClickTimer)
  if (episodesScrollTimer) clearTimeout(episodesScrollTimer)
  if (hideControlsTimer) clearTimeout(hideControlsTimer)
  if (tapClickTimer) clearTimeout(tapClickTimer)
  if (seekHintTimer) clearTimeout(seekHintTimer)
  initLoad?.abort()
  mediaLoad?.abort()
  const prev = media
  media = undefined
  prev?.release()
  video.value?.pause()
  releaseMediaSession(mediaOwner)
})

async function loadDirect(token: string, startMs?: number, refresh = false) {
  const el = video.value
  if (unmounted || !el || !token) return
  initialized = true
  mediaReady = false
  outroSkipped = false
  error.value = ''
  retried = refresh
  buffering.value = true
  duration.value = 0
  bufferedEnd.value = 0
  qualityLevels.value = []
  selectedQuality.value = -1
  danmakuItems.value = []
  resetDanmakuTiming()
  mediaLoad?.abort()
  const controller = new AbortController()
  mediaLoad = controller
  const prev = media
  media = undefined
  prev?.release()
  el.pause()
  try {
    const info = await audioApi.directPlayback(token, controller.signal)
    if (unmounted || controller.signal.aborted) return
    directTitle.value = info.title
    directSourceName.value = info.sourceName
    directProgressKey = info.progressKey
    document.title = t('{0} - 视频播放', [info.title || t('视频播放')])
    const nextResumeSec = startMs !== undefined
      ? Math.max(0, startMs / 1000)
      : refresh
        ? Math.max(resumeTarget, position.value)
        : readDirectProgress(info.progressKey)
    resumeTarget = nextResumeSec
    position.value = nextResumeSec
    pendingSeek = nextResumeSec
    updateMediaSession()
    const playback = await attachDirectMedia(el, {
      info,
      startPosition: pendingSeek,
      onFatalError: onVideoError,
      onLevelsChanged: (levels) => {
        if (!unmounted && !controller.signal.aborted) qualityLevels.value = levels
      },
      signal: controller.signal,
    })
    if (unmounted || controller.signal.aborted) return playback.release()
    media = playback
  } catch (cause) {
    if (unmounted || controller.signal.aborted) return
    buffering.value = false
    error.value = classifyLoadError(cause)
  }
}

async function load(i: number, startMs = 0, refresh = false) {
  const el = video.value
  if (unmounted || !el || !eps.value[i]) return
  const switching = initialized && i !== cur.value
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
  cur.value = i
  error.value = ''
  retried = refresh
  buffering.value = true
  resumeTarget = nextResumeSec
  position.value = nextResumeSec
  duration.value = 0
  bufferedEnd.value = 0
  pendingSeek = nextResumeSec
  qualityLevels.value = []
  selectedQuality.value = -1
  danmakuItems.value = []
  resetDanmakuTiming()
  mediaLoad?.abort()
  const controller = new AbortController()
  mediaLoad = controller
  const prev = media
  media = undefined
  prev?.release()
  el.pause()
  updateMediaSession()
  try {
    const targetBookId = activeBookId || bookId.value
    const result = await attachChapterMedia(el, {
      bookId: targetBookId,
      index: eps.value[i].index,
      refresh,
      expectedMode: 'video',
      startPosition: pendingSeek,
      onFatalError: onVideoError,
      onLevelsChanged: (levels) => {
        if (!unmounted && !controller.signal.aborted) qualityLevels.value = levels
      },
      signal: controller.signal,
    })
    if (result.redirected) {
      if (unmounted || controller.signal.aborted) return
      redirecting = true
      buffering.value = false
      const target = result.chapterType === 'audio' ? 'listen' : 'read'
      void router.replace({ name: target, params: { id: targetBookId }, query: { index: String(eps.value[i].index) } })
      return
    }
    if (unmounted || controller.signal.aborted) return result.release()
    media = result
    if (result.hasDanmaku) {
      audioApi.sub(targetBookId, eps.value[i].index, controller.signal)
        .then((sub) => {
          if (unmounted || controller.signal.aborted) return
          danmakuItems.value = sub.danmaku ? parseDanmaku(sub.danmaku) : []
          resetDanmakuTiming()
        })
        .catch(() => {
          if (!unmounted && !controller.signal.aborted) danmakuItems.value = []
        })
    } else {
      danmakuItems.value = []
    }
  } catch (cause) {
    if (unmounted || controller.signal.aborted) return
    buffering.value = false
    error.value = classifyLoadError(cause)
  }
}

function manualRefresh() {
  const resumeMs = Math.round(Math.max(position.value, resumeTarget) * 1000)
  if (isDirect.value) void loadDirect(directToken.value, resumeMs, true)
  else void load(cur.value, resumeMs, true)
}

function applyPendingSeek(el: HTMLVideoElement, allowResetAtEnd = false) {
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
  const el = video.value
  if (unmounted || !el || mediaLoad?.signal.aborted) return
  el.playbackRate = boosting.value ? boostRate() : rate.value
  if (volume.value <= 0) volume.value = 1
  el.volume = volume.value
  el.muted = muted.value
  updateOrientation()
  duration.value = Number.isFinite(el.duration) ? el.duration : 0
  applyPendingSeek(el, true)
  syncBuffered()
  mediaReady = true
  buffering.value = false
  updateMediaSession()
  updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: el.playbackRate, position: el.currentTime })
  play()
  prefetchNext()
}

const prefetched = new Set<number>()
function prefetchNext() {
  if (activeMode !== 'chapter') return
  const id = activeBookId
  const next = eps.value[cur.value + 1]
  if (!next || !Number.isFinite(id) || id <= 0 || prefetched.has(next.index)) return
  prefetched.add(next.index)
  audioApi.info(id, next.index).catch(() => prefetched.delete(next.index))
}

function onVideoError(err?: PlaybackError) {
  if (unmounted || !media || mediaLoad?.signal.aborted) return
  const el = video.value
  const ticketExpired = media.expiresAt <= Date.now()
  const currentSec = mediaReady && el && pendingSeek <= 0 && el.currentTime > 0 ? el.currentTime : 0
  const resumeSec = Math.max(currentSec, pendingSeek, position.value, resumeTarget)
  position.value = resumeSec
  resumeTarget = resumeSec
  const playbackErr = err ?? classifyMediaElementError(el, media)
  if (ticketExpired || (!retried && playbackErr.recoverable && !playbackErr.refreshed)) {
    if (isDirect.value) loadDirect(directToken.value, Math.round(resumeSec * 1000), !ticketExpired)
    else load(cur.value, Math.round(resumeSec * 1000), !ticketExpired)
    return
  }
  const prev = media
  media = undefined
  prev.release()
  buffering.value = false
  playing.value = false
  error.value = playbackErr.message
}

function onPause() {
  playing.value = false
  updateMediaSessionState(mediaOwner, 'paused')
  clearHideTimer()
  controlsHidden.value = false
  if (!unmounted && mediaReady) saveProgress()
}

function onPlay() {
  audioPlayer.pauseIfPlaying()
  playing.value = true
  updateMediaSessionState(mediaOwner, 'playing')
  scheduleHideControls()
}

function restoreAudibleVolume(el: HTMLVideoElement) {
  if (volume.value <= 0) volume.value = 1
  el.volume = volume.value
  el.muted = false
  muted.value = false
  autoMuted.value = false
}

async function play() {
  const el = video.value
  if (!el) return
  try {
    await el.play()
  } catch (e: any) {
    if (e?.name === 'NotAllowedError') {
      el.muted = true
      muted.value = true
      autoMuted.value = true
      el.play().catch(() => {})
    }
  }
}

function toggle() {
  const el = video.value
  if (!el) return
  if (muted.value || el.muted || el.volume <= 0) {
    restoreAudibleVolume(el)
    if (!el.paused) return
  }
  if (error.value) {
    manualRefresh()
    return
  }
  if (el.paused) play()
  else el.pause()
}

function toggleMute() {
  const el = video.value
  if (!el) return
  if (muted.value || el.muted || volume.value <= 0 || el.volume <= 0) {
    restoreAudibleVolume(el)
  } else {
    el.muted = true
    muted.value = true
    autoMuted.value = false
  }
}

function onVolumeInput(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  if (!Number.isFinite(v)) return
  volume.value = Math.max(0, Math.min(1, v))
  if (video.value) {
    video.value.volume = volume.value
    if (volume.value > 0 && video.value.muted) {
      video.value.muted = false
      muted.value = false
      autoMuted.value = false
    } else if (volume.value === 0) {
      video.value.muted = true
      muted.value = true
      autoMuted.value = false
    }
  }
  try {
    if (volume.value > 0) localStorage.setItem(VOL_KEY, String(volume.value))
  } catch {}
}

function onTimeUpdate() {
  const el = video.value
  if (unmounted || !mediaReady || !el) return
  if (pendingSeek > 0) {
    if (Math.abs(el.currentTime - pendingSeek) <= 2) {
      pendingSeek = 0
    } else if (el.currentTime < 2 && pendingSeek > 5) {
      applyPendingSeek(el, false)
      return
    }
  }
  if (!draggingBar.value) {
    position.value = el.currentTime
    if (el.currentTime > 0) resumeTarget = el.currentTime
  }
  if (Number.isFinite(el.duration) && el.duration && el.duration !== duration.value) duration.value = el.duration
  syncBuffered()
  if (Date.now() - lastPosSync > 2000) {
    lastPosSync = Date.now()
    updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: el.playbackRate, position: el.currentTime })
  }
  // 跳过片尾：确保总时长显著大于片头+片尾，防止短视频陷入死循环切集
  if (
    !isDirect.value &&
    skipOutro.value > 0 &&
    !outroSkipped &&
    playing.value &&
    !draggingBar.value &&
    duration.value > skipIntro.value + skipOutro.value + 5 &&
    el.currentTime >= duration.value - skipOutro.value
  ) {
    outroSkipped = true
    if (sleepMode.value === 'chapter') {
      el.pause()
      stopSleep()
      saveProgress()
    } else if (autoNext.value && cur.value < eps.value.length - 1) {
      go(1)
    }
    return
  }
  if (Date.now() - lastSave > 10_000 && playing.value) saveProgress()
}

function onDurationChange() {
  const el = video.value
  if (!unmounted && mediaReady && el) {
    duration.value = Number.isFinite(el.duration) ? el.duration : 0
    if (pendingSeek > 0) applyPendingSeek(el, false)
  }
}

function onCanPlay() {
  onBuffering(false)
  if (!unmounted && mediaReady && video.value && pendingSeek > 0) applyPendingSeek(video.value, false)
}

function onBuffering(v: boolean) {
  if (!unmounted && mediaReady) buffering.value = v
}

function onEnded() {
  playing.value = false
  updateMediaSessionState(mediaOwner, 'paused')
  if (isDirect.value) return
  if (sleepMode.value === 'chapter') {
    stopSleep()
    saveProgress()
    return
  }
  if (!autoNext.value) {
    saveProgress()
    return
  }
  if (cur.value < eps.value.length - 1) go(1)
  else message.info(t('已经是最后一集了'))
}

watch(rate, (r) => {
  if (video.value && !boosting.value) video.value.playbackRate = r
  localStorage.setItem(RATE_KEY, String(r))
  updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: r, position: position.value })
})

// ---------------- 上下滑动切换剧集 ----------------

const stage = ref<HTMLElement | null>(null)
const dragY = ref(0)
const animating = ref(false)
const sliding = ref(0)

const trackStyle = computed(() => {
  const h = winSize.value.h
  const offset = -h + dragY.value - sliding.value * h
  return {
    transform: `translate3d(0, ${offset}px, 0)`,
    transition: animating.value ? 'transform 0.28s cubic-bezier(0.2, 0.7, 0.3, 1)' : 'none',
  }
})

function go(dir: 1 | -1) {
  if (isDirect.value) return
  const next = cur.value + dir
  if (animating.value) return
  if (next < 0 || next >= eps.value.length) {
    message.info(dir > 0 ? t('已经是最后一集了') : t('已经是第一集了'))
    return snapBack()
  }
  animating.value = true
  sliding.value = dir
  dragY.value = 0
  if (slideTimer) clearTimeout(slideTimer)
  slideTimer = setTimeout(() => {
    slideTimer = null
    if (unmounted) return
    animating.value = false
    sliding.value = 0
    load(next, 0)
  }, 290)
}

function snapBack() {
  animating.value = true
  dragY.value = 0
  if (slideTimer) clearTimeout(slideTimer)
  slideTimer = setTimeout(() => {
    slideTimer = null
    if (!unmounted) animating.value = false
  }, 290)
}

let touchY = 0
let tracking = false
let touchT = 0
let touchMoved = false
function onTouchStart(e: TouchEvent) {
  if (isDirect.value || animating.value || e.touches.length !== 1) return
  touchY = e.touches[0].clientY
  tracking = true
  touchT = Date.now()
  touchMoved = false
}
function onTouchMove(e: TouchEvent) {
  if (animating.value || !tracking) return
  let dy = e.touches[0].clientY - touchY
  if (Math.abs(dy) > 8) touchMoved = true
  if ((dy > 0 && cur.value === 0) || (dy < 0 && cur.value === eps.value.length - 1)) dy /= 3
  dragY.value = dy
}
function onTouchEnd() {
  if (!tracking) return
  const dy = dragY.value
  const fast = Math.abs(dy) / Math.max(1, Date.now() - touchT) > 0.5
  tracking = false
  if (!touchMoved) return
  const h = stage.value?.clientHeight || window.innerHeight
  if (dy < -h * 0.18 || (fast && dy < -40)) go(1)
  else if (dy > h * 0.18 || (fast && dy > 40)) go(-1)
  else snapBack()
}

function onClickVideo(e: MouseEvent) {
  if (touchMoved || suppressClick) {
    touchMoved = false
    suppressClick = false
    return
  }
  if (muted.value || volume.value <= 0 || error.value) {
    toggle()
    return
  }
  const now = Date.now()
  if (now - lastTap.t < 250 && Math.hypot(e.clientX - lastTap.x, e.clientY - lastTap.y) < 52) {
    if (tapClickTimer) {
      clearTimeout(tapClickTimer)
      tapClickTimer = null
    }
    lastTap.t = 0
    const rect = (video.value || stage.value)?.getBoundingClientRect()
    const ratio = rect && rect.width > 0 ? (e.clientX - rect.left) / rect.width : 0.5
    if (ratio < 0.28) seekDelta(-10)
    else if (ratio > 0.72) seekDelta(10)
    else {
      toggle()
      if (isWideMode.value) revealControls()
    }
    return
  }
  lastTap = { t: now, x: e.clientX, y: e.clientY }
  if (tapClickTimer) clearTimeout(tapClickTimer)
  tapClickTimer = setTimeout(() => {
    tapClickTimer = null
    if (unmounted) return
    if (!isWideMode.value) {
      toggle()
    } else {
      controlsHidden.value = !controlsHidden.value
      if (!controlsHidden.value) scheduleHideControls()
      else clearHideTimer()
    }
  }, 220)
}

// ---------------- 长按倍速 ----------------

const boosting = ref(false)
let pressTimer: ReturnType<typeof setTimeout> | null = null
let pressX = 0
let pressY = 0
let suppressClick = false
const boostRate = () => (rate.value < 2 ? 2 : 3)

function onPressStart(e: PointerEvent) {
  if (e.pointerType === 'mouse' && e.button !== 0) return
  cancelPress()
  pressX = e.clientX
  pressY = e.clientY
  pressTimer = setTimeout(() => {
    pressTimer = null
    const el = video.value
    if (!el || error.value) return
    boosting.value = true
    el.playbackRate = boostRate()
    if (el.paused) play()
  }, 450)
}

function onPressMove(e: PointerEvent) {
  if (pressTimer && Math.hypot(e.clientX - pressX, e.clientY - pressY) > 10) cancelPress()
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
  if (video.value) video.value.playbackRate = rate.value
}

function cancelPress() {
  if (pressTimer) clearTimeout(pressTimer)
  pressTimer = null
}

// ---------------- 横屏视频与全屏 ----------------

const isLandscape = ref(false)
function updateOrientation() {
  const el = video.value
  if (el?.videoWidth && el.videoHeight) isLandscape.value = el.videoWidth > el.videoHeight * 1.05
}
const isFullscreen = ref(false)
const watchEl = ref<HTMLElement | null>(null)

const isIOS = /iP(hone|ad|od)/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
const pipSupported = typeof document !== 'undefined' && !!document.pictureInPictureEnabled && !isIOS
const isWideMode = computed(() => isLandscape.value || isFullscreen.value || isDirect.value)
const overlayHidden = computed(
  () => controlsHidden.value && isWideMode.value && playing.value && !buffering.value && !error.value && !showEpisodes.value && !showSkipModal.value && !draggingBar.value && !boosting.value,
)

function clearHideTimer() {
  if (hideControlsTimer) {
    clearTimeout(hideControlsTimer)
    hideControlsTimer = null
  }
}

function scheduleHideControls() {
  clearHideTimer()
  if (!isWideMode.value || !playing.value || showEpisodes.value || showSkipModal.value || draggingBar.value) return
  hideControlsTimer = setTimeout(() => {
    hideControlsTimer = null
    if (!unmounted && isWideMode.value && playing.value && !showEpisodes.value && !showSkipModal.value && !draggingBar.value) {
      controlsHidden.value = true
    }
  }, 3500)
}

function revealControls() {
  controlsHidden.value = false
  scheduleHideControls()
}

function onStagePointerMove(e: PointerEvent) {
  if (e.pointerType === 'mouse' && isWideMode.value && playing.value) revealControls()
}

watch(isWideMode, (wide) => {
  if (wide && playing.value) scheduleHideControls()
  else if (!wide) {
    clearHideTimer()
    controlsHidden.value = false
  }
})

function showSeekHint(text: string) {
  seekHint.value = text
  if (seekHintTimer) clearTimeout(seekHintTimer)
  seekHintTimer = setTimeout(() => {
    seekHintTimer = null
    seekHint.value = ''
  }, 900)
}

function seekTo(sec: number) {
  const el = video.value
  const clamped = Math.max(0, Math.min((el?.duration || duration.value || Infinity) - 0.5, sec))
  position.value = clamped
  resumeTarget = clamped
  if (mediaReady && el) {
    pendingSeek = 0
    el.currentTime = clamped
    resetDanmakuTiming()
    updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: el.playbackRate, position: clamped })
  } else {
    pendingSeek = clamped
  }
}

function seekDelta(sec: number) {
  const base = mediaReady && video.value ? video.value.currentTime : position.value
  seekTo(base + sec)
  showSeekHint(sec > 0 ? `+${sec}s` : `${sec}s`)
  if (isWideMode.value) revealControls()
}

function togglePip() {
  const el = video.value as (HTMLVideoElement & { requestPictureInPicture?: () => Promise<unknown> }) | null
  if (!el || !pipSupported) return
  if (document.pictureInPictureElement) document.exitPictureInPicture?.().catch(() => {})
  else el.requestPictureInPicture?.().catch(() => {})
}

function toggleFullscreen() {
  const el = watchEl.value
  const v = video.value as (HTMLVideoElement & { webkitEnterFullscreen?: () => void }) | null
  if (!el || !v) return
  if (document.fullscreenElement) {
    document.exitFullscreen().catch(() => {})
    return
  }
  if (isIOS && v.webkitEnterFullscreen) {
    v.webkitEnterFullscreen()
    return
  }
  if (el.requestFullscreen) {
    el.requestFullscreen()
      .then(() => {
        const orientation = screen.orientation as ScreenOrientation & { lock?: (o: string) => Promise<void> }
        if (isLandscape.value) orientation.lock?.('landscape').catch(() => {})
      })
      .catch(() => v.webkitEnterFullscreen?.())
    return
  }
  v.webkitEnterFullscreen?.()
}

const winSize = ref({ w: window.innerWidth, h: window.innerHeight })
function onWinResize() {
  winSize.value = { w: window.innerWidth, h: window.innerHeight }
}
window.addEventListener('resize', onWinResize)
onBeforeUnmount(() => window.removeEventListener('resize', onWinResize))

function onFullscreenChange() {
  isFullscreen.value = !!document.fullscreenElement
  if (!isFullscreen.value) (screen.orientation as ScreenOrientation & { unlock?: () => void }).unlock?.()
}
document.addEventListener('fullscreenchange', onFullscreenChange)
onBeforeUnmount(() => {
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
})

let wheelAcc = 0
let wheelLock = 0
function onWheel(e: WheelEvent) {
  // 横屏/宽屏/直链视频禁止滚轮误切集，仅竖屏短剧流保留滚轮切集
  if (isDirect.value || showEpisodes.value || showSkipModal.value || isWideMode.value) return
  if (Date.now() < wheelLock) return
  wheelAcc += e.deltaY
  if (Math.abs(wheelAcc) > 80) {
    go(wheelAcc > 0 ? 1 : -1)
    wheelAcc = 0
    wheelLock = Date.now() + 700
  }
}

function onKey(e: KeyboardEvent) {
  const target = e.target as HTMLElement
  if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable)) return
  if (!isDirect.value && (e.key === 'ArrowDown' || e.key === 'j')) go(1)
  else if (!isDirect.value && (e.key === 'ArrowUp' || e.key === 'k')) go(-1)
  else if (e.key === ' ') {
    e.preventDefault()
    toggle()
  } else if (e.key === 'f' || e.key === 'F') {
    toggleFullscreen()
  } else if (e.key === 'm' || e.key === 'M') {
    toggleMute()
  } else if (e.key === 'ArrowRight' && video.value) {
    seekDelta(10)
  } else if (e.key === 'ArrowLeft' && video.value) {
    seekDelta(-10)
  } else return
  e.preventDefault()
}

// ---------------- 原生可访问进度条 ----------------

const draggingBar = ref(false)
function onRangeInput(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  if (!Number.isFinite(v)) return
  draggingBar.value = true
  position.value = v
}
function onRangeChange(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  draggingBar.value = false
  if (Number.isFinite(v)) seekTo(v)
}

// ---------------- 选集（支持搜索、正/倒序、宫格/列表视图、定位当前） ----------------

const showEpisodes = ref(false)
const epFilter = ref('')
const epReverse = ref(false)
const epListView = ref(false)
const epContainer = ref<HTMLElement | null>(null)

const displayedEps = computed(() => {
  const q = epFilter.value.trim().toLowerCase()
  const base = eps.value.map((chapter, idx) => ({ chapter, idx }))
  const ordered = epReverse.value ? [...base].reverse() : base
  if (!q) return ordered
  return ordered.filter(({ chapter, idx }) => chapter.title.toLowerCase().includes(q) || String(idx + 1).includes(q))
})

function scrollToCurrentEpisode() {
  epContainer.value?.querySelector<HTMLElement>('.ep-active')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
}

watch(showEpisodes, async (v) => {
  if (!v) return
  await nextTick()
  if (unmounted) return
  if (episodesScrollTimer) clearTimeout(episodesScrollTimer)
  episodesScrollTimer = setTimeout(() => {
    episodesScrollTimer = null
    if (!unmounted) scrollToCurrentEpisode()
  }, 50)
})

function pick(i: number) {
  showEpisodes.value = false
  if (i !== cur.value) load(i, 0)
}

function epLabel(c: Chapter, i: number) {
  const m = c.title.match(/(\d+)/)
  return m && c.title.length <= 12 ? m[1] : String(i + 1)
}

// ---------------- 进度 ----------------

let lastSave = 0
function saveProgress(keepalive = false) {
  if (redirecting || !initialized || !activeMode) return
  const sec = mediaReady && video.value && pendingSeek <= 0 && video.value.currentTime > 0
    ? video.value.currentTime
    : Math.max(position.value, resumeTarget)
  if (activeMode === 'direct') {
    lastSave = Date.now()
    writeDirectProgress(directProgressKey, sec)
    return
  }
  const ep = episode.value
  const id = activeBookId
  if (!book.value || !ep || !Number.isFinite(id) || id <= 0) return
  lastSave = Date.now()
  const pos = Math.round(sec * 1000)
  if (keepalive) {
    fetch(`/api/shelf/${id}/progress`, {
      method: 'PUT',
      keepalive: true,
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${getToken()}` },
      body: JSON.stringify({ index: ep.index, pos, title: ep.title }),
    }).catch(() => {})
  } else {
    shelfApi.progress(id, ep.index, pos, ep.title).catch(() => {})
  }
}
function onBeforeUnload() {
  saveProgress(true)
}

function back() {
  if (activeMode === 'direct' || isDirect.value) goBack(router, { name: 'shelf' })
  else goBack(router, { name: 'book', params: { id: activeBookId || bookId.value } })
}
</script>

<template>
  <div ref="watchEl" class="watch" @wheel.passive="onWheel">
    <div
      ref="stage"
      class="stage"
      :class="{ wide: isLandscape }"
      @pointermove="onStagePointerMove"
      @touchstart.passive="onTouchStart"
      @touchmove.passive="onTouchMove"
      @touchend="onTouchEnd"
      @touchcancel="onTouchEnd"
    >
      <div class="track" :style="trackStyle">
        <div class="slide">
          <div v-if="eps[cur - 1]" class="poster" :style="cover ? { backgroundImage: `url(${cover})` } : {}">
            <span>{{ eps[cur - 1].title }}</span>
          </div>
        </div>
        <div class="slide">
          <video
            ref="video"
            class="video"
            :class="{ cover: fillCover }"
            playsinline
            webkit-playsinline
            preload="auto"
            :poster="cover || undefined"
            @click="onClickVideo"
            @pointerdown="onPressStart"
            @pointermove="onPressMove"
            @pointerup="onPressEnd"
            @pointercancel="onPressEnd"
            @pointerleave="onPressEnd"
            @contextmenu.prevent
            @loadedmetadata="onLoadedMetadata"
            @resize="updateOrientation"
            @loadeddata="updateOrientation"
            @timeupdate="onTimeUpdate"
            @progress="syncBuffered"
            @durationchange="onDurationChange"
            @play="onPlay"
            @playing="onBuffering(false)"
            @pause="onPause"
            @waiting="onBuffering(true)"
            @canplay="onCanPlay"
            @ended="onEnded"
            @error="onVideoError()"
            @enterpictureinpicture="isPip = true"
            @leavepictureinpicture="isPip = false"
          />
          <div v-if="visibleDanmaku.length" class="danmaku-layer" :class="{ paused: !playing || buffering }">
            <span
              v-for="dm in visibleDanmaku"
              :key="dm.key"
              class="dm-item"
              :class="dm.mode"
              :style="dm.style"
            >{{ dm.text }}</span>
          </div>
          <div v-if="!playing && !buffering && !error && !loading" class="center-play" @click="toggle">
            <n-icon :component="Play" size="64" />
          </div>
          <div v-if="buffering && !error" class="center-spin"><n-spin size="large" /></div>
          <div v-if="boosting" class="boost-tip"><n-icon :component="PlayForward" size="16" /> {{ t('{0}x 快速播放中', [boostRate()]) }}</div>
          <div v-else-if="seekHint" class="boost-tip" role="status">{{ seekHint }}</div>
          <button
            v-else-if="autoMuted && playing && !error"
            type="button"
            class="unmute-pill"
            @click.stop="toggle"
          >
            <n-icon :component="VolumeMuteOutline" size="16" aria-hidden="true" />
            <span>{{ t('已静音，点击开启声音') }}</span>
          </button>
          <div v-if="error" class="center-error" role="alert">
            <div>{{ error }}</div>
            <div class="err-actions">
              <button type="button" class="retry" @click="toggle">{{ t('点击重试') }}</button>
              <button v-if="!isDirect && cur < eps.length - 1" type="button" class="retry secondary" @click="go(1)">{{ t('下一集') }}</button>
            </div>
          </div>
        </div>
        <div class="slide">
          <div v-if="eps[cur + 1]" class="poster" :style="cover ? { backgroundImage: `url(${cover})` } : {}">
            <span>{{ eps[cur + 1].title }}</span>
          </div>
        </div>
      </div>

      <!-- 顶部 -->
      <div class="top" :class="{ hidden: overlayHidden }">
        <button type="button" class="round" :title="t('返回')" :aria-label="t('返回')" @click="back">
          <n-icon :component="ArrowBackOutline" size="22" />
        </button>
        <div class="top-right">
          <button type="button" class="round" :title="t('重新解析播放地址')" :aria-label="t('重新解析播放地址')" @click="manualRefresh">
            <n-icon :component="RefreshOutline" size="19" />
          </button>
          <button
            type="button"
            class="round"
            :class="{ active: fillCover }"
            :title="fillCover ? t('画面：铺满（点击切换适应）') : t('画面：适应（点击切换铺满）')"
            :aria-label="fillCover ? t('画面：铺满') : t('画面：适应')"
            :aria-pressed="fillCover"
            @click="fillCover = !fillCover"
          >
            <n-icon :component="ScanOutline" size="19" />
          </button>
        </div>
      </div>

      <!-- 右侧操作 -->
      <div class="actions" :class="{ hidden: overlayHidden }">
        <button v-if="!isDirect && eps.length > 1" type="button" class="act desktop-only" :disabled="cur <= 0" :title="t('上一集')" :aria-label="t('上一集')" @click="go(-1)">
          <n-icon :component="PlaySkipBack" size="24" /><span>{{ t('上一集') }}</span>
        </button>
        <button v-if="!isDirect && eps.length > 1" type="button" class="act desktop-only" :disabled="cur >= eps.length - 1" :title="t('下一集')" :aria-label="t('下一集')" @click="go(1)">
          <n-icon :component="PlaySkipForward" size="24" /><span>{{ t('下一集') }}</span>
        </button>
        <button v-if="!isDirect" type="button" class="act" :class="{ on: autoNext }" :aria-pressed="autoNext" :title="autoNext ? t('自动连播：开') : t('自动连播：关')" :aria-label="autoNext ? t('自动连播：开') : t('自动连播：关')" @click="autoNext = !autoNext">
          <n-icon :component="RepeatOutline" size="24" /><span>{{ autoNext ? t('连播开') : t('连播关') }}</span>
        </button>
        <button v-if="!isDirect" type="button" class="act" :class="{ on: skipIntro > 0 || skipOutro > 0 }" :title="t('跳过片头 / 片尾')" :aria-label="t('跳过片头 / 片尾')" @click="openSkipModal">
          <n-icon :component="OptionsOutline" size="24" />
          <span>{{ skipIntro > 0 || skipOutro > 0 ? `${skipIntro}/${skipOutro}s` : t('片头尾') }}</span>
        </button>
        <n-dropdown :options="sleepOptions" trigger="click" placement="left" @select="onSleep">
          <button type="button" class="act" :class="{ on: sleepMode !== 'off' }" :title="t('定时关闭')" :aria-label="t('定时关闭')">
            <n-icon :component="TimerOutline" size="24" /><span>{{ sleepText }}</span>
          </button>
        </n-dropdown>
        <n-dropdown v-if="qualityLevels.length > 1" :options="qualityOptions" trigger="click" placement="left" @select="onSelectQuality">
          <button type="button" class="act" :class="{ on: selectedQuality >= 0 }" :title="t('清晰度')" :aria-label="t('清晰度')">
            <n-icon :component="TvOutline" size="24" /><span>{{ qualityLabel }}</span>
          </button>
        </n-dropdown>
        <button v-if="pipSupported" type="button" class="act" :title="t('画中画')" :aria-label="t('画中画')" @click="togglePip">
          <n-icon :component="CopyOutline" size="24" /><span>{{ isPip ? t('退出') : t('画中画') }}</span>
        </button>
        <button type="button" class="act" :title="isFullscreen ? t('退出全屏') : t('全屏')" :aria-label="isFullscreen ? t('退出全屏') : t('全屏')" @click="toggleFullscreen">
          <n-icon :component="isFullscreen ? ContractOutline : ExpandOutline" size="25" /><span>{{ isFullscreen ? t('退出') : t('全屏') }}</span>
        </button>
        <button v-if="!isDirect && danmakuItems.length" type="button" class="act" :title="danmakuEnabled ? t('关闭弹幕') : t('开启弹幕')" :aria-label="danmakuEnabled ? t('关闭弹幕') : t('开启弹幕')" @click="danmakuEnabled = !danmakuEnabled">
          <n-icon :component="ChatbubbleEllipsesOutline" size="25" :style="{ opacity: danmakuEnabled ? 1 : 0.45 }" />
          <span>{{ danmakuEnabled ? t('弹幕开') : t('弹幕关') }}</span>
        </button>
        <button v-if="!isDirect && book?.hasCustomButton" type="button" class="act" :title="t('书源功能')" :aria-label="t('书源功能')" :disabled="runningCallback" @click="runCustomButton">
          <n-icon :component="ExtensionPuzzleOutline" size="25" /><span>{{ t('扩展') }}</span>
        </button>
        <button v-if="!isDirect" type="button" class="act" :title="t('选集')" :aria-label="t('选集')" @click="showEpisodes = true">
          <n-icon :component="AlbumsOutline" size="25" /><span>{{ t('选集') }}</span>
        </button>
        <n-dropdown :options="rateOptions" trigger="click" placement="left" @select="(k: number) => (rate = k)">
          <button type="button" class="act" :title="t('倍速')" :aria-label="t('倍速')">
            <n-icon :component="SpeedometerOutline" size="25" /><span>{{ rate }}x</span>
          </button>
        </n-dropdown>
      </div>

      <!-- 底部信息和控制栏 -->
      <div class="bottom" :class="{ hidden: overlayHidden }">
        <div class="name">{{ isDirect ? (directTitle || t('视频播放')) : book?.name }}</div>
        <div v-if="isDirect ? !!directSourceName : true" class="ep">
          <template v-if="isDirect">{{ directSourceName }}</template>
          <template v-else>{{ episode?.title }}<span v-if="eps.length" class="count"> {{ t('· 第 {0} 集 / 共 {1} 集', [cur + 1, eps.length]) }}</span></template>
        </div>
        <div v-if="!isDirect && (book?.customIntro || book?.intro)" class="intro">{{ book?.customIntro || book?.intro }}</div>

        <div class="seek-box" @touchstart.stop @touchmove.stop @touchend.stop>
          <div class="seek-track">
            <div class="seek-buf" :style="{ width: `${bufferedPct}%` }" />
            <div class="seek-fill" :style="{ width: `${progressPct}%` }" />
          </div>
          <input
            type="range"
            class="seek-range"
            :min="0"
            :max="Math.max(duration, 1)"
            :step="0.5"
            :value="position"
            :disabled="!duration"
            :aria-label="t('播放进度')"
            :aria-valuetext="`${fmt(position)} / ${fmt(duration)}`"
            @input="onRangeInput"
            @change="onRangeChange"
          />
        </div>

        <div class="ctl-row" @touchstart.stop @touchmove.stop @touchend.stop>
          <button type="button" class="mini-btn" :title="playing ? t('暂停') : t('播放')" :aria-label="playing ? t('暂停') : t('播放')" @click="toggle">
            <n-icon :component="playing ? Pause : Play" size="18" />
          </button>
          <button type="button" class="mini-btn text" :title="t('快退 10 秒')" :aria-label="t('快退 10 秒')" @click="seekDelta(-10)">-10s</button>
          <button type="button" class="mini-btn text" :title="t('快进 10 秒')" :aria-label="t('快进 10 秒')" @click="seekDelta(10)">+10s</button>
          <span class="time-text">{{ fmt(position) }} / {{ duration ? fmt(duration) : '--:--' }}</span>
          <div class="vol-group">
            <button type="button" class="mini-btn" :title="muted ? t('取消静音') : t('静音')" :aria-label="muted ? t('取消静音') : t('静音')" @click="toggleMute">
              <n-icon :component="muted || volume === 0 ? VolumeMuteOutline : VolumeHighOutline" size="18" />
            </button>
            <input
              type="range"
              class="vol-range desktop-only"
              min="0"
              max="1"
              step="0.05"
              :value="muted ? 0 : volume"
              :aria-label="t('音量')"
              @input="onVolumeInput"
            />
          </div>
        </div>

        <div v-if="draggingBar" class="drag-time">{{ fmt(position) }} / {{ fmt(duration) }}</div>
      </div>
    </div>

    <n-modal v-model:show="showSkipModal" preset="card" :title="t('跳过片头 / 片尾')" style="width: 360px; max-width: calc(100vw - 24px)">
      <p class="muted small" style="margin: 0 0 12px">{{ t('仅对当前剧集生效；切集时自动跳过片头，接近结尾时自动切到下一集。') }}</p>
      <div class="skip-row">
        <span>{{ t('跳过片头（秒）') }}</span>
        <n-input-number v-model:value="skipIntroDraft" :min="0" :max="300" :step="5" size="small" style="width: 120px" />
      </div>
      <div class="skip-row">
        <span>{{ t('跳过片尾（秒）') }}</span>
        <n-input-number v-model:value="skipOutroDraft" :min="0" :max="300" :step="5" size="small" style="width: 120px" />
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

    <n-drawer v-if="!isDirect" v-model:show="showEpisodes" placement="bottom" height="65%" :auto-focus="false">
      <n-drawer-content :title="t('选集 · 共 {0} 集', [eps.length])" :native-scrollbar="false">
        <div class="ep-toolbar">
          <n-input v-model:value="epFilter" size="small" :placeholder="t('搜索剧集')" clearable style="flex: 1" />
          <n-button size="small" quaternary :title="t('定位当前集')" @click="scrollToCurrentEpisode">
            <template #icon><n-icon :component="LocateOutline" /></template>
          </n-button>
          <n-button size="small" quaternary :title="epReverse ? t('切回正序') : t('切换倒序')" @click="epReverse = !epReverse">
            <template #icon><n-icon :component="SwapVerticalOutline" /></template>
            {{ epReverse ? t('倒序') : t('正序') }}
          </n-button>
          <n-button size="small" quaternary :title="epListView ? t('切换宫格视图') : t('切换列表视图')" @click="epListView = !epListView">
            <template #icon><n-icon :component="epListView ? GridOutline : ListOutline" /></template>
          </n-button>
        </div>
        <div ref="epContainer" :class="epListView ? 'ep-list' : 'ep-grid'">
          <button
            v-for="{ chapter, idx } in displayedEps"
            :key="chapter.index"
            type="button"
            :class="[epListView ? 'ep-row' : 'ep-item', { active: idx === cur, 'ep-active': idx === cur }]"
            :title="chapter.title"
            @click="pick(idx)"
          >{{ epListView ? chapter.title : epLabel(chapter, idx) }}</button>
        </div>
      </n-drawer-content>
    </n-drawer>
  </div>
</template>

<style scoped>
.watch {
  position: fixed;
  inset: 0;
  background: #000;
  color: #fff;
  overflow: hidden;
  user-select: none;
  -webkit-user-select: none;
}

.stage {
  position: relative;
  height: 100%;
  width: 100%;
  margin: 0 auto;
  overflow: hidden;
  touch-action: none;
}

.stage.wide {
  width: 100% !important;
}

.boost-tip {
  position: absolute;
  top: calc(64px + env(safe-area-inset-top));
  left: 50%;
  transform: translateX(-50%);
  padding: 6px 14px;
  border-radius: 16px;
  background: rgba(0, 0, 0, 0.55);
  font-size: 13px;
  display: flex;
  align-items: center;
  gap: 4px;
  pointer-events: none;
  white-space: nowrap;
}

.unmute-pill {
  position: absolute;
  top: calc(64px + env(safe-area-inset-top));
  left: 50%;
  transform: translateX(-50%);
  min-height: 36px;
  padding: 6px 16px;
  border-radius: 18px;
  border: 1px solid rgba(255, 255, 255, 0.28);
  background: rgba(0, 0, 0, 0.72);
  color: #fff;
  font-size: 13px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  white-space: nowrap;
  z-index: 3;
}

.unmute-pill:focus-visible {
  outline: 2px solid #fff;
  outline-offset: 2px;
}

@media (min-width: 768px) {
  .stage {
    width: min(100vw, max(56.25vh, 420px));
  }
}

.track {
  position: absolute;
  left: 0;
  right: 0;
  top: 0;
  height: 300%;
  display: flex;
  flex-direction: column;
  will-change: transform;
}

.slide {
  position: relative;
  flex: 1;
  min-height: 0;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
}

.video {
  width: 100%;
  height: 100%;
  object-fit: contain;
  background: #000;
  -webkit-touch-callout: none;
  user-select: none;
}

.video.cover {
  object-fit: cover;
}

.danmaku-layer {
  position: absolute;
  inset: 0;
  pointer-events: none;
  overflow: hidden;
  z-index: 1;
  container-type: inline-size;
}

.dm-item {
  position: absolute;
  font-size: 16px;
  font-weight: 600;
  line-height: 1.3;
  white-space: nowrap;
  text-shadow: 0 1px 3px rgba(0, 0, 0, 0.85), 0 0 2px rgba(0, 0, 0, 0.85);
  will-change: transform;
}

.dm-item.scroll {
  left: 100%;
  animation: dm-scroll 7s linear forwards;
}

.dm-item.top,
.dm-item.bottom {
  left: 50%;
  transform: translateX(-50%);
  max-width: 90%;
  overflow: hidden;
  text-overflow: ellipsis;
}

.danmaku-layer.paused .dm-item {
  animation-play-state: paused;
}

@keyframes dm-scroll {
  from { transform: translate3d(0, 0, 0); }
  to { transform: translate3d(calc(-100cqw - 100%), 0, 0); }
}

.poster {
  position: absolute;
  inset: 0;
  background: #111 center / cover no-repeat;
  display: flex;
  align-items: center;
  justify-content: center;
}

.poster::before {
  content: '';
  position: absolute;
  inset: 0;
  backdrop-filter: blur(18px) brightness(0.5);
}

.poster span {
  position: relative;
  font-size: 18px;
  font-weight: 600;
}

.center-play,
.center-spin,
.center-error {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
}

.center-play {
  opacity: 0.8;
  cursor: pointer;
}

.center-spin {
  pointer-events: none;
}

.center-error {
  padding: 0 32px;
  text-align: center;
  font-size: 14px;
}

.err-actions {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  justify-content: center;
}

.retry {
  padding: 7px 18px;
  border-radius: 18px;
  border: none;
  color: #fff;
  font-size: 13px;
  cursor: pointer;
  background: rgba(255, 255, 255, 0.22);
}

.retry.secondary {
  background: rgba(255, 255, 255, 0.12);
}

.top {
  position: absolute;
  top: calc(10px + env(safe-area-inset-top));
  left: calc(10px + env(safe-area-inset-left));
  right: calc(10px + env(safe-area-inset-right));
  display: flex;
  justify-content: space-between;
  align-items: center;
  z-index: 2;
  pointer-events: none;
  transition: opacity 0.22s ease;
}

.top-right {
  display: flex;
  gap: 8px;
}

.round {
  pointer-events: auto;
  width: 38px;
  height: 38px;
  border-radius: 50%;
  border: none;
  background: rgba(0, 0, 0, 0.42);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.round.active {
  background: var(--app-accent, #18a058);
}

.actions {
  position: absolute;
  right: calc(8px + env(safe-area-inset-right));
  bottom: 132px;
  max-height: calc(100dvh - 200px);
  overflow-y: auto;
  scrollbar-width: none;
  display: flex;
  flex-direction: column;
  gap: 12px;
  z-index: 2;
  transition: opacity 0.22s ease;
}

.actions::-webkit-scrollbar {
  display: none;
}

.act {
  border: none;
  background: none;
  color: #fff;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  font-size: 11px;
  cursor: pointer;
  text-shadow: 0 1px 3px rgba(0, 0, 0, 0.6);
  filter: drop-shadow(0 1px 2px rgba(0, 0, 0, 0.5));
}

.act.on {
  color: #7ee2b8;
}

.act:disabled {
  opacity: 0.35;
  cursor: default;
}

.bottom {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  padding: 36px calc(14px + env(safe-area-inset-right)) calc(12px + env(safe-area-inset-bottom)) calc(14px + env(safe-area-inset-left));
  background: linear-gradient(transparent, rgba(0, 0, 0, 0.72));
  z-index: 2;
  pointer-events: none;
  transition: opacity 0.22s ease;
}

.name,
.ep,
.intro {
  padding-right: 58px;
}

.top.hidden,
.actions.hidden,
.bottom.hidden {
  opacity: 0;
  pointer-events: none;
}

.bottom.hidden .seek-box,
.bottom.hidden .ctl-row {
  pointer-events: none;
}

.name {
  font-size: 16px;
  font-weight: 700;
  margin-bottom: 3px;
}

.ep {
  font-size: 13.5px;
}

.count {
  opacity: 0.75;
}

.intro {
  margin-top: 3px;
  font-size: 12px;
  opacity: 0.72;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.seek-box {
  position: relative;
  height: 26px;
  margin-top: 8px;
  display: flex;
  align-items: center;
  pointer-events: auto;
}

.seek-track {
  position: relative;
  width: 100%;
  height: 4px;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.26);
  overflow: hidden;
  pointer-events: none;
}

.seek-buf {
  position: absolute;
  inset: 0 auto 0 0;
  background: rgba(255, 255, 255, 0.45);
}

.seek-fill {
  position: absolute;
  inset: 0 auto 0 0;
  background: #fff;
}

.seek-range {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  appearance: none;
  background: transparent;
  cursor: pointer;
}

.seek-range::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  width: 13px;
  height: 13px;
  border-radius: 50%;
  background: #fff;
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.5);
}

.seek-range::-moz-range-thumb {
  width: 13px;
  height: 13px;
  border: 0;
  border-radius: 50%;
  background: #fff;
}

.ctl-row {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 2px;
  pointer-events: auto;
}

.mini-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 32px;
  min-height: 32px;
  padding: 0 6px;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: #fff;
  cursor: pointer;
}

.mini-btn.text {
  font-size: 12px;
  font-weight: 600;
}

.mini-btn:hover {
  background: rgba(255, 255, 255, 0.16);
}

.time-text {
  font-size: 12px;
  opacity: 0.88;
  font-variant-numeric: tabular-nums;
  margin-left: 4px;
}

.vol-group {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 4px;
}

.vol-range {
  width: 72px;
  accent-color: #fff;
  cursor: pointer;
}

.round:focus-visible,
.act:focus-visible,
.retry:focus-visible,
.mini-btn:focus-visible,
.seek-range:focus-visible,
.ep-item:focus-visible,
.ep-row:focus-visible {
  outline: 2px solid #fff;
  outline-offset: 2px;
}

@media (max-width: 767px), (pointer: coarse) {
  .desktop-only {
    display: none;
  }
}

@media (prefers-reduced-motion: reduce) {
  .top,
  .actions,
  .bottom {
    transition: none;
  }
}

.drag-time {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 72px;
  text-align: center;
  font-size: 20px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  text-shadow: 0 2px 6px rgba(0, 0, 0, 0.8);
}

.skip-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 0;
  font-size: 13.5px;
}

.ep-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 12px;
}

.ep-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(56px, 1fr));
  gap: 10px;
}

.ep-item {
  height: 44px;
  border-radius: 8px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  color: var(--app-text);
  cursor: pointer;
  font-size: 14px;
}

.ep-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.ep-row {
  width: 100%;
  min-height: 42px;
  padding: 8px 12px;
  border-radius: 8px;
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  color: var(--app-text);
  cursor: pointer;
  font-size: 13.5px;
  text-align: left;
}

.ep-item.active,
.ep-row.active {
  border-color: var(--app-accent);
  color: var(--app-accent);
  font-weight: 700;
}
</style>
