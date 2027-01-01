import type { ErrorData, HlsConfig } from 'hls.js'
import { audioApi, type ChapterMediaType, type DirectVideoPlaybackInfo, type MediaStreamType } from '@/api'
import { t } from '@/i18n'

export type PlaybackErrorKind = 'expired' | 'timeout' | 'empty' | 'format' | 'segment' | 'network'

export interface PlaybackError {
  readonly kind: PlaybackErrorKind
  readonly message: string
  readonly status?: number
  readonly refreshed?: boolean
  readonly recoverable: boolean
}

export interface MediaQualityLevel {
  readonly index: number
  readonly height: number
  readonly bitrate: number
  readonly label: string
}

interface ChapterMediaOptions {
  readonly bookId: number
  readonly index: number
  readonly refresh: boolean
  readonly expectedMode?: 'video' | 'audio'
  readonly startPosition?: number
  readonly onFatalError: (error: PlaybackError) => void
  readonly onLevelsChanged?: (levels: MediaQualityLevel[]) => void
  readonly signal: AbortSignal
}

export interface ChapterPlayback {
  readonly release: () => void
  readonly expiresAt: number
  readonly hls: boolean
  readonly streamType: MediaStreamType
  readonly chapterType?: ChapterMediaType
  readonly hasLyric?: boolean
  readonly hasDanmaku?: boolean
  readonly setQualityLevel?: (levelIndex: number) => void
}

export type ChapterAttachResult =
  | { readonly redirected: true; readonly chapterType: ChapterMediaType }
  | ({ readonly redirected?: false } & ChapterPlayback)

export interface DirectPlayback extends ChapterPlayback {
  readonly title: string
  readonly sourceName: string
  readonly progressKey: string
}

interface DirectMediaOptions {
  readonly info: DirectVideoPlaybackInfo
  readonly startPosition?: number
  readonly onFatalError: (error: PlaybackError) => void
  readonly onLevelsChanged?: (levels: MediaQualityLevel[]) => void
  readonly signal: AbortSignal
}

interface MediaOptions {
  readonly hls: boolean
  readonly streamType?: MediaStreamType
  readonly startPosition?: number
  readonly disableManifestRetry?: boolean
  readonly onFatalError: (error: PlaybackError) => void
  readonly onLevelsChanged?: (levels: MediaQualityLevel[]) => void
  readonly onQualityControl?: (setLevel: (levelIndex: number) => void) => void
  readonly onReady?: () => void
  readonly signal?: AbortSignal
}

function parseServerErrorText(text?: string): string | undefined {
  if (!text) return undefined
  try {
    const parsed = JSON.parse(text)
    if (typeof parsed?.error === 'string' && parsed.error.trim()) return parsed.error.trim()
  } catch {
    // 非 JSON 上游响应正文忽略
  }
  return undefined
}

function readServerErrorText(data: Pick<ErrorData, 'response' | 'networkDetails'>): string | undefined {
  const candidates: string[] = []
  if (typeof data.response?.text === 'string') candidates.push(data.response.text)
  const respData = (data.response as { data?: unknown } | undefined)?.data
  if (typeof respData === 'string') candidates.push(respData)
  const net = data.networkDetails
  if (net && typeof net === 'object') {
    try {
      const xhr = net as XMLHttpRequest
      if ((!xhr.responseType || xhr.responseType === 'text') && typeof xhr.responseText === 'string') {
        candidates.push(xhr.responseText)
      } else if (xhr.response instanceof ArrayBuffer && xhr.response.byteLength > 0 && xhr.response.byteLength <= 16_384) {
        candidates.push(new TextDecoder().decode(xhr.response))
      }
    } catch {
      // 忽略受限或非文本响应读取异常
    }
  }
  for (const text of candidates) {
    const msg = parseServerErrorText(text)
    if (msg) return msg
  }
  return undefined
}

function readHeader(networkDetails: unknown, name: string): string | null {
  if (!networkDetails || typeof networkDetails !== 'object') return null
  if ('getResponseHeader' in networkDetails && typeof networkDetails.getResponseHeader === 'function') {
    try {
      return (networkDetails as XMLHttpRequest).getResponseHeader(name)
    } catch {
      return null
    }
  }
  if ('headers' in networkDetails && networkDetails.headers && typeof (networkDetails as Response).headers.get === 'function') {
    return (networkDetails as Response).headers.get(name)
  }
  return null
}

