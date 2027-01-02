import { ApiError, captureAuthSession, http, NetworkError, notifyUnauthorized, request, requestArrayBuffer, requestBlob, requestResponse, streamNdjson } from './http'
import { locale } from '@/i18n'
import type {
  Book, BookGroup, Bookmark, BookSearchResult, ReadingSummary, LocalArchiveResult, LocalBookInfo, TtsEngine, TtsEngineConfig, TtsProviderEngine, TtsProviderInfo, TtsVoiceOption, Chapter, ChapterContent, ExploreKind, ImportResult, Invite, LoginConfig,
  LoginV2Render, Me, PublicConfig, ReplaceRule, SearchBook, SourceSummary, Subscription, User,
  DictRule, TxtTocRule,
} from './types'
import { t } from '@/i18n'

type SourceMutationListener = () => void
const sourceMutationListeners = new Set<SourceMutationListener>()

/** 书源变更后通知搜索缓存失效；api 不直接 import store，避免循环依赖。 */
export function onSourceMutation(listener: SourceMutationListener): () => void {
  sourceMutationListeners.add(listener)
  return () => { sourceMutationListeners.delete(listener) }
}

function sourceMutated<T>(promise: Promise<T>): Promise<T> {
  return promise.then((value) => {
    for (const listener of sourceMutationListeners) listener()
    return value
  })
}

function errorText(value: unknown): string | null {
  if (typeof value !== 'object' || value === null) return null
  const error = Reflect.get(value, 'error')
  return typeof error === 'string' && error ? error : null
}

export interface AuthResult {
  token: string
  user: User
}

export const authApi = {
  config: () => http.get<PublicConfig>('/api/auth/config'),
  login: (username: string, password: string, captchaToken?: string) =>
    http.post<AuthResult>('/api/auth/login', { username, password, captchaToken }),
  register: (username: string, password: string, inviteCode?: string, captchaToken?: string) =>
    http.post<AuthResult>('/api/auth/register', { username, password, inviteCode, captchaToken }),
  me: () => http.get<Me>('/api/auth/me'),
  changePassword: (oldPassword: string, newPassword: string) =>
    http.post<AuthResult>('/api/auth/password', { oldPassword, newPassword }),
}

export const inviteApi = {
  list: () => http.get<Invite[]>('/api/invites'),
  create: (data: { count: number; maxUses: number; expireDays?: number | null; note?: string }) =>
    http.post<Invite[]>('/api/invites', data),
  setDisabled: (id: number, disabled: boolean) => http.patch(`/api/invites/${id}`, { disabled }),
  remove: (id: number) => http.del(`/api/invites/${id}`),
}

/** 检查更新：时间都是镜像的构建时间（秒），本地开发运行时 buildTime 为 null */
export interface UpdateStatus {
  buildTime: number | null
  image: string
  latestTime: number | null
  checkedAt: number | null
  error: string | null
  hasUpdate: boolean
  enabled: boolean
}

export const adminApi = {
  users: () => http.get<User[]>('/api/admin/users'),
  sharedCloakSites: () => http.get<readonly string[]>('/api/browser/shared-sites'),
  createUser: (username: string, password: string) =>
    http.post<User>('/api/admin/users', { username, password }),
  updateUser: (id: number, data: { enabled?: boolean; password?: string; canAddSource?: boolean }) =>
    http.patch<User>(`/api/admin/users/${id}`, data),
  deleteUser: (id: number) => http.del(`/api/admin/users/${id}`),
  settings: () => http.get<Record<string, string>>('/api/admin/settings'),
  saveSettings: (s: Record<string, string>) => http.put<Record<string, string>>('/api/admin/settings', s),
  /** 测试浏览器调试地址，返回浏览器版本 */
  testBrowser: (cdp: string) => http.post<{ browser: string; userAgent: string }>('/api/admin/browser/test', { cdp }),
  /** 测试代理连通性，返回协议、主机、端口与 TCP 握手耗时（毫秒） */
  testProxy: (url: string) => http.post<{ type: string; host: string; port: number; ms: number }>('/api/admin/proxy/test', { url }),
  /** 当前版本（构建时间）与最近一次检查更新的结果 */
  /** auto 为 true 时（管理员打开网页）服务端按需检查一次 */
  update: (auto = false) => http.get<UpdateStatus>(`/api/admin/update${auto ? '?auto=true' : ''}`),
  checkUpdate: () => http.post<UpdateStatus>('/api/admin/update/check'),
}

export interface SourceDetail {
  id: number
  isPublic: boolean
  canEdit: boolean
  source: any
}

/** 书源校验结果 */
export interface SourceCheckResult {
  id: number
  name: string
  ok: boolean
  /** 失败在哪一步：搜索失效、发现失效、详情失效、目录失效、正文失效、校验超时 */
  stage: string | null
  error: string | null
  errorType: 'dns' | 'timeout' | 'tls' | 'connection' | 'http' | 'rule' | 'blocked' | 'noResult' | 'other' | null
  time: number
  /** 当前用户能否删除这个书源（自己的书源，或管理员） */
  editable: boolean
  exploreOnly?: boolean
  exploreAvailable?: boolean
}

