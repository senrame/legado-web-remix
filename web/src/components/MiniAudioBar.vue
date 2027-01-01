<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { NIcon } from 'naive-ui'
import { CloseOutline, MusicalNotesOutline, Pause, Play, PlaySkipForward } from '@vicons/ionicons5'
import { proxyImage } from '@/api/http'
import { useAudioPlayerStore } from '@/stores/audioPlayer'
import { t } from '@/i18n'

/**
 * 全局悬浮迷你听书栏：离开 AudioView 逛书架 / 发现 / 搜索时继续播放并支持一键回到播放页。
 */
const router = useRouter()
const player = useAudioPlayerStore()

const coverSrc = computed(() => {
  const b = player.book
  const u = player.coverUrl
  return b && u ? proxyImage(u, { origin: b.origin, cover: true }) : ''
})

const progressPct = computed(() =>
  player.duration > 0 ? Math.min(100, (player.position / player.duration) * 100) : 0,
)

function openFullPlayer() {
  if (player.activeBookId > 0) {
    void router.push({ name: 'listen', params: { id: player.activeBookId } })
  }
}
</script>

<template>
  <transition name="mini-fade">
    <aside v-if="player.hasActive" class="mini-audio" role="region" :aria-label="t('听书迷你播放器')">
      <div class="ma-progress" aria-hidden="true">
        <div class="ma-progress-fill" :style="{ width: `${progressPct}%` }" />
      </div>
      <div class="ma-body">
        <button type="button" class="ma-info" :title="t('返回听书播放页')" @click="openFullPlayer">
          <span class="ma-cover">
            <img v-if="coverSrc" :src="coverSrc" alt="" />
            <n-icon v-else :component="MusicalNotesOutline" size="18" />
          </span>
          <span class="ma-text">
            <span class="ma-title ellipsis">{{ player.chapter?.title || player.book?.name }}</span>
            <span class="ma-sub ellipsis">{{ player.book?.name }}</span>
          </span>
        </button>

        <div class="ma-actions">
          <button
            type="button"
            class="ma-btn primary"
            :title="player.playing ? t('暂停') : t('播放')"
            :aria-label="player.playing ? t('暂停') : t('播放')"
            @click="player.toggle()"
          >
            <n-icon :component="player.playing ? Pause : Play" size="18" />
          </button>
          <button
            type="button"
            class="ma-btn"
            :title="t('下一集')"
            :aria-label="t('下一集')"
            @click="player.next()"
          >
            <n-icon :component="PlaySkipForward" size="17" />
          </button>
          <button
            type="button"
            class="ma-btn"
            :title="t('关闭播放器')"
            :aria-label="t('关闭播放器')"
            @click="player.stopAndReset()"
          >
            <n-icon :component="CloseOutline" size="18" />
          </button>
        </div>
      </div>
    </aside>
  </transition>
</template>

<style scoped>
.mini-audio {
  position: fixed;
  right: 18px;
  bottom: 18px;
  width: min(360px, calc(100vw - 24px));
  z-index: 120;
  border-radius: 12px;
  border: 1px solid var(--app-border);
  background: color-mix(in srgb, var(--app-surface) 94%, transparent);
  backdrop-filter: blur(12px);
  box-shadow: 0 8px 26px rgba(0, 0, 0, 0.24);
  overflow: hidden;
}

@media (max-width: 767px) {
  .mini-audio {
    left: 10px;
    right: 10px;
    width: auto;
    bottom: calc(62px + env(safe-area-inset-bottom));
  }
}

.ma-progress {
  height: 2.5px;
  background: color-mix(in srgb, var(--app-text) 12%, transparent);
}

.ma-progress-fill {
  height: 100%;
  background: var(--app-accent);
  transition: width 0.2s linear;
}

.ma-body {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
}

.ma-info {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  border: none;
  background: none;
  padding: 0;
  color: var(--app-text);
  text-align: left;
  cursor: pointer;
}

.ma-cover {
  width: 38px;
  height: 38px;
  border-radius: 8px;
  overflow: hidden;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: color-mix(in srgb, var(--app-accent) 14%, transparent);
  color: var(--app-accent);
}

.ma-cover img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.ma-text {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.ma-title {
  font-size: 13.5px;
  font-weight: 600;
}

.ma-sub {
  font-size: 11.5px;
  color: var(--app-text-2);
}

.ma-actions {
  display: flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}

.ma-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: var(--app-text);
  cursor: pointer;
}

.ma-btn.primary {
  background: var(--app-accent);
  color: #fff;
}

.ma-btn:hover:not(.primary) {
  background: color-mix(in srgb, var(--app-text) 10%, transparent);
}

.ma-btn:focus-visible,
.ma-info:focus-visible {
  outline: 2px solid var(--app-accent);
  outline-offset: 2px;
}

@media (pointer: coarse) {
  .ma-btn {
    width: 38px;
    height: 38px;
  }
}

.mini-fade-enter-active,
.mini-fade-leave-active {
  transition: transform 0.2s ease, opacity 0.2s ease;
}

.mini-fade-enter-from,
.mini-fade-leave-to {
  transform: translateY(16px);
  opacity: 0;
}
</style>
