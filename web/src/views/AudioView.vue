<script setup lang="ts">
import { goBack } from '@/utils/navigation'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NAlert, NButton, NDrawer, NDrawerContent, NDropdown, NIcon, NInput, NInputNumber, NModal, NSpace, NSpin, useMessage } from 'naive-ui'
import {
  ArrowBackOutline, ExtensionPuzzleOutline, ListOutline, LocateOutline, MusicalNotesOutline,
  OptionsOutline, PauseCircle, PlayCircle, PlaySkipBack, PlaySkipForward, RefreshOutline,
  SpeedometerOutline, SwapVerticalOutline, TimerOutline,
} from '@vicons/ionicons5'
import BookCover from '@/components/BookCover.vue'
import { shelfApi } from '@/api'
import type { Chapter } from '@/api/types'
import { activeLyricIndex } from '@/utils/mediaSubtitles'
import { useScriptEffects } from '@/utils/effects'
import { useAudioPlayerStore } from '@/stores/audioPlayer'
import { t } from '@/i18n'

defineOptions({ name: 'AudioView' })

const route = useRoute()
const router = useRouter()
const message = useMessage()
const effects = useScriptEffects()
const player = useAudioPlayerStore()

const bookId = computed(() => Number(route.params.id))
const showLyrics = ref(false)
const lyricsRef = ref<HTMLElement | null>(null)
const runningCallback = ref(false)
const activeLyric = computed(() => activeLyricIndex(player.lyrics, player.position))

const rates = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3]
const rateOptions = computed(() => rates.map((r) => ({ label: `${r}x${r === player.rate ? '  ✓' : ''}`, key: r })))

const showSkipModal = ref(false)
const skipIntroDraft = ref(0)
const skipOutroDraft = ref(0)

function openSkipModal() {
  skipIntroDraft.value = player.skipIntro
  skipOutroDraft.value = player.skipOutro
  showSkipModal.value = true
}

function applySkipModal() {
  player.saveSkipConfig(skipIntroDraft.value, skipOutroDraft.value)
  showSkipModal.value = false
  message.success(t('已保存跳过设置'))
}

function clearSkipModal() {
  skipIntroDraft.value = 0
  skipOutroDraft.value = 0
  player.saveSkipConfig(0, 0)
  showSkipModal.value = false
  message.success(t('已清除跳过设置'))
}

function fmt(sec: number) {
  if (!isFinite(sec) || sec < 0) sec = 0
  const s = Math.floor(sec % 60)
  const m = Math.floor(sec / 60) % 60
  const h = Math.floor(sec / 3600)
  const mm = String(m).padStart(h ? 2 : 1, '0')
  return `${h ? `${h}:` : ''}${mm}:${String(s).padStart(2, '0')}`
}

const progressPct = computed(() => (player.duration > 0 ? Math.min(100, (player.position / player.duration) * 100) : 0))
const bufferedPct = computed(() => (player.duration > 0 ? Math.min(100, (player.bufferedEnd / player.duration) * 100) : 0))

function onRangeInput(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  if (!Number.isFinite(v)) return
  player.seeking = true
  player.position = v
}

function onRangeChange(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  player.seeking = false
  if (Number.isFinite(v)) player.seekTo(v)
}

const sleepOptions = [
  { label: t('不开启'), key: 'off' },
  { label: t('15 分钟'), key: 15 },
  { label: t('30 分钟'), key: 30 },
  { label: t('45 分钟'), key: 45 },
  { label: t('60 分钟'), key: 60 },
  { label: t('90 分钟'), key: 90 },
  { label: t('播完本集'), key: 'chapter' },
]
const sleepText = computed(() =>
  player.sleepMode === 'timer'
    ? fmt(player.sleepLeft)
    : player.sleepMode === 'chapter'
      ? t('本集结束')
      : t('定时'),
)

async function openFromRoute() {
  const id = bookId.value
  if (!Number.isFinite(id) || id <= 0) return
  const rawQ = route.query.index !== undefined ? Number(route.query.index) : null
  const q = rawQ !== null && Number.isFinite(rawQ) ? Math.trunc(rawQ) : null
  await player.openBook(id, q)
  if (player.book) document.title = t('{0} - 听书', [player.book.name])
}