export type SourceCheckEvent =
  | { type: 'result'; done: number; total: number; result: SourceCheckResult }
  | { type: 'progress'; progress: { id: number; name: string; stage: string; elapsed: number } }
  | { type: 'end' }

export type AiApiFormat = 'chat_completions' | 'responses'

export interface AiModel {
  readonly id: number
  readonly name: string
  readonly baseUrl: string
  readonly model: string
  readonly hasApiKey: boolean
  readonly temperature: number | null
  readonly maxTokens: number | null
  readonly apiFormat?: AiApiFormat
  readonly stream?: boolean
  readonly reasoningEffort?: string | null
}
export interface AiModelInput {
  name: string
  baseUrl: string
  model: string
  apiKey: string
  temperature: number | null
  maxTokens: number | null
  apiFormat?: AiApiFormat
  stream?: boolean
  reasoningEffort?: string | null
}
export interface AiRepairDiff {
  readonly field: string
  readonly old?: string | null
  readonly new?: string | null
  readonly javascript: boolean
}
export type AiRepairStage = 'search' | 'bookInfo' | 'toc' | 'content' | 'explore'
export type AiRepairEvent =
   | { readonly type: 'ready' }
   | { readonly type: 'activity'; readonly stage: AiRepairStage; readonly activity: 'http' | 'browser' | 'verification' | 'response'; readonly status?: number }
   | { readonly type: 'progress'; readonly phase: 'check'; readonly stage: AiRepairStage }
   | { readonly type: 'progress'; readonly phase: 'model'; readonly stage: AiRepairStage; readonly round: number }
   | { readonly type: 'model-progress'; readonly stage: AiRepairStage; readonly round: number; readonly phase: 'reasoning' | 'output'; readonly outputChars: number; readonly reasoningChars: number; readonly preview?: string }
  | { readonly type: 'evidence'; readonly evidence: { readonly stage: string | null; readonly error: string; readonly errorType: string | null; readonly requests: readonly { readonly stage: string; readonly method: string; readonly url: string; readonly status: number; readonly body: string }[]; readonly hits: Readonly<Record<string, number>>; readonly samples?: Readonly<Record<string, unknown>>; readonly diagnostics?: readonly string[] } }
  | { readonly type: 'log'; readonly message: string; readonly stage?: string; readonly round?: number }
   | { readonly type: 'result'; readonly source: string; readonly diff: AiRepairDiff[]; readonly autoApplicable: boolean }
   | { readonly type: 'awaiting-confirmation'; readonly source: string; readonly diff: AiRepairDiff[]; readonly confirmationToken: string; readonly risks: string[] }
   | { readonly type: 'detect-failed'; readonly stage: string; readonly error: string; readonly errorType?: string; readonly code?: 'needs-verification' | 'detect-failed' | 'temporary-http' | 'no-patch' | 'search-landing'; readonly reason?: 'noResults' | 'wrongPage' | 'insufficientEvidence' }
  | { readonly type: 'error'; readonly message: string; readonly code?: 'challenge' }
  | { readonly type: 'end' }

export const aiApi = {
  fetchModels: (body: { baseUrl: string; apiKey?: string; id?: number }) => http.post<string[]>('/api/ai/models/fetch-list', body),
  /** 从真实网站创建候选书源，校验完成后由用户确认保存。 */
  create: (body: { url: string; keyword: string; modelId: number; confirmationToken?: string }, onEvent: (event: AiRepairEvent) => void, signal: AbortSignal) =>
    streamNdjson('POST', '/api/sources/ai-create', body, onEvent, signal),
  /** 列出当前用户自己的 AI 模型，密钥不返回。 */
  list: () => http.get<AiModel[]>('/api/ai/models'),
  /** 新建或修改自己的模型，密钥留空时保留原值。 */
  save: (id: number | null, input: AiModelInput) => id === null
    ? http.post<AiModel>('/api/ai/models', input) : http.put<AiModel>(`/api/ai/models/${id}`, input),
  /** 删除自己的 AI 模型。 */
  remove: (id: number) => http.del(`/api/ai/models/${id}`),
  /** 从服务器测试已保存模型的连接。 */
  test: (id: number) => http.post(`/api/ai/models/${id}/test`),
  /** 流式检测书源，失败且配置了模型时修复；modelId 为 0 时只检测。 */
  repair: (body: { sourceId: number; modelId: number; keyword?: string; exploreUrl?: string; exploreFullChain?: boolean; confirmationToken?: string }, onEvent: (event: AiRepairEvent) => void, signal: AbortSignal) =>
    streamNdjson('POST', '/api/sources/ai-repair', body, onEvent, signal),
}

export interface ImportPreviewItem {
  name: string
  url: string
  group?: string | null
  status: 'new' | 'update' | 'exists'
  json: string
}

