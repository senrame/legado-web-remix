<script setup lang="ts">
import { goBack } from '@/utils/navigation'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NDrawer, NDrawerContent, NDropdown, NIcon, NSpin, useMessage } from 'naive-ui'
import {
  ArrowBackOutline, Play, AlbumsOutline, SpeedometerOutline, VolumeMuteOutline, ExpandOutline, ContractOutline, PlayForward,
  ChatbubbleEllipsesOutline, ExtensionPuzzleOutline, CopyOutline, PlaySkipBack, PlaySkipForward,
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
  type PlaybackError,
} from '@/utils/mediaSource'
import { parseDanmaku, type DanmakuItem } from '@/utils/mediaSubtitles'
import { useScriptEffects } from '@/utils/effects'
import { t } from '@/i18n'

defineOptions({ name: 'VideoView' })

const route = useRoute()
const router = useRouter()
const message = useMessage()
const effects = useScriptEffects()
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
const position = ref(0)
const duration = ref(0)
const video = ref<HTMLVideoElement | null>(null)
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
const controlsHidden = ref(false)
const seekHint = ref('')
const isPip = ref(false)

const RATE_KEY = 'legado_video_rate'
const DANMAKU_KEY = 'legado_video_danmaku'
const DIRECT_PROGRESS_KEY = 'legado_direct_video_progress'
const rate = ref(Number(localStorage.getItem(RATE_KEY)) || 1)
const danmakuEnabled = ref(localStorage.getItem(DANMAKU_KEY) !== '0')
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
  [0.75, 1, 1.25, 1.5, 2, 3].map((r) => ({ label: `${r}x${r === rate.value ? '  ✓' : ''}`, key: r })),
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
    // 忽略受限存储环境错误
  }
}

const episode = computed(() => eps.value[cur.value])
const cover = computed(() => {
  if (isDirect.value) return ''
  const b = book.value
  const u = b?.customCoverUrl || b?.coverUrl
  return b && u ? proxyImage(u, { origin: b.origin, cover: true }) : ''
})

function fmt(sec: number) {
  if (!isFinite(sec) || sec < 0) sec = 0
  const s = Math.floor(sec % 60)
  const m = Math.floor(sec / 60)
  return `${m}:${String(s).padStart(2, '0')}`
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
  position.value = 0
  duration.value = 0
  pendingSeek = 0
  resumeTarget = 0
  initialized = false
  mediaReady = false
  redirecting = false
  retried = false
  showEpisodes.value = false
  danmakuItems.value = []
  resetDanmakuTiming()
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
})

