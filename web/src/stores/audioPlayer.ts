import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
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
import { parseLrc, type LyricLine } from '@/utils/mediaSubtitles'
import {
  claimMediaSession,
  releaseMediaSession,
  updateMediaSessionPosition,
  updateMediaSessionState,
} from '@/utils/mediaSession'
import { onAuthLogout, useAuthStore } from '@/stores/auth'
import { t } from '@/i18n'

interface SkipEntry {
  intro: number
  outro: number
  updatedAt: number
}

const RATE_KEY = 'legado_audio_rate'
const clampSkip = (v: number | null | undefined) => Math.max(0, Math.min(180, Math.round(Number(v) || 0)))

/**
 * 全局听书播放引擎：
 * - 脱离 AudioView 生命周期常驻，用户退回书架、搜索或详情页时音频持续播放并显示悬浮迷你栏
 * - 重新进入同一本书的 AudioView 时无感接管，零卡顿、不重载
 * - 支持下一集预取、Media Session 锁屏进度条精确同步（setPositionState）、按书跳过片头/片尾、定时关闭与账号登出彻底清理
 */
export const useAudioPlayerStore = defineStore('audioPlayer', () => {
  const auth = useAuthStore()

  const book = ref<Book | null>(null)
  const chapters = ref<Chapter[]>([])
  const cur = ref(0)
  const activeBookId = ref(0)
  const loading = ref(false)
  const buffering = ref(false)
  const error = ref('')
  const playing = ref(false)
  const position = ref(0)
  const duration = ref(0)
  const bufferedEnd = ref(0)
  const lyrics = ref<LyricLine[]>([])
  const seeking = ref(false)

  const rate = ref(Number(localStorage.getItem(RATE_KEY)) || 1)
  const skipIntro = ref(0)
  const skipOutro = ref(0)
  const sleepMode = ref<'off' | 'timer' | 'chapter'>('off')
  const sleepLeft = ref(0)

  const chapter = computed(() => chapters.value[cur.value] ?? null)
  const coverUrl = computed(() => book.value?.customCoverUrl || book.value?.coverUrl || '')
  const hasActive = computed(() => !!book.value && activeBookId.value > 0)

  const mediaOwner = Symbol('global-audio-player')
  let audioEl: HTMLAudioElement | null = null
  let media: ChapterPlayback | undefined
  let mediaLoad: AbortController | undefined
  let initLoad: AbortController | undefined
  let sleepTimer: ReturnType<typeof setInterval> | null = null
  let redirectCallback: ((target: 'watch' | 'read', bookId: number, index: number) => void) | null = null
  let noticeCallback: ((msg: string) => void) | null = null

  let retried = false
  let initialized = false
  let mediaReady = false
  let redirecting = false
  let outroSkipped = false
  let pendingSeek = 0
  let resumeTarget = 0
  let pendingPlay = false
  let lastSave = 0
  let lastPosSync = 0
  const prefetched = new Set<number>()

  function ensureAudio(): HTMLAudioElement {
    if (audioEl) return audioEl
    const el = new Audio()
    el.preload = 'auto'
    el.addEventListener('loadedmetadata', onLoadedMetadata)
    el.addEventListener('durationchange', onDurationChange)
    el.addEventListener('timeupdate', onTimeUpdate)
    el.addEventListener('progress', syncBuffered)
    el.addEventListener('play', onPlay)
    el.addEventListener('playing', () => onBuffering(false))
    el.addEventListener('pause', onPause)
    el.addEventListener('waiting', () => onBuffering(true))
    el.addEventListener('canplay', onCanPlay)
    el.addEventListener('ended', onEnded)
    el.addEventListener('error', () => onAudioError())
    audioEl = el
    return el
  }

  if (typeof window !== 'undefined') {
    window.addEventListener('beforeunload', () => saveProgress(true))
  }

  const skipStorageKey = () => `legado_audio_skip_${auth.user?.id ?? 0}`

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

  function saveSkipConfig(intro: number, outro: number) {
    const id = activeBookId.value
    skipIntro.value = clampSkip(intro)
    skipOutro.value = clampSkip(outro)
    if (!Number.isFinite(id) || id <= 0) return
    try {
      const raw = localStorage.getItem(skipStorageKey())
      const map: Record<string, SkipEntry> = raw ? JSON.parse(raw) : {}
      if (skipIntro.value === 0 && skipOutro.value === 0) delete map[String(id)]
      else map[String(id)] = { intro: skipIntro.value, outro: skipOutro.value, updatedAt: Date.now() }
      const entries = Object.entries(map)
        .sort((a, b) => (b[1]?.updatedAt ?? 0) - (a[1]?.updatedAt ?? 0))
        .slice(0, 200)
      localStorage.setItem(skipStorageKey(), JSON.stringify(Object.fromEntries(entries)))
    } catch {
      /* ignore */
    }
  }

  function syncBuffered() {
    const el = audioEl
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
    if (!('mediaSession' in navigator) || !book.value) return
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
        play: () => void play(),
        pause: () => audioEl?.pause(),
        previoustrack: () => prev(),
        nexttrack: () => next(),
        seekbackward: () => seekBy(-15),
        seekforward: () => seekBy(15),
        seekto: (d) => d.seekTime !== undefined && seekTo(d.seekTime),
      },
      playing.value ? 'playing' : 'paused',
    )
  }

  function setHandlers(opts: {
    onRedirect?: (target: 'watch' | 'read', bookId: number, index: number) => void
    onNotice?: (msg: string) => void
  } | null) {
    redirectCallback = opts?.onRedirect ?? null
    noticeCallback = opts?.onNotice ?? null
  }

  async function openBook(targetBookId: number, queryIndex: number | null = null) {
    // 已在播放同一本书：无感接管，不打断音频
    if (activeBookId.value === targetBookId && book.value && chapters.value.length && !error.value) {
      if (queryIndex !== null && queryIndex !== cur.value && chapters.value[queryIndex]) {
        await load(queryIndex, 0, true)
      }
      return
    }
    if (activeBookId.value > 0) saveProgress(true)
    stopAndReset()

    const controller = new AbortController()
    initLoad = controller
    activeBookId.value = targetBookId
    loading.value = true
    error.value = ''
    try {
      const [b, c] = await Promise.all([
        shelfApi.get(targetBookId, controller.signal),
        shelfApi.chapters(targetBookId, controller.signal),
      ])
      if (controller.signal.aborted) return
      book.value = b
      chapters.value = c
      loadSkipConfig(targetBookId)
      if (!c.length) {
        error.value = t('目录为空，请在书籍详情中更新目录')
        return
      }
      const index = Math.min(c.length - 1, Math.max(0, queryIndex ?? b.durChapterIndex))
      const startMs = queryIndex === null || queryIndex === b.durChapterIndex ? b.durChapterPos : 0
      await load(index, startMs, false)
    } catch (e: any) {
      if (!controller.signal.aborted) error.value = e?.message || t('加载失败')
    } finally {
      if (initLoad === controller) loading.value = false
    }
  }

  function prefetchNext() {
    const id = activeBookId.value
    const nextIdx = nextIndex(cur.value, 1)
    if (nextIdx < 0 || !Number.isFinite(id) || id <= 0 || prefetched.has(nextIdx)) return
    prefetched.add(nextIdx)
    audioApi.info(id, nextIdx).catch(() => prefetched.delete(nextIdx))
  }

  async function load(index: number, startMs = 0, autoplay = true, refresh = false) {
    const el = ensureAudio()
    if (!chapters.value[index]) return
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
    bufferedEnd.value = 0
    mediaLoad?.abort()
    const controller = new AbortController()
    mediaLoad = controller
    const prevMedia = media
    media = undefined
    prevMedia?.release()
    el.pause()
    pendingSeek = nextResumeSec
    pendingPlay = autoplay
    updateMediaSession()
    try {
      const targetId = activeBookId.value
      const result = await attachChapterMedia(el, {
        bookId: targetId,
        index,
        refresh,
        expectedMode: 'audio',
        startPosition: pendingSeek,
        onFatalError: onAudioError,
        signal: controller.signal,
      })
      if (result.redirected) {
        if (controller.signal.aborted) return
        redirecting = true
        buffering.value = false
        const target = result.chapterType === 'video' ? 'watch' : 'read'
        stopAndReset()
        redirectCallback?.(target, targetId, index)
        return
      }
      if (controller.signal.aborted) return result.release()
      media = result
      if (result.hasLyric) {
        audioApi.sub(targetId, index, controller.signal)
          .then((sub) => {
            if (controller.signal.aborted) return
            lyrics.value = sub.lyric ? parseLrc(sub.lyric) : []
          })
          .catch(() => {
            if (!controller.signal.aborted) lyrics.value = []
          })
      } else {
        lyrics.value = []
      }
    } catch (cause) {
      if (controller.signal.aborted) return
      buffering.value = false
      error.value = classifyLoadError(cause)
    }
  }

  function applyPendingSeek(el: HTMLAudioElement, allowResetAtEnd = false) {
    if (pendingSeek <= 0) return
    const dur = el.duration
    if (!Number.isFinite(dur) || dur <= 0) {
      if (el.readyState >= 1) {
        try { el.currentTime = pendingSeek } catch {}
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
    const el = audioEl
    if (!el || mediaLoad?.signal.aborted) return
    el.playbackRate = rate.value
    duration.value = Number.isFinite(el.duration) ? el.duration : 0
    applyPendingSeek(el, true)
    syncBuffered()
    mediaReady = true
    updateMediaSession()
    updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: rate.value, position: el.currentTime })
    const shouldPlay = pendingPlay
    pendingPlay = false
    if (shouldPlay) void play()
    buffering.value = false
    prefetchNext()
  }

  function onAudioError(err?: PlaybackError) {
    if (!media || mediaLoad?.signal.aborted) return
    const el = audioEl
    const ticketExpired = media.expiresAt <= Date.now()
    const currentSec = mediaReady && el && pendingSeek <= 0 && el.currentTime > 0 ? el.currentTime : 0
    const resumeSec = Math.max(currentSec, pendingSeek, position.value, resumeTarget)
    position.value = resumeSec
    resumeTarget = resumeSec
    const playbackErr = err ?? classifyMediaElementError(el, media)
    if (ticketExpired || (!retried && playbackErr.recoverable && !playbackErr.refreshed)) {
      void load(cur.value, Math.round(resumeSec * 1000), playing.value || pendingPlay, !ticketExpired)
      return
    }
    const prevMedia = media
    media = undefined
    prevMedia.release()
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
    if (mediaReady) saveProgress()
  }

  async function play() {
    const el = ensureAudio()
    if (!mediaReady && buffering.value) {
      pendingPlay = true
      return
    }
    try {
      await el.play()
    } catch (e: any) {
      if (e?.name !== 'NotAllowedError' && e?.name !== 'AbortError') error.value = e?.message || t('播放失败')
    }
  }

  function pauseIfPlaying() {
    pendingPlay = false
    if (audioEl && !audioEl.paused) {
      audioEl.pause()
    }
  }

  function toggle() {
    const el = ensureAudio()
    if (error.value) {
      void refreshCurrent()
      return
    }
    if (!mediaReady && buffering.value) {
      pendingPlay = !pendingPlay
      return
    }
    if (el.paused) void play()
    else el.pause()
  }

  function refreshCurrent() {
    return load(cur.value, Math.round(Math.max(position.value, resumeTarget) * 1000), true, true)
  }

  function seekBy(sec: number) {
    const el = audioEl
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
    updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: rate.value, position: nextPos })
  }

  function seekTo(v: number) {
    const clamped = Math.max(0, Math.min(duration.value || Infinity, v))
    position.value = clamped
    resumeTarget = clamped
    if (mediaReady && audioEl) {
      pendingSeek = 0
      audioEl.currentTime = clamped
      updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: rate.value, position: clamped })
    } else {
      pendingSeek = clamped
    }
  }

  function nextIndex(from: number, dir: 1 | -1) {
    let i = from + dir
    while (chapters.value[i]?.isVolume) i += dir
    return i >= 0 && i < chapters.value.length ? i : -1
  }

  function prev() {
    const i = nextIndex(cur.value, -1)
    if (i < 0) {
      noticeCallback?.(t('已经是第一集了'))
      return
    }
    void load(i, 0, true)
  }

  function next(auto = false) {
    const i = nextIndex(cur.value, 1)
    if (i < 0) {
      if (!auto) noticeCallback?.(t('已经是最后一集了'))
      return
    }
    void load(i, 0, true)
  }

  function onEnded() {
    playing.value = false
    updateMediaSessionState(mediaOwner, 'paused')
    if (sleepMode.value === 'chapter') {
      stopSleep()
      saveProgress()
      return
    }
    next(true)
  }

  function onTimeUpdate() {
    const el = audioEl
    if (!mediaReady || !el) return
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
    syncBuffered()
    if (Date.now() - lastPosSync > 2000) {
      lastPosSync = Date.now()
      updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: rate.value, position: el.currentTime })
    }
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
        audioEl?.pause()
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
    const el = audioEl
    if (mediaReady && el) {
      duration.value = Number.isFinite(el.duration) ? el.duration : 0
      if (pendingSeek > 0) applyPendingSeek(el, false)
    }
  }

  function onCanPlay() {
    onBuffering(false)
    if (mediaReady && audioEl && pendingSeek > 0) applyPendingSeek(audioEl, false)
  }

  function onBuffering(v: boolean) {
    if (mediaReady) buffering.value = v
  }

  function saveProgress(keepalive = false) {
    const id = activeBookId.value
    if (redirecting || !book.value || !chapter.value || !initialized || !Number.isFinite(id) || id <= 0) return
    lastSave = Date.now()
    const index = cur.value
    const sec = mediaReady && audioEl && pendingSeek <= 0 && audioEl.currentTime > 0
      ? audioEl.currentTime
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

  function stopSleep() {
    if (sleepTimer) clearInterval(sleepTimer)
    sleepTimer = null
    sleepMode.value = 'off'
    sleepLeft.value = 0
  }

  function setSleep(key: string | number) {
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
        audioEl?.pause()
        stopSleep()
        saveProgress()
      }
    }, 1000)
  }

  function stopAndReset() {
    saveProgress(true)
    initLoad?.abort()
    mediaLoad?.abort()
    const prevMedia = media
    media = undefined
    prevMedia?.release()
    audioEl?.pause()
    stopSleep()
    prefetched.clear()
    activeBookId.value = 0
    book.value = null
    chapters.value = []
    cur.value = 0
    loading.value = false
    buffering.value = false
    error.value = ''
    playing.value = false
    position.value = 0
    duration.value = 0
    bufferedEnd.value = 0
    lyrics.value = []
    seeking.value = false
    pendingSeek = 0
    resumeTarget = 0
    pendingPlay = false
    initialized = false
    mediaReady = false
    redirecting = false
    retried = false
    outroSkipped = false
    releaseMediaSession(mediaOwner)
  }

  watch(rate, (r) => {
    if (audioEl) audioEl.playbackRate = r
    try { localStorage.setItem(RATE_KEY, String(r)) } catch {}
    updateMediaSessionPosition(mediaOwner, { duration: duration.value, playbackRate: r, position: position.value })
  })

  onAuthLogout(() => {
    // 切换/退出账号时立刻停止音频并清空状态，杜绝跨账号残留
    initLoad?.abort()
    mediaLoad?.abort()
    const prevMedia = media
    media = undefined
    prevMedia?.release()
    audioEl?.pause()
    stopSleep()
    prefetched.clear()
    activeBookId.value = 0
    book.value = null
    chapters.value = []
    cur.value = 0
    loading.value = false
    buffering.value = false
    error.value = ''
    playing.value = false
    position.value = 0
    duration.value = 0
    bufferedEnd.value = 0
    lyrics.value = []
    initialized = false
    mediaReady = false
    releaseMediaSession(mediaOwner)
  })

  return {
    book,
    chapters,
    cur,
    activeBookId,
    chapter,
    coverUrl,
    hasActive,
    loading,
    buffering,
    error,
    playing,
    position,
    duration,
    bufferedEnd,
    lyrics,
    seeking,
    rate,
    skipIntro,
    skipOutro,
    sleepMode,
    sleepLeft,
    setHandlers,
    openBook,
    load,
    play,
    pauseIfPlaying,
    toggle,
    refreshCurrent,
    seekBy,
    seekTo,
    prev,
    next,
    saveProgress,
    saveSkipConfig,
    setSleep,
    stopSleep,
    stopAndReset,
  }
})