export const sourceApi = {
  /** 校验书源：搜索 -> 详情 -> 目录 -> 正文，每校验完一个回调一次 */
  check: (ids: number[], keyword: string, onEvent: (e: SourceCheckEvent) => void, signal?: AbortSignal) =>
    streamNdjson('POST', '/api/sources/check', { ids, keyword: keyword || null }, onEvent, signal),
  list: (management = false) => http.get<SourceSummary[]>(`/api/sources${management ? '?management=true' : ''}`),
  /** 预览或确认将私有书源同步到独立公共列表。 */
  syncPublic: (body: { ids: number[]; mode: 'incremental' | 'overwrite'; revision?: string }, preview = true) => {
    const p = http.post<{ added: number; updated: number; removed: number; unchanged: number; revision: string; items: { name: string; url: string; action: string }[] }>(`/api/sources/public-sync${preview ? '/preview' : ''}`, body)
    return preview ? p : sourceMutated(p)
  },
  groups: () => http.get<string[]>('/api/sources/groups'),
  /** 分组改名，to 为空表示删除分组（只移除分组名，书源保留） */
  renameGroup: (from: string, to: string | null) =>
    sourceMutated(http.post<{ changed: number; skipped: number }>('/api/sources/groups/rename', { from, to })),
  /** 批量移除或合并分组 */
  batchGroups: (groups: string[], action: 'remove' | 'merge', target?: string | null) =>
    sourceMutated(http.post<{ changed: number; skipped: number }>('/api/sources/groups/batch', { groups, action, target: target ?? null })),
  get: (id: number) => http.get<SourceDetail>(`/api/sources/${id}`),
  importText: (text: string, isPublic = false, groupMode: 'keep' | 'replace' | 'clear' = 'keep', customGroup?: string | null) =>
    sourceMutated(http.post<ImportResult>('/api/sources/import', { text, isPublic, groupMode, customGroup: customGroup ?? null })),
  importUrl: (url: string, isPublic = false, groupMode: 'keep' | 'replace' | 'clear' = 'keep', customGroup?: string | null) =>
    sourceMutated(http.post<ImportResult>('/api/sources/import-url', { url, isPublic, groupMode, customGroup: customGroup ?? null })),
  /** 下载链接里的书源并列出新增 / 更新 / 已有，勾选后用 importText 导入 */
  importPreview: (url: string) => http.post<ImportPreviewItem[]>('/api/sources/import-preview', { url }),
  create: (source: string, isPublic?: boolean) =>
    sourceMutated(http.post<{ id: number }>('/api/sources', { source, isPublic })),
  save: (id: number, source: string, isPublic?: boolean) =>
    sourceMutated(http.put<{ id: number }>(`/api/sources/${id}`, { source, isPublic })),
  remove: (id: number) => sourceMutated(http.del(`/api/sources/${id}`)),
  removePublic: (ids: number[]) => sourceMutated(http.post('/api/sources/public/remove', { ids })),
  batch: (ids: number[], action: string, value?: string) =>
    sourceMutated(http.post('/api/sources/batch', { ids, action, value })),
  exportUrl: (ids?: number[], scope?: 'private' | 'public') => {
    const params = new URLSearchParams()
    if (ids !== undefined) params.set('ids', ids.join(','))
    if (scope) params.set('scope', scope)
    return `/api/sources/export${params.size ? `?${params}` : ''}`
  },
  ...sourceLoginApi('/api/sources', sourceMutated),
  exploreKinds: (id: number, refresh = false, signal?: AbortSignal) =>
    http.get<{ kinds: ExploreKind[]; infoMap: Record<string, string> }>(`/api/sources/${id}/explore${refresh ? "?refresh=true" : ""}`, signal),
  exploreAction: (id: number, body: { title: string; value?: string | null; action?: string | null }, signal?: AbortSignal) =>
    sourceMutated(http.post<ActionResult>(`/api/sources/${id}/explore/action`, body, signal)),
  explore: (sourceId: number, url: string, page: number, signal?: AbortSignal) =>
    http.post<{ books: SearchBook[]; messages: string[]; openUrls: string[] }>("/api/explore", { sourceId, url, page }, signal),
  debug: (
    body: { sourceId?: number; source?: string; key: string },
    onLog: (item: { state: number; msg: string }) => void,
    signal?: AbortSignal,
  ) => streamNdjson('POST', '/api/sources/debug', body, onLog, signal),
}

export function sourceLoginApi(base: string, changed = <T>(request: Promise<T>) => request) {
  return {
  loginConfig: (id: number) => http.get<LoginConfig>(`${base}/${id}/login`),
  login: (id: number, info: Record<string, string>) =>
    changed(http.post<ActionResult>(`${base}/${id}/login`, { info })),
  /** 登录地址是网址：在远程浏览器中打开登录页，等用户操作完成后返回 */
  webLogin: (id: number) => changed(http.post<ActionResult>(`${base}/${id}/web-login`, {})),
  /** 只保存登录界面中填写的内容 */
  saveLoginInfo: (id: number, info: Record<string, string>) =>
    changed(http.post(`${base}/${id}/login-info`, { info })),
  action: (id: number, action: string, info: Record<string, string>, isLongClick = false) =>
    changed(http.post<ActionResult>(`${base}/${id}/action`, { action, info, isLongClick })),
  loginV2Render: (id: number, state?: string | null) =>
    http.post<LoginV2Render>(`${base}/${id}/login/v2/render`, { state }),
  loginV2Action: (id: number, action: string, state: string | null, form: Record<string, string>) =>
    changed(http.post<LoginV2ActionResult>(`${base}/${id}/login/v2/action`, { action, state, form })),
  logout: (id: number) => changed(http.del(`${base}/${id}/login`)),
  setVariable: (id: number, variable: string) =>
    changed(http.put(`${base}/${id}/variable`, { variable })),
  /** 手动设置 / 查看书源网站的 Cookie（url 为空时用登录地址或书源地址） */
  getCookie: (id: number, url?: string) =>
    http.get<{ url: string; domain: string; cookie: string }>(`${base}/${id}/cookie${url ? `?url=${encodeURIComponent(url)}` : ''}`),
  setCookie: (id: number, cookie: string, url?: string) =>
    changed(http.post<{ url: string; domain: string; cookie: string }>(`${base}/${id}/cookie`, { cookie, url })),
  }
}

