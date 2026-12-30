export interface LyricLine {
  readonly time: number
  readonly text: string
}

export interface DanmakuItem {
  readonly time: number
  readonly text: string
  readonly color: string
  readonly mode: 'scroll' | 'top' | 'bottom'
}

const MAX_LYRIC_LINES = 2000
const MAX_DANMAKU_ITEMS = 5000
const TIME_TAG_RE = /\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]/g
const OFFSET_RE = /\[offset:\s*([+-]?\d+)\s*\]/i
const HEX_COLOR_RE = /^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{3})$/

function sanitizeColor(raw: unknown): string {
  if (typeof raw === 'number' && Number.isFinite(raw) && raw >= 0 && raw <= 0xffffff) {
    return '#' + Math.floor(raw).toString(16).padStart(6, '0')
  }
  if (typeof raw === 'string') {
    const trimmed = raw.trim()
    if (HEX_COLOR_RE.test(trimmed)) return trimmed
    if (/^\d{1,8}$/.test(trimmed)) {
      const n = Number(trimmed)
      if (Number.isFinite(n) && n >= 0 && n <= 0xffffff) {
        return '#' + n.toString(16).padStart(6, '0')
      }
    }
  }
  return '#ffffff'
}

function cleanText(raw: string): string {
  return raw.replace(/[\u0000-\u001f\u007f]/g, ' ').replace(/\s+/g, ' ').trim()
}

/** 解析标准 LRC 歌词文本（纯文本，绝不生成 HTML）。 */
export function parseLrc(raw: string): LyricLine[] {
  if (!raw || !raw.trim()) return []
  const offsetMatch = OFFSET_RE.exec(raw)
  const offsetSec = offsetMatch
    ? Math.max(-60, Math.min(60, Number(offsetMatch[1]) / 1000))
    : 0
  const lines: LyricLine[] = []
  for (const row of raw.split(/\r?\n/)) {
    if (lines.length >= MAX_LYRIC_LINES) break
    TIME_TAG_RE.lastIndex = 0
    const times: number[] = []
    let match: RegExpExecArray | null
    while ((match = TIME_TAG_RE.exec(row))) {
      const min = Number(match[1])
      const sec = Number(match[2])
      const fracRaw = match[3] || ''
      const frac = fracRaw ? Number(fracRaw) / (fracRaw.length === 1 ? 10 : fracRaw.length === 2 ? 100 : 1000) : 0
      const t = Math.max(0, min * 60 + sec + frac + offsetSec)
      if (Number.isFinite(t)) times.push(t)
    }
    if (!times.length) continue
    const text = cleanText(row.replace(TIME_TAG_RE, ''))
    if (!text) continue
    for (const time of times) {
      if (lines.length >= MAX_LYRIC_LINES) break
      lines.push({ time, text: text.slice(0, 200) })
    }
  }
  lines.sort((a, b) => a.time - b.time)
  return lines
}

/** 查找当前播放时间对应的歌词行索引。 */
export function activeLyricIndex(lines: readonly LyricLine[], timeSec: number): number {
  if (!lines.length || !Number.isFinite(timeSec)) return -1
  let lo = 0
  let hi = lines.length - 1
  let ans = -1
  while (lo <= hi) {
    const mid = (lo + hi) >> 1
    if (lines[mid].time <= timeSec + 0.15) {
      ans = mid
      lo = mid + 1
    } else {
      hi = mid - 1
    }
  }
  return ans
}

function decodeBasicXmlEntities(raw: string): string {
  return raw
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&amp;/g, '&')
}

function pushXmlDanmaku(out: DanmakuItem[], pAttr: string, rawText: string) {
  const parts = pAttr.split(',')
  const time = Number(parts[0])
  if (!Number.isFinite(time) || time < 0) return
  const text = cleanText(rawText)
  if (!text) return
  const rawMode = Number(parts[1])
  const mode: DanmakuItem['mode'] = rawMode === 5 ? 'top' : rawMode === 4 ? 'bottom' : 'scroll'
  const color = sanitizeColor(parts[3])
  out.push({ time, text: text.slice(0, 120), color, mode })
}

