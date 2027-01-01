<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, onMounted, ref } from 'vue'
import { NButton, NCheckbox, NEmpty, NInput, NPopconfirm, NSelect, NSpin, useMessage } from 'naive-ui'
import { sourceApi, subscriptionApi } from '@/api'
import { isAbortError, proxyImage } from '@/api/http'
import { rssApi, type RssArticle, type RssAudioTrack, type RssDocument, type RssFavorite, type RssPage, type RssSource } from '@/api/rss'
import type { Subscription } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { safeHref } from '@/utils/safeUrl'
import { splitSourceGroups } from '@/utils/sourceGroups'
import { t } from '@/i18n'
import ResponsiveDialog from '@/components/ResponsiveDialog.vue'
import SourceConfigModal from '@/components/SourceConfigModal.vue'
import RssDebug from '@/components/RssDebug.vue'
import RssVideoPlayer from '@/components/RssVideoPlayer.vue'
import RssImageGallery from '@/components/RssImageGallery.vue'
import RssAudioPlayer from '@/components/RssAudioPlayer.vue'
import ImageViewer from '@/components/ImageViewer.vue'
import QueuedThumb from '@/components/QueuedThumb.vue'

const auth = useAuthStore()
const ui = useUiStore()
const message = useMessage()
const sources = ref<RssSource[]>([])
const group = ref<string | null>(null)
const source = ref<number | null>(null)
const categories = ref<string[]>([])
const category = ref(0)
const page = ref<RssPage | null>(null)
const articles = ref<RssFavorite[]>([])
const favorites = ref(false)
const displayed = ref<RssDocument | null>(null)
const reading = ref<RssFavorite | null>(null)
const loading = ref(false)
const error = ref('')
const manage = ref(false)
const managing = ref(false)
const editId = ref<number | null>(null)
const shared = ref(false)
const input = ref('')
const importLink = ref('')
const feedName = ref('')
const feedUrl = ref('')
const linkManager = ref(false)
const links = ref<Subscription[]>([])
const linkId = ref<number | null>(null)
const linkName = ref('')
const linkUrl = ref('')
const autoUpdate = ref(true)
const debugSource = ref<RssSource | null>(null)
const debugShow = ref(false)
const loginId = ref<number | null>(null)
const loginShow = ref(false)
const canManageLinks = computed(() => auth.isAdmin || auth.me?.canAddSource === true)
let requestId = 0
let navAbort: AbortController | null = null

function abortActiveNav() {
  navAbort?.abort()
  navAbort = null
}

const selected = computed(() => sources.value.find((item) => item.id === source.value))
const groupOptions = computed(() => [...new Set(sources.value.flatMap((item) => splitSourceGroups(item.group)))].sort()
  .map((value) => ({ label: value, value })))
const sourceOptions = computed(() => sources.value.filter((item) => item.enabled && (!group.value || splitSourceGroups(item.group).includes(group.value)))
  .map((item) => ({ label: item.name, value: item.id })))
const categoryOptions = computed(() => categories.value.map((label, value) => ({ label, value })))
const rawVideoPoster = computed(() => displayed.value?.poster || reading.value?.article.image || '')
const videoPoster = computed(() => (rawVideoPoster.value ? proxyImage(rawVideoPoster.value, { rssSourceId: reading.value?.sourceId, cover: true }) : ''))
const extraAudios = ref<RssAudioTrack[]>([])
const resolvedAudios = computed<RssAudioTrack[]>(() => {
  const fromDoc = displayed.value?.audios ?? []
  return fromDoc.length ? fromDoc : extraAudios.value
})

/**
 * 解析非视频订阅文章中的图片与文字：
 * - 图集/漫画类文章（>=2 张图，或单图且无长段文字）抽出原生 RssImageGallery，不再塞进带滚动条的 iframe
 * - 其余文字/图文混排文章也自适应高度展开，图片居中并支持点击灯箱放大
 */
