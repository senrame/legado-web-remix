/**
 * 漫画图片加载队列与尺寸记忆：
 * 1. 控制同时并发加载的代理图片数量，避免一章几十张图一口气打满上游并发限制或触发超时；
 * 2. 按优先级调度（当前可见页 > 近邻页 > 后台预加载）；
 * 3. 记录已加载图片的宽高比，翻回或重载时保留占位比例，消除滚动跳动（CLS）。
 */

export type ImagePriority = 'high' | 'normal' | 'low'

export interface ImageDimensions {
  w: number
  h: number
}

const MAX_CONCURRENT = 3
const MAX_LOW_CONCURRENT = 2
const MAX_ASPECT_CACHE = 2000
const MAX_WARMED_CACHE = 600

interface QueueItem {
  priority: number
  seq: number
  grant: () => void
  signal?: AbortSignal
  onAbort?: () => void
}

const PRIORITY_WEIGHT: Record<ImagePriority, number> = {
  high: 0,
  normal: 1,
  low: 2,
}

let activeCount = 0
let seqCounter = 0
const waitQueue: QueueItem[] = []
const aspectCache = new Map<string, ImageDimensions>()
const warmedUrls = new Set<string>()
const inflightPreloads = new Set<string>()

export function normalizeImageCacheKey(url: string): string {
  if (!url || url.startsWith('data:')) return url
  try {
    const parsed = new URL(url, typeof location !== 'undefined' ? location.href : 'http://localhost')
    parsed.searchParams.delete('refresh')
    parsed.searchParams.delete('_r')
    parsed.searchParams.delete('token')
    return parsed.pathname + parsed.search
  } catch {
    return url
  }
}

export function rememberImageAspect(url: string, w: number, h: number) {
  if (!url || !Number.isFinite(w) || !Number.isFinite(h) || w <= 0 || h <= 0) return
  const key = normalizeImageCacheKey(url)
  aspectCache.delete(key)
  aspectCache.set(key, { w, h })
  if (aspectCache.size > MAX_ASPECT_CACHE) {
    const first = aspectCache.keys().next().value
    if (first !== undefined) aspectCache.delete(first)
  }
  markImageWarmed(url)
}

export function getImageAspect(url: string): ImageDimensions | undefined {
  if (!url) return undefined
  return aspectCache.get(normalizeImageCacheKey(url))
}

export function markImageWarmed(url: string) {
  if (!url) return
  const key = normalizeImageCacheKey(url)
  warmedUrls.add(key)
  if (warmedUrls.size > MAX_WARMED_CACHE) {
    const first = warmedUrls.values().next().value
    if (first !== undefined) warmedUrls.delete(first)
  }
}

export function isImageWarmed(url: string): boolean {
  if (!url) return false
  return warmedUrls.has(normalizeImageCacheKey(url))
}

export function appendRefreshParam(url: string, attempt: number): string {
  if (!url || url.startsWith('data:') || attempt <= 0) return url
  const sep = url.includes('?') ? '&' : '?'
  return `${url}${sep}refresh=1&_r=${attempt}`
}

function canStart(priority: number): boolean {
  if (priority >= PRIORITY_WEIGHT.low) return activeCount < MAX_LOW_CONCURRENT
  return activeCount < MAX_CONCURRENT
}

function pumpQueue() {
  while (waitQueue.length > 0) {
    const idx = waitQueue.findIndex((item) => canStart(item.priority))
    if (idx < 0) break
    const next = waitQueue.splice(idx, 1)[0]
    if (next.signal && next.onAbort) {
      next.signal.removeEventListener('abort', next.onAbort)
    }
    if (next.signal?.aborted) continue
    activeCount++
    next.grant()
  }
}

/**
 * 申请一个图片加载并发槽位。调用方必须在图片加载完成、失败或组件卸载时调用返回的 release 函数。
 * 为浏览器 HTTP/1.1 连接池（单源 6 连接，SSE 占 1 连接）始终预留 2~3 条通道给交互 API，避免慢图片阻塞其它页面操作。
 */
export function acquireImageSlot(priority: ImagePriority = 'normal', signal?: AbortSignal): Promise<() => void> {
  if (signal?.aborted) {
    return Promise.reject(new DOMException('Aborted', 'AbortError'))
  }
  let released = false
  const release = () => {
    if (released) return
    released = true
    activeCount = Math.max(0, activeCount - 1)
    pumpQueue()
  }
  const weight = PRIORITY_WEIGHT[priority]
  if (canStart(weight)) {
    activeCount++
    return Promise.resolve(release)
  }
  return new Promise<() => void>((resolve, reject) => {
    const item: QueueItem = {
      priority: PRIORITY_WEIGHT[priority],
      seq: ++seqCounter,
      grant: () => resolve(release),
      signal,
    }
    if (signal) {
      item.onAbort = () => {
        const idx = waitQueue.indexOf(item)
        if (idx >= 0) waitQueue.splice(idx, 1)
        reject(new DOMException('Aborted', 'AbortError'))
      }
      signal.addEventListener('abort', item.onAbort, { once: true })
    }
    // 按优先级与 FIFO 顺序插入
    let insertAt = waitQueue.length
    for (let i = 0; i < waitQueue.length; i++) {
      if (waitQueue[i].priority > item.priority) {
        insertAt = i
        break
      }
    }
    waitQueue.splice(insertAt, 0, item)
  })
}

/**
 * 低优先级预热指定图片 URL，不抢占当前可视区槽位。
 */
export function preloadImageUrls(urls: string[], signal?: AbortSignal) {
  for (const url of urls) {
    if (!url || url.startsWith('data:') || signal?.aborted) continue
    const key = normalizeImageCacheKey(url)
    if (warmedUrls.has(key) || inflightPreloads.has(key)) continue
    inflightPreloads.add(key)
    void acquireImageSlot('low', signal)
      .then((release) => {
        if (signal?.aborted) {
          inflightPreloads.delete(key)
          release()
          return
        }
        const img = new Image()
        const done = (ok: boolean) => {
          img.onload = null
          img.onerror = null
          inflightPreloads.delete(key)
          if (ok && img.naturalWidth > 0 && img.naturalHeight > 0) {
            rememberImageAspect(url, img.naturalWidth, img.naturalHeight)
          }
          release()
        }
        if (signal) {
          signal.addEventListener(
            'abort',
            () => {
              img.src = ''
              done(false)
            },
            { once: true },
          )
        }
        img.decoding = 'async'
        img.onload = () => done(true)
        img.onerror = () => done(false)
        img.src = url
      })
      .catch(() => {
        inflightPreloads.delete(key)
      })
  }
}

export function getImageQueueMetrics() {
  return { active: activeCount, queued: waitQueue.length, cachedAspects: aspectCache.size }
}