export const subscriptionApi = {
  /** 由服务器安全下载链接并导入指定类型的规则。 */
  importRuleUrl: (type: 'replace' | 'dict' | 'txt-toc', url: string) =>
    http.post<{ count: number }>(`/api/rule-import/${type}`, { url }),
  /** 修改书源订阅的名称、链接和更新设置。 */
  update: (id: number, data: { name: string; url: string; isPublic: boolean; autoUpdate: boolean; groupMode?: string; customGroup?: string | null }) =>
    sourceMutated(http.put(`/api/subscriptions/${id}`, data)),
  list: () => http.get<Subscription[]>('/api/subscriptions'),
  create: (data: { name: string; url: string; isPublic: boolean; autoUpdate: boolean; groupMode?: string; customGroup?: string | null }) =>
    sourceMutated(http.post<{ id: number }>('/api/subscriptions', data)),
  /** 刷新书源订阅会导入 / 更新书源，搜索缓存一并失效 */
  refresh: (id: number) => sourceMutated(http.post<ImportResult>(`/api/subscriptions/${id}/refresh`)),
  remove: (id: number) => http.del(`/api/subscriptions/${id}`),
}

export type SearchEvent =
  | { type: 'books'; books: SearchBook[] }
  | { type: 'progress'; done: number; total: number; source: string; error?: string | null }
  | { type: 'end' }

export const searchApi = {
  /** refresh 为 true 时绕过服务端搜索缓存。 */
  search: (
    params: { key: string; page?: number; group?: string; sourceIds?: number[]; refresh?: boolean },
    onEvent: (e: SearchEvent) => void,
    signal?: AbortSignal,
  ) => {
    const p = new URLSearchParams({ key: params.key, page: String(params.page ?? 1) })
    if (params.group) p.set('group', params.group)
    if (params.sourceIds?.length) p.set('sourceIds', params.sourceIds.join(','))
    if (params.refresh) p.set('refresh', 'true')
    return streamNdjson('GET', `/api/search?${p}`, undefined, onEvent, signal)
  },
  searchInSource: (sourceId: number, key: string) =>
    http.get<SearchBook[]>(`/api/search/source/${sourceId}?key=${encodeURIComponent(key)}`),
}

export interface OpenBookRequest {
  bookUrl: string
  origin: string
  sourceId?: number
  name?: string
  author?: string
  kind?: string | null
  coverUrl?: string | null
  intro?: string | null
  wordCount?: string | null
  latestChapterTitle?: string | null
  tocUrl?: string | null
  type?: number
  variable?: string | null
  inShelf?: boolean
  groupId?: number
}

export function toOpenRequest(b: SearchBook, inShelf = false): OpenBookRequest {
  return {
    bookUrl: b.bookUrl,
    origin: b.origin,
    sourceId: b.sourceId,
    name: b.name,
    author: b.author,
    kind: b.kind,
    coverUrl: b.coverUrl,
    intro: b.intro,
    wordCount: b.wordCount,
    latestChapterTitle: b.latestChapterTitle,
    tocUrl: b.tocUrl,
    type: b.type,
    variable: b.variable,
    inShelf,
  }
}

