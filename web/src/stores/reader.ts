import { defineStore } from 'pinia'
import { ref, watch } from 'vue'
import { prefsApi } from '@/api'
import { defaultKeyBindings, normalizeKeyBindings, type KeyBindings } from '@/utils/keys'
import { isLight, mix } from '@/utils/color'
import { t } from '@/i18n'
import { isRecord, normalizeColor } from '@/utils/appTheme'
import { onAuthLogout, useAuthStore } from '@/stores/auth'

export interface ReaderTheme {
  key: string
  name: string
  bg: string
  text: string
  /** 工具栏/面板背景 */
  panel: string
  /** 纸张外的底色（宽屏时正文显示在居中的纸张上） */
  desk: string
}

/**
 * 自定义主题。panel、desk 留空时由背景色自动推算
 */
export interface CustomTheme {
  id: string
  name: string
  bg: string
  text: string
  panel?: string
  desk?: string
  /** 用户偏好中背景图片的版本标记 */
  image?: string
}

/** 自定义主题在 theme 设置中的值 */
export const customThemeKey = (id: string) => `custom:${id}`

/** 自定义主题转为完整的主题颜色：没有填写的面板色、底色由背景色推算 */
export function customToTheme(c: CustomTheme): ReaderTheme {
  const light = isLight(c.bg)
  return {
    key: customThemeKey(c.id),
    name: c.name,
    bg: c.bg,
    text: c.text,
    panel: c.panel || (light ? mix(c.bg, '#ffffff', 0.45) : mix(c.bg, '#ffffff', 0.08)),
    desk: c.desk || (light ? mix(c.bg, '#000000', 0.08) : mix(c.bg, '#000000', 0.3)),
  }
}

export const readerThemes: ReaderTheme[] = [
  { key: 'paper', name: t('羊皮纸'), bg: '#f3ead7', text: '#3b3226', panel: '#fbf6ea', desk: '#e4d9c1' },
  { key: 'white', name: t('白色'), bg: '#ffffff', text: '#222222', panel: '#f7f7f7', desk: '#ebebeb' },
  { key: 'green', name: t('护眼'), bg: '#cfe6cf', text: '#233423', panel: '#e3f1e3', desk: '#bad5ba' },
  { key: 'blue', name: t('浅蓝'), bg: '#dce9f5', text: '#1f2d3a', panel: '#ebf3fa', desk: '#c6d7e8' },
  { key: 'gray', name: t('雾灰'), bg: '#3a3a3c', text: '#d8d8d8', panel: '#48484b', desk: '#2b2b2d' },
  { key: 'night', name: t('夜间'), bg: '#141414', text: '#8f8a80', panel: '#1f1f1f', desk: '#0a0a0a' },
  // 阅读 App 自带的阅读样式
  { ...customToTheme({ id: '', name: '', bg: '#ddc090', text: '#3e3422' }), key: 'legado-literary', name: t('文学') },
  { ...customToTheme({ id: '', name: '', bg: '#c2d8aa', text: '#596c44' }), key: 'legado-eye', name: t('青竹') },
  { ...customToTheme({ id: '', name: '', bg: '#000000', text: '#adadad' }), key: 'legado-black', name: t('纯黑') },
]

export const readerFonts = [
  { label: t('系统默认'), value: 'system' },
  { label: t('宋体 / 衬线'), value: 'serif' },
  { label: t('楷体'), value: 'kai' },
  { label: t('黑体'), value: 'sans' },
]

/** 用户上传的字体：设置中保存为 custom:<id>，加载后注册为 legado-font-<id> */
export const customFontId = (v: string) => (v.startsWith('custom:') ? Number(v.slice(7)) || null : null)
export const customFontName = (id: number) => `legado-font-${id}`

export function fontFamily(v: string) {
  const id = customFontId(v)
  // 字体还没加载完或已被删除时，用系统字体显示
  if (id) return `"${customFontName(id)}", "PingFang SC", "Microsoft YaHei", sans-serif`
  switch (v) {
    case 'serif':
      return '"Noto Serif SC", "Source Han Serif SC", "Songti SC", SimSun, serif'
    case 'kai':
      return '"LXGW WenKai", "Kaiti SC", STKaiti, KaiTi, serif'
    case 'sans':
      return '"PingFang SC", "Microsoft YaHei", "Noto Sans SC", sans-serif'
    default:
      return 'inherit'
  }
}