onMounted(async () => {
  window.addEventListener('keydown', onKey)
  player.setHandlers({
    onRedirect: (target, id, idx) => {
      void router.replace({ name: target, params: { id }, query: { index: String(idx) } })
    },
    onNotice: (msg) => message.info(msg),
  })
  await openFromRoute()
})

watch(
  () => `${String(route.name)}:${String(route.params.id ?? '')}:${String(route.query.index ?? '')}`,
  async (nextKey, prevKey) => {
    if (!prevKey || nextKey === prevKey || route.name !== 'listen') return
    showToc.value = false
    await openFromRoute()
  },
)

watch(() => player.book?.name, (name) => {
  if (name && route.name === 'listen') document.title = t('{0} - 听书', [name])
})

onBeforeUnmount(() => {
  // 离开 AudioView 时不停止播放，交由全局迷你听书栏无缝接管
  window.removeEventListener('keydown', onKey)
  player.saveProgress(true)
  player.setHandlers(null)
})

watch([activeLyric, showLyrics], async ([idx, shown]) => {
  if (!shown || idx < 0) return
  await nextTick()
  lyricsRef.value?.querySelector<HTMLElement>('.lyric-line.active')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
})

async function runCustomButton() {
  const b = player.book
  const id = player.activeBookId || bookId.value
  if (!b || !b.hasCustomButton || runningCallback.value || !Number.isFinite(id) || id <= 0) return
  runningCallback.value = true
  try {
    const r = await shelfApi.callback(id, 'clickCustomButton', player.cur)
    await effects.apply(r, b.origin)
    if (!r.ok && r.message) message.error(String(r.message).split(/\n| Source context/)[0])
  } catch (e: any) {
    message.error(e.message)
  } finally {
    runningCallback.value = false
  }
}

// ---------------- 目录（搜索、倒序、定位当前） ----------------

const showToc = ref(false)
const tocFilter = ref('')
const tocReverse = ref(false)
const tocRef = ref<HTMLElement | null>(null)
const shownChapters = computed(() => {
  const f = tocFilter.value.trim().toLowerCase()
  const base = tocReverse.value ? [...player.chapters].reverse() : player.chapters
  return f ? base.filter((c) => c.title.toLowerCase().includes(f)) : base
})
function scrollTocToCurrent() {
  const i = shownChapters.value.findIndex((c) => c.index === player.cur)
  if (i < 0 || !tocRef.value) return
  tocRef.value.scrollTo({ top: Math.max(0, i * 42 - tocRef.value.clientHeight / 2 + 21), behavior: 'smooth' })
}
function pick(c: Chapter) {
  if (c.isVolume) return
  showToc.value = false
  void player.load(c.index, 0, true)
}
watch(tocFilter, (f) => !f.trim() && nextTick(scrollTocToCurrent))

function onKey(e: KeyboardEvent) {
  const target = e.target as HTMLElement
  if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable)) return
  if (e.key === ' ') {
    e.preventDefault()
    player.toggle()
  } else if (e.key === 'ArrowLeft') player.seekBy(-15)
  else if (e.key === 'ArrowRight') player.seekBy(15)
  else if (e.key === '[') player.prev()
  else if (e.key === ']') player.next()
}

function back() {
  goBack(router, { name: 'book', params: { id: player.activeBookId || bookId.value } })
}
</script>