export const shelfApi = {
  list: () => http.get<Book[]>('/api/shelf'),
  open: (req: OpenBookRequest) => http.post<Book>('/api/shelf/open', req),
  refreshAll: () => http.post<{ message: string }>('/api/shelf/refresh'),
  get: (id: number, signal?: AbortSignal) => http.get<Book>(`/api/shelf/${id}`, signal),
  update: (id: number, data: Partial<Pick<Book, 'name' | 'author' | 'groupId' | 'inShelf' | 'customCoverUrl' | 'customIntro' | 'canUpdate' | 'order' | 'reSegment' | 'removeSameTitle' | 'useReplaceRule'>> & { coverSelection?: Pick<SearchBook, 'sourceId' | 'bookUrl'> }) =>
    http.patch<Book>(`/api/shelf/${id}`, data),
  remove: (id: number) => http.del(`/api/shelf/${id}`),
  /** 手动排序：按新顺序排列的书籍 id */
  saveOrder: (ids: number[]) => http.put('/api/shelf/order', { ids }),
  refresh: (id: number, info = false) => http.post<Book>(`/api/shelf/${id}/refresh${info ? '?info=true' : ''}`),
  /** 本地 TXT 按指定目录规则重新分章；tocUrl 为空字符串时自动选择 */
  setTxtToc: (id: number, tocUrl: string) => http.post<Book>(`/api/shelf/${id}/txt-toc`, { tocUrl }),
  chapters: (id: number, signal?: AbortSignal) => http.get<Chapter[]>(`/api/shelf/${id}/chapters`, signal),
  content: (id: number, index: number, refresh = false, signal?: AbortSignal) =>
    http.get<ChapterContent>(`/api/shelf/${id}/content/${index}${refresh ? '?refresh=true' : ''}`, signal),
  /** time：记录进度的时间，传入时服务器只接受比已有进度新的 */
  progress: (id: number, index: number, pos: number, title?: string, time?: number, signal?: AbortSignal) =>
    request<{ ok: boolean; message: string | null }>('PUT', `/api/shelf/${id}/progress`, { index, pos, title, time }, { signal }),
  cache: (id: number, start: number, count: number) => http.post(`/api/shelf/${id}/cache`, { start, count }),
  /** 书内全文搜索（在线书籍只搜已缓存的章节） */
  search: (id: number, q: string) => http.get<BookSearchResult>(`/api/shelf/${id}/search?q=${encodeURIComponent(q)}`),
  clearCache: (id: number) => http.del(`/api/shelf/${id}/cache`),
  changeSource: (id: number, req: OpenBookRequest) => http.post<Book>(`/api/shelf/${id}/change-source`, req),
  /** 点击正文图片（段评、本章说等），src 为正文中的完整图片地址 */
  clickImage: (id: number, index: number, src: string) =>
    http.post<ActionResult>(`/api/shelf/${id}/content/${index}/click`, { src }),
  /** 书源事件回调（callBackJs：自定义按钮、阅读开始/结束等） */
  callback: (id: number, event: string, index?: number | null, result?: string | null) =>
    http.post<ActionResult>(`/api/shelf/${id}/callback`, { event, index: index ?? null, result: result ?? null }),
  localInfo: () => http.get<LocalBookInfo>('/api/shelf/local/info'),
  /** 上传本地书籍（EPUB / TXT / MOBI / AZW3 / AZW / UMD / PDF），onProgress 为 0-1 */
  /** pages：PDF 的页数（浏览器读出后提交，服务器按页数生成目录） */
  uploadLocal: (file: File, groupId: number, onProgress?: (p: number) => void, pages?: number) =>
    new Promise<Book | LocalArchiveResult>((resolve, reject) => {
      const q = new URLSearchParams({ name: file.name, groupId: String(groupId) })
      if (pages) q.set('pages', String(pages))
      const xhr = new XMLHttpRequest()
      const session = captureAuthSession()
      xhr.open('POST', `/api/shelf/local?${q}`)
      if (session.token) xhr.setRequestHeader('Authorization', `Bearer ${session.token}`)
      xhr.setRequestHeader('Accept-Language', locale)
      xhr.setRequestHeader('Content-Type', 'application/octet-stream')
      xhr.upload.onprogress = (e) => { if (e.lengthComputable) onProgress?.(e.loaded / e.total) }
      xhr.onload = () => {
        let data: unknown = null
        try { data = JSON.parse(xhr.responseText) } catch { /* 非 JSON 错误页 */ }
        if (xhr.status >= 200 && xhr.status < 300) resolve(data as Book | LocalArchiveResult)
        else {
          notifyUnauthorized(xhr.status, session)
          reject(new ApiError(xhr.status, errorText(data) || t('上传失败（{0}）', [xhr.status])))
        }
      }
      xhr.onerror = () => reject(new NetworkError())
      xhr.send(file)
    }),
  /** PDF 封面（浏览器渲染的第一页） */
  uploadLocalCover: (id: number, image: Blob) =>
    http.postBlob<Book>(`/api/shelf/${id}/local/cover`, image),
}

/** 书源原生段评（ruleReview）：para 为段落序号（从 1 开始，-1 为本章说） */
export interface ReviewSummary {
  counts: Record<string, number>
  keys: Record<string, string>
}

export interface ReviewItem {
  id: string | null
  avatar: string | null
  name: string | null
  replyToName: string | null
  badges: string[]
  content: string | null
  imageUrl: string | null
  audioUrl: string | null
  time: string | null
  likeCount: number | null
  replyCount: number | null
  replies: ReviewItem[]
}

export interface ReviewPage {
  items: ReviewItem[]
  nextCursor: string | null
  hasMore: boolean
}

const reviewQuery = (o: Record<string, string | number | null | undefined>) =>
  new URLSearchParams(Object.entries(o).filter(([, v]) => v != null && v !== '').map(([k, v]) => [k, String(v)])).toString()

export const reviewApi = {
  summary: (bookId: number, index: number) => http.get<ReviewSummary>(`/api/shelf/${bookId}/review/${index}/summary`),
  detail: (bookId: number, index: number, para: number, paraData?: string | null, page = 1, cursor?: string | null) =>
    http.get<ReviewPage>(`/api/shelf/${bookId}/review/${index}/detail?${reviewQuery({ para, paraData, page, cursor })}`),
  replies: (bookId: number, index: number, para: number, reviewId: string, paraData?: string | null, page = 1) =>
    http.get<ReviewPage>(`/api/shelf/${bookId}/review/${index}/replies?${reviewQuery({ para, paraData, reviewId, page })}`),
}