const parsedRssHtml = computed(() => {
  const html = displayed.value?.html
  if (!html || displayed.value?.video || typeof DOMParser === 'undefined') {
    return { galleryImages: [] as string[], remainingHtml: html ?? null, useGallery: false }
  }
  const doc = new DOMParser().parseFromString(html, 'text/html')
  const imgEls = Array.from(doc.body.querySelectorAll('img[src]'))
  const urls: string[] = []
  const seen = new Set<string>()
  for (const el of imgEls) {
    const src = (el.getAttribute('src') || '').trim()
    if (!src || (!/^https?:\/\//i.test(src) && !/^data:image\//i.test(src))) continue
    if (seen.has(src)) continue
    seen.add(src)
    urls.push(src)
  }
  const plainText = (doc.body.textContent || '').replace(/\s+/g, ' ').trim()
  const useGallery = urls.length >= 2 || (urls.length === 1 && plainText.length < 120)
  if (!useGallery) {
    return { galleryImages: urls, remainingHtml: html, useGallery: false }
  }
  for (const el of imgEls) {
    const parent = el.parentElement
    el.remove()
    if (parent && parent !== doc.body && !parent.textContent?.trim() && !parent.querySelector('img, a')) {
      parent.remove()
    }
  }
  const leftText = (doc.body.textContent || '').replace(/\s+/g, ' ').trim()
  const leftLinks = doc.body.querySelector('a[href]')
  return {
    galleryImages: urls,
    remainingHtml: leftText || leftLinks ? doc.body.innerHTML : null,
    useGallery: true,
  }
})

const articleViewerOpen = ref(false)
const articleViewerImages = ref<string[]>([])
const articleViewerIndex = ref(0)

function openArticleImageViewer(images: string[], idx: number) {
  if (!images.length) return
  articleViewerImages.value = images
  articleViewerIndex.value = Math.min(images.length - 1, Math.max(0, idx))
  articleViewerOpen.value = true
}

function stripDuplicatePoster(html: string, posterUrl: string): string | null {
  if (!posterUrl || typeof DOMParser === 'undefined') return html
  const parsed = new DOMParser().parseFromString(html, 'text/html')
  const norm = (u: string) => u.trim().replace(/^https?:/i, '').replace(/#.*$/, '')
  const target = norm(posterUrl)
  const imgs = Array.from(parsed.body.querySelectorAll('img'))
  for (const img of imgs) {
    const src = img.getAttribute('src') || ''
    if (!src) continue
    if (norm(src) === target || (imgs.length === 1 && displayed.value?.poster && norm(displayed.value.poster) === norm(src))) {
      const parent = img.parentElement
      img.remove()
      if (parent && parent !== parsed.body && !parent.textContent?.trim() && !parent.querySelector('img, a')) {
        parent.remove()
      }
    }
  }
  const hasText = Boolean(parsed.body.textContent?.trim())
  const hasImg = Boolean(parsed.body.querySelector('img'))
  return hasText || hasImg ? parsed.body.innerHTML : null
}

const frameHtml = computed(() => {
  if (displayed.value?.html == null) return undefined
  void ui.isDark
  const isVideo = Boolean(displayed.value.video)
  const isAudio = resolvedAudios.value.length > 0
  let bodyHtml: string | null = isVideo && rawVideoPoster.value
    ? stripDuplicatePoster(displayed.value.html, rawVideoPoster.value)
    : parsedRssHtml.value.useGallery
      ? parsedRssHtml.value.remainingHtml
      : displayed.value.html
  if (isAudio && bodyHtml && rawVideoPoster.value) {
    bodyHtml = stripDuplicatePoster(bodyHtml, rawVideoPoster.value)
  }
  if (!bodyHtml) return undefined
  const styles = getComputedStyle(document.documentElement)
  const text = styles.getPropertyValue('--app-text').trim() || 'CanvasText'
  const muted = styles.getPropertyValue('--app-text-2').trim() || 'GrayText'
  const border = styles.getPropertyValue('--app-border').trim() || 'rgba(128,128,128,0.25)'
  const extraCss = isVideo || parsedRssHtml.value.useGallery
    ? `body{margin:0;padding:14px 16px;background:transparent;color:${text};font:0.95rem/1.65 system-ui,-apple-system,sans-serif;overflow-wrap:anywhere}
       img{display:block;max-width:100%;max-height:280px;width:auto;height:auto;border-radius:8px;margin:0 auto 10px;object-fit:cover;cursor:zoom-in}
       h1,h2,h3{margin:0 0 8px;font-size:1.05rem;line-height:1.4}
       p,div{margin:0 0 6px}
       small,.muted{color:${muted}}
       hr{border:0;border-top:1px solid ${border};margin:10px 0}`
    : `body{margin:0;padding:16px 18px;background:transparent;color:${text};font:1rem/1.75 system-ui,-apple-system,sans-serif;overflow-wrap:anywhere}
       img{display:block;max-width:100%;height:auto;margin:12px auto;border-radius:8px;cursor:zoom-in}
       p{margin:0 0 10px}
       hr{border:0;border-top:1px solid ${border};margin:14px 0}`
  return `<!doctype html><html lang="${document.documentElement.lang}"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><meta name="referrer" content="no-referrer"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src http: https: data:; base-uri 'none'; form-action 'none'"><style>:root{color-scheme:light dark}${extraCss}pre{white-space:pre-wrap}a{color:inherit}</style></head><body>${bodyHtml}</body></html>`
})
let frameResizeCleanup: (() => void) | null = null

function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : t('执行失败')
}

async function reload() {
  sources.value = await rssApi.list()
  if (source.value !== null && !sourceOptions.value.some((item) => item.value === source.value)) await selectSource(null)
}

onMounted(async () => {
  try { await reload() } catch (cause) { error.value = errorMessage(cause) }
})

async function load(action: (version: number, signal: AbortSignal) => Promise<void>) {
  abortActiveNav()
  const controller = new AbortController()
  navAbort = controller
  const version = ++requestId
  loading.value = true
  error.value = ''
  try {
    await action(version, controller.signal)
  } catch (cause) {
    if (version === requestId && !controller.signal.aborted && !isAbortError(cause)) {
      error.value = errorMessage(cause)
    }
  } finally {
    if (version === requestId) {
      if (navAbort === controller) navAbort = null
      loading.value = false
    }
  }
}

function resetContent() {
  reading.value = null
  displayed.value = null
  extraAudios.value = []
  page.value = null
  articles.value = []
}

async function selectSource(id: number | null) {
  source.value = id
  favorites.value = false
  category.value = 0
  categories.value = []
  resetContent()
  if (id === null) {
    abortActiveNav()
    ++requestId
    loading.value = false
    error.value = ''
    return
  }
  await load(async (version, signal) => {
    const result = await rssApi.categories(id, signal)
    if (version !== requestId || signal.aborted) return
    categories.value = result
    if (selected.value?.single) {
      const doc = await rssApi.single(id, 0, signal)
      if (version === requestId && !signal.aborted) displayed.value = doc
    } else {
      const pageRes = await rssApi.page(id, 0, undefined, signal)
      if (version !== requestId || signal.aborted) return
      articles.value = pageRes.articles.map((article) => ({ sourceId: id, article }))
      page.value = pageRes
    }
  })
}

async function loadCategory(value: number) {
  category.value = value
  resetContent()
  const id = source.value
  if (id === null) return
  if (selected.value?.single) {
    await load(async (version, signal) => {
      const result = await rssApi.single(id, value, signal)
      if (version === requestId && !signal.aborted) displayed.value = result
    })
  } else await loadPage(false)
}

async function loadPage(more: boolean) {
  const id = source.value
  if (id === null) return
  await load(async (version, signal) => {
    const result = await rssApi.page(id, category.value, more ? page.value ?? undefined : undefined, signal)
    if (version !== requestId || signal.aborted) return
    const prior = new Set(articles.value.map(({ article }) => article.key))
    const fresh = result.articles.filter((article) => !prior.has(article.key))
    articles.value.push(...fresh.map((article) => ({ sourceId: id, article })))
    page.value = fresh.length ? result : { ...result, nextPage: null }
  })
}

async function showFavorites() {
  favorites.value = true
  source.value = null
  categories.value = []
  resetContent()
  await load(async (version, signal) => {
    const result = await rssApi.favorites(signal)
    if (version === requestId && !signal.aborted) articles.value = result
  })
}

async function openArticle(item: RssFavorite) {
  reading.value = item
  extraAudios.value = []
  displayed.value = { html: item.article.html || null, url: item.article.link }
  const { article, sourceId } = item
  await load(async (version, signal) => {
    if (!article.read) {
      rssApi.state(sourceId, article, true, article.starred).catch(() => {})
      article.read = true
    }
    if (version === requestId && !signal.aborted && article.link && article.access) {
      const result = await rssApi.article(sourceId, article.link, article.access, signal)
      if (version === requestId && !signal.aborted) displayed.value = result
    }
    if (version === requestId && !signal.aborted && article.audio && article.audioAccess && !(displayed.value?.audios?.length)) {
      const track = await rssApi.audio(sourceId, article.audio, article.audioAccess, article.title, signal).catch(() => null)
      if (version === requestId && !signal.aborted && track) extraAudios.value = [track]
    }
  })
}

async function toggleStar(item: RssFavorite) {
  const { article, sourceId } = item
  try {
    await rssApi.state(sourceId, article, article.read, !article.starred)
    article.starred = !article.starred
    if (favorites.value && !article.starred) articles.value = articles.value.filter((entry) => entry !== item)
  } catch (cause) {
    message.error(errorMessage(cause))
  }
}

function closeArticle() {
  abortActiveNav()
  ++requestId
  loading.value = false
  error.value = ''
  reading.value = null
  displayed.value = null
  extraAudios.value = []
}

async function manageAction(action: () => Promise<unknown>, refresh = true) {
  if (managing.value) return
  managing.value = true
  try {
    await action()
    if (refresh) await reload()
  } catch (cause) { message.error(errorMessage(cause)) } finally { managing.value = false }
}

function clearEditor() {
  editId.value = null
  input.value = ''
  shared.value = false
}

function edit(id: number) {
  return manageAction(async () => {
    const result = await rssApi.edit(id)
    editId.value = id
    shared.value = result.shared
    input.value = JSON.stringify(result.config, null, 2)
  }, false)
}

function remove(id: number) {
  return manageAction(async () => {
    await rssApi.remove(id)
    if (editId.value === id) clearEditor()
  })
}

function editLink(item?: Subscription) {
  linkId.value = item?.id ?? null
  linkName.value = item?.name ?? ''
  linkUrl.value = item?.url ?? ''
  autoUpdate.value = item?.autoUpdate ?? true
}

function openLinks() {
  return manageAction(async () => {
    links.value = await rssApi.subscriptions()
    editLink()
    manage.value = false
    linkManager.value = true
  }, false)
}

function linkAction(action: () => Promise<unknown>) {
  return manageAction(async () => {
    try { await action() } finally { links.value = await rssApi.subscriptions() }
  })
}

function saveLink() {
  return linkAction(async () => {
    const url = safeHref(linkUrl.value.trim())
    if (!url) throw new Error(t('链接无效'))
    if (linkId.value === null) await rssApi.addSubscription(linkName.value.trim(), url, autoUpdate.value)
    else await rssApi.saveSubscription(linkId.value, linkName.value.trim(), url, autoUpdate.value)
    editLink()
  })
}

function refreshLink(id: number) {
  return linkAction(() => rssApi.refreshSubscription(id))
}

function removeLink(id: number) {
  return linkAction(async () => {
    await rssApi.removeSubscription(id)
    if (linkId.value === id) editLink()
  })
}

function debug(item: RssSource) {
  manage.value = false
  debugSource.value = item
  debugShow.value = true
}

function openLogin(id: number) {
  loginId.value = id
  loginShow.value = true
}

function setEnabled(item: RssSource) {
  return manageAction(async () => {
    const { config, shared } = await rssApi.edit(item.id)
    await rssApi.save(item.id, { ...config, enabled: !item.enabled }, shared)
    if (editId.value === item.id) clearEditor()
  })
}

function save() {
  return manageAction(async () => {
    if (editId.value === null) await rssApi.import(input.value)
    else await rssApi.save(editId.value, JSON.parse(input.value) as unknown, shared.value)
    clearEditor()
    message.success(t('操作成功'))
  })
}

function addFeed() {
  return manageAction(async () => {
    const url = safeHref(feedUrl.value.trim())
    if (!url) throw new Error(t('链接无效'))
    await rssApi.import(JSON.stringify({ sourceName: feedName.value.trim(), sourceUrl: url }))
    feedName.value = ''
    feedUrl.value = ''
    message.success(t('操作成功'))
  })
}

function readFile(event: Event) {
  const field = event.target as HTMLInputElement
  const file = field.files?.[0]
  field.value = ''
  if (!file) return
  void manageAction(async () => {
    clearEditor()
    input.value = await file.text()
  }, false)
}

function exportSources() {
  return manageAction(async () => {
    const result = await rssApi.export()
    const url = URL.createObjectURL(new Blob([JSON.stringify(result, null, 2)], { type: 'application/json' }))
    const link = document.createElement('a')
    link.href = url
    link.download = 'rssSources.json'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  }, false)
}

function importFromLink() {
  return manageAction(async () => {
    const url = new URL(importLink.value.trim())
    if (url.protocol === 'http:' || url.protocol === 'https:') await rssApi.importUrl(url.href)
    else {
      const target = safeHref(url.searchParams.get('src'))
      if (url.protocol !== 'legado:' || url.host !== 'import' || !target) throw new Error(t('链接无效'))
      switch (url.pathname.toLowerCase()) {
        case '/rsssource': await rssApi.importUrl(target); break
        case '/booksource': await sourceApi.importUrl(target); break
        case '/replacerule': await subscriptionApi.importRuleUrl('replace', target); break
        case '/dictrule': await subscriptionApi.importRuleUrl('dict', target); break
        case '/texttocrule': await subscriptionApi.importRuleUrl('txt-toc', target); break
        case '/httptts': await rssApi.importTts(target); break
        default: throw new Error(t('不支持此导入链接'))
      }
    }
    importLink.value = ''
    message.success(t('操作成功'))
  })
}

function reviewImport(link: string) {
  importLink.value = link
  manage.value = true
}

onDeactivated(() => {
  abortActiveNav()
})

onBeforeUnmount(() => {
  abortActiveNav()
  frameResizeCleanup?.()
  frameResizeCleanup = null
})

function frameLoaded(event: Event) {
  frameResizeCleanup?.()
  frameResizeCleanup = null
  const frame = event.target as HTMLIFrameElement
  const frameDoc = frame.contentDocument
  if (!frameDoc?.body.children.length) return
  const doc = frameDoc
  function followLink(event: Event) {
    const node = event.target as Node | null
    const target = node?.nodeType === Node.ELEMENT_NODE ? node as Element : node?.parentElement
    const imgEl = target?.closest('img[src]') as HTMLImageElement | null
    if (imgEl && !target?.closest('a[href]')) {
      const imgs = Array.from(doc.querySelectorAll<HTMLImageElement>('img[src]'))
        .map((el) => el.getAttribute('src')?.trim() || '')
        .filter((s) => /^https?:\/\//i.test(s) || /^data:image\//i.test(s))
      const idx = imgs.indexOf((imgEl.getAttribute('src') || '').trim())
      if (imgs.length) {
        event.preventDefault()
        openArticleImageViewer(imgs, idx >= 0 ? idx : 0)
        return
      }
    }
    const link = target?.closest('a[href]')?.getAttribute('href')?.trim()
    if (!link) return
    if (link.startsWith('#')) return
    event.preventDefault()
    if (/^legado:\/\/import\//i.test(link)) {
      reviewImport(link)
    } else if (safeHref(link)) {
      window.open(link, '_blank', 'noopener,noreferrer')
    }
  }
  doc.addEventListener('click', followLink, { capture: true })

  // 所有订阅正文（视频简介与普通图文）统一按内容真实高度自适应展开，避免再嵌一层带滚动条的小框。
  const syncHeight = () => {
    const h = Math.max(doc.body.scrollHeight, doc.documentElement.scrollHeight)
    if (h > 0) frame.style.height = `${Math.min(12000, Math.ceil(h) + 4)}px`
  }
  syncHeight()
  const imgs = Array.from(doc.querySelectorAll('img'))
  for (const img of imgs) {
    img.addEventListener('load', syncHeight)
    img.addEventListener('error', syncHeight)
  }
  const ro = typeof ResizeObserver !== 'undefined' ? new ResizeObserver(syncHeight) : null
  ro?.observe(doc.body)
  frameResizeCleanup = () => {
    ro?.disconnect()
    for (const img of imgs) {
      img.removeEventListener('load', syncHeight)
      img.removeEventListener('error', syncHeight)
    }
  }
  frame.dataset.ready = 'true'
}
</script>

<template>
  <section class="rss">
    <div class="rss-actions">
      <n-select v-model:value="group" clearable :options="groupOptions" :placeholder="t('选择分组')"
        @update:value="() => { if (!sourceOptions.some((item) => item.value === source)) selectSource(null) }" />
      <n-select :value="source" :options="sourceOptions" :virtual-scroll="false" filterable :placeholder="t('选择订阅源')" @update:value="selectSource" />
      <n-button :type="favorites ? 'primary' : 'default'" @click="showFavorites">{{ t('收藏') }}</n-button>
      <n-button @click="manage = true">{{ t('管理订阅源') }}</n-button>
      <n-button v-if="selected?.hasLogin" @click="openLogin(selected.id)">{{ t('订阅源登录') }}</n-button>
    </div>
    <n-select v-if="categoryOptions.length > 1 && !reading" :value="category" :options="categoryOptions" :placeholder="t('分类')" @update:value="loadCategory" />
    <div v-if="reading" class="rss-actions">
      <n-button @click="closeArticle">{{ t('返回') }}</n-button>
      <strong>{{ reading.article.title }}</strong>
      <n-button :disabled="loading" @click="toggleStar(reading)">{{ reading.article.starred ? t('取消收藏') : t('收藏') }}</n-button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <n-spin :show="loading">
      <template v-if="displayed">
        <a v-if="safeHref(displayed.url)" :href="safeHref(displayed.url)" target="_blank" rel="noopener noreferrer">{{ t('在新标签页打开') }}</a>
        <rss-video-player v-if="reading?.article.access && displayed.url && displayed.video" :key="`${reading.sourceId}:${displayed.url}`"
          :source-id="reading.sourceId" :url="displayed.url" :access="reading.article.access" :title="reading.article.title"
          :poster="videoPoster" />
        <rss-audio-player v-if="resolvedAudios.length" :key="`audio:${reading?.sourceId}:${displayed.url}`"
          :tracks="resolvedAudios" :title="reading?.article.title" :poster="videoPoster" />
        <rss-image-gallery v-if="parsedRssHtml.useGallery" :key="`gallery:${reading?.sourceId}:${displayed.url}`"
          :images="parsedRssHtml.galleryImages" :title="reading?.article.title" :origin="displayed.url ?? undefined"
          :rss-source-id="reading?.sourceId" />
        <div v-if="displayed.imports?.length" class="rss-actions">
          <n-button v-for="item in displayed.imports" :key="item.url" @click="reviewImport(item.url)">{{ item.label || t('导入链接') }}</n-button>
        </div>
        <iframe v-if="frameHtml" :key="frameHtml" class="rss-auto-frame" :class="{ 'rss-video-description': displayed.video || parsedRssHtml.useGallery }" :title="reading?.article.title ?? selected?.name"
          sandbox="allow-same-origin" referrerpolicy="no-referrer" :srcdoc="frameHtml" @load="frameLoaded" />
        <iframe v-else-if="selected?.single && safeHref(displayed.url)" :title="selected.name" :src="safeHref(displayed.url)"
          sandbox="allow-scripts allow-forms" referrerpolicy="no-referrer" />
        <image-viewer v-model:show="articleViewerOpen" :src="articleViewerImages[articleViewerIndex] ?? ''" :images="articleViewerImages" v-model:index="articleViewerIndex" />
      </template>
      <template v-else>
        <div v-for="item in articles" :key="`${item.sourceId}:${item.article.key}`" class="rss-article card">
          <queued-thumb v-if="item.article.image" :src="proxyImage(item.article.image, { rssSourceId: item.sourceId, cover: true })" />
          <n-button text class="rss-title" :class="{ muted: item.article.read }" @click="openArticle(item)">{{ item.article.title }}</n-button>
          <small v-if="item.article.date" class="muted">{{ item.article.date }}</small>
          <n-button size="small" @click="toggleStar(item)">{{ item.article.starred ? t('取消收藏') : t('收藏') }}</n-button>
        </div>
        <n-button v-if="page?.nextPage" :disabled="loading" @click="loadPage(true)">{{ t('加载更多') }}</n-button>
        <n-empty v-if="!loading && !error && !articles.length" :description="source || favorites ? t('暂无文章') : t('选择订阅源')" />
      </template>
    </n-spin>

    <responsive-dialog v-model:show="manage" :title="t('管理订阅源')">
      <div class="rss">
        <div class="rss-actions">
          <n-input v-model:value="importLink" :placeholder="t('订阅源 JSON 地址或 legado:// 导入链接')" />
          <n-button :disabled="!importLink.trim()" :loading="managing" @click="importFromLink">{{ t('导入链接') }}</n-button>
        </div>
        <div class="rss-actions">
          <n-input v-model:value="feedName" :placeholder="t('名称')" />
          <n-input v-model:value="feedUrl" placeholder="https://…/feed.xml" />
          <n-button :disabled="!feedName.trim() || !feedUrl.trim()" :loading="managing" @click="addFeed">{{ t('添加 RSS / Atom') }}</n-button>
        </div>
        <div class="rss-actions">
          <label class="rss-file">{{ t('选择文件') }} <input type="file" accept=".json,application/json" @change="readFile"></label>
          <n-button :disabled="managing" @click="exportSources">{{ t('导出') }}</n-button>
          <n-button v-if="canManageLinks" :disabled="managing" @click="openLinks">{{ t('管理订阅源更新链接') }}</n-button>
        </div>
        <div v-for="item in sources" :key="item.id" class="rss-actions rss-source">
          <strong>{{ item.name }}</strong>
          <span v-if="item.shared" class="muted">{{ t('公开') }}</span>
          <small v-if="item.video" class="muted">{{ item.video === 'CONFIGURED' ? t('已配置媒体规则') : t('疑似需要媒体适配') }}</small>
          <n-button v-if="item.editable" :disabled="managing" size="small" @click="setEnabled(item)">{{ item.enabled ? t('禁用') : t('启用') }}</n-button>
          <n-button v-if="item.editable" :disabled="managing" size="small" @click="edit(item.id)">{{ t('编辑') }}</n-button>
          <n-button v-if="item.enabled && item.editable" :disabled="managing" size="small" @click="debug(item)">{{ t('调试') }}</n-button>
          <n-popconfirm v-if="item.editable" @positive-click="remove(item.id)">
            <template #trigger><n-button :disabled="managing" size="small">{{ t('删除') }}</n-button></template>
            {{ t('确认删除？') }}
          </n-popconfirm>
        </div>
        <n-input v-model:value="input" type="textarea" :rows="6" :placeholder="t('粘贴阅读 3 的订阅源 JSON')" />
        <div class="rss-actions">
          <n-checkbox v-if="editId !== null && auth.isAdmin" v-model:checked="shared">{{ t('公开可见') }}</n-checkbox>
          <n-button v-if="editId !== null" @click="clearEditor">{{ t('取消') }}</n-button>
          <n-button type="primary" :disabled="!input.trim()" :loading="managing" @click="save">{{ editId === null ? t('导入') : t('保存') }}</n-button>
        </div>
      </div>
    </responsive-dialog>
    <responsive-dialog v-model:show="linkManager" :title="t('管理订阅源更新链接')">
      <div class="rss">
        <label for="rss-update-name">{{ t('名称') }}</label>
        <n-input v-model:value="linkName" :input-props="{ id: 'rss-update-name' }" />
        <label for="rss-update-url">{{ t('订阅链接') }}</label>
        <n-input v-model:value="linkUrl" :input-props="{ id: 'rss-update-url', inputmode: 'url' }" placeholder="https://…/rssSources.json" />
        <div class="rss-actions">
          <n-checkbox v-model:checked="autoUpdate">{{ t('自动更新') }}</n-checkbox>
          <n-button v-if="linkId !== null" @click="editLink()">{{ t('取消') }}</n-button>
          <n-button type="primary" :loading="managing" :disabled="!linkUrl.trim()" @click="saveLink">{{ t('保存') }}</n-button>
        </div>
        <div v-for="item in links" :key="item.id" class="rss rss-source">
          <strong>{{ item.name }}</strong>
          <small v-if="item.lastResult" class="muted">{{ item.lastResult }}</small>
          <div class="rss-actions">
            <n-button :disabled="managing" size="small" @click="editLink(item)">{{ t('编辑') }}</n-button>
            <n-button :disabled="managing" size="small" @click="refreshLink(item.id)">{{ t('刷新') }}</n-button>
            <n-popconfirm @positive-click="removeLink(item.id)">
              <template #trigger><n-button :disabled="managing" size="small">{{ t('删除订阅') }}</n-button></template>
              {{ t('删除更新链接不会删除已导入的订阅源。') }}
            </n-popconfirm>
          </div>
        </div>
      </div>
    </responsive-dialog>
    <rss-debug v-if="debugShow && debugSource" v-model:show="debugShow" :source="debugSource" />
    <source-config-modal v-if="loginId !== null" v-model:show="loginShow" :source-id="loginId" rss
      @update:show="(show) => { if (!show && source === loginId) loadCategory(category) }" />
  </section>
</template>

<style scoped>
.rss { display: grid; gap: 12px; }
.rss-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.rss-actions > :is(.n-select, .n-input) { flex: 1 1 160px; width: auto; }
.rss-actions > strong { flex: 1 1 auto; min-width: 0; overflow-wrap: anywhere; }
.rss-article { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 10px; margin-bottom: 8px; }
.rss-article img { width: 48px; height: 48px; object-fit: cover; border-radius: 4px; }
.rss-title { flex: 1 1 120px; min-width: 0; white-space: normal; text-align: start; justify-content: start; overflow-wrap: anywhere; }
.rss iframe { display: block; width: 100%; height: 65dvh; min-height: 240px; margin-top: 8px; border: 1px solid var(--app-border); border-radius: 10px; background: var(--app-surface); }
.rss iframe.rss-auto-frame { height: 120px; min-height: 0; }
.rss iframe.rss-video-description { height: 80px; min-height: 0; margin-top: 4px; }
.rss-file { max-width: 100%; }
.rss-file input { max-width: 100%; }
.rss-source { padding-block: 6px; overflow-wrap: anywhere; }
.rss :deep(button.n-button) { min-height: 36px; }
@media (pointer: coarse) { .rss :deep(button.n-button) { min-height: 44px; } }
</style>