const SEGMENT_ERROR_DETAILS = new Set([
  'fragLoadError',
  'fragLoadTimeOut',
  'keyLoadError',
  'keyLoadTimeOut',
])

const TIMEOUT_ERROR_DETAILS = new Set([
  'manifestLoadTimeOut',
  'levelLoadTimeOut',
  'audioTrackLoadTimeOut',
])

const FORMAT_ERROR_DETAILS = new Set([
  'manifestParsingError',
  'levelParsingError',
  'fragParsingError',
  'manifestIncompatibleCodecsError',
  'bufferAddCodecError',
  'bufferIncompatibleCodecsError',
])

const NON_RECOVERABLE_FORMAT_DETAILS = new Set([
  'manifestIncompatibleCodecsError',
  'bufferAddCodecError',
  'bufferIncompatibleCodecsError',
])

export function classifyHlsFatalError(data: Pick<ErrorData, 'type' | 'details' | 'response' | 'networkDetails'>): PlaybackError {
  const details = String(data.details || '')
  const status = typeof data.response?.code === 'number' && data.response.code > 0 ? data.response.code : undefined
  const serverMsg = readServerErrorText(data)
  const refreshed = readHeader(data.networkDetails, 'X-Media-Refreshed') === '1'

  if (serverMsg && /内容为空|正文为空|Content is empty/i.test(serverMsg)) {
    return { kind: 'empty', message: serverMsg, status, refreshed, recoverable: false }
  }

  if (SEGMENT_ERROR_DETAILS.has(details)) {
    if (details.endsWith('TimeOut') || status === 504) {
      return { kind: 'timeout', message: serverMsg || t('媒体分片加载超时，请重试'), status, refreshed, recoverable: true }
    }
    if (status === 401 || status === 403 || status === 410) {
      return { kind: 'expired', message: serverMsg || t('播放地址或媒体分片已过期'), status, refreshed, recoverable: true }
    }
    return { kind: 'segment', message: serverMsg || t('媒体分片加载失败，请重试'), status, refreshed, recoverable: true }
  }

  if (TIMEOUT_ERROR_DETAILS.has(details) || status === 504) {
    return { kind: 'timeout', message: serverMsg || t('上游响应超时，请稍后重试'), status, refreshed, recoverable: !refreshed }
  }

  if (status === 401 || status === 403 || status === 410) {
    return { kind: 'expired', message: serverMsg || t('播放地址已过期，请重新加载'), status, refreshed, recoverable: !refreshed }
  }

  if (status === 400) {
    return {
      kind: 'format',
      message: serverMsg || t('媒体格式识别或解析失败'),
      status,
      refreshed,
      recoverable: false,
    }
  }

  if (FORMAT_ERROR_DETAILS.has(details) || (data.type === 'mediaError' && (!status || status < 400))) {
    const unrecoverable = NON_RECOVERABLE_FORMAT_DETAILS.has(details)
    return {
      kind: 'format',
      message: serverMsg || t('媒体格式识别或解析失败'),
      status,
      refreshed,
      recoverable: !unrecoverable && !refreshed,
    }
  }

  return {
    kind: 'network',
    message: serverMsg || (status ? t('媒体加载失败（HTTP {0}）', [status]) : t('媒体加载失败，请检查书源或网络')),
    status,
    refreshed,
    recoverable: !refreshed,
  }
}

export function classifyMediaElementError(el: HTMLMediaElement | null, playback?: Pick<ChapterPlayback, 'expiresAt'>): PlaybackError {
  if (playback && playback.expiresAt <= Date.now()) {
    return { kind: 'expired', message: t('播放地址已过期，请重新加载'), recoverable: true }
  }
  const code = el?.error?.code
  if (code === 3) {
    return { kind: 'format', message: t('媒体解码失败，格式可能不受支持'), recoverable: false }
  }
  if (code === 4) {
    return { kind: 'format', message: t('媒体格式识别失败或地址已失效'), recoverable: true }
  }
  if (code === 2) {
    return { kind: 'network', message: t('媒体加载中断，请重试'), recoverable: true }
  }
  return { kind: 'network', message: t('媒体加载失败，请检查书源或网络'), recoverable: true }
}