export const groupApi = {
  list: () => http.get<BookGroup[]>('/api/groups'),
  create: (name: string, order = 0) => http.post<BookGroup>('/api/groups', { name, order }),
  update: (id: number, name: string, order = 0) => http.put<BookGroup>(`/api/groups/${id}`, { name, order }),
  remove: (id: number) => http.del(`/api/groups/${id}`),
}

export const replaceApi = {
  list: () => http.get<ReplaceRule[]>('/api/replace-rules'),
  save: (r: Partial<ReplaceRule>) => http.post<ReplaceRule>('/api/replace-rules', r),
  import: (json: string) => http.postRaw<{ count: number }>('/api/replace-rules/import', json),
  remove: (ids: number[]) => http.post('/api/replace-rules/delete', { ids }),
}

/** 字典规则（与 App 格式相同）；canEdit 为 false 时只能启用/停用、排序 */
export const dictApi = {
  list: () => http.get<{ rules: DictRule[]; canEdit: boolean }>('/api/dict-rules'),
  save: (rule: DictRule, oldName?: string) => http.post<DictRule>('/api/dict-rules', { rule, oldName }),
  remove: (names: string[]) => http.post('/api/dict-rules/delete', { names }),
  /** 拖动排序：按顺序保存 */
  saveOrder: (names: string[]) => http.post('/api/dict-rules/order', { names }),
  import: (json: string) => http.postRaw<{ count: number }>('/api/dict-rules/import', json),
  importDefaults: () => http.post('/api/dict-rules/defaults'),
  search: (name: string, word: string) => http.post<{ html: string; baseUrl: string | null }>('/api/dict-rules/search', { name, word }),
}

/** TXT 目录规则（与 App 格式相同）；canEdit 为 false 时不能保存带 js 处理的规则 */
export const txtTocApi = {
  list: () => http.get<{ rules: TxtTocRule[]; canEdit: boolean }>('/api/txt-toc-rules'),
  save: (rule: TxtTocRule) => http.post<TxtTocRule>('/api/txt-toc-rules', rule),
  remove: (ids: number[]) => http.post('/api/txt-toc-rules/delete', { ids }),
  import: (json: string) => http.postRaw<{ count: number }>('/api/txt-toc-rules/import', json),
  importDefaults: () => http.post('/api/txt-toc-rules/defaults'),
}

/** 与阅读 App 互通的备份 */
export interface BackupParts {
  books: boolean
  sources: boolean
  rules: boolean
  subs: boolean
  rss: boolean
  integrations?: boolean
  backupPassword?: string
}

export interface BackupImportSummary {
  committed: boolean
  rolledBack: boolean
  failures: { file: string; reason: string }[]
  booksAdded: number
  booksUpdated: number
  booksSkipped: number
  groupsAdded: number
  sourcesAdded: number
  sourcesUpdated: number
  sourcesSkipped: number
  rulesAdded: number
  dictRulesImported: number
  tocRulesImported: number
  bookmarksAdded?: number
  subsAdded: number
  rssSourcesRestored?: number
  rssStatesRestored?: number
  rssSkipped?: number
  files: string[]
  warnings: string[]
}

export type ChapterMediaType = 'video' | 'audio' | 'image' | 'text'
export type MediaStreamType = 'hls' | 'dash' | 'flv' | 'ts' | 'direct'

export interface ChapterPlaybackInfo {
  readonly hls: boolean
  readonly streamType?: MediaStreamType
  readonly src?: string
  readonly expiresIn?: number
  readonly chapterType?: ChapterMediaType
  readonly hasLyric?: boolean
  readonly hasDanmaku?: boolean
}

export interface DirectVideoPlaybackInfo {
  readonly title: string
  readonly sourceName: string
  readonly hls: boolean
  readonly streamType?: MediaStreamType
  readonly progressKey: string
  readonly src: string
  readonly expiresIn: number
}

export interface ChapterSubContent {
  readonly lyric: string | null
  readonly danmaku: string | null
}

/** 音频书籍：音频由服务器转发（带书源请求头、Cookie，支持拖动进度） */
export const audioApi = {
  info: (id: number, index: number, refresh = false) =>
    http.get<{ hls: boolean; streamType?: MediaStreamType; chapterType?: ChapterMediaType; hasLyric?: boolean; hasDanmaku?: boolean }>(
      `/api/shelf/${id}/audio/${index}/info${refresh ? '?refresh=1' : ''}`,
    ),
  playback: (id: number, index: number, refresh: boolean, signal: AbortSignal) =>
    http.get<ChapterPlaybackInfo>(
      `/api/shelf/${id}/audio/${index}/info?ticket=1${refresh ? '&refresh=1' : ''}`, signal,
    ),
  sub: (id: number, index: number, signal?: AbortSignal) =>
    http.get<ChapterSubContent>(`/api/shelf/${id}/audio/${index}/sub`, signal),
  directPlayback: (token: string, signal: AbortSignal) =>
    http.get<DirectVideoPlaybackInfo>(`/api/video/direct/${encodeURIComponent(token)}/info`, signal),
}

