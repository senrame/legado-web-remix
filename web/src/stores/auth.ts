import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import { authApi } from '@/api'
import { ApiError, getToken, setToken } from '@/api/http'
import type { Me, PublicConfig } from '@/api/types'
function parseJwtSub(token: string | null | undefined): string | null {
  if (!token) return null
  const parts = token.split('.')
  if (parts.length < 2) return null
  try {
    const b64 = parts[1].replace(/-/g, '+').replace(/_/g, '/')
    const padded = b64 + '='.repeat((4 - (b64.length % 4)) % 4)
    const payload = JSON.parse(atob(padded)) as { sub?: unknown }
    return payload && (typeof payload.sub === 'string' || typeof payload.sub === 'number') ? String(payload.sub) : null
  } catch {
    return null
  }
}
import { t } from '@/i18n'

const ME_KEY = 'legado_me'

type LogoutListener = () => void
const logoutListeners = new Set<LogoutListener>()

/** 登出或凭据切换到其他账号时通知各 store / 缓存立即取消旧账号后台任务并清理状态 */
export function onAuthLogout(listener: LogoutListener): () => void {
  logoutListeners.add(listener)
  return () => { logoutListeners.delete(listener) }
}

function loadCachedMe(): Me | null {
  try {
    const s = localStorage.getItem(ME_KEY)
    return s ? (JSON.parse(s) as Me) : null
  } catch {
    return null
  }
}

function saveCachedMe(me: Me | null) {
  try {
    if (me) localStorage.setItem(ME_KEY, JSON.stringify(me))
    else localStorage.removeItem(ME_KEY)
  } catch {
    /* ignore */
  }
}

function notifyAccountReset() {
  for (const listener of logoutListeners) {
    try {
      listener()
    } catch {
      /* ignore */
    }
  }
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref(getToken())
  const me = ref<Me | null>(null)
  const config = ref<PublicConfig | null>(null)
  let authSeq = 0


  const user = computed(() => me.value?.user ?? null)
  const isAdmin = computed(() => me.value?.user.role === 'admin')
  const loggedIn = computed(() => !!token.value)
  /** 站点名称：管理员没有改过（仍是默认的“阅读 Web”）时按界面语言显示 */
  const siteName = computed(() => {
    const n = config.value?.siteName?.trim()
    return n && n !== '阅读 Web' ? n : t('阅读 Web')
  })


  async function loadConfig() {
    config.value = await authApi.config()
    document.title = siteName.value
    return config.value
  }

  /**
   * 获取当前用户。离线时使用上次缓存的用户信息（离线阅读需要知道是哪个用户的数据）
   */
  async function fetchMe() {
    const startToken = token.value
    if (!startToken) return null
    const seq = authSeq
    const isCurrent = () => seq === authSeq && token.value === startToken
    let nextMe: Me | null = null
    try {
      const fetched = await authApi.me()
      if (!isCurrent()) return null
      nextMe = fetched
      me.value = fetched
      saveCachedMe(fetched)
    } catch (e) {
      if (!isCurrent()) return null
      const cached = e instanceof ApiError && e.status === 401 ? null : loadCachedMe()
      const tokenSub = parseJwtSub(startToken)
      if (!cached || (tokenSub && String(cached.user.id) !== tokenSub)) throw e
      nextMe = cached
      me.value = cached
    }
    return me.value
  }

  function applyToken(next: string, expectedUserId?: number) {
    const prev = token.value
    const prevUid = me.value?.user.id != null ? String(me.value.user.id) : parseJwtSub(prev) ?? (loadCachedMe()?.user.id != null ? String(loadCachedMe()!.user.id) : null)
    const nextUid = expectedUserId != null ? String(expectedUserId) : parseJwtSub(next)
    const switchedAccount = !!prev && prev !== next && (
      !next ||
      (prevUid !== null && nextUid !== prevUid) ||
      (prevUid === null && nextUid !== null) ||
      (prevUid === null && nextUid === null)
    )
    if (prev !== next) authSeq++
    token.value = next
    setToken(next)
    if (switchedAccount) {
      me.value = null
      saveCachedMe(null)
      notifyAccountReset()
    }
  }

  async function login(username: string, password: string, captchaToken?: string) {
    const r = await authApi.login(username, password, captchaToken)
    applyToken(r.token, r.user?.id)
    await fetchMe()
  }

  async function register(username: string, password: string, inviteCode?: string, captchaToken?: string) {
    const r = await authApi.register(username, password, inviteCode, captchaToken)
    applyToken(r.token, r.user?.id)
    await fetchMe()
  }

  function logout() {
    const hadToken = !!token.value
    applyToken('')
    if (!hadToken) {
      authSeq++
      me.value = null
      saveCachedMe(null)
      notifyAccountReset()
    }
  }


  return { token, me, user, isAdmin, loggedIn, config, siteName, loadConfig, fetchMe, login, register, logout, applyToken }
})