export function classifyDashError(event: unknown): PlaybackError {
  const err = (event as { error?: unknown } | null)?.error
  if (typeof err === 'string') {
    if (err === 'capability' || err === 'mediasource') {
      return { kind: 'format', message: t('当前浏览器不支持播放 DASH 媒体流'), recoverable: false }
    }
    if (err === 'manifestError') {
      return { kind: 'format', message: t('DASH 播放清单解析失败'), recoverable: true }
    }
    if (err === 'download') {
      const req = (event as { event?: { request?: XMLHttpRequest } } | null)?.event?.request
      const status = typeof req?.status === 'number' && req.status > 0 ? req.status : undefined
      if (status === 401 || status === 403 || status === 410) {
        return { kind: 'expired', message: t('播放地址已过期，请重新加载'), status, recoverable: true }
      }
      if (status === 504) {
        return { kind: 'timeout', message: t('上游响应超时，请稍后重试'), status, recoverable: true }
      }
      return {
        kind: 'network',
        message: status ? t('媒体加载失败（HTTP {0}）', [status]) : t('媒体加载失败，请检查书源或网络'),
        status,
        recoverable: true,
      }
    }
  }
  if (err && typeof err === 'object') {
    const rec = err as {
      code?: unknown
      message?: unknown
      data?: { response?: { status?: number; statusText?: string }; request?: { status?: number } }
    }
    const code = typeof rec.code === 'number' ? rec.code : undefined
    const status =
      typeof rec.data?.response?.status === 'number' && rec.data.response.status > 0
        ? rec.data.response.status
        : typeof rec.data?.request?.status === 'number' && rec.data.request.status > 0
          ? rec.data.request.status
          : undefined
    if (code === 23 || code === 24 || code === 34 || code === 35) {
      return { kind: 'format', message: t('当前浏览器不支持播放 DASH 媒体流'), status, recoverable: false }
    }
    if (code === 10 || code === 31 || code === 32) {
      return { kind: 'format', message: t('DASH 播放清单解析失败'), status, recoverable: true }
    }
    if (code === 17 || code === 27 || code === 28) {
      if (status === 401 || status === 403 || status === 410) {
        return { kind: 'expired', message: t('播放地址或媒体分片已过期'), status, recoverable: true }
      }
      if (status === 504) {
        return { kind: 'timeout', message: t('媒体分片加载超时，请重试'), status, recoverable: true }
      }
      return { kind: 'segment', message: t('媒体分片加载失败，请重试'), status, recoverable: true }
    }
    if (status === 401 || status === 403 || status === 410) {
      return { kind: 'expired', message: t('播放地址已过期，请重新加载'), status, recoverable: true }
    }
    if (status === 504) {
      return { kind: 'timeout', message: t('上游响应超时，请稍后重试'), status, recoverable: true }
    }
  }
  return { kind: 'network', message: t('媒体加载失败，请检查书源或网络'), recoverable: true }
}

export function classifyMpegtsError(errorType: string, errorDetail: string, info?: unknown): PlaybackError {
  const rec = info && typeof info === 'object' ? (info as { code?: unknown; msg?: unknown }) : undefined
  const status = typeof rec?.code === 'number' && rec.code >= 400 ? rec.code : undefined
  if (status === 401 || status === 403 || status === 410) {
    return { kind: 'expired', message: t('播放地址已过期，请重新加载'), status, recoverable: true }
  }
  if (status === 504 || /Timeout/i.test(errorDetail)) {
    return { kind: 'timeout', message: t('上游响应超时，请稍后重试'), status, recoverable: true }
  }
  if (/MediaError/i.test(errorType)) {
    const unrecoverable = /Unsupported/i.test(errorDetail)
    return {
      kind: 'format',
      message: unrecoverable ? t('当前浏览器不支持播放该流媒体格式') : t('媒体格式识别或解析失败'),
      status,
      recoverable: !unrecoverable,
    }
  }
  return {
    kind: 'network',
    message: status ? t('媒体加载失败（HTTP {0}）', [status]) : t('媒体加载失败，请检查书源或网络'),
    status,
    recoverable: true,
  }
}

export function classifyLoadError(cause: unknown): string {
  if (!(cause instanceof Error) || !cause.message.trim()) return t('执行失败')
  return cause.message
}

/**
 * 给 audio / video 元素加载章节的媒体（经服务器转发）。
 * 按 streamType 按需加载 hls.js / dashjs / mpegts.js；返回释放资源的函数；
 * 混合型书源的当前章节为其他形态时返回 redirected，交由调用方切换对应阅读/播放页。
 */
