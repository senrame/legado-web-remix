<script setup lang="ts">
import { computed, nextTick, onActivated, onBeforeUnmount, onDeactivated, onMounted, ref, toRefs, watch } from 'vue'
import { useExploreStore } from '@/stores/explore'
import { flexItemStyle } from '@/utils/flex'
import { onBeforeRouteLeave, useRouter } from 'vue-router'
import { NButton, NEmpty, NInput, NSelect, NSpin, NTabPane, NTabs, useMessage } from 'naive-ui'
import SearchResultItem from '@/components/SearchResultItem.vue'
import RssSubscriptions from '@/components/RssSubscriptions.vue'
import { shelfApi, sourceApi, toOpenRequest } from '@/api'
import { isAbortError } from '@/api/http'
import type { ExploreKind, SearchBook } from '@/api/types'
import { safeHref } from '@/utils/safeUrl'
import { showSourceToast } from '@/utils/effects'
import { t } from '@/i18n'
import { belongsToGroup, splitSourceGroups } from '@/utils/sourceGroups'
import { useAuthStore } from '@/stores/auth'

defineOptions({ name: 'ExploreView' })

const router = useRouter()
const message = useMessage()

const explore = useExploreStore()
const auth = useAuthStore()
const { sources, sourceId, group, kinds, infoMap, activeKind, books, page, noMore } = toRefs(explore.state)
const kindsLoading = ref(false)
const kindsExpanded = ref(false)
const loading = ref(false)
const opening = ref<string | null>(null)
const acting = ref<string | null>(null)
const openLinks = ref<string[]>([])
const loadMoreEl = ref<HTMLElement | null>(null)
const collapsibleKinds = computed(() => kinds.value.length > 14)

let kindsRequest = 0
let resultsRequest = 0
let controlRequest = 0
let kindsAbort: AbortController | null = null
let resultsAbort: AbortController | null = null
let controlAbort: AbortController | null = null
let loadMoreObserver: IntersectionObserver | null = null
const activeTab = ref<'books' | 'rss'>('books')

function abortResults() {
  resultsAbort?.abort()
  resultsAbort = null
}

// 切换书源、切到订阅源或离开页面时立即中止在途请求，释放浏览器 HTTP/1.1 连接避免阻塞其它页面操作。
function invalidateRequests() {
  kindsRequest++
  resultsRequest++
  controlRequest++
  kindsAbort?.abort()
  kindsAbort = null
  abortResults()
  controlAbort?.abort()
  controlAbort = null
  kindsLoading.value = false
  loading.value = false
  acting.value = null
  openLinks.value = []
}

watch(activeTab, (tab) => {
  if (tab !== 'books') {
    invalidateRequests()
  } else if (explore.state.initialized && sourceId.value !== null && !kinds.value.length && !kindsLoading.value) {
    void loadKinds()
  }
})

watch([sourceId, () => auth.user?.id], () => {
  invalidateRequests()
  kindsExpanded.value = false
}, { flush: 'sync' })
onDeactivated(() => {
  invalidateRequests()
})
onBeforeUnmount(() => {
  invalidateRequests()
  loadMoreObserver?.disconnect()
  loadMoreObserver = null
})

watch(loadMoreEl, (el, prev) => {
  if (prev) loadMoreObserver?.unobserve(prev)
  if (!el || typeof IntersectionObserver === 'undefined') return
  if (!loadMoreObserver) {
    loadMoreObserver = new IntersectionObserver(
      (entries) => {
        if (!entries.some((e) => e.isIntersecting)) return
        if (!activeKind.value || !isLink(activeKind.value) || loading.value || noMore.value || !books.value.length) return
        void loadPage()
      },
      { rootMargin: '240px 0px' },
    )
  }
  loadMoreObserver.observe(el)
})

function clearDiscovery() {
  resultsRequest++
  abortResults()
  loading.value = false
  kinds.value = []
  infoMap.value = {}
  activeKind.value = null
  books.value = []
  page.value = 1
  noMore.value = false
}