<template>
  <div class="listen">
    <header class="bar">
      <n-button quaternary circle :title="t('返回')" :aria-label="t('返回')" @click="back">
        <template #icon><n-icon :component="ArrowBackOutline" /></template>
      </n-button>
      <div class="bar-title ellipsis">{{ player.book?.name }}</div>
      <n-button quaternary circle :title="t('重新解析播放地址')" :aria-label="t('重新解析播放地址')" :disabled="!player.chapters.length" @click="player.refreshCurrent()">
        <template #icon><n-icon :component="RefreshOutline" /></template>
      </n-button>
      <n-button quaternary circle :title="t('目录')" :aria-label="t('目录')" :disabled="!player.chapters.length" @click="showToc = true">
        <template #icon><n-icon :component="ListOutline" /></template>
      </n-button>
    </header>

    <n-spin :show="player.loading" class="body-spin">
      <main v-if="player.book" class="body">
        <div v-if="showLyrics && player.lyrics.length" ref="lyricsRef" class="lyrics-box">
          <div
            v-for="(line, idx) in player.lyrics"
            :key="idx"
            class="lyric-line"
            :class="{ active: idx === activeLyric }"
            @click="player.seekTo(line.time)"
          >{{ line.text }}</div>
        </div>
        <book-cover
          v-else
          :url="player.coverUrl"
          :name="player.book.name"
          :author="player.book.author"
          :origin="player.book.origin"
          :width="210"
          class="cover"
          :class="{ clickable: player.lyrics.length > 0 }"
          @click="player.lyrics.length > 0 && (showLyrics = true)"
        />
        <div class="titles">
          <h1 class="ellipsis-2">{{ player.chapter?.title || player.book.name }}</h1>
          <div class="muted ellipsis">{{ player.book.name }}<template v-if="player.book.author"> · {{ player.book.author }}</template></div>
          <div class="muted small ellipsis">{{ t('第 {0} / {1} 集 · {2}', [player.cur + 1, player.chapters.length, player.book.originName]) }}</div>
        </div>

        <n-alert v-if="player.error" type="error" :bordered="false" class="err">
          {{ player.error }}
          <n-button size="tiny" style="margin-left: 8px" @click="player.refreshCurrent()">{{ t('重试') }}</n-button>
        </n-alert>

        <div class="progress">
          <div class="seek-wrap">
            <div class="seek-track">
              <div class="seek-buf" :style="{ width: `${bufferedPct}%` }" />
              <div class="seek-fill" :style="{ width: `${progressPct}%` }" />
            </div>
            <input
              type="range"
              class="seek-range"
              :min="0"
              :max="Math.max(player.duration, 1)"
              :step="0.5"
              :value="player.position"
              :disabled="!player.duration"
              :aria-label="t('播放进度')"
              :aria-valuetext="`${fmt(player.position)} / ${fmt(player.duration)}`"
              @input="onRangeInput"
              @change="onRangeChange"
            />
          </div>
          <div class="times muted small">
            <span>{{ fmt(player.position) }}</span>
            <span v-if="player.buffering" class="buffering">{{ t('加载中…') }}</span>
            <span>{{ player.duration ? fmt(player.duration) : '--:--' }}</span>
          </div>
        </div>

        <div class="controls">
          <button type="button" class="ctl" :title="t('上一集 [')" :aria-label="t('上一集 [')" @click="player.prev()"><n-icon :component="PlaySkipBack" size="26" /></button>
          <button type="button" class="ctl text" :title="t('后退 15 秒 ←')" :aria-label="t('后退 15 秒 ←')" @click="player.seekBy(-15)">-15s</button>
          <button type="button" class="ctl main" :title="player.playing ? t('暂停（空格）') : t('播放（空格）')" :aria-label="player.playing ? t('暂停（空格）') : t('播放（空格）')" @click="player.toggle()">
            <n-icon :component="player.playing ? PauseCircle : PlayCircle" size="72" />
          </button>
          <button type="button" class="ctl text" :title="t('前进 15 秒 →')" :aria-label="t('前进 15 秒 →')" @click="player.seekBy(15)">+15s</button>
          <button type="button" class="ctl" :title="t('下一集 ]')" :aria-label="t('下一集 ]')" @click="player.next()"><n-icon :component="PlaySkipForward" size="26" /></button>
        </div>

        <div class="extras">
          <n-dropdown :options="rateOptions" trigger="click" @select="(k: number) => (player.rate = k)">
            <n-button quaternary size="small">
              <template #icon><n-icon :component="SpeedometerOutline" /></template>
              {{ player.rate }}x
            </n-button>
          </n-dropdown>
          <n-dropdown :options="sleepOptions" trigger="click" @select="player.setSleep">
            <n-button quaternary size="small" :type="player.sleepMode !== 'off' ? 'primary' : 'default'">
              <template #icon><n-icon :component="TimerOutline" /></template>
              {{ sleepText }}
            </n-button>
          </n-dropdown>
          <n-button quaternary size="small" :type="player.skipIntro > 0 || player.skipOutro > 0 ? 'primary' : 'default'" @click="openSkipModal">
            <template #icon><n-icon :component="OptionsOutline" /></template>
            {{ player.skipIntro > 0 || player.skipOutro > 0 ? t('跳过 {0}s/{1}s', [player.skipIntro, player.skipOutro]) : t('片头/尾') }}
          </n-button>
          <n-button v-if="player.lyrics.length" quaternary size="small" :type="showLyrics ? 'primary' : 'default'" @click="showLyrics = !showLyrics">
            <template #icon><n-icon :component="MusicalNotesOutline" /></template>
            {{ t('歌词') }}
          </n-button>
          <n-button v-if="player.book.hasCustomButton" quaternary size="small" :loading="runningCallback" @click="runCustomButton">
            <template #icon><n-icon :component="ExtensionPuzzleOutline" /></template>
            {{ t('书源功能') }}
          </n-button>
          <n-button quaternary size="small" @click="showToc = true">
            <template #icon><n-icon :component="ListOutline" /></template>
            {{ t('目录') }}
          </n-button>
        </div>
      </main>
    </n-spin>

    <n-modal v-model:show="showSkipModal" preset="card" :title="t('跳过片头 / 片尾')" style="width: 360px; max-width: calc(100vw - 24px)">
      <p class="muted small" style="margin: 0 0 12px">{{ t('仅对当前书籍生效；切换章节时自动跳过片头，接近结尾时自动切到下一集。') }}</p>
      <div class="skip-row">
        <span>{{ t('跳过片头（秒）') }}</span>
        <n-input-number v-model:value="skipIntroDraft" :min="0" :max="180" :step="5" size="small" style="width: 120px" />
      </div>
      <div class="skip-row">
        <span>{{ t('跳过片尾（秒）') }}</span>
        <n-input-number v-model:value="skipOutroDraft" :min="0" :max="180" :step="5" size="small" style="width: 120px" />
      </div>
      <template #footer>
        <n-space justify="space-between" align="center">
          <n-button size="small" quaternary :disabled="player.skipIntro === 0 && player.skipOutro === 0 && skipIntroDraft === 0 && skipOutroDraft === 0" @click="clearSkipModal">{{ t('清除') }}</n-button>
          <n-space>
            <n-button size="small" @click="showSkipModal = false">{{ t('取消') }}</n-button>
            <n-button size="small" type="primary" @click="applySkipModal">{{ t('保存') }}</n-button>
          </n-space>
        </n-space>
      </template>
    </n-modal>

    <n-drawer v-model:show="showToc" :width="360" placement="right" style="max-width: 88vw" :auto-focus="false" @after-enter="scrollTocToCurrent">
      <n-drawer-content :title="t('目录（{0} 集）', [player.chapters.length])" :native-scrollbar="false" body-content-style="padding: 0">
        <div class="toc-filter">
          <n-input v-model:value="tocFilter" size="small" :placeholder="t('搜索')" clearable style="flex: 1" />
          <n-button size="small" quaternary :title="t('定位当前集')" @click="scrollTocToCurrent">
            <template #icon><n-icon :component="LocateOutline" /></template>
          </n-button>
          <n-button size="small" quaternary :title="tocReverse ? t('切回正序') : t('切换倒序')" @click="tocReverse = !tocReverse">
            <template #icon><n-icon :component="SwapVerticalOutline" /></template>
          </n-button>
        </div>
        <div ref="tocRef" class="toc">
          <div
            v-for="c in shownChapters"
            :key="c.index"
            class="toc-item ellipsis"
            :class="{ active: c.index === player.cur, volume: c.isVolume }"
            @click="pick(c)"
          >{{ c.title }}</div>
        </div>
      </n-drawer-content>
    </n-drawer>
  </div>
