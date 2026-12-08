import { defineStore } from 'pinia'
import { reactive, ref, watch } from 'vue'
import { authApi, shelfApi } from '@/api'
import { isAbortError, isNetworkError } from '@/api/http'
import type { Book, Chapter } from '@/api/types'
import {
  deleteOfflineBook, getLocalProgress, getOfflineBook, getOfflineFile, listDirtyProgress, listOfflineBooks, markProgressSynced,
  nextProgressTime, offlineContentIndexes, putLocalProgress, putOfflineBook, putOfflineContent, putOfflineFile, setOfflineUser,
} from '@/offline/db'
import { onAuthLogout, useAuthStore } from '@/stores/auth'
import { fetchBookFile, forgetAllBookPdfs, forgetBookPdf, isPdfBook } from '@/utils/pdf'
import { t } from '@/i18n'

export interface DownloadTask {
  bookId: number
  bookName: string
  total: number
  done: number
  failed: number
  running: boolean
  preparing?: boolean
  error?: string
  cancelled?: boolean
}

interface ActiveRun {
  ownerUid: number
  controller: AbortController
  task: DownloadTask
  promise: Promise<DownloadTask>
}

/** 仅支持离线保存的书籍类型（音频、视频、漫画图片书不支持离线） */
export function isOfflineSupported(book: Pick<Book, 'isAudio' | 'isVideo' | 'isImage'>): boolean {
  return !book.isAudio && !book.isVideo && !book.isImage
}

/** 同时下载的章节数 */
const CONCURRENCY = 3