/** 在线朗读引擎（App 的 httpTTS） */
export const statsApi = {
  /** 上报阅读时长、字数的增量；day 为本地日期 yyyy-MM-dd */
  report: (r: { day: string; bookId: number; seconds: number; chars: number }) => http.post('/api/stats/reading', r),
  summary: (from: string) => http.get<ReadingSummary>(`/api/stats/reading?from=${from}`),
  setHidden: (bookId: number, hidden: boolean) => http.put(`/api/stats/reading/hidden/${bookId}`, { hidden }),
}

export const bookmarkApi = {
  list: (bookId: number) => http.get<Bookmark[]>(`/api/shelf/${bookId}/bookmarks`),
  add: (bookId: number, b: Pick<Bookmark, 'chapterIndex' | 'chapterName' | 'chapterPos' | 'bookText' | 'content'>) =>
    http.post<Bookmark>(`/api/shelf/${bookId}/bookmarks`, b),
  update: (id: number, content: string) => http.put(`/api/bookmarks/${id}`, { content }),
  remove: (ids: number[]) => http.post('/api/bookmarks/delete', { ids }),
}

/** 阅读字体（用户上传，在所有设备上可用） */
export interface UserFont {
  id: number
  name: string
  format: string
  size: number
}

export const fontApi = {
  list: () => http.get<UserFont[]>('/api/fonts'),
  /** 上传字体文件（TTF、OTF、WOFF、WOFF2、TTC，最大 30MB） */
  upload: async (file: File): Promise<UserFont> => {
    const res = await requestResponse('POST', `/api/fonts?name=${encodeURIComponent(file.name)}`, {
      body: file,
      headers: { 'Content-Type': 'application/octet-stream' },
      errorMessage: (status) => t('上传失败（{0}）', [status]),
    })
    const data: unknown = await res.json().catch(() => null)
    if (typeof data !== 'object' || data === null) throw new ApiError(res.status, t('上传失败（{0}）', [res.status]))
    return data as UserFont
  },
  remove: (id: number) => http.del(`/api/fonts/${id}`),
  /** 字体文件内容（浏览器会长期缓存） */
  file: (id: number) => requestArrayBuffer('GET', `/api/fonts/${id}/file`, {
    errorMessage: (status) => t('字体加载失败（{0}）', [status]),
  }),
}

export const ttsApi = {
  list: () => http.get<TtsEngine[]>('/api/tts'),
  import: (text: string) => http.postRaw<{ added: number; updated: number }>('/api/tts/import', text),
  export: () => http.get<unknown[]>('/api/tts/export'),
  remove: (id: number) => http.del(`/api/tts/${id}`),
  get: (id: number) => http.get<TtsEngineConfig>(`/api/tts/${id}`),
  /** 新建（没有 id）或修改 */
  save: (e: import('./types').TtsEngineSaveInput) => (e.id ? http.put<TtsEngineConfig>(`/api/tts/${e.id}`, e) : http.post<TtsEngineConfig>('/api/tts', e)),
  /** 合成一段语音，返回音频 */
  speak: (id: number, text: string, speed: number, signal?: AbortSignal) =>
    ttsAudio(`/api/tts/${id}/speak`, { text, speed }, signal),
  /** 用编辑中（还没保存）的引擎试听 */
  test: (engine: import('./types').TtsEngineSaveInput, text: string, speed = 10) => ttsAudio('/api/tts/test', { engine, text, speed }),
  providers: () => http.get<TtsProviderInfo[]>('/api/tts/providers'),
  edgeVoices: () => http.get<TtsVoiceOption[]>('/api/tts/edge/voices'),
  edgeSpeak: (text: string, voice: string, speed: number, signal?: AbortSignal) =>
    ttsAudio('/api/tts/edge/speak', { text, voice, speed }, signal),
  getProvider: (id: number) => http.get<TtsProviderEngine>(`/api/tts/provider/${id}`),
  saveProvider: (id: number | undefined, e: TtsProviderEngine) =>
    id ? http.put<TtsProviderEngine>(`/api/tts/provider/${id}`, e) : http.post<TtsProviderEngine>('/api/tts/provider', e),
  /** 用编辑中的配置试听；API Key 留空时用 [id] 已保存的 */
  testProvider: (id: number | undefined, engine: TtsProviderEngine, text: string, speed = 10) =>
    ttsAudio('/api/tts/provider/test', { id, engine, text, speed }),
  /** 从服务商获取音色（分页、搜索） */
  providerVoices: (req: import('./types').TtsProviderVoicesRequest) =>
    http.post<import('./types').TtsProviderVoicePage>('/api/tts/provider/voices', req),
}

/** 请求朗读引擎合成语音，返回音频；出错时把服务器的错误信息作为异常 */
async function ttsAudio(url: string, body: unknown, signal?: AbortSignal): Promise<Blob> {
  return requestBlob('POST', url, {
    body,
    signal,
    errorMessage: (status) => t('朗读失败（{0}）', [status]),
  })
}