onBeforeRouteLeave(() => {
  explore.state.scrollTop = document.scrollingElement?.scrollTop ?? 0
})
onActivated(async () => {
  await nextTick()
  window.scrollTo(0, explore.state.scrollTop)
})

const availableSources = computed(() =>
  sources.value
    .filter((s) => s.hasExplore && s.enabledExplore && s.enabled),
)

/** 分组筛选的保留值（正常分组名不会与它们冲突） */
const ALL_GROUPS = '__all__'
const UNGROUPED_GROUP = '__ungrouped__'

/** 按当前分组筛选后的书源；一个书源可以属于多个分组 */
const filteredSources = computed(() => {
  const current = group.value
  if (current === null) return availableSources.value
  if (current === UNGROUPED_GROUP) return availableSources.value.filter((s) => !splitSourceGroups(s.bookSourceGroup).length)
  return availableSources.value.filter((s) => belongsToGroup(s, current))
})

/** 分组下拉：全部、已有分组和未分组 */
const groupOptions = computed(() => {
  const names = new Set<string>()
  for (const source of availableSources.value) {
    for (const name of splitSourceGroups(source.bookSourceGroup)) names.add(name)
  }
  const options: { label: string; value: string }[] = [{ label: t('全部'), value: ALL_GROUPS }]
  options.push(...[...names].sort((a, b) => a.localeCompare(b)).map((label) => ({ label, value: label })))
  if (availableSources.value.some((s) => !splitSourceGroups(s.bookSourceGroup).length)) {
    options.push({ label: t('未分组'), value: UNGROUPED_GROUP })
  }
  return options
})

/** 分组筛选框的值：store 中用 null 表示全部 */
const groupSelection = computed<string>({
  get: () => group.value ?? ALL_GROUPS,
  set: (value) => { group.value = value === ALL_GROUPS ? null : value },
})

const sourceOptions = computed(() => {
  const counts = new Map<string, number>()
  for (const s of filteredSources.value) {
    counts.set(s.bookSourceName, (counts.get(s.bookSourceName) ?? 0) + 1)
  }
  return filteredSources.value.map((source) => ({
    label: (counts.get(source.bookSourceName) ?? 0) > 1
      ? `${source.bookSourceName} (${source.isPublic ? t('公共') : t('私有')})`
      : source.bookSourceName,
    value: source.id,
  }))
})

/** 重新获取书源列表；当前书源不可用时切换到第一个。返回书源是否变化 */
async function reloadSources(): Promise<boolean> {
  sources.value = await sourceApi.list()
  // 已选分组不存在时回到“全部”，避免筛选结果一直为空
  const current = group.value
  if (current !== null) {
    const exists = current === UNGROUPED_GROUP
      ? availableSources.value.some((s) => !splitSourceGroups(s.bookSourceGroup).length)
      : availableSources.value.some((s) => belongsToGroup(s, current))
    if (!exists) group.value = null
  }
  if (!filteredSources.value.some((o) => o.id === sourceId.value)) {
    sourceId.value = filteredSources.value[0]?.id ?? null
    return true
  }
  return false
}

/** 切换分组后，如果当前书源不在该分组中，切换到分组里的第一个并加载分类 */
watch(group, async () => {
  const list = filteredSources.value
  if (list.some((source) => source.id === sourceId.value)) return
  sourceId.value = list[0]?.id ?? null
  if (sourceId.value) {
    await loadKinds()
  } else clearDiscovery()
})

onMounted(async () => {
  if (explore.state.initialized) return
  try {
    await reloadSources()
    if (sourceId.value && activeTab.value === 'books') await loadKinds()
    explore.state.initialized = true
  } catch (e: any) {
    message.error(e.message)
  }
})

