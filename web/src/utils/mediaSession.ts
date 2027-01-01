/**
 * 系统媒体控件（Media Session）所有权管理：
 * 多个播放页（听书、视频、订阅音视频、朗读等）切换时，只有当前持有者才能更新或清空句柄，
 * 避免旧播放页卸载时把新播放页刚注册的锁屏 / 耳机按钮清掉。
 */

const ALL_MEDIA_ACTIONS: readonly MediaSessionAction[] = [
  'play',
  'pause',
  'stop',
  'previoustrack',
  'nexttrack',
  'seekbackward',
  'seekforward',
  'seekto',
]

let activeOwner: symbol | null = null

function getMediaSession(): MediaSession | null {
  return typeof navigator !== 'undefined' && 'mediaSession' in navigator ? navigator.mediaSession : null
}

function setAction(ms: MediaSession, action: MediaSessionAction, handler: MediaSessionActionHandler | null) {
  try {
    ms.setActionHandler(action, handler)
  } catch {
    /* 浏览器不支持该操作 */
  }
}

export function claimMediaSession(
  owner: symbol,
  metadata: MediaMetadata | null,
  handlers: Partial<Record<MediaSessionAction, MediaSessionActionHandler | null>>,
  playbackState?: MediaSessionPlaybackState,
) {
  const ms = getMediaSession()
  if (!ms) return
  activeOwner = owner
  ms.metadata = metadata
  for (const action of ALL_MEDIA_ACTIONS) {
    setAction(ms, action, handlers[action] ?? null)
  }
  if (playbackState !== undefined) {
    ms.playbackState = playbackState
  }
}

export function updateMediaSessionState(owner: symbol, playbackState: MediaSessionPlaybackState) {
  const ms = getMediaSession()
  if (!ms || activeOwner !== owner) return
  ms.playbackState = playbackState
}

/**
 * 同步系统锁屏 / 通知栏播放器进度条（duration / playbackRate / position）。
 * 浏览器不支持或时长无效（NaN / Infinity / 0）时安全跳过，避免抛异常。
 */
export function updateMediaSessionPosition(
  owner: symbol,
  state: { duration: number; playbackRate?: number; position: number },
) {
  const ms = getMediaSession()
  if (!ms || activeOwner !== owner || typeof ms.setPositionState !== 'function') return
  const dur = state.duration
  if (!Number.isFinite(dur) || dur <= 0) return
  const pos = Number.isFinite(state.position) ? Math.max(0, Math.min(dur, state.position)) : 0
  const rate =
    state.playbackRate !== undefined && Number.isFinite(state.playbackRate) && state.playbackRate > 0
      ? state.playbackRate
      : 1
  try {
    ms.setPositionState({ duration: dur, playbackRate: rate, position: pos })
  } catch {
    /* 部分移动端浏览器在特定状态下拒绝更新 */
  }
}

export function releaseMediaSession(owner: symbol) {
  if (activeOwner !== owner) return
  activeOwner = null
  const ms = getMediaSession()
  if (!ms) return
  ms.metadata = null
  ms.playbackState = 'none'
  try {
    if (typeof ms.setPositionState === 'function') ms.setPositionState()
  } catch {
    /* ignore */
  }
  for (const action of ALL_MEDIA_ACTIONS) {
    setAction(ms, action, null)
  }
}