export const backupApi = {
  /** 下载备份 zip，返回文件名和内容 */
  export: async (parts: BackupParts) => {
    const res = await requestResponse('GET', `/api/backup/export?${partsQuery(parts)}`, {
      headers: { 'X-Backup-Password': parts.backupPassword || '' },
    })
    const cd = res.headers.get("content-disposition") || ""
    const name = /filename="?([^";]+)"?/.exec(cd)?.[1] || "backup.zip"
    return { name, blob: await res.blob() }
  },
  import: (file: Blob, parts: BackupParts) => request<BackupImportSummary>('POST', `/api/backup/import?${partsQuery(parts)}`, file, {
    headers: { 'X-Backup-Password': parts.backupPassword || '', 'Content-Type': 'application/zip' },
  }),
}

export interface WebDavConfig {
  url: string
  account: string
  hasPassword: boolean
  dir: string
  deviceName: string
  autoBackup: boolean
  /** 同步阅读进度（与 App 共用 bookProgress 目录） */
  syncProgress: boolean
  lastBackup: number
  lastError: string | null
}

export interface WebDavConfigInput {
  url: string
  account: string
  /** 留空表示不修改 */
  password?: string
  dir: string
  deviceName: string
  autoBackup: boolean
  syncProgress: boolean
}

/** 云端阅读进度（pos 已换算为网页版的位置） */
export interface RemoteProgress {
  index: number
  pos: number
  title: string | null
  time: number
}

export interface WebDavFile {
  name: string
  size: number
  lastModified: number
  isDir: boolean
}

const partsQuery = (p: BackupParts) => new URLSearchParams(Object.entries(p).filter(([k]) => k !== 'backupPassword').map(([k, v]) => [k, String(v)])).toString()

export const webdavApi = {
  config: () => http.get<WebDavConfig>("/api/webdav/config"),
  save: (c: WebDavConfigInput) => http.put<WebDavConfig>("/api/webdav/config", c),
  clear: () => http.del("/api/webdav/config"),
  backup: (p: BackupParts) => request<{ name: string; size: number }>('POST', `/api/webdav/backup?${partsQuery(p)}`, undefined, { headers: { 'X-Backup-Password': p.backupPassword || '' } }),
  list: () => http.get<WebDavFile[]>("/api/webdav/backups"),
  preview: (name: string) => http.post<{ books: { url: string; name: string }[]; sources: { url: string; name: string }[] }>('/api/webdav/preview', { name }),
  restore: (name: string, p: BackupParts, selection?: { bookUrls: string[]; sourceUrls: string[] }) =>
    request<BackupImportSummary>('POST', `/api/webdav/restore?${partsQuery(p)}`, { name, ...selection }, { headers: { 'X-Backup-Password': p.backupPassword || '' } }),
  /** 云端阅读进度；未开启同步或云端没有这本书时 progress 为 null */
  progress: (bookId: number) => http.get<{ progress: RemoteProgress | null }>(`/api/webdav/progress/${bookId}`),
}

export const prefsApi = {
  get: async <T>(key: string): Promise<T | null> => {
    const r = await http.get<{ value: string | null }>(`/api/prefs/${key}`)
    if (!r.value) return null
    try {
      return JSON.parse(r.value) as T
    } catch {
      return null
    }
  },
  set: (key: string, value: unknown) => http.putRaw(`/api/prefs/${key}`, JSON.stringify(value)),
}

/** 书源登录 / 按钮操作的结果 */
export interface ActionResult {
  ok: boolean
  message: string | null
  result?: string | null
  /** 脚本中 java.toast 的提示 */
  messages: string[]
  /** 脚本请求打开的网页 */
  openUrls: string[]
  /** 脚本请求的界面刷新：reLoginView / refreshExplore 等 */
  events: string[]
  /** 脚本通过 upLoginData 更新的表单值 */
  uiData: Record<string, string | null>
  /** 脚本通过 copyText 要复制的文本 */
  clipboard?: string | null
  /** 脚本通过 java.showPhoto 请求预览的图片地址 */
  photos?: string[]
}

export interface LoginV2ActionResult {
  ok: boolean
  message: string | null
  errors: Record<string, string>
  close: boolean
  render: LoginV2Render | null
  effects: ActionResult | null
}

export interface ApiKeyInfo {
  id: number
  name: string
  prefix: string
  createdAt: number
  lastUsedAt: number | null
}

export interface SiteAccount {
  /** 网站（二级域名） */
  domain: string
  /** 书源请求用的 Cookie 名称 */
  names: string[]
  /** 远程浏览器自己保存的 Cookie 名称 */
  browserNames: string[]
}

export const siteAccountApi = {
  clearAll: () => http.del('/api/site-accounts/all'),
  list: () => http.get<SiteAccount[]>('/api/site-accounts'),
  clear: (domain: string) => http.del(`/api/site-accounts?domain=${encodeURIComponent(domain)}`),
  setCookie: (url: string, cookie: string) => http.post<{ domain: string }>('/api/site-accounts/cookie', { url, cookie }),
  /** 在远程浏览器中打开网址登录，网页关闭时 Cookie 自动保存 */
  login: (url: string, client: string) => http.post('/api/site-accounts/login', { url, client }),
}

export const apiKeyApi = {
  list: () => http.get<ApiKeyInfo[]>('/api/apikeys'),
  /** 明文 key 只在创建时返回一次 */
  create: (name: string) => http.post<{ key: string; info: ApiKeyInfo }>('/api/apikeys', { name }),
  remove: (id: number) => http.del(`/api/apikeys/${id}`),
}