</template>

<style scoped>
.listen {
  min-height: 100vh;
  min-height: 100dvh;
  display: flex;
  flex-direction: column;
  background: var(--app-bg);
  color: var(--app-text);
}

.bar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 12px;
  padding: calc(8px + env(safe-area-inset-top)) calc(12px + env(safe-area-inset-right)) 8px calc(12px + env(safe-area-inset-left));
}

.bar-title {
  flex: 1;
  min-width: 0;
  font-weight: 600;
  text-align: center;
}

.body-spin {
  flex: 1;
}

.body {
  max-width: 520px;
  margin: 0 auto;
  padding: 12px 20px 32px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 18px;
}

.cover {
  margin-top: 12px;
  border-radius: 12px;
  box-shadow: 0 10px 30px rgba(0, 0, 0, 0.25);
}

.cover.clickable {
  cursor: pointer;
}

.lyrics-box {
  width: 100%;
  height: 280px;
  margin-top: 12px;
  padding: 16px 14px;
  border-radius: 12px;
  background: rgba(127, 127, 127, 0.08);
  overflow-y: auto;
  text-align: center;
  box-sizing: border-box;
}

.lyric-line {
  padding: 6px 4px;
  font-size: 14px;
  line-height: 1.6;
  color: var(--app-text-2);
  cursor: pointer;
  transition: color 0.15s, transform 0.15s;
}