export const useOfflineStore = defineStore('offline', () => {
  const auth = useAuthStore()
  const online = ref(typeof navigator === 'undefined' ? true : navigator.onLine)
  /** 已离线下载的书 */
  const bookIds = ref(new Set<number>())
  const tasks = reactive(new Map<number, DownloadTask>())
  let userId: number | null = null

  const activeRuns = new Map<number, ActiveRun>()
  const bookVersions = new Map<string, number>()
  const removingCounts = new Map<string, number>()
  const inFlightWrites = new Map<string, Set<Promise<unknown>>>()
  const inFlightProgress = new Map<number, AbortController>()

  const effectiveUid = () => userId ?? auth.user?.id ?? 0
  const bookKey = (uid: number, bookId: number) => `${uid}:${bookId}`
  const versionOf = (uid: number, bookId: number) => bookVersions.get(bookKey(uid, bookId)) ?? 0
  const isRemoving = (uid: number, bookId: number) => (removingCounts.get(bookKey(uid, bookId)) ?? 0) > 0
  const bumpVersion = (uid: number, bookId: number) => {
    const k = bookKey(uid, bookId)
    bookVersions.set(k, (bookVersions.get(k) ?? 0) + 1)
  }

  async function trackWrite(uid: number, bookId: number, write: () => Promise<void>) {
    const k = bookKey(uid, bookId)
    let set = inFlightWrites.get(k)
    if (!set) {
      set = new Set()
      inFlightWrites.set(k, set)
    }
    const p = write()
    set.add(p)
    try {
      await p
    } finally {
      set.delete(p)
      if (!set.size) inFlightWrites.delete(k)
    }
  }

  async function waitWrites(uid: number, bookId: number) {
    const k = bookKey(uid, bookId)
    while (inFlightWrites.get(k)?.size) {
      await Promise.allSettled([...inFlightWrites.get(k)!])
    }
  }

  function cancelProgressSave(bookId?: number) {
    if (bookId !== undefined) {
      inFlightProgress.get(bookId)?.abort()
      inFlightProgress.delete(bookId)
      return
    }
    for (const ctrl of inFlightProgress.values()) ctrl.abort()
    inFlightProgress.clear()
  }

  function cancelAll() {
    cancelProgressSave()
    for (const run of activeRuns.values()) {
      run.task.cancelled = true
      run.task.running = false
      run.task.preparing = false
      run.controller.abort()
    }
    activeRuns.clear()
    tasks.clear()
  }

  onAuthLogout(() => {
    cancelAll()
    forgetAllBookPdfs()
    userId = null
    setOfflineUser(0)
    bookIds.value = new Set()
  })

  watch(
    () => auth.user?.id,
    (nextId) => {
      if (nextId != null && userId !== null && nextId !== userId) {
        void init(nextId)
      }
    },
  )

  /** 切换到某个用户的离线数据 */
  async function init(uid: number | null | undefined) {
    const nextUid = uid ?? 0
    if (nextUid === userId) return
    cancelAll()
    forgetAllBookPdfs()
    userId = nextUid
    setOfflineUser(nextUid)
    bookIds.value = new Set()
    await reloadBookIds(nextUid)
  }

  async function reloadBookIds(targetUid = effectiveUid()) {
    try {
      const list = await listOfflineBooks(targetUid)
      if (effectiveUid() !== targetUid) return
      bookIds.value = new Set(list.map((b) => b.bookId).filter((id) => !isRemoving(targetUid, id)))
    } catch {
      if (effectiveUid() === targetUid) bookIds.value = new Set()
    }
  }

  function setOnline(v: boolean) {
    online.value = v
  }

  /**
   * 服务器请求失败时标记离线（navigator.onLine 在连着 WiFi 但服务器不可达时仍是 true）。
   * 单个请求失败也可能只是被浏览器取消（页面跳转、按 Esc 停止加载等），所以先探测一次服务器，
   * 确实连不上才标记离线。返回是否离线。
   */
  let probing: Promise<boolean> | null = null
  function markError(e: unknown): Promise<boolean> {
    if (!isNetworkError(e)) return Promise.resolve(false)
    if (!navigator.onLine) {
      online.value = false
      return Promise.resolve(true)
    }
    probing ??= authApi
      .config()
      .then(() => false, (err) => isNetworkError(err))
      .then((off) => {
        if (off) online.value = false
        return off
      })
      .finally(() => (probing = null))
    return probing
  }

  /**
   * 离线下载章节：range 为空时下载全部。已下载过的章节会跳过。
   * 在首次异步操作前同步登记任务并绑定发起账号，避免重复启动、跨账号写串和删除后复活。
   */
  function download(bookId: number, range?: { start: number; count: number }, bookName = ''): Promise<DownloadTask> {
    const existing = activeRuns.get(bookId)
    if (existing?.task.running) return existing.promise

    const ownerUid = effectiveUid()
    const startVersion = versionOf(ownerUid, bookId)
    const controller = new AbortController()
    tasks.set(bookId, {
      bookId,
      bookName,
      total: 0,
      done: 0,
      failed: 0,
      running: true,
      preparing: true,
    })
    // 必须从 reactive Map 中取出代理对象再修改，界面才会更新
    const task = tasks.get(bookId)!

    const run: ActiveRun = {
      ownerUid,
      controller,
      task,
      promise: Promise.resolve(task),
    }
    const isAlive = () =>
      !task.cancelled &&
      !controller.signal.aborted &&
      activeRuns.get(bookId) === run &&
      effectiveUid() === ownerUid &&
      versionOf(ownerUid, bookId) === startVersion &&
      !isRemoving(ownerUid, bookId)

    const promise = (async () => {
      try {
        const [book, chapters] = await Promise.all([
          shelfApi.get(bookId, controller.signal),
          shelfApi.chapters(bookId, controller.signal),
        ])
        if (!isAlive()) return task
        task.bookName = book.name

        if (!isOfflineSupported(book)) {
          task.error = t('所选书籍不支持离线下载')
          return task
        }

        // PDF 的正文是在浏览器里渲染的页面：离线阅读需要原文件
        if (isPdfBook(book)) {
          const existingFile = await getOfflineFile(bookId, ownerUid)
          if (!isAlive()) return task
          if (!existingFile) {
            const fileBuf = await fetchBookFile(bookId, controller.signal)
            if (!isAlive()) return task
            await trackWrite(ownerUid, bookId, () =>
              putOfflineFile(bookId, new Blob([fileBuf], { type: 'application/pdf' }), ownerUid),
            )
            if (!isAlive()) return task
          }
        }

        await trackWrite(ownerUid, bookId, () => putOfflineBook(book, chapters, ownerUid))
        if (!isAlive()) return task
        bookIds.value = new Set(bookIds.value).add(bookId)

        const have = await offlineContentIndexes(bookId, ownerUid)
        if (!isAlive()) return task
        const start = range ? Math.max(0, range.start) : 0
        const end = range ? Math.min(chapters.length, start + range.count) : chapters.length
        const todo = chapters.slice(start, end).filter((c) => !c.isVolume && !have.has(c.index)).map((c) => c.index)
        task.total = todo.length
        task.preparing = false

        let next = 0
        const worker = async () => {
          while (next < todo.length && isAlive()) {
            const index = todo[next++]
            try {
              const c = await shelfApi.content(bookId, index, false, controller.signal)
              if (!isAlive()) break
              // 不完整的章节（书源分页获取失败）不保存，算作失败，之后重新下载时会再获取
              if (c.incomplete) {
                task.failed++
                continue
              }
              await trackWrite(ownerUid, bookId, () => putOfflineContent(bookId, index, c.title, c.content, ownerUid))
              if (!isAlive()) break
              task.done++
            } catch (e: unknown) {
              if (isAbortError(e) || !isAlive()) break
              if (isNetworkError(e)) {
                task.cancelled = true
                task.error = t('网络中断，下载已暂停')
                controller.abort()
                markError(e)
              } else if ((e as { name?: string; message?: string })?.name === 'QuotaExceededError' || /quota/i.test(String((e as { message?: string })?.message))) {
                task.cancelled = true
                task.error = t('存储空间不足')
                controller.abort()
              } else {
                task.failed++
              }
            }
          }
        }
        await Promise.all(Array.from({ length: Math.min(CONCURRENCY, todo.length) }, worker))
      } catch (e: unknown) {
        if (!isAbortError(e) && isAlive()) {
          if (isNetworkError(e)) {
            task.cancelled = true
            task.error = t('网络中断，下载已暂停')
            markError(e)
          } else if ((e as { name?: string; message?: string })?.name === 'QuotaExceededError' || /quota/i.test(String((e as { message?: string })?.message))) {
            task.cancelled = true
            task.error = t('存储空间不足')
          } else {
            task.error = e instanceof Error ? e.message : t('下载失败')
          }
        }
      } finally {
        task.preparing = false
        task.running = false
        if (activeRuns.get(bookId) === run) activeRuns.delete(bookId)
      }
      return task
    })()

    run.promise = promise
    activeRuns.set(bookId, run)
    return promise
  }

  function cancel(bookId: number) {
    const run = activeRuns.get(bookId)
    if (run) {
      run.task.cancelled = true
      run.task.running = false
      run.task.preparing = false
      run.task.error = t('已取消')
      run.controller.abort()
      activeRuns.delete(bookId)
      return
    }
    const task = tasks.get(bookId)
    if (task?.running) {
      task.cancelled = true
      task.running = false
      task.preparing = false
      task.error = t('已取消')
    }
  }

  function dismissTask(bookId: number) {
    const task = tasks.get(bookId)
    if (task && !task.running) tasks.delete(bookId)
  }

  async function remove(bookId: number) {
    const targetUid = effectiveUid()
    const key = bookKey(targetUid, bookId)
    removingCounts.set(key, (removingCounts.get(key) ?? 0) + 1)
    bumpVersion(targetUid, bookId)
    cancel(bookId)
    if (effectiveUid() === targetUid) {
      tasks.delete(bookId)
      if (bookIds.value.has(bookId)) {
        const s = new Set(bookIds.value)
        s.delete(bookId)
        bookIds.value = s
      }
    }
    try {
      await waitWrites(targetUid, bookId)
      await deleteOfflineBook(bookId, targetUid)
      await waitWrites(targetUid, bookId)
      forgetBookPdf(bookId)
      if (effectiveUid() === targetUid) {
        tasks.delete(bookId)
        if (bookIds.value.has(bookId)) {
          const s = new Set(bookIds.value)
          s.delete(bookId)
          bookIds.value = s
        }
      }
    } finally {
      const left = (removingCounts.get(key) ?? 1) - 1
      if (left <= 0) removingCounts.delete(key)
      else removingCounts.set(key, left)
    }
  }

  /**
   * 在线阅读已下载的书时，顺手更新本地的书籍信息和目录。
   * 换源后章节序号对不上，旧的正文全部删除（书仍保持离线状态，之后读到的章节会重新保存）。
   */
  async function refreshBook(book: Book, chapters: Chapter[]) {
    const targetUid = effectiveUid()
    if (!bookIds.value.has(book.id) || isRemoving(targetUid, book.id)) return
    const startVersion = versionOf(targetUid, book.id)
    try {
      const old = await getOfflineBook(book.id, targetUid)
      if (effectiveUid() !== targetUid || versionOf(targetUid, book.id) !== startVersion || isRemoving(targetUid, book.id)) return
      if (old && old.book.bookUrl !== book.bookUrl) await deleteOfflineBook(book.id, targetUid)
      if (effectiveUid() !== targetUid || versionOf(targetUid, book.id) !== startVersion || isRemoving(targetUid, book.id)) return
      await trackWrite(targetUid, book.id, () => putOfflineBook(book, chapters, targetUid))
    } catch {
      /* ignore */
    }
  }

  /** 在线读到的章节：已下载的书顺手存下来 */
  async function saveContent(bookId: number, index: number, title: string, content: string) {
    const targetUid = effectiveUid()
    if (!bookIds.value.has(bookId) || isRemoving(targetUid, bookId)) return
    const startVersion = versionOf(targetUid, bookId)
    if (effectiveUid() !== targetUid || versionOf(targetUid, bookId) !== startVersion || isRemoving(targetUid, bookId)) return
    await trackWrite(targetUid, bookId, () => putOfflineContent(bookId, index, title, content, targetUid)).catch(() => {})
  }

  // ---------------- 阅读进度 ----------------

  /**
   * 记录进度：先写本地，再尝试同步到服务器。
   * 服务器按时间比较，只接受更新的进度（多设备以最后阅读的为准）。
   */
  async function saveProgress(bookId: number, index: number, pos: number, title: string) {
    const targetUid = effectiveUid()
    const time = nextProgressTime()
    cancelProgressSave(bookId)
    const ctrl = new AbortController()
    inFlightProgress.set(bookId, ctrl)
    try {
      await putLocalProgress({ bookId, index, pos, title, time, dirty: true }, targetUid).catch(() => {})
      if (ctrl.signal.aborted || inFlightProgress.get(bookId) !== ctrl || effectiveUid() !== targetUid) return
      await shelfApi.progress(bookId, index, pos, title, time, ctrl.signal)
      if (ctrl.signal.aborted || effectiveUid() !== targetUid) return
      await markProgressSynced(bookId, time, targetUid).catch(() => {})
      online.value = true
    } catch (e) {
      if (!isAbortError(e)) markError(e)
    } finally {
      if (inFlightProgress.get(bookId) === ctrl) inFlightProgress.delete(bookId)
    }
  }

  /** 把离线期间的进度同步到服务器 */
  let syncing = false
  async function syncProgress() {
    if (syncing) return 0
    const targetUid = effectiveUid()
    syncing = true
    let n = 0
    try {
      for (const p of await listDirtyProgress(targetUid)) {
        if (effectiveUid() !== targetUid) break
        try {
          await shelfApi.progress(p.bookId, p.index, p.pos, p.title, p.time)
          await markProgressSynced(p.bookId, p.time, targetUid)
          n++
        } catch (e) {
          if (isNetworkError(e)) {
            markError(e)
            break
          }
          // 书已被删除等：不再重试
          await markProgressSynced(p.bookId, p.time, targetUid).catch(() => {})
        }
      }
      if (n) online.value = true
    } catch {
      /* 本地存储不可用 */
    } finally {
      syncing = false
    }
    return n
  }

  /** 服务器进度与本地未同步进度中较新的一个（已同步的本地记录以服务器为准，避免手机时间不准） */
  async function resolveProgress(book: Book): Promise<{ index: number; pos: number; local: boolean }> {
    const local = await getLocalProgress(book.id, effectiveUid()).catch(() => undefined)
    if (local?.dirty && local.time > (book.durChapterTime || 0)) return { index: local.index, pos: local.pos, local: true }
    return { index: book.durChapterIndex, pos: book.durChapterPos, local: false }
  }

  /** 离线时读取书籍（书籍信息使用本地进度） */
  async function loadOfflineBook(bookId: number) {
    const targetUid = effectiveUid()
    const rec = await getOfflineBook(bookId, targetUid)
    if (!rec) return null
    const p = await getLocalProgress(bookId, targetUid).catch(() => undefined)
    const book = { ...rec.book }
    if (p && p.time > (book.durChapterTime || 0)) {
      Object.assign(book, { durChapterIndex: p.index, durChapterPos: p.pos, durChapterTitle: p.title, durChapterTime: p.time })
    }
    return { book, chapters: rec.chapters }
  }

  /** 离线书架 */
  async function loadOfflineShelf(): Promise<Book[]> {
    const list = await listOfflineBooks(effectiveUid())
    const books = await Promise.all(list.map((r) => loadOfflineBook(r.bookId)))
    return books.filter((b): b is { book: Book; chapters: Chapter[] } => !!b).map((b) => b.book)
  }

  return {
    online, bookIds, tasks, init, reloadBookIds, setOnline, markError, download, cancel, cancelAll, cancelProgressSave, dismissTask, remove, refreshBook,
    saveContent, saveProgress, syncProgress, resolveProgress, loadOfflineBook, loadOfflineShelf,
  }
})
