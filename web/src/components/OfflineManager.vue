<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { NButton, NEmpty, NProgress, NSpin, useDialog, useMessage } from 'naive-ui'
import { listOfflineBooks, offlineStats, type OfflineBook } from '@/offline/db'
import { useOfflineStore, type DownloadTask } from '@/stores/offline'
import { t } from '@/i18n'

const router = useRouter()
const message = useMessage()
const dialog = useDialog()
const offline = useOfflineStore()

interface Row {
  rec: OfflineBook
  count: number
  size: number
}

const rows = ref<Row[]>([])
const loading = ref(false)
const usage = ref<{ usage: number; quota: number } | null>(null)
const persisted = ref<boolean | null>(null)

const totalSize = computed(() => rows.value.reduce((s, r) => s + r.size, 0))
const taskList = computed(() => [...offline.tasks.values()])

function fmtSize(n: number) {
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`
}

function taskPercentage(task: DownloadTask) {
  if (task.preparing) return 0
  if (!task.total) return task.running ? 0 : 100
  return Math.min(100, Math.round((task.done / task.total) * 100))
}

function taskStatus(task: DownloadTask): 'default' | 'success' | 'error' | 'warning' {
  if (task.error) return 'error'
  if (task.running) return 'default'
  if (task.failed > 0) return 'warning'
  return 'success'
}

let loadSeq = 0
async function load(silent = false) {
  const seq = ++loadSeq
  if (!silent) loading.value = true
  try {
    const [books, stats] = await Promise.all([listOfflineBooks(), offlineStats()])
    if (seq !== loadSeq) return
    rows.value = books
      .map((rec) => ({ rec, count: stats.get(rec.bookId)?.count ?? 0, size: stats.get(rec.bookId)?.size ?? 0 }))
      .sort((a, b) => b.size - a.size)
    if (navigator.storage?.estimate) {
      const e = await navigator.storage.estimate()
      if (seq !== loadSeq) return
      usage.value = { usage: e.usage ?? 0, quota: e.quota ?? 0 }
    }
    if (navigator.storage?.persisted) {
      const p = await navigator.storage.persisted()
      if (seq !== loadSeq) return
      persisted.value = p
    }
  } catch (e: any) {
    if (!silent && seq === loadSeq) message.error(e.message)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

let refreshTimer: ReturnType<typeof setTimeout> | null = null
function scheduleRefresh() {
  if (refreshTimer) return
  refreshTimer = setTimeout(() => {
    refreshTimer = null
    load(true)
  }, 400)
}

watch(
  () => taskList.value.map((task) => `${task.bookId}:${task.running}:${task.done}:${task.failed}:${task.error ?? ''}`).join('|'),
  () => scheduleRefresh(),
)

watch(() => offline.bookIds.size, () => scheduleRefresh())

onMounted(() => load())
onBeforeUnmount(() => {
  loadSeq++
  if (refreshTimer) clearTimeout(refreshTimer)
})

async function requestPersist() {
  if (!navigator.storage?.persist) return message.warning(t('当前浏览器不支持'))
  persisted.value = await navigator.storage.persist()
  if (persisted.value) message.success(t('已开启，浏览器不会在空间不足时自动清理离线数据'))
  else message.warning(t('浏览器拒绝了请求。把网站添加到主屏幕（安装为应用）后再试，成功率更高'))
}

function remove(r: Row) {
  dialog.warning({
    title: t('删除离线数据'),
    content: t('删除《{0}》保存在本机的 {1} 章？', [r.rec.book.name, r.count]),
    positiveText: t('删除'),
    negativeText: t('取消'),
    onPositiveClick: async () => {
      await offline.remove(r.rec.bookId)
      await load()
    },
  })
}

function removeAll() {
  dialog.warning({
    title: t('清空离线数据'),
    content: t('删除本机保存的全部 {0} 本书？服务器上的书架和进度不受影响。', [rows.value.length]),
    positiveText: t('全部删除'),
    negativeText: t('取消'),
    onPositiveClick: async () => {
      const ids = [...new Set([...rows.value.map((r) => r.rec.bookId), ...taskList.value.map((task) => task.bookId)])]
      for (const id of ids) await offline.remove(id)
      await load()
    },
  })
}
</script>

<template>
  <div>
    <div class="summary small">
      <span>{{ t('离线书籍 {0} 本，约 {1}', [rows.length, fmtSize(totalSize)]) }}</span>
      <span v-if="usage" class="muted">{{ t('· 浏览器已用 {0} / 可用 {1}', [fmtSize(usage.usage), fmtSize(usage.quota)]) }}</span>
      <div style="flex: 1" />
      <template v-if="persisted !== null">
        <span v-if="persisted" class="muted">{{ t('已开启持久存储') }}</span>
        <n-button v-else size="tiny" @click="requestPersist">{{ t('防止浏览器自动清理') }}</n-button>
      </template>
      <n-button v-if="rows.length" size="tiny" type="error" quaternary @click="removeAll">{{ t('全部删除') }}</n-button>
    </div>

    <div v-if="taskList.length" class="task-list">
      <div v-for="task in taskList" :key="task.bookId" class="task-row">
        <div class="task-head">
          <span class="name ellipsis" @click="router.push({ name: 'book', params: { id: task.bookId } })">
            {{ task.bookName || t('正在准备下载…') }}
          </span>
          <span class="muted small nowrap">
            <template v-if="task.preparing">{{ t('正在准备下载…') }}</template>
            <template v-else>{{ t('离线下载 {0}/{1}', [task.done, task.total]) }}</template>
            <template v-if="task.failed"> · {{ t('{0} 失败', [task.failed]) }}</template>
          </span>
          <n-button v-if="task.running" size="tiny" quaternary @click="offline.cancel(task.bookId)">{{ t('取消') }}</n-button>
          <n-button v-else size="tiny" quaternary @click="offline.dismissTask(task.bookId)">{{ t('关闭') }}</n-button>
        </div>
        <n-progress
          type="line"
          :percentage="taskPercentage(task)"
          :status="taskStatus(task)"
          :height="5"
          :show-indicator="false"
        />
        <div v-if="task.error" class="task-error small">{{ task.error }}</div>
      </div>
    </div>

    <n-spin :show="loading">
      <n-empty v-if="!rows.length && !taskList.length && !loading" :description="t('还没有离线下载的书')" size="small" style="padding: 16px 0" />
      <div v-for="r in rows" :key="r.rec.bookId" class="row">
        <div class="name ellipsis" @click="router.push({ name: 'book', params: { id: r.rec.bookId } })">
          {{ r.rec.book.name }}
          <span class="muted small">· {{ r.rec.book.author }}</span>
        </div>
        <span class="muted small nowrap">{{ t('{0}/{1} 章 · {2}', [r.count, r.rec.chapters.filter((c) => !c.isVolume).length, fmtSize(r.size)]) }}</span>
        <n-button size="tiny" quaternary type="error" @click="remove(r)">{{ t('删除') }}</n-button>
      </div>
    </n-spin>
  </div>
</template>

<style scoped>
.small {
  font-size: 13px;
}

.summary {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.task-list {
  margin-bottom: 10px;
}

.task-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 0;
  border-top: 1px solid rgba(128, 128, 128, 0.15);
}

.task-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.task-error {
  color: #d03050;
}

.row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 0;
  border-top: 1px solid rgba(128, 128, 128, 0.15);
}

.name {
  flex: 1;
  min-width: 0;
  cursor: pointer;
}

.nowrap {
  white-space: nowrap;
}
</style>
