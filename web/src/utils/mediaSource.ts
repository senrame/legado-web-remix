import { audioApi } from '@/api'
import { t } from '@/i18n'

interface ChapterMediaOptions {
  readonly bookId: number
  readonly index: number
  readonly refresh: boolean
  readonly onFatalError: () => void
  readonly signal: AbortSignal
}

export interface ChapterPlayback {
  readonly release: () => void
  readonly expiresAt: number
}

/**
 * 给 audio / video 元素加载章节的媒体（经服务器转发）。
 * m3u8 在不支持原生播放的浏览器中用 hls.js（按需加载）。返回释放资源的函数。
 */
export async function attachChapterMedia(
  el: HTMLMediaElement,
  { bookId, index, refresh, onFatalError, signal }: ChapterMediaOptions,
): Promise<ChapterPlayback> {
  const { hls, src, expiresIn } = await audioApi.playback(bookId, index, refresh, signal)
  const expiresAt = Date.now() + expiresIn * 1000
  const release = await attachMedia(el, src, { hls, onFatalError, signal })
  return { release, expiresAt }
}

interface MediaOptions {
  readonly hls: boolean
  readonly onFatalError: () => void
  readonly signal?: AbortSignal
}

export async function attachMedia(
  el: HTMLMediaElement,
  src: string,
  { hls: hlsStream, onFatalError, signal }: MediaOptions,
): Promise<() => void> {
  signal?.throwIfAborted()
  if (hlsStream && !el.canPlayType('application/vnd.apple.mpegurl')) {
    const { default: Hls } = await import('hls.js')
    signal?.throwIfAborted()
    if (!Hls.isSupported()) throw new Error(t('当前浏览器不支持播放 m3u8'))
    const hls = new Hls()
    hls.on(Hls.Events.ERROR, (_: unknown, data: { fatal?: boolean }) => {
      if (data.fatal && !signal?.aborted) onFatalError()
    })
    hls.loadSource(src)
    hls.attachMedia(el)
    return () => hls.destroy()
  }
  el.src = src
  el.load()
  return () => {
    el.removeAttribute('src')
    el.load()
  }
}