const refreshing = ref(false)
/** 刷新：重新获取书源列表和当前书源的分类 */
async function refreshAll() {
  refreshing.value = true
  try {
    const changed = await reloadSources()
    if (sourceId.value) await loadKinds(true, !changed)
    else clearDiscovery()
    message.success(t('已刷新，共 {0} 个支持发现的书源', [availableSources.value.length]))
  } catch (e: any) {
    message.error(e.message)
  } finally {
    refreshing.value = false
  }
}

async function loadKinds(refresh = false, keepSelection = false) {
  const id = sourceId.value
  if (id === null) return
  const request = ++kindsRequest
  kindsAbort?.abort()
  const controller = new AbortController()
  kindsAbort = controller
  kindsLoading.value = true
  const prevTitle = activeKind.value?.title
  if (!keepSelection) clearDiscovery()
  try {
    const r = await sourceApi.exploreKinds(id, refresh, controller.signal)
    if (request !== kindsRequest || controller.signal.aborted) return
    kinds.value = r.kinds
    infoMap.value = r.infoMap
    const again = keepSelection && prevTitle ? r.kinds.find((k) => k.title === prevTitle && k.url) : null
    const first = again ?? r.kinds.find((k) => isLink(k))
    if (first && activeTab.value === 'books') await selectKind(first)
  } catch (error) {
    if (request === kindsRequest && !controller.signal.aborted && !isAbortError(error)) {
      message.error(error instanceof Error ? error.message : String(error))
    }
  } finally {
    if (kindsAbort === controller) kindsAbort = null
    if (request === kindsRequest) kindsLoading.value = false
  }
}

function changeSource(id: number | null) {
  sourceId.value = id
  if (id === null) clearDiscovery()
  else return loadKinds()
}

// ---------- 分类类型 ----------
const isControl = (k: ExploreKind) => k.type !== 'url'
/** 书源的发现规则执行出错（与 App 相同，出错时返回一个标题为 ERROR: 的分类，地址是错误详情） */
const isError = (k: ExploreKind) => k.title?.startsWith('ERROR:')
/** 错误信息只取第一行（脚本错误会附带大段源码上下文） */
const errorText = (k: ExploreKind) => k.title.slice(6).split(/\n| Source context/)[0].trim() || t('未知错误')
const isLink = (k: ExploreKind) => !isControl(k) && !isError(k) && !!k.url && !k.url.trim().startsWith('{{')
const isJsLink = (k: ExploreKind) => !isControl(k) && !isError(k) && !!k.url && k.url.trim().startsWith('{{')
const label = (k: ExploreKind) => k.displayName || k.title

/** 按书源设定的 FlexChildStyle 布局，与 App 一致 */
function itemStyle(k: ExploreKind) {
  return flexItemStyle(k.style, false)
}

function applyEffects(r: { messages?: string[]; openUrls?: string[] }) {
  r.messages?.forEach((m) => m && showSourceToast(message, m))
  if (r.openUrls?.length) {
    openLinks.value = r.openUrls
    r.openUrls.forEach((u) => window.open(u, '_blank', 'noopener'))
  }
}