async function loadDirect(token: string, startMs?: number, refresh = false) {
  const el = video.value
  if (unmounted || !el || !token) return
  initialized = true
  mediaReady = false
  error.value = ''
  retried = refresh
  buffering.value = true
  duration.value = 0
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
    const playback = await attachDirectMedia(el, {
      info,
      startPosition: pendingSeek,
      onFatalError: onVideoError,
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
  const nextResumeSec = switching
    ? Math.max(0, startMs / 1000)
    : startMs > 0
      ? startMs / 1000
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
  pendingSeek = nextResumeSec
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
    const targetBookId = activeBookId || bookId.value
    const result = await attachChapterMedia(el, {
      bookId: targetBookId,
      index: eps.value[i].index,
      refresh,
      expectedMode: 'video',
      startPosition: pendingSeek,
      onFatalError: onVideoError,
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
    // 重新解析或 HLS 时长尚未完全展开时，不清零已保存的恢复进度。
    el.currentTime = Math.max(0, dur - 1)
  }
}

function onLoadedMetadata() {
  const el = video.value
  if (unmounted || !el || mediaLoad?.signal.aborted) return
  el.playbackRate = boosting.value ? boostRate() : rate.value
  updateOrientation()
  duration.value = Number.isFinite(el.duration) ? el.duration : 0
  applyPendingSeek(el, true)
  mediaReady = true
  buffering.value = false
  play()
  prefetchNext()
}

/**
 * 提前获取下一集的播放地址：有的书源（如番茄短剧）要等后台解密转码才返回地址，
 * 提前请求让后台先处理，滑到下一集时不用等待（服务器会合并同一集的重复请求）
 */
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
  // 复用单次自动恢复：票据过期仅换票据，其余可恢复错误（且服务端尚未刷新过）重新向书源解析一次并保留进度。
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
  clearHideTimer()
  controlsHidden.value = false
  if (!unmounted && mediaReady) saveProgress()
}

function onPlay() {
  playing.value = true
  scheduleHideControls()
}

async function play() {
  const el = video.value
  if (!el) return
  try {
    await el.play()
  } catch (e: any) {
    if (e?.name === 'NotAllowedError') {
      // 浏览器不允许有声自动播放：先静音播放，点一下取消静音
      el.muted = true
      muted.value = true
      el.play().catch(() => {})
    }
  }
}

function toggle() {
  const el = video.value
  if (!el) return
  if (muted.value) {
    el.muted = false
    muted.value = false
    if (!el.paused) return
  }
  if (error.value) {
    const resumeMs = Math.round(Math.max(position.value, resumeTarget) * 1000)
    if (isDirect.value) return loadDirect(directToken.value, resumeMs, true)
    return load(cur.value, resumeMs, true)
  }
  if (el.paused) play()
  else el.pause()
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
  if (isDirect.value) return
  if (cur.value < eps.value.length - 1) go(1)
  else message.info(t('已经是最后一集了'))
}

watch(rate, (r) => {
  if (video.value && !boosting.value) video.value.playbackRate = r
  localStorage.setItem(RATE_KEY, String(r))
})

// ---------------- 上下滑动切换剧集 ----------------

const stage = ref<HTMLElement | null>(null)
const dragY = ref(0)
const animating = ref(false)
/** 滑动动画：-1 上一集，1 下一集 */
const sliding = ref(0)

const trackStyle = computed(() => {
  // 播放区域的高度（播放页铺满窗口）。直接按窗口尺寸计算，不读页面元素的高度：
  // 窗口尺寸变化（转屏、iOS 浏览器工具栏伸缩）的瞬间页面还没重新排版，读到的是旧高度，画面会偏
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
  // 第一集 / 最后一集时增加阻力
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
  // 滑动、长按倍速之后浏览器仍会触发一次点击
  if (touchMoved || suppressClick) {
    touchMoved = false
    suppressClick = false
    return
  }
  // 竖屏短剧保持单击即暂停/播放；静音或报错时单击直接响应
  if (!isWideMode.value || muted.value || error.value) {
    toggle()
    return
  }
  const now = Date.now()
  if (now - lastTap.t < 260 && Math.hypot(e.clientX - lastTap.x, e.clientY - lastTap.y) < 48) {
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
      revealControls()
    }
    return
  }
  lastTap = { t: now, x: e.clientX, y: e.clientY }
  if (tapClickTimer) clearTimeout(tapClickTimer)
  tapClickTimer = setTimeout(() => {
    tapClickTimer = null
    if (unmounted) return
    controlsHidden.value = !controlsHidden.value
    if (!controlsHidden.value) scheduleHideControls()
    else clearHideTimer()
  }, 240)
}

// ---------------- 长按倍速（与抖音相同：按住 2 倍速，松开恢复） ----------------

const boosting = ref(false)
let pressTimer: ReturnType<typeof setTimeout> | null = null
let pressX = 0
let pressY = 0
let suppressClick = false
/** 长按时的倍速：平时不到 2 倍用 2 倍，已经 2 倍及以上再快一档 */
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
  // 移动了就是在滑动切集，不是长按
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

// ---------------- 横屏视频 ----------------

/** 当前视频是横屏的（宽大于高） */
const isLandscape = ref(false)
/**
 * 视频尺寸变化时重新判断。iOS Safari 播放 m3u8 时，读取到视频信息那一刻往往还不知道画面尺寸（为 0），
 * 要等到 resize 事件才有，只在 loadedmetadata 判断会认不出横屏视频
 */
function updateOrientation() {
  const el = video.value
  if (el?.videoWidth && el.videoHeight) isLandscape.value = el.videoWidth > el.videoHeight * 1.05
}
const isFullscreen = ref(false)
const watchEl = ref<HTMLElement | null>(null)

/** iPhone / iPad（iPadOS 的 Safari 会伪装成 Mac） */
const isIOS = /iP(hone|ad|od)/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
const pipSupported = typeof document !== 'undefined' && !!document.pictureInPictureEnabled && !isIOS
const isWideMode = computed(() => isLandscape.value || isFullscreen.value || isDirect.value)
const overlayHidden = computed(
  () => controlsHidden.value && isWideMode.value && playing.value && !buffering.value && !error.value && !showEpisodes.value && !draggingBar.value && !boosting.value,
)

function clearHideTimer() {
  if (hideControlsTimer) {
    clearTimeout(hideControlsTimer)
    hideControlsTimer = null
  }
}

function scheduleHideControls() {
  clearHideTimer()
  if (!isWideMode.value || !playing.value || showEpisodes.value || draggingBar.value) return
  hideControlsTimer = setTimeout(() => {
    hideControlsTimer = null
    if (!unmounted && isWideMode.value && playing.value && !showEpisodes.value && !draggingBar.value) {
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

function seekDelta(sec: number) {
  const el = video.value
  if (!el) return
  if (mediaReady) {
    pendingSeek = 0
    const next = Math.max(0, Math.min((el.duration || Infinity) - 0.5, el.currentTime + sec))
    el.currentTime = next
    position.value = next
    resumeTarget = next
    resetDanmakuTiming()
  } else {
    position.value = Math.max(0, position.value + sec)
    pendingSeek = position.value
    resumeTarget = position.value
  }
  showSeekHint(sec > 0 ? `+${sec}s` : `${sec}s`)
  if (isWideMode.value) revealControls()
}

function togglePip() {
  const el = video.value as (HTMLVideoElement & { requestPictureInPicture?: () => Promise<unknown> }) | null
  if (!el || !pipSupported) return
  if (document.pictureInPictureElement) {
    document.exitPictureInPicture?.().catch(() => {})
  } else {
    el.requestPictureInPicture?.().catch(() => {})
  }
}

function toggleFullscreen() {
  const el = watchEl.value
  const v = video.value as (HTMLVideoElement & { webkitEnterFullscreen?: () => void }) | null
  if (!el || !v) return
  if (document.fullscreenElement) {
    document.exitFullscreen().catch(() => {})
    return
  }
  // iOS：iPhone 不支持网页元素全屏、网页也隐藏不了浏览器栏，直接用系统播放器全屏
  // （横屏跟随手机的实际方向）。必须在点击时同步调用，中间不能有 await，否则会被拒绝
  if (isIOS && v.webkitEnterFullscreen) {
    v.webkitEnterFullscreen()
    return
  }
  if (el.requestFullscreen) {
    el.requestFullscreen()
      .then(() => {
        // 横屏视频全屏时转为横屏（Android Chrome 支持；不支持时忽略）
        const orientation = screen.orientation as ScreenOrientation & { lock?: (o: string) => Promise<void> }
        if (isLandscape.value) orientation.lock?.('landscape').catch(() => {})
      })
      .catch(() => v.webkitEnterFullscreen?.())
    return
  }
  v.webkitEnterFullscreen?.()
}

/** 窗口尺寸（播放区域高度按它计算） */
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
  if (isDirect.value || showEpisodes.value) return
  if (Date.now() < wheelLock) return
  wheelAcc += e.deltaY
  if (Math.abs(wheelAcc) > 60) {
    go(wheelAcc > 0 ? 1 : -1)
    wheelAcc = 0
    wheelLock = Date.now() + 700
  }
}

function onKey(e: KeyboardEvent) {
  const t = e.target as HTMLElement
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
  if (!isDirect.value && (e.key === 'ArrowDown' || e.key === 'j')) go(1)
  else if (!isDirect.value && (e.key === 'ArrowUp' || e.key === 'k')) go(-1)
  else if (e.key === ' ') {
    e.preventDefault()
    toggle()
  } else if (e.key === 'f' || e.key === 'F') {
    toggleFullscreen()
  } else if (e.key === 'm' || e.key === 'M') {
    if (video.value) {
      video.value.muted = !video.value.muted
      muted.value = video.value.muted
    }
  } else if (e.key === 'ArrowRight' && video.value) {
    seekDelta(5)
  } else if (e.key === 'ArrowLeft' && video.value) {
    seekDelta(-5)
  }
  else return
  e.preventDefault()
}

// ---------------- 进度条 ----------------

const draggingBar = ref(false)
const bar = ref<HTMLElement | null>(null)
function barRatio(e: PointerEvent) {
  const r = bar.value!.getBoundingClientRect()
  const v = (e.clientX - r.left) / r.width
  return Math.max(0, Math.min(1, v))
}
function onBarDown(e: PointerEvent) {
  if (!duration.value) return
  draggingBar.value = true
  ;(e.target as HTMLElement).setPointerCapture(e.pointerId)
  position.value = barRatio(e) * duration.value
}
function onBarMove(e: PointerEvent) {
  if (draggingBar.value) position.value = barRatio(e) * duration.value
}
function onBarUp() {
  if (!draggingBar.value) return
  draggingBar.value = false
  resumeTarget = position.value
  if (mediaReady && video.value) {
    pendingSeek = 0
    video.value.currentTime = position.value
    resetDanmakuTiming()
  } else {
    pendingSeek = position.value
  }
}

// ---------------- 选集 ----------------

const showEpisodes = ref(false)
const epGrid = ref<HTMLElement | null>(null)
/** 打开选集时滚动到当前集（放在可视区域中间） */
function scrollToCurrentEpisode() {
  epGrid.value?.querySelector<HTMLElement>('.ep-item.active')?.scrollIntoView({ block: 'center' })
}
// 内容渲染出来就滚动，不等弹出动画结束（动画事件在部分设备上不可靠）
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
        <!-- 上一集 / 下一集只显示封面，切换后加载视频 -->
        <div class="slide">
          <div v-if="eps[cur - 1]" class="poster" :style="cover ? { backgroundImage: `url(${cover})` } : {}">
            <span>{{ eps[cur - 1].title }}</span>
          </div>
        </div>
        <div class="slide">
          <video
            ref="video"
            class="video"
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
        <button type="button" class="round" :title="t('返回')" :aria-label="t('返回')" @click="back"><n-icon :component="ArrowBackOutline" size="22" /></button>
      </div>

      <!-- 右侧操作 -->
      <div class="actions" :class="{ hidden: overlayHidden }">
        <button v-if="muted" type="button" class="act" :title="t('取消静音')" :aria-label="t('取消静音')" @click="toggle">
          <n-icon :component="VolumeMuteOutline" size="28" /><span>{{ t('静音中') }}</span>
        </button>
        <button v-if="!isDirect && eps.length > 1" type="button" class="act desktop-only" :disabled="cur <= 0" :title="t('上一集')" :aria-label="t('上一集')" @click="go(-1)">
          <n-icon :component="PlaySkipBack" size="24" /><span>{{ t('上一集') }}</span>
        </button>
        <button v-if="!isDirect && eps.length > 1" type="button" class="act desktop-only" :disabled="cur >= eps.length - 1" :title="t('下一集')" :aria-label="t('下一集')" @click="go(1)">
          <n-icon :component="PlaySkipForward" size="24" /><span>{{ t('下一集') }}</span>
        </button>
        <button v-if="pipSupported" type="button" class="act" :title="t('画中画')" :aria-label="t('画中画')" @click="togglePip">
          <n-icon :component="CopyOutline" size="26" /><span>{{ isPip ? t('退出画中画') : t('画中画') }}</span>
        </button>
        <button v-if="isLandscape || isFullscreen || isDirect" type="button" class="act" :title="isFullscreen ? t('退出全屏') : t('全屏（横屏播放）')" :aria-label="isFullscreen ? t('退出全屏') : t('全屏（横屏播放）')" @click="toggleFullscreen">
          <n-icon :component="isFullscreen ? ContractOutline : ExpandOutline" size="28" /><span>{{ isFullscreen ? t('退出') : t('全屏') }}</span>
        </button>
        <button v-if="!isDirect && danmakuItems.length" type="button" class="act" :title="danmakuEnabled ? t('关闭弹幕') : t('开启弹幕')" :aria-label="danmakuEnabled ? t('关闭弹幕') : t('开启弹幕')" @click="danmakuEnabled = !danmakuEnabled">
          <n-icon :component="ChatbubbleEllipsesOutline" size="28" :style="{ opacity: danmakuEnabled ? 1 : 0.45 }" />
          <span>{{ danmakuEnabled ? t('弹幕开') : t('弹幕关') }}</span>
        </button>
        <button v-if="!isDirect && book?.hasCustomButton" type="button" class="act" :title="t('书源功能')" :aria-label="t('书源功能')" :disabled="runningCallback" @click="runCustomButton">
          <n-icon :component="ExtensionPuzzleOutline" size="28" /><span>{{ t('扩展') }}</span>
        </button>
        <button v-if="!isDirect" type="button" class="act" :title="t('选集')" :aria-label="t('选集')" @click="showEpisodes = true">
          <n-icon :component="AlbumsOutline" size="28" /><span>{{ t('选集') }}</span>
        </button>
        <n-dropdown :options="rateOptions" trigger="click" placement="left" @select="(k: number) => (rate = k)">
          <button type="button" class="act" :title="t('倍速')" :aria-label="t('倍速')">
            <n-icon :component="SpeedometerOutline" size="28" /><span>{{ rate }}x</span>
          </button>
        </n-dropdown>
      </div>

      <!-- 底部信息和进度 -->
      <div class="bottom" :class="{ hidden: overlayHidden }">
        <div class="name">{{ isDirect ? (directTitle || t('视频播放')) : book?.name }}</div>
        <div v-if="isDirect ? !!directSourceName : true" class="ep">
          <template v-if="isDirect">{{ directSourceName }}</template>
          <template v-else>{{ episode?.title }}<span v-if="eps.length" class="count"> {{ t('· 第 {0} 集 / 共 {1} 集', [cur + 1, eps.length]) }}</span></template>
        </div>
        <div v-if="!isDirect && (book?.customIntro || book?.intro)" class="intro">{{ book?.customIntro || book?.intro }}</div>
        <div v-if="duration > 0" class="time-row">
          <span>{{ fmt(position) }}</span>
          <span>{{ fmt(duration) }}</span>
        </div>
        <div
          ref="bar"
          class="bar"
          :class="{ active: draggingBar }"
          @pointerdown="onBarDown"
          @pointermove="onBarMove"
          @pointerup="onBarUp"
          @pointercancel="onBarUp"
          @touchstart.stop
          @touchmove.stop
          @touchend.stop
        >
          <div class="bar-fill" :style="{ width: duration ? `${(position / duration) * 100}%` : '0' }" />
        </div>
        <div v-if="draggingBar" class="drag-time">{{ fmt(position) }} / {{ fmt(duration) }}</div>
      </div>
    </div>

    <n-drawer v-if="!isDirect" v-model:show="showEpisodes" placement="bottom" height="60%" :auto-focus="false">
      <n-drawer-content :title="t('选集 · 共 {0} 集', [eps.length])" :native-scrollbar="false">
        <div ref="epGrid" class="ep-grid">
          <button
            v-for="(c, i) in eps"
            :key="c.index"
            class="ep-item"
            :class="{ active: i === cur }"
            :title="c.title"
            @click="pick(i)"
          >{{ epLabel(c, i) }}</button>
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

/* 竖屏短剧：宽屏上按 9:16 居中 */
.stage {
  position: relative;
  height: 100%;
  width: 100%;
  margin: 0 auto;
  overflow: hidden;
  touch-action: none;
}

/* 横屏视频：宽屏上铺满宽度 */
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
  /* 横屏视频在宽的播放区域里按比例的高度可能超过一屏：不让视频撑高滑块 */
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
  /* 长按时不弹出系统的“保存视频”菜单 */
  -webkit-touch-callout: none;
  user-select: none;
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
  from {
    transform: translate3d(0, 0, 0);
  }
  to {
    transform: translate3d(calc(-100cqw - 100%), 0, 0);
  }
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
  z-index: 2;
  transition: opacity 0.22s ease;
}

.round {
  width: 38px;
  height: 38px;
  border-radius: 50%;
  border: none;
  background: rgba(0, 0, 0, 0.35);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.actions {
  position: absolute;
  right: calc(8px + env(safe-area-inset-right));
  bottom: 150px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  z-index: 2;
  transition: opacity 0.22s ease;
}

.act {
  border: none;
  background: none;
  color: #fff;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  font-size: 12px;
  cursor: pointer;
  text-shadow: 0 1px 3px rgba(0, 0, 0, 0.6);
  filter: drop-shadow(0 1px 2px rgba(0, 0, 0, 0.5));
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
  padding: 40px calc(72px + env(safe-area-inset-right)) calc(14px + env(safe-area-inset-bottom)) calc(14px + env(safe-area-inset-left));
  background: linear-gradient(transparent, rgba(0, 0, 0, 0.55));
  z-index: 2;
  pointer-events: none;
  transition: opacity 0.22s ease;
}

.top.hidden,
.actions.hidden,
.bottom.hidden {
  opacity: 0;
  pointer-events: none;
}

.bottom.hidden .bar {
  pointer-events: none;
}

.time-row {
  display: flex;
  justify-content: space-between;
  margin: 8px -58px -6px 0;
  font-size: 11.5px;
  opacity: 0.82;
  font-variant-numeric: tabular-nums;
  text-shadow: 0 1px 2px rgba(0, 0, 0, 0.7);
}

.round:focus-visible,
.act:focus-visible,
.retry:focus-visible,
.ep-item:focus-visible {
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

.name {
  font-size: 16px;
  font-weight: 700;
  margin-bottom: 4px;
}

.ep {
  font-size: 14px;
}

.count {
  opacity: 0.75;
}

.intro {
  margin-top: 4px;
  font-size: 12.5px;
  opacity: 0.75;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.bar {
  margin: 12px -58px 0 0;
  height: 16px;
  display: flex;
  align-items: center;
  cursor: pointer;
  pointer-events: auto;
  touch-action: none;
  position: relative;
}

.bar::before {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  height: 2px;
  background: rgba(255, 255, 255, 0.25);
  border-radius: 2px;
}

.bar-fill {
  position: relative;
  height: 2px;
  background: #fff;
  border-radius: 2px;
}

.bar.active::before,
.bar.active .bar-fill {
  height: 4px;
}

.drag-time {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 60px;
  text-align: center;
  font-size: 20px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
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

.ep-item.active {
  border-color: var(--app-accent);
  color: var(--app-accent);
  font-weight: 700;
}
</style>