/** 解析弹幕数据（支持 B 站标准 XML `<d p="...">text</d>` 与常见 JSON 弹幕格式，全部按纯文本清洗）。 */
export function parseDanmaku(raw: string): DanmakuItem[] {
  if (!raw || !raw.trim()) return []
  const trimmed = raw.trim()
  const out: DanmakuItem[] = []
  if (trimmed.startsWith('<')) {
    let parsedXmlOk = false
    try {
      const doc = new DOMParser().parseFromString(trimmed, 'text/xml')
      if (doc.getElementsByTagName('parsererror').length === 0) {
        const nodes = doc.getElementsByTagName('d')
        if (nodes.length > 0) {
          parsedXmlOk = true
          for (let i = 0; i < nodes.length && out.length < MAX_DANMAKU_ITEMS; i++) {
            const node = nodes[i]
            pushXmlDanmaku(out, node.getAttribute('p') || '', node.textContent || '')
          }
        }
      }
    } catch {
      parsedXmlOk = false
    }
    // 真实弹幕 XML 常含未转义的 & 或 <（如表情、书源规则反实体化后），严格 XML 解析失败时用纯文本正则兜底。
    if (!parsedXmlOk) {
      const tagRe = /<d\b[^>]*\bp\s*=\s*(?:"([^"]*)"|'([^']*)')[^>]*>([\s\S]*?)<\/d>/gi
      let match: RegExpExecArray | null
      while ((match = tagRe.exec(trimmed)) && out.length < MAX_DANMAKU_ITEMS) {
        const pAttr = match[1] ?? match[2] ?? ''
        const text = decodeBasicXmlEntities(match[3] || '')
        pushXmlDanmaku(out, pAttr, text)
      }
    }
  } else if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
    try {
      const parsed: unknown = JSON.parse(trimmed)
      const list = Array.isArray(parsed)
        ? parsed
        : parsed && typeof parsed === 'object' && Array.isArray((parsed as { data?: unknown }).data)
          ? (parsed as { data: unknown[] }).data
          : parsed && typeof parsed === 'object' && Array.isArray((parsed as { danmuku?: unknown }).danmuku)
            ? (parsed as { danmuku: unknown[] }).danmuku
            : []
      for (const item of list) {
        if (out.length >= MAX_DANMAKU_ITEMS) break
        if (Array.isArray(item) && item.length >= 2) {
          const time = Number(item[0])
          if (!Number.isFinite(time) || time < 0) continue
          const text = cleanText(String(item[item.length - 1] ?? ''))
          if (!text) continue
          const rawMode = item[1]
          const mode: DanmakuItem['mode'] =
            rawMode === 1 || rawMode === 'top' || rawMode === 5
              ? 'top'
              : rawMode === 2 || rawMode === 'bottom' || rawMode === 4
                ? 'bottom'
                : 'scroll'
          const color = sanitizeColor(item[2])
          out.push({ time, text: text.slice(0, 120), color, mode })
        } else if (item && typeof item === 'object') {
          const rec = item as Record<string, unknown>
          const time = Number(rec.time ?? rec.t ?? rec.progress)
          if (!Number.isFinite(time) || time < 0) continue
          const text = cleanText(String(rec.text ?? rec.content ?? rec.m ?? ''))
          if (!text) continue
          const rawMode = rec.mode ?? rec.type
          const mode: DanmakuItem['mode'] =
            rawMode === 'top' || rawMode === 5
              ? 'top'
              : rawMode === 'bottom' || rawMode === 4
                ? 'bottom'
                : 'scroll'
          const color = sanitizeColor(rec.color ?? rec.c)
          out.push({ time, text: text.slice(0, 120), color, mode })
        }
      }
    } catch {
      return []
    }
  }
  out.sort((a, b) => a.time - b.time)
  return out
}
