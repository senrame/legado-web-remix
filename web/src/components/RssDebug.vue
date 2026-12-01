<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import { NButton, NSelect } from 'naive-ui'
import { rssApi, type RssArticle, type RssSource } from '@/api/rss'
import { t } from '@/i18n'
import ResponsiveDialog from './ResponsiveDialog.vue'

const props = defineProps<{ source: RssSource }>()
const show = defineModel<boolean>('show', { required: true })
const categories = ref<string[]>([])
const category = ref(0)
const articles = ref<RssArticle[]>([])
const article = ref<string | null>(null)
const logs = ref<{ stage: string; result: string; failed: boolean }[]>([])
const running = ref(false)
const cancel = new AbortController()
onUnmounted(() => cancel.abort())
const selected = computed(() => articles.value.find((item) => item.key === article.value))
const categoryOptions = computed(() => categories.value.map((label, value) => ({ label, value })))

async function run(stage: string, action: () => Promise<string>) {
  if (running.value) return
  running.value = true
  try {
    logs.value.push({ stage, result: await action(), failed: false })
  } catch (cause) {
    logs.value.push({ stage, result: cause instanceof Error ? cause.message : t('执行失败'), failed: true })
  } finally {
    running.value = false
  }
}

function checkCategories() {
  logs.value = []
  categories.value = []
  category.value = 0
  articles.value = []
  article.value = null
  return run(t('分类'), async () => {
    categories.value = await rssApi.categories(props.source.id)
    return t('匹配 {0} 项', [categories.value.length])
  })
}

function checkList() {
  articles.value = []
  article.value = null
  return run(props.source.single ? t('单页工具') : t('文章列表'), async () => {
    if (props.source.single) {
      const result = await rssApi.single(props.source.id, category.value)
      return result.html ? t('正文长度 {0} 字符', [result.html.length]) : t('在新标签页打开')
    }
    const result = await rssApi.page(props.source.id, category.value)
    articles.value = result.articles
    article.value = articles.value[0]?.key ?? null
    return t('匹配 {0} 项', [articles.value.length])
  })
}

function checkArticle() {
  const item = selected.value
  if (!item) return
  return run(t('正文'), async () => {
    const html = item.link && item.access
      ? (await rssApi.article(props.source.id, item.link, item.access)).html
      : item.html
    return t('正文长度 {0} 字符', [html?.length ?? 0])
  })
}

function checkMedia() {
  const item = selected.value
  if (!item?.link || !item.access) return
  const { link, access } = item
  return run(t('测试媒体规则'), async () => {
    const result = await rssApi.video(props.source.id, { url: link, access, episode: 1, direct: false }, cancel.signal)
    return t('已解析 {0} 集', [result.episodes])
  })
}
</script>

<template>
  <responsive-dialog v-model:show="show" :title="`${t('调试')} · ${source.name}`">
    <div class="rss-debug">
      <n-button :loading="running" @click="checkCategories">{{ t('检测分类') }}</n-button>
      <template v-if="categories.length">
        <label>{{ t('分类') }}</label>
        <n-select v-model:value="category" :options="categoryOptions" :aria-label="t('分类')" :disabled="running"
          @update:value="() => { articles = []; article = null }" />
        <n-button :disabled="running" @click="checkList">{{ source.single ? t('检测单页工具') : t('检测文章列表') }}</n-button>
      </template>
      <template v-if="articles.length">
        <label>{{ t('文章列表') }}</label>
        <n-select v-model:value="article" :aria-label="t('文章列表')" :disabled="running" :options="articles.map((item) => ({ label: item.title, value: item.key }))" />
        <n-button :disabled="running || !article" @click="checkArticle">{{ t('检测正文') }}</n-button>
        <n-button v-if="selected?.link && selected.access" :disabled="running" @click="checkMedia">{{ t('测试媒体规则') }}</n-button>
      </template>
      <ul v-if="logs.length" aria-live="polite">
        <li v-for="(log, index) in logs" :key="index">{{ log.stage }} · {{ log.failed ? `${t('执行失败')} · ` : '' }}{{ log.result }}</li>
      </ul>
    </div>
  </responsive-dialog>
</template>

<style scoped>
.rss-debug { display: grid; gap: 8px; overflow-wrap: anywhere; }
.rss-debug ul { margin: 0; padding-inline-start: 1.5em; }
@media (pointer: coarse) { .rss-debug :deep(button.n-button) { min-height: 44px; } }
</style>