export async function attachChapterMedia(
  el: HTMLMediaElement,
  { bookId, index, refresh, expectedMode, startPosition, onFatalError, onLevelsChanged, signal }: ChapterMediaOptions,
): Promise<ChapterAttachResult> {
  const info = await audioApi.playback(bookId, index, refresh, signal)
  if (
    info.chapterType === 'text' ||
    info.chapterType === 'image' ||
    (expectedMode && info.chapterType && info.chapterType !== expectedMode)
  ) {
    return { redirected: true, chapterType: info.chapterType }
  }
  if (!info.src || !info.expiresIn) {
    throw new Error(t('媒体加载失败，请检查书源或网络'))
  }
  const streamType: MediaStreamType = info.streamType ?? (info.hls ? 'hls' : 'direct')
  const expiresAt = Date.now() + info.expiresIn * 1000
  let setQualityLevel: ((levelIndex: number) => void) | undefined
  const release = await attachMedia(el, info.src, {
    hls: streamType === 'hls',
    streamType,
    startPosition,
    disableManifestRetry: true,
    onFatalError,
    onLevelsChanged,
    onQualityControl: (fn) => { setQualityLevel = fn },
    signal,
  })
  return {
    release,
    expiresAt,
    hls: streamType === 'hls',
    streamType,
    chapterType: info.chapterType,
    hasLyric: info.hasLyric,
    hasDanmaku: info.hasDanmaku,
    setQualityLevel,
  }
}

/** 给 video 元素加载 java.openVideoPlayer 触发的站内直链视频。 */
export async function attachDirectMedia(
  el: HTMLMediaElement,
  { info, startPosition, onFatalError, onLevelsChanged, signal }: DirectMediaOptions,
): Promise<DirectPlayback> {
  const streamType: MediaStreamType = info.streamType ?? (info.hls ? 'hls' : 'direct')
  const expiresAt = Date.now() + info.expiresIn * 1000
  let setQualityLevel: ((levelIndex: number) => void) | undefined
  const release = await attachMedia(el, info.src, {
    hls: streamType === 'hls',
    streamType,
    startPosition,
    disableManifestRetry: true,
    onFatalError,
    onLevelsChanged,
    onQualityControl: (fn) => { setQualityLevel = fn },
    signal,
  })
  return {
    release,
    expiresAt,
    hls: streamType === 'hls',
    streamType,
    title: info.title,
    sourceName: info.sourceName,
    progressKey: info.progressKey,
    setQualityLevel,
  }
}