export interface ReaderConfig {
  theme: string
  /** 自定义主题 */
  customThemes?: CustomTheme[]
  /** 切到夜间前使用的主题（切回日间时恢复） */
  dayTheme?: string
  fontSize: number
  lineHeight: number
  paragraphSpacing: number
  letterSpacing: number
  fontFamily: string
  /** 正文最大宽度（px） */
  width: number
  /** scroll: 上下滚动；page: 左右翻页；vpage: 上下翻页 */
  mode: 'scroll' | 'page' | 'vpage'
  indent: boolean
  /** 首行缩进的字数（与 App 的段首缩进相同，默认两个全角空格） */
  indentChars?: number
  /** 正文对齐：justify 两端对齐；left 左对齐 */
  textAlign?: 'justify' | 'left'
  /** 正文左右边距（px）；未设置时按屏幕宽度自动 */
  paddingX?: number
  /** 正文上、下边距（px）；未设置时按屏幕宽度自动 */
  paddingTop?: number
  paddingBottom?: number
  /** 亮度（20-100），低于 100 时在正文上盖一层半透明黑色 */
  brightness?: number
  /** 点击左侧也向后翻页（单手模式） */
  tapNextOnLeft: boolean
  fontWeight: number
  /** 快捷键 */
  keys: KeyBindings
  /** 朗读引擎：browser 为浏览器自带语音，edge 为内置的 Edge 朗读，http:{id} 为在线朗读引擎 */
  ttsEngine?: string
  /** 朗读语速（1 为正常） */
  ttsRate?: number
  /** 整章合成后连续播放；默认关闭，沿用逐段朗读 */
  ttsContinuous?: boolean
  /** 浏览器语音名称（为空时自动选择中文语音） */
  ttsVoice?: string
  /** Edge 朗读的语音（ShortName，为空时用服务器默认的晓晓） */
  ttsEdgeVoice?: string
  /** 阅读时保持屏幕常亮 */
  keepScreenOn?: boolean
  /** 双页显示（左右翻页）：auto 为横向宽屏时左右两页并排，off 为始终单页 */
  doublePage?: 'auto' | 'off'
  /** 翻页动画（翻页模式）：slide 平移；cover 覆盖；curl 仿真；fade 淡入淡出；none 无 */
  pageAnim?: PageAnim
  /** 自动滚动速度（像素 / 秒，上下滚动模式） */
  autoScrollSpeed?: number
  /** 自动翻页间隔（秒，翻页模式） */
  autoPageSeconds?: number
  /** 章节标题：left 居左；center 居中；hidden 隐藏（与 App 的标题设置相同） */
  titleAlign?: 'left' | 'center' | 'hidden'
  /** 标题字号（相对正文字号的倍数） */
  titleSize?: number
  /** 标题上、下间距（em） */
  titleTop?: number
  titleBottom?: number
  /** 漫画阅读模式：scroll 条漫；ltr 单页左开；rtl 单页右开（日漫）；double-ltr 双页左开；double-rtl 双页右开 */
  comicMode?: ComicMode
  /** 漫画条漫宽度（px，0 表示 100% 铺满） */
  comicWidth?: number
  /** 漫画翻页适应方式：contain 适应屏幕；width 适应宽度；height 适应高度；original 原始比例 */
  comicFit?: ComicFit
  /** 漫画条漫页间距（px） */
  comicGap?: number
  /** 漫画双页模式：首页单独显示作为封面，避免跨页错位 */
  comicCoverOffset?: boolean
  /** 漫画提前预加载张数 */
  comicPreload?: number
  /** 设置版本，用于迁移旧的默认值 */
  version?: number
}

export type PageAnim = 'slide' | 'cover' | 'curl' | 'fade' | 'none'
export type ComicMode = 'scroll' | 'ltr' | 'rtl' | 'double-ltr' | 'double-rtl'
export type ComicFit = 'contain' | 'width' | 'height' | 'original'

const defaults: ReaderConfig = {
  theme: 'paper',
  fontSize: 19,
  lineHeight: 1.8,
  paragraphSpacing: 0.6,
  letterSpacing: 0.02,
  fontFamily: 'system',
  width: 670,
  mode: 'scroll',
  indent: true,
  indentChars: 2,
  textAlign: 'justify',
  tapNextOnLeft: false,
  fontWeight: 400,
  keys: defaultKeyBindings(),
  ttsEngine: 'browser',
  ttsRate: 1,
  ttsVoice: '',
  keepScreenOn: true,
  pageAnim: 'slide',
  doublePage: 'auto',
  autoScrollSpeed: 40,
  autoPageSeconds: 15,
  titleAlign: 'left',
  titleSize: 1.4,
  titleTop: 0.4,
  titleBottom: 1.2,
  comicMode: 'scroll',
  comicWidth: 860,
  comicFit: 'contain',
  comicGap: 0,
  comicCoverOffset: true,
  comicPreload: 4,
  version: 2,
}

/** 旧版默认页宽 760，迁移为新的默认 670（用户手动调过的不变） */
function migrate(c: ReaderConfig): ReaderConfig {
  c = { ...c, keys: normalizeKeyBindings(c.keys) }
  if ((c.version ?? 1) < 2) return { ...c, width: c.width === 760 ? 670 : c.width, version: 2 }
  return c
}

const LOCAL_KEY = 'legado_reader_config'

