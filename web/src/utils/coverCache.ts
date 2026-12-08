export const COVER_META_CACHE = 'covers-meta'
export const COVER_META_URL = 'https://legado.local/__cover_auth__'

let activeUid: string | null | undefined = undefined
let epoch = Date.now()
let chain: Promise<void> = Promise.resolve()

export function parseJwtSub(jwt: string): string | null {
  if (!jwt) return null
  try {
    const parts = jwt.split('.')
    if (parts.length !== 3 || !parts[1]) return null
    const b64 = parts[1].replace(/-/g, '+').replace(/_/g, '/')
    const pad = b64 + '='.repeat((4 - (b64.length % 4)) % 4)
    const payload = JSON.parse(atob(pad))
    return payload && payload.sub != null ? String(payload.sub) : null
  } catch {
    return null
  }
}

/**
 * 将客户端已确认的可信登录账号与会话代际（epoch）写入 Cache Storage 元数据供 Service Worker 核验。
 * 登出或跨账号切换时：先持久化新代际/空账号以阻断在途封面响应回写，再清理封面缓存。
 */
export function syncCoverCacheAuth(uid: number | null | undefined): Promise<void> {
  const nextUid = uid != null ? String(uid) : null
  const switchedUser = activeUid !== undefined && activeUid !== null && activeUid !== nextUid
  const changed = activeUid !== nextUid
  if (changed) epoch++
  activeUid = nextUid
  if (typeof caches === 'undefined') return Promise.resolve()
  const snapEpoch = epoch
  const wipeCovers = nextUid === null || switchedUser
  chain = chain
    .then(async () => {
      const meta = await caches.open(COVER_META_CACHE)
      await meta.put(
        COVER_META_URL,
        new Response(JSON.stringify({ uid: nextUid, epoch: snapEpoch }), {
          headers: { 'Content-Type': 'application/json' },
        }),
      )
      await Promise.all([
        caches.delete('covers').catch(() => false),
        ...(wipeCovers ? [caches.delete('covers-v2').catch(() => false)] : []),
      ])
    })
    .catch(() => {})
  return chain
}

export function waitCoverCacheAuth(): Promise<void> {
  return chain
}