.lyric-line.active {
  color: var(--app-accent);
  font-weight: 600;
  font-size: 15.5px;
}

.titles {
  width: 100%;
  text-align: center;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.titles h1 {
  margin: 0;
  font-size: 20px;
  line-height: 1.35;
}

.err {
  width: 100%;
}

.progress {
  width: 100%;
}

.seek-wrap {
  position: relative;
  height: 28px;
  display: flex;
  align-items: center;
}

.seek-track {
  position: relative;
  width: 100%;
  height: 5px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--app-text) 16%, transparent);
  overflow: hidden;
  pointer-events: none;
}

.seek-buf {
  position: absolute;
  inset: 0 auto 0 0;
  background: color-mix(in srgb, var(--app-text) 32%, transparent);
}

.seek-fill {
  position: absolute;
  inset: 0 auto 0 0;
  background: var(--app-accent);
}

.seek-range {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  appearance: none;
  background: transparent;
  cursor: pointer;
}

.seek-range::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  width: 15px;
  height: 15px;
  border-radius: 50%;
  background: var(--app-accent);
  border: 2px solid var(--app-bg);
  box-shadow: 0 1px 4px rgba(0, 0, 0, 0.3);
}

.seek-range::-moz-range-thumb {
  width: 15px;
  height: 15px;
  border-radius: 50%;
  background: var(--app-accent);
  border: 2px solid var(--app-bg);
}

.seek-range:focus-visible {
  outline: 2px solid var(--app-accent);
  outline-offset: 2px;
  border-radius: 4px;
}

.times {
  display: flex;
  justify-content: space-between;
  margin-top: 2px;
  font-variant-numeric: tabular-nums;
}

.buffering {
  color: var(--app-text-2);
}

.controls {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
}

.ctl {
  border: none;
  background: none;
  color: inherit;
  cursor: pointer;
  padding: 6px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  -webkit-tap-highlight-color: transparent;
}

.ctl:hover {
  background: rgba(127, 127, 127, 0.12);
}

.ctl:focus-visible {
  outline: 2px solid var(--app-accent);
  outline-offset: 2px;
}

.skip-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 0;
  font-size: 13.5px;
}

.ctl.text {
  font-size: 13px;
  font-weight: 600;
  min-width: 44px;
  min-height: 44px;
}

.ctl.main {
  color: var(--app-accent);
  padding: 0;
}

.ctl.main:hover {
  background: none;
  transform: scale(1.04);
}

.extras {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  justify-content: center;
}

.small {
  font-size: 12.5px;
}

.toc-filter {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 10px 16px;
}

.toc {
  max-height: calc(100vh - 120px);
  max-height: calc(100dvh - 120px);
  overflow: auto;
}

.toc-item {
  height: 42px;
  line-height: 42px;
  padding: 0 16px;
  cursor: pointer;
  font-size: 14px;
}

.toc-item:hover {
  background: rgba(127, 127, 127, 0.1);
}

.toc-item.active {
  color: var(--app-accent);
  font-weight: 600;
}

.toc-item.volume {
  cursor: default;
  font-weight: 600;
  opacity: 0.7;
}
</style>