function parseReaderConfig(value: unknown): ReaderConfig {
  if (!isRecord(value)) return migrate({ ...defaults })
  const customThemes: CustomTheme[] = []
  if (Array.isArray(value.customThemes)) {
    for (const item of value.customThemes) {
      if (!isRecord(item) || typeof item.id !== 'string' || !item.id || typeof item.name !== 'string') continue
      const bg = normalizeColor(item.bg)
      const text = normalizeColor(item.text)
      if (!bg || !text) continue
      customThemes.push({
        id: item.id, name: item.name, bg, text,
        panel: normalizeColor(item.panel) ?? undefined,
        desk: normalizeColor(item.desk) ?? undefined,
        image: typeof item.image === 'string' ? item.image : undefined,
      })
    }
  }
  return migrate({
    ...defaults, version: 1, ...value, customThemes,
    theme: typeof value.theme === 'string' ? value.theme : defaults.theme,
    dayTheme: typeof value.dayTheme === 'string' ? value.dayTheme : undefined,
  })
}

export const useReaderStore = defineStore('reader', () => {
  const auth = useAuthStore()
  let initial = migrate({ ...defaults })
  try {
    const s = localStorage.getItem(LOCAL_KEY)
    if (s) initial = parseReaderConfig(JSON.parse(s))
  } catch {
    /* ignore */
  }
  const config = ref<ReaderConfig>(initial)
  let syncTimer: ReturnType<typeof setTimeout> | null = null
  let loadedRemote = false
  let hydrating = false
  let dirtyLocal = false
  let editVersion = 0
  let inFlightPuts = 0
  let remoteSeq = 0
  let loadedUid: number | null = null

  function persistLocal(v: ReaderConfig) {
    try {
      localStorage.setItem(LOCAL_KEY, JSON.stringify(v))
    } catch {
      /* ignore */
    }
  }

  function clearSyncTimer() {
    if (syncTimer) clearTimeout(syncTimer)
    syncTimer = null
  }

  function scheduleRemoteSync(v: ReaderConfig) {
    clearSyncTimer()
    const ownerUid = auth.user?.id ?? null
    const snapshot = JSON.parse(JSON.stringify(v)) as ReaderConfig
    const targetVersion = editVersion
    syncTimer = setTimeout(() => {
      syncTimer = null
      if (!auth.loggedIn || (auth.user?.id ?? null) !== ownerUid) return
      inFlightPuts++
      prefsApi.set('readConfig', snapshot)
        .then(() => {
          if (auth.loggedIn && (auth.user?.id ?? null) === ownerUid && editVersion === targetVersion) {
            dirtyLocal = false
          }
        })
        .catch(() => {})
        .finally(() => {
          inFlightPuts = Math.max(0, inFlightPuts - 1)
        })
    }, 1500)
  }

  function resetAccountState() {
    clearSyncTimer()
    remoteSeq++
    editVersion++
    inFlightPuts = 0
    loadedRemote = false
    dirtyLocal = false
    loadedUid = null
    try {
      localStorage.removeItem(LOCAL_KEY)
    } catch {
      /* ignore */
    }
    hydrating = true
    config.value = migrate({ ...defaults })
    hydrating = false
  }

  onAuthLogout(resetAccountState)

  watch(
    config,
    (v) => {
      if (hydrating) return
      editVersion++
      persistLocal(v)
      dirtyLocal = true
      if (!loadedRemote || !auth.loggedIn) return
      scheduleRemoteSync(v)
    },
    { deep: true, flush: 'sync' },
  )

  /** 从服务器同步阅读设置（多设备共享） */
  async function loadRemote() {
    if (!auth.loggedIn) return
    const targetUid = auth.user?.id ?? null
    if (loadedUid !== null && loadedUid !== targetUid) {
      resetAccountState()
    }
    const seq = ++remoteSeq
    const startEditVersion = editVersion
    try {
      const remote = await prefsApi.get<unknown>('readConfig')
      if (seq !== remoteSeq || !auth.loggedIn || (auth.user?.id ?? null) !== targetUid) return
      loadedUid = targetUid
      loadedRemote = true
      if (dirtyLocal || syncTimer !== null || inFlightPuts > 0 || editVersion !== startEditVersion) {
        // 拉取期间或保存 PUT 在途时已有本地新改动：保留本地值，未排队且无在途 PUT 时补排一次同步
        if (dirtyLocal && syncTimer === null && inFlightPuts === 0) {
          scheduleRemoteSync(config.value)
        }
        return
      }
      if (remote) {
        const parsed = parseReaderConfig(remote)
        hydrating = true
        config.value = parsed
        hydrating = false
        persistLocal(parsed)
      }
    } catch {
      if (seq === remoteSeq && auth.loggedIn && (auth.user?.id ?? null) === targetUid) {
        loadedUid = targetUid
        loadedRemote = true
        if (dirtyLocal && syncTimer === null && inFlightPuts === 0) scheduleRemoteSync(config.value)
      }
    }
  }

  /** 恢复默认排版：保留自定义主题、快捷键和朗读设置 */
  function reset() {
    const { customThemes, keys, ttsEngine, ttsRate, ttsVoice, ttsEdgeVoice, ttsContinuous } = config.value
    config.value = { ...defaults, customThemes, keys, ttsEngine, ttsRate, ttsVoice, ttsEdgeVoice, ttsContinuous }
  }

  return { config, loadRemote, reset }
})