/** 执行控件 action，完成后重新生成分类（action 通常会修改书源变量） */
async function runControl(k: ExploreKind, value: string | null) {
  const id = sourceId.value
  if (id === null || !kinds.value.includes(k)) return
  const request = ++controlRequest
  controlAbort?.abort()
  const controller = new AbortController()
  controlAbort = controller
  if (value !== null) infoMap.value[k.title] = value
  acting.value = k.title
  try {
    const r = await sourceApi.exploreAction(
      id,
      {
        title: k.title,
        value,
        action: k.action,
      },
      controller.signal,
    )
    if (request !== controlRequest || controller.signal.aborted) return
    applyEffects(r)
    if (!r.ok) message.error(r.message || t('执行失败'))
    else if (r.result && /^https?:\/\//.test(r.result)) window.open(r.result, '_blank', 'noopener')
    await loadKinds(false, true)
  } catch (error) {
    if (request === controlRequest && !controller.signal.aborted && !isAbortError(error)) {
      message.error(error instanceof Error ? error.message : String(error))
    }
  } finally {
    if (controlAbort === controller) controlAbort = null
    if (request === controlRequest) acting.value = null
  }
}

function toggleNext(k: ExploreKind) {
  const chars = k.chars?.length ? k.chars : ['false', 'true']
  const cur = infoMap.value[k.title] ?? k.default ?? chars[0]
  const next = chars[(chars.indexOf(cur) + 1) % chars.length]
  runControl(k, next)
}

async function clickKind(k: ExploreKind) {
  const id = sourceId.value
  const url = k.url
  if (id === null || !url || !kinds.value.includes(k)) return
  if (isLink(k)) return selectKind(k)
  if (isJsLink(k)) {
    // 只执行 js 的分类（如打开登录页），不影响当前列表
    const request = resultsRequest
    controlAbort?.abort()
    const controller = new AbortController()
    controlAbort = controller
    try {
      const r = await sourceApi.explore(id, url, 1, controller.signal)
      if (request !== resultsRequest || controller.signal.aborted) return
      applyEffects(r)
      if (r.books.length) {
        resultsRequest++
        loading.value = false
        activeKind.value = k
        books.value = r.books
        page.value = 2
        noMore.value = false
      }
    } catch (error) {
      if (request === resultsRequest && !controller.signal.aborted && !isAbortError(error)) {
        message.error(error instanceof Error ? error.message : String(error))
      }
    } finally {
      if (controlAbort === controller) controlAbort = null
    }
  }
}

async function selectKind(k: ExploreKind) {
  if (!k.url) return
  abortResults()
  loading.value = false
  activeKind.value = k
  page.value = 1
  books.value = []
  noMore.value = false
  await loadPage()
}

async function loadPage() {
  const id = sourceId.value
  const url = activeKind.value?.url
  if (id === null || !url || loading.value) return
  const request = ++resultsRequest
  abortResults()
  const controller = new AbortController()
  resultsAbort = controller
  loading.value = true
  try {
    const r = await sourceApi.explore(id, url, page.value, controller.signal)
    if (request !== resultsRequest || controller.signal.aborted) return
    applyEffects(r)
    const exists = new Set(books.value.map((b) => b.bookUrl))
    const fresh = r.books.filter((b) => !exists.has(b.bookUrl))
    books.value.push(...fresh)
    if (!fresh.length) noMore.value = true
    page.value++
  } catch (error) {
    if (request === resultsRequest && !controller.signal.aborted && !isAbortError(error)) {
      message.error(error instanceof Error ? error.message : String(error))
    }
  } finally {
    if (resultsAbort === controller) resultsAbort = null
    if (request === resultsRequest) loading.value = false
  }
}

async function open(b: SearchBook) {
  opening.value = b.bookUrl
  try {
    const book = await shelfApi.open(toOpenRequest(b))
    router.push({ name: 'book', params: { id: book.id } })
  } catch (e: any) {
    message.error(e.message)
  } finally {
    opening.value = null
  }
}
</script>

<template>
  <div class="page">
    <n-tabs v-model:value="activeTab" type="segment">
      <n-tab-pane name="books" :tab="t('书源发现')" display-directive="show">
    <div class="page-header explore-header">
      <h2>{{ t('发现') }}</h2>
      <n-select
        v-model:value="groupSelection"
        :options="groupOptions"
        filterable
        :placeholder="t('选择分组')"
        class="group-select"
      />
      <n-select
        :value="sourceId"
        :options="sourceOptions"
        :virtual-scroll="false"
        filterable
        :placeholder="t('选择书源')"
        class="source-select"
        @update:value="changeSource"
      />
      <n-button size="small" :loading="refreshing" :title="t('重新获取书源列表和分类')" style="flex-shrink: 0" @click="refreshAll">{{ t('刷新') }}</n-button>
    </div>

    <n-empty v-if="!sourceOptions.length" :description="t('没有支持发现的书源')" style="padding: 60px 0" />

    <div v-if="openLinks.length" class="links card">
      <span class="muted">{{ t('书源请求打开以下网页（若未自动弹出请点击）：') }}</span>
      <a v-for="u in openLinks" :key="u" :href="safeHref(u)" target="_blank" rel="noopener">{{ u }}</a>
      <n-button text size="tiny" @click="openLinks = []">{{ t('关闭') }}</n-button>
    </div>

    <n-spin :show="kindsLoading">
      <div class="kinds" :class="{ collapsed: collapsibleKinds && !kindsExpanded }">
        <template v-for="(k, i) in kinds" :key="i">
          <!-- 发现规则执行出错 -->
          <div v-if="isError(k)" class="kind-error">
            <div>{{ t('获取发现分类失败：{0}', [errorText(k)]) }}</div>
            <details v-if="k.url">
              <summary>{{ t('错误详情') }}</summary>
              <pre>{{ k.url.slice(0, 4000) }}</pre>
            </details>
          </div>
          <!-- 下拉选择 -->
          <div v-else-if="k.type === 'select'" class="kind control" :style="itemStyle(k)">
            <span class="control-label">{{ label(k) }}</span>
            <n-select
              size="small"
              :value="infoMap[k.title] ?? k.default ?? null"
              :options="(k.chars || []).map((c) => ({ label: c, value: c }))"
              :loading="acting === k.title"
              filterable
              @update:value="(v: string) => runControl(k, v)"
            />
          </div>
          <!-- 文本输入 -->
          <div v-else-if="k.type === 'text' || k.type === 'password'" class="kind control" :style="itemStyle(k)">
            <span class="control-label">{{ label(k) }}</span>
            <n-input
              size="small"
              :type="k.type === 'password' ? 'password' : 'text'"
              :value="infoMap[k.title] ?? ''"
              :loading="acting === k.title"
              @update:value="(v: string) => (infoMap[k.title] = v)"
              @keyup.enter="runControl(k, infoMap[k.title] ?? '')"
              @blur="runControl(k, infoMap[k.title] ?? '')"
            />
          </div>
          <!-- 开关：在 chars 中循环 -->
          <n-button
            v-else-if="k.type === 'toggle'"
            class="kind"
            :style="itemStyle(k)"
            size="small"
            :loading="acting === k.title"
            @click="toggleNext(k)"
          >{{ label(k) }}：{{ infoMap[k.title] ?? k.default ?? '' }}</n-button>
          <!-- 按钮 -->
          <n-button
            v-else-if="k.type === 'button'"
            class="kind"
            :style="itemStyle(k)"
            size="small"
            secondary
            :loading="acting === k.title"
            @click="runControl(k, null)"
          >{{ label(k) }}</n-button>
          <!-- 分类链接 -->
          <button
            v-else-if="k.url"
            class="kind chip"
             :class="{ active: activeKind?.title === k.title && activeKind?.url === k.url, js: isJsLink(k) }"
            :style="itemStyle(k)"
            @click="clickKind(k)"
          >{{ label(k) }}</button>
          <!-- 纯标题（分隔行 / 占位） -->
          <div v-else class="kind heading" :class="{ spacer: /^-+$/.test(k.title.trim()) }" :style="itemStyle(k)">
            {{ /^-+$/.test(k.title.trim()) ? '' : k.title }}
          </div>
        </template>
      </div>
      <div v-if="collapsibleKinds" class="kinds-toggle">
        <span v-if="!kindsExpanded && activeKind" class="muted small ellipsis">{{ t('当前：{0}', [label(activeKind)]) }}</span>
        <n-button
          text
          size="tiny"
          :aria-expanded="kindsExpanded"
          @click="kindsExpanded = !kindsExpanded"
        >{{ kindsExpanded ? t('收起分类') : t('展开全部分类 ({0})', [kinds.length]) }}</n-button>
      </div>
    </n-spin>

    <div class="results">
      <search-result-item v-for="b in books" :key="b.bookUrl" :book="b" :loading="opening === b.bookUrl" @open="open(b)" />
    </div>
    <div v-if="activeKind && isLink(activeKind)" ref="loadMoreEl" class="more">
      <n-button v-if="!noMore" :loading="loading" @click="loadPage">{{ t('加载更多') }}</n-button>
      <span v-else class="muted">{{ t('没有更多了') }}</span>
    </div>
      </n-tab-pane>
      <n-tab-pane name="rss" :tab="t('订阅源')" display-directive="show:lazy">
        <rss-subscriptions />
      </n-tab-pane>
    </n-tabs>
  </div>
</template>

<style scoped>
/* 分组和书源下拉框：宽屏靠右，窄屏自动换行，避免 390px 横向溢出 */
.explore-header {
  flex-wrap: wrap;
}

/* 去掉全局样式给标题的最小宽度 120px；宽屏时标题占剩余空间（下拉框和按钮靠右），窄屏时下拉框变窄 */
.explore-header h2 {
  flex: 1 0 auto;
  min-width: 0;
  white-space: nowrap;
}

.group-select {
  flex: 0 1 160px;
  min-width: 0;
}

.source-select {
  flex: 0 1 240px;
  min-width: 0;
}

@media (max-width: 600px) {
  /* 390px 窄屏：标题独占一行，分组和书源各占一份，避免横向溢出 */
  .explore-header h2 {
    flex: 1 1 100%;
  }

  .group-select {
    flex: 1 1 110px;
  }

  .source-select {
    flex: 1 1 150px;
  }
}

.kinds {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
  min-height: 32px;
}

.kinds.collapsed {
  max-height: 86px;
  overflow: hidden;
  position: relative;
}

.kinds-toggle {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  margin: -4px 0 14px;
}

.kinds-toggle .small {
  font-size: 12px;
  margin-right: auto;
}

.kind {
  min-width: 0;
}

.control {
  display: flex;
  align-items: center;
  gap: 8px;
}

.control-label {
  font-size: 13px;
  color: var(--app-text-2);
  white-space: nowrap;
}

.chip {
  border: 1px solid var(--app-border);
  background: var(--app-surface);
  color: var(--app-text);
  border-radius: 6px;
  padding: 5px 10px;
  font-size: 13px;
  cursor: pointer;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  transition: border-color 0.15s, color 0.15s;
}

.chip:hover {
  border-color: var(--app-accent);
}

.chip.active {
  border-color: var(--app-accent);
  color: var(--app-accent);
  background: color-mix(in srgb, var(--app-accent) 10%, var(--app-surface));
  font-weight: 600;
}

.chip.js {
  border-style: dashed;
}

.heading {
  font-size: 13px;
  font-weight: 600;
  color: var(--app-text-2);
  padding: 8px 2px 2px;
  text-align: center;
}

.heading.spacer {
  padding: 0;
}

.links {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px 14px;
  margin-bottom: 14px;
  font-size: 13px;
}

.links a {
  color: var(--app-accent);
  word-break: break-all;
}

.results {
  display: grid;
  /* minmax(0, …)：列宽不被书籍卡片里不换行的长文字撑开（手机上会超出屏幕） */
  grid-template-columns: repeat(auto-fill, minmax(min(420px, 100%), 1fr));
  gap: 12px;
}

.more {
  text-align: center;
  padding: 20px;
}

@media (max-width: 767px) {
  .results {
    grid-template-columns: minmax(0, 1fr);
  }
}
.kind-error {
  flex: 1 1 100%;
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(208, 48, 80, 0.08);
  color: #d03050;
  font-size: 13px;
}

.kind-error pre {
  max-height: 240px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-all;
  font-size: 11px;
  color: var(--app-text-2);
}
</style>