export async function attachMedia(
  el: HTMLMediaElement,
  src: string,
  { hls: hlsStream, streamType, startPosition, disableManifestRetry, onFatalError, onLevelsChanged, onQualityControl, onReady, signal }: MediaOptions,
): Promise<() => void> {
  signal?.throwIfAborted()
  const resolvedType: MediaStreamType = streamType ?? (hlsStream ? 'hls' : 'direct')
  if (resolvedType === 'hls') {
    // 优先使用 hls.js（含支持原生 HLS 的桌面 Safari / 新版 Chromium），保留服务端错误详情、起播位置与分片容错；
    // 仅在不支持 MSE（如 iOS Safari）时回退到原生 <video> HLS。
    const { default: Hls } = await import('hls.js')
    signal?.throwIfAborted()
    if (Hls.isSupported()) {
      const config: Partial<HlsConfig> = {}
      if (startPosition && startPosition > 0) config.startPosition = startPosition
      if (disableManifestRetry) {
        // 章节清单请求已由服务端 openMedia 负责单次刷新，避免 hls.js 叠加重复重试。
        config.manifestLoadPolicy = {
          default: {
            maxTimeToFirstByteMs: 15_000,
            maxLoadTimeMs: 30_000,
            timeoutRetry: null,
            errorRetry: null,
          },
        }
      }
      const hls = new Hls(config)
      let reported = false
      let mediaRecoveries = 0
      let lastMediaRecoveryAt = 0
      onQualityControl?.((levelIndex: number) => {
        if (!signal?.aborted) hls.currentLevel = levelIndex
      })
      hls.on(Hls.Events.MANIFEST_PARSED, () => {
        if (signal?.aborted) return
        if (onLevelsChanged) {
          const levels: MediaQualityLevel[] = (hls.levels ?? [])
            .map((lv, idx) => ({
              index: idx,
              height: lv.height || 0,
              bitrate: lv.bitrate || 0,
              label: lv.height > 0 ? `${lv.height}p` : lv.bitrate > 0 ? `${Math.round(lv.bitrate / 1000)}k` : `#${idx + 1}`,
            }))
            .sort((a, b) => (b.height - a.height) || (b.bitrate - a.bitrate))
          onLevelsChanged(levels)
        }
        onReady?.()
      })
      hls.on(Hls.Events.ERROR, (_: unknown, data: ErrorData) => {
        if (!data.fatal || reported || signal?.aborted) return
        // Android Chrome MSE 对不规范切片/广告拼接/音轨编码跳变更敏感：先按 hls.js 官方策略恢复媒体错误，
        // 首次 recoverMediaError，二次 swapAudioCodec + recoverMediaError，仍失败再上报致命错误。
        if (data.type === Hls.ErrorTypes.MEDIA_ERROR && !NON_RECOVERABLE_FORMAT_DETAILS.has(String(data.details || ''))) {
          const now = Date.now()
          if (mediaRecoveries === 0 && now - lastMediaRecoveryAt > 1500) {
            mediaRecoveries = 1
            lastMediaRecoveryAt = now
            hls.recoverMediaError()
            return
          }
          if (mediaRecoveries === 1 && now - lastMediaRecoveryAt > 1500) {
            mediaRecoveries = 2
            lastMediaRecoveryAt = now
            hls.swapAudioCodec()
            hls.recoverMediaError()
            return
          }
        }
        reported = true
        onFatalError(classifyHlsFatalError(data))
      })
      hls.loadSource(src)
      hls.attachMedia(el)
      return () => hls.destroy()
    }
    if (!el.canPlayType('application/vnd.apple.mpegurl')) {
      throw new Error(t('当前浏览器不支持播放 m3u8'))
    }
  }
  if (resolvedType === 'dash') {
    const dashjs = await import('dashjs')
    signal?.throwIfAborted()
    const hasMse = typeof MediaSource !== 'undefined' || typeof (window as { ManagedMediaSource?: unknown }).ManagedMediaSource !== 'undefined'
    if (!hasMse) throw new Error(t('当前浏览器不支持播放 DASH 媒体流'))
    const player = dashjs.MediaPlayer().create()
    player.updateSettings({
      debug: { logLevel: 0 },
      streaming: disableManifestRetry ? { retryAttempts: { MPD: 0 } } : undefined,
    })
    let reported = false
    player.on('error', (ev: unknown) => {
      if (!reported && !signal?.aborted) {
        reported = true
        onFatalError(classifyDashError(ev))
      }
    })
    const startSec = startPosition && startPosition > 0 ? startPosition : undefined
    player.initialize(el, src, false, startSec)
    onReady?.()
    return () => {
      try { player.reset() } catch {}
    }
  }
  if (resolvedType === 'flv' || resolvedType === 'ts') {
    const mpegtsMod = await import('mpegts.js')
    signal?.throwIfAborted()
    const mpegts = mpegtsMod.default ?? mpegtsMod
    if (!mpegts.isSupported()) throw new Error(t('当前浏览器不支持播放该流媒体格式'))
    mpegts.LoggingControl.enableAll = false
    mpegts.LoggingControl.enableError = true
    const player = mpegts.createPlayer(
      {
        type: resolvedType === 'flv' ? 'flv' : 'mpegts',
        url: src,
        isLive: false,
      },
      {
        enableWorker: false,
        lazyLoad: true,
        autoCleanupSourceBuffer: true,
      },
    )
    let reported = false
    player.on(mpegts.Events.ERROR, (errorType: string, errorDetail: string, info?: unknown) => {
      if (!reported && !signal?.aborted) {
        reported = true
        onFatalError(classifyMpegtsError(errorType, errorDetail, info))
      }
    })
    player.attachMediaElement(el)
    player.load()
    onReady?.()
    return () => {
      try { player.pause() } catch {}
      try { player.unload() } catch {}
      try { player.detachMediaElement() } catch {}
      try { player.destroy() } catch {}
    }
  }
  el.src = src
  el.load()
  onReady?.()
  return () => {
    el.removeAttribute('src')
    el.load()
  }
}
