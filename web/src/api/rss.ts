import { http, request } from './http'
import type { Subscription } from './types'

export interface RssSource {
  id: number
  name: string
  group: string | null
  enabled: boolean
  single: boolean
  shared: boolean
  editable: boolean
  hasLogin: boolean
  video?: RssVideoHint | null
}

export interface RssArticle {
  key: string
  title: string
  link: string | null
  date: string
  html: string
  image: string | null
  read: boolean
  starred: boolean
  access: string | null
  audio?: string | null
  audioAccess?: string | null
}

export type RssVideoHint = 'CONFIGURED' | 'CANDIDATE'
export interface RssAudioTrack {
  title: string
  src: string
  directUrl: string
}
export interface RssDocument {
  html: string | null
  url: string | null
  imports?: { label: string; url: string }[]
  video?: RssVideoHint | null
  poster?: string | null
  audios?: RssAudioTrack[]
}
export interface RssPage { articles: RssArticle[]; next: string | null; nextAccess: string | null; nextPage: number | null }
export interface RssFavorite { sourceId: number; article: RssArticle }

export interface RssVideoSelection {
  url: string
  access: string
  episode: number
  route?: number
  season?: number
  direct: boolean
}

export interface RssVideoStream {
  src: string
  episodes: number
  hls: boolean
  episodeLabels?: string[]
  routes?: string[]
  route?: number
  seasons?: string[]
  season?: number
}

export const rssApi = {
  list: (signal?: AbortSignal) => http.get<RssSource[]>('/api/rss', signal),
  edit: (id: number) => http.get<{ config: Record<string, unknown>; shared: boolean }>(`/api/rss/${id}/edit`),
  save: (id: number, config: unknown, shared: boolean) => http.put(`/api/rss/${id}`, { config, shared }),
  remove: (id: number) => http.del(`/api/rss/${id}`),
  import: (text: string) => http.postRaw('/api/rss/import', text),
  importUrl: (url: string) => http.post('/api/rss/import-url', { url }),
  importTts: (url: string) => http.post('/api/rss/import-tts-url', { url }),
  export: () => http.get<unknown[]>('/api/rss/export'),
  categories: (id: number, signal?: AbortSignal) => http.get<string[]>(`/api/rss/${id}/categories`, signal),
  page: (id: number, category: number, previous?: RssPage, signal?: AbortSignal) => http.post<RssPage>(`/api/rss/${id}/page`, {
    category, page: previous?.nextPage ?? 1, next: previous?.next, access: previous?.nextAccess,
  }, signal),
  single: (id: number, category: number, signal?: AbortSignal) => http.get<RssDocument>(`/api/rss/${id}/single?category=${category}`, signal),
  article: (id: number, url: string, access: string | null, signal?: AbortSignal) => http.post<RssDocument>(`/api/rss/${id}/article`, { url, access }, signal),
  audio: (id: number, url: string, access: string | null, title: string, signal?: AbortSignal) =>
    http.post<RssAudioTrack>(`/api/rss/${id}/audio`, { url, access, title }, signal),
  video: (id: number, selection: RssVideoSelection, signal?: AbortSignal) =>
    request<RssVideoStream>('POST', `/api/rss/${id}/video`, selection, { signal }),
  state: (id: number, article: RssArticle, read: boolean, starred: boolean) => http.put(`/api/rss/${id}/state`, { article, read, starred }),
  favorites: (signal?: AbortSignal) => http.get<RssFavorite[]>('/api/rss/favorites', signal),
  subscriptions: () => http.get<Subscription[]>('/api/rss/subscriptions'),
  addSubscription: (name: string, url: string, autoUpdate: boolean) =>
    http.post('/api/rss/subscriptions', { name, url, autoUpdate }),
  saveSubscription: (id: number, name: string, url: string, autoUpdate: boolean) =>
    http.put(`/api/rss/subscriptions/${id}`, { name, url, autoUpdate }),
  refreshSubscription: (id: number) => http.post(`/api/rss/subscriptions/${id}/refresh`),
  removeSubscription: (id: number) => http.del(`/api/rss/subscriptions/${id}`),
}
