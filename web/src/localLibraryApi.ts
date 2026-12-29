import { getCsrfToken } from './api'
import { removeOfflineProgress } from './offlineStorage'

export type LocalLibrarySettings = {
  enabled: boolean
  scanRootDir: string
  scanOnStartup: boolean
  autoScanEnabled: boolean
  autoScanIntervalMinutes: number
  recursiveScan: boolean
  incrementalScan: boolean
  parseMode: 'full' | 'on_demand' | 'hybrid'
  parseConcurrency: number
  maxFileSizeMb: number
  fileStableWaitSeconds: number
  autoDeduplicate: boolean
  autoCategorize: boolean
  autoExtractCover: boolean
  autoAddToShelf: boolean
  keepOriginalFiles: boolean
  maxRetries: number
  cacheQuotaGb: number
  minFreeDiskGb: number
  defaultPageSize: number
  customTocRegex: string
}

export type LocalLibraryBookItem = {
  id: string
  bookUrl: string
  sourceId: string
  sourceType: string
  title: string
  author: string
  intro?: string | null
  category: string
  versionTag: string
  format: string
  coverUrl?: string | null
  fileSize: number
  chapterCount: number
  wordCount: number
  encoding: string
  manualEncoding?: boolean
  parseStatus: string
  parseError?: string | null
  retryCount: number
  isFavorite: boolean
  inBookshelf: boolean
  readStatus: string
  lastReadAt: number
  lastChapterIndex: number
  lastChapterName: string
  readProgress: number
  manualEdited: boolean
  hiddenDuplicate: boolean
  primaryBookId?: string | null
  customTocRegex?: string | null
  fileMtime: number
  contentHash?: string | null
  contentVersion?: number
  relativePath: string
  addedAt: number
  updatedAt: number
}

export type LocalLibraryFileInfo = {
  id: number
  bookId: string
  relativePath: string
  fileName: string
  folderPath: string
  format: string
  fileSize: number
  fileMtime: number
  sha256?: string | null
  status: string
  isPrimary: boolean
  lastSeenAt: number
}

export type LocalLibraryBookDetail = {
  book: LocalLibraryBookItem
  files: LocalLibraryFileInfo[]
}

export type LocalLibraryBookListResponse = {
  items: LocalLibraryBookItem[]
  total: number
  page: number
  pageSize: number
  totalPages: number
  randomSeed?: number | null
}

export type LocalLibraryCategoryNode = {
  path: string
  name: string
  parentPath?: string | null
  bookCount: number
}

export type LocalLibraryTaskItem = {
  id: string
  taskType: string
  targetId: string
  targetName: string
  priority: number
  triggerSource?: 'auto' | 'manual' | 'reader' | string
  status: string
  stage?: string
  retryCount: number
  maxRetries: number
  totalItems: number
  processedItems: number
  succeededItems: number
  failedItems: number
  waitingItems?: number
  duplicateItems?: number
  currentItem?: string | null
  errorMessage?: string | null
  createdAt: number
  startedAt?: number | null
  walkFinishedAt?: number | null
  ingestFinishedAt?: number | null
  parseFinishedAt?: number | null
  updatedAt: number
  finishedAt?: number | null
}

export type LocalLibraryScanProgress = {
  state: string
  stage?: string
  activeTaskId?: string | null
  taskType?: string | null
  totalFiles: number
  processedFiles: number
  succeededFiles: number
  duplicateFiles?: number
  failedFiles: number
  pendingParseTasks: number
  runningParseTasks: number
  pendingUploadFiles?: number
  lowDiskSpacePaused?: boolean
  effectiveConcurrency?: number
  currentFile?: string | null
  filesPerSecond: number
  elapsedMs: number
  etaMs?: number | null
  libraryRevision?: number
  updatedAt: number
}

export type LocalLibraryLogItem = {
  id: number
  taskId?: string | null
  level: string
  message: string
  createdAt: number
}

export type LocalLibraryEmptyFileItem = {
  bookId: string
  relativePath: string
  fileName: string
  errorMessage: string
  updatedAt: number
}

export type LocalLibraryStatsResponse = {
  totalBooks: number
  totalOriginalBytes: number
  txtCount: number
  epubCount: number
  parsedCount: number
  pendingCount: number
  parsingCount: number
  failedCount: number
  duplicateCount: number
  missingCount: number
  readCount: number
  unreadCount: number
  favoriteCount: number
  inShelfCount: number
  databaseBytes: number
  epubCacheBytes: number
  coverCacheBytes: number
  totalCacheBytes: number
  booksRootPath: string
  booksRootAccessible: boolean
  booksDiskTotalBytes: number
  booksDiskUsableBytes: number
  dataDiskTotalBytes: number
  dataDiskUsableBytes: number
  minFreeDiskGb?: number
  lowDiskSpacePaused?: boolean
  pendingUploadFiles?: number
  emptyFileCount?: number
  emptyFiles?: LocalLibraryEmptyFileItem[]
  progress: LocalLibraryScanProgress
}

export type LocalLibraryDuplicateMember = {
  book: LocalLibraryBookItem
  isPrimary: boolean
  isHidden: boolean
  similarity: number
  reason?: string | null
}

export type LocalLibraryDuplicateGroup = {
  groupKey: string
  dupType: string
  members: LocalLibraryDuplicateMember[]
}

export type LocalLibrarySubdirsResponse = {
  rootPath: string
  accessible: boolean
  subdirs: string[]
}

export type LocalLibrarySimpleResponse = {
  ok: boolean
  message: string
  taskId?: string | null
}

export type LocalLibraryIntegrityIssue = {
  type: 'missing_chapter' | 'duplicate_chapter' | 'empty_chapter' | 'garbled_text' | 'unparsed' | 'unreadable_sample' | string
  severity: string
  chapterIndex?: number | null
  chapterTitle?: string | null
  detail: string
}

export type LocalLibraryIntegrityReport = {
  bookId: string
  title: string
  encoding: string
  totalChapters: number
  checkedSampleChapters: number
  attemptedSampleChapters?: number
  unreadableSampleChapters?: number
  status?: 'healthy' | 'issues' | 'unparsed' | 'uncheckable' | 'partial' | string
  statusMessage?: string
  healthy: boolean
  missingChapterCount: number
  duplicateChapterCount: number
  emptyChapterCount: number
  garbledChapterCount: number
  issues: LocalLibraryIntegrityIssue[]
  checkedAt: number
}

export type LocalLibraryTocPreviewRequest = {
  encoding?: string
  customTocRegex?: string
  maxChapters?: number
}

export type LocalLibraryTocPreviewChapter = {
  index: number
  title: string
  wordCount: number
}

export type LocalLibraryTocPreviewResponse = {
  ok: boolean
  bookId: string
  format: string
  detectedEncoding: string
  regexUsed: string
  regexValid: boolean
  errorMessage?: string | null
  totalChapters: number
  totalWordCount: number
  previewChapters: LocalLibraryTocPreviewChapter[]
}

export type LocalLibraryAnomalyType = 'missing' | 'empty' | 'oversized' | 'parse_failed'

export type LocalLibraryAnomalySummary = {
  missingCount: number
  emptyCount: number
  oversizedCount: number
  parseFailedCount: number
  totalCount: number
}

export type LocalLibraryAnomalyItem = {
  bookId: string
  title: string
  format: string
  relativePath: string
  fileSize: number
  parseStatus: string
  anomalyType: LocalLibraryAnomalyType | string
  errorMessage: string
  inBookshelf: boolean
  updatedAt: number
}

export type LocalLibraryAnomalyListResponse = {
  summary: LocalLibraryAnomalySummary
  items: LocalLibraryAnomalyItem[]
}

export type LocalLibraryCleanupMissingResponse = {
  ok: boolean
  cleanedBooks: number
  skippedPresent: number
  removedShelfRows: number
  message: string
}

export type LocalLibraryBookQuery = {
  q?: string
  field?: 'all' | 'title' | 'author'
  category?: string
  folder?: string
  format?: string
  parseStatus?: string
  readStatus?: string
  favorite?: boolean
  inShelf?: boolean
  minWords?: number
  maxWords?: number
  minSizeBytes?: number
  maxSizeBytes?: number
  includeHidden?: boolean
  sort?: string
  randomSeed?: number
  page?: number
  pageSize?: number
}

export class LocalLibraryApiError extends Error {
  readonly status: number
  readonly code?: string

  constructor(message: string, status: number, code?: string) {
    super(message)
    this.name = 'LocalLibraryApiError'
    this.status = status
    this.code = code
  }
}

type LocalLibraryRequestInit = RequestInit & { timeoutMs?: number }

async function req<T>(path: string, init: LocalLibraryRequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers)
  if (!(init.body instanceof FormData) && init.body && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }
  const method = (init.method || 'GET').toUpperCase()
  if (method !== 'GET' && method !== 'HEAD') {
    const token = getCsrfToken()
    if (token) headers.set('X-CSRF-Token', token)
  }
  const controller = new AbortController()
  const timeout = setTimeout(() => controller.abort(), init.timeoutMs ?? 30_000)
  const externalSignal = init.signal
  const forwardAbort = () => controller.abort()
  externalSignal?.addEventListener('abort', forwardAbort, { once: true })
  try {
    const res = await fetch(path, { ...init, signal: controller.signal, headers, credentials: 'same-origin' })
    if (!res.ok) {
      let msg = `请求失败 (${res.status})`
      let code: string | undefined
      try {
        const err = await res.json()
        if (err && typeof err.message === 'string') msg = err.message
        if (err && typeof err.code === 'string') code = err.code
      } catch {
        // ignore non-JSON error responses
      }
      if ((res.status === 401 || res.status === 403) && typeof window !== 'undefined') {
        window.dispatchEvent(new CustomEvent('legado-auth-required', { detail: { status: res.status, code } }))
      }
      throw new LocalLibraryApiError(msg, res.status, code)
    }
    if (res.status === 204) return undefined as T
    return res.json() as Promise<T>
  } finally {
    clearTimeout(timeout)
    externalSignal?.removeEventListener('abort', forwardAbort)
  }
}

export const localLibraryApi = {
  listBooks(query: LocalLibraryBookQuery = {}, options: { signal?: AbortSignal } = {}): Promise<LocalLibraryBookListResponse> {
    const params = new URLSearchParams()
    if (query.q) params.set('q', query.q)
    if (query.field && query.field !== 'all') params.set('field', query.field)
    if (query.category) params.set('category', query.category)
    if (query.folder) params.set('folder', query.folder)
    if (query.format && query.format !== 'all') params.set('format', query.format)
    if (query.parseStatus && query.parseStatus !== 'all') params.set('parseStatus', query.parseStatus)
    if (query.readStatus && query.readStatus !== 'all') params.set('readStatus', query.readStatus)
    if (query.favorite !== undefined) params.set('favorite', String(query.favorite))
    if (query.inShelf !== undefined) params.set('inShelf', String(query.inShelf))
    if (query.minWords !== undefined && query.minWords > 0) params.set('minWords', String(Math.trunc(query.minWords)))
    if (query.maxWords !== undefined && query.maxWords > 0) params.set('maxWords', String(Math.trunc(query.maxWords)))
    if (query.minSizeBytes !== undefined && query.minSizeBytes > 0) params.set('minSizeBytes', String(Math.trunc(query.minSizeBytes)))
    if (query.maxSizeBytes !== undefined && query.maxSizeBytes > 0) params.set('maxSizeBytes', String(Math.trunc(query.maxSizeBytes)))
    if (query.includeHidden) params.set('includeHidden', 'true')
    if (query.sort) params.set('sort', query.sort)
    if (query.randomSeed !== undefined && Number.isFinite(query.randomSeed)) {
      params.set('randomSeed', String(Math.trunc(query.randomSeed)))
    }
    if (query.page) params.set('page', String(query.page))
    if (query.pageSize) params.set('pageSize', String(query.pageSize))
    const qs = params.toString()
    return req<LocalLibraryBookListResponse>(`/api/local-library/books${qs ? `?${qs}` : ''}`, { signal: options.signal })
  },

  getBookDetail(id: string): Promise<LocalLibraryBookDetail> {
    return req<LocalLibraryBookDetail>(`/api/local-library/books/${encodeURIComponent(id)}`)
  },

  checkIntegrity(id: string): Promise<LocalLibraryIntegrityReport> {
    return req<LocalLibraryIntegrityReport>(`/api/local-library/books/${encodeURIComponent(id)}/integrity`)
  },

  previewBookToc(
    id: string,
    body: LocalLibraryTocPreviewRequest = {},
  ): Promise<LocalLibraryTocPreviewResponse> {
    return req<LocalLibraryTocPreviewResponse>(`/api/local-library/books/${encodeURIComponent(id)}/preview-toc`, {
      method: 'POST',
      body: JSON.stringify(body),
    })
  },

  editBook(
    id: string,
    body: {
      title?: string
      author?: string
      category?: string
      intro?: string
      versionTag?: string
      encoding?: string
      customTocRegex?: string
    },
  ): Promise<LocalLibraryBookItem> {
    return req<LocalLibraryBookItem>(`/api/local-library/books/${encodeURIComponent(id)}`, {
      method: 'PUT',
      body: JSON.stringify(body),
    })
  },

  uploadCover(id: string, file: File): Promise<LocalLibraryBookItem> {
    const fd = new FormData()
    fd.append('cover', file)
    return req<LocalLibraryBookItem>(`/api/local-library/books/${encodeURIComponent(id)}/cover`, {
      method: 'POST',
      body: fd,
    })
  },

  reparseBook(
    id: string,
    body: { encoding?: string; redetectEncoding?: boolean; customTocRegex?: string; priority?: number } = {},
  ): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>(`/api/local-library/books/${encodeURIComponent(id)}/reparse`, {
      method: 'POST',
      body: JSON.stringify(body),
    })
  },

  addToShelf(id: string): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>(`/api/local-library/books/${encodeURIComponent(id)}/shelf`, { method: 'POST' })
  },

  removeFromShelf(id: string): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>(`/api/local-library/books/${encodeURIComponent(id)}/shelf`, { method: 'DELETE' })
  },

  setFavorite(id: string, favorite: boolean): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>(`/api/local-library/books/${encodeURIComponent(id)}/favorite`, {
      method: 'POST',
      body: JSON.stringify({ favorite }),
    })
  },

  setReadStatus(id: string, status: 'unread' | 'reading' | 'finished'): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>(`/api/local-library/books/${encodeURIComponent(id)}/read-status`, {
      method: 'POST',
      body: JSON.stringify({ status }),
    })
  },

  async clearProgress(id: string): Promise<LocalLibrarySimpleResponse> {
    const res = await req<LocalLibrarySimpleResponse>(`/api/local-library/books/${encodeURIComponent(id)}/progress`, {
      method: 'DELETE',
    })
    removeOfflineProgress('loc_book', `local://lib/${id}`)
    return res
  },

  async batchAction(bookIds: string[], action: string, encoding?: string): Promise<{ affected: number; message: string }> {
    const res = await req<{ affected: number; message: string }>('/api/local-library/books/batch', {
      method: 'POST',
      body: JSON.stringify({ bookIds, action, encoding: encoding || undefined }),
    })
    if (action === 'clear_progress') {
      for (const id of bookIds) {
        removeOfflineProgress('loc_book', `local://lib/${id}`)
      }
    }
    return res
  },

  listCategories(): Promise<LocalLibraryCategoryNode[]> {
    return req<LocalLibraryCategoryNode[]>('/api/local-library/categories')
  },

  listFolders(): Promise<LocalLibraryCategoryNode[]> {
    return req<LocalLibraryCategoryNode[]>('/api/local-library/folders')
  },

  listSubdirs(): Promise<LocalLibrarySubdirsResponse> {
    return req<LocalLibrarySubdirsResponse>('/api/local-library/subdirs')
  },

  getSettings(): Promise<LocalLibrarySettings> {
    return req<LocalLibrarySettings>('/api/local-library/settings')
  },

  saveSettings(settings: LocalLibrarySettings): Promise<LocalLibrarySettings> {
    return req<LocalLibrarySettings>('/api/local-library/settings', {
      method: 'PUT',
      body: JSON.stringify(settings),
    })
  },

  getStats(): Promise<LocalLibraryStatsResponse> {
    return req<LocalLibraryStatsResponse>('/api/local-library/stats')
  },

  listEmptyFiles(limit = 100): Promise<LocalLibraryEmptyFileItem[]> {
    return req<LocalLibraryEmptyFileItem[]>(`/api/local-library/empty-files?limit=${limit}`)
  },

  listAnomalies(type: 'all' | LocalLibraryAnomalyType = 'all', limit = 200): Promise<LocalLibraryAnomalyListResponse> {
    const params = new URLSearchParams()
    if (type && type !== 'all') params.set('type', type)
    params.set('limit', String(limit))
    return req<LocalLibraryAnomalyListResponse>(`/api/local-library/anomalies?${params.toString()}`)
  },

  cleanupMissing(
    body: { bookIds?: string[]; removeFromShelf?: boolean } = {},
  ): Promise<LocalLibraryCleanupMissingResponse> {
    return req<LocalLibraryCleanupMissingResponse>('/api/local-library/anomalies/cleanup-missing', {
      method: 'POST',
      body: JSON.stringify(body),
    })
  },

  listTasks(limit = 50): Promise<LocalLibraryTaskItem[]> {
    return req<LocalLibraryTaskItem[]>(`/api/local-library/tasks?limit=${limit}`)
  },

  getProgress(): Promise<LocalLibraryScanProgress> {
    return req<LocalLibraryScanProgress>('/api/local-library/tasks/progress')
  },

  startScan(mode: 'incremental' | 'full' | 'subdir' | 'rebuild', subDir?: string): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/scan', {
      method: 'POST',
      body: JSON.stringify({ mode, subDir }),
    })
  },

  pauseTasks(): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/tasks/pause', { method: 'POST' })
  },

  resumeTasks(): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/tasks/resume', { method: 'POST' })
  },

  resumePendingTasks(): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/tasks/resume-pending', { method: 'POST' })
  },

  cancelTasks(): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/tasks/cancel', { method: 'POST' })
  },

  retryFailed(): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/tasks/retry-failed', { method: 'POST' })
  },

  listLogs(limit = 100): Promise<LocalLibraryLogItem[]> {
    return req<LocalLibraryLogItem[]>(`/api/local-library/logs?limit=${limit}`)
  },

  listDuplicates(): Promise<LocalLibraryDuplicateGroup[]> {
    return req<LocalLibraryDuplicateGroup[]>('/api/local-library/duplicates')
  },

  duplicateAction(groupKey: string, bookId: string, action: 'set_primary' | 'hide' | 'unhide' | 'unlink'): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/duplicates/action', {
      method: 'POST',
      body: JSON.stringify({ groupKey, bookId, action }),
    })
  },

  cleanupCache(
    mode: 'all' | 'book' | 'unused',
    bookId?: string,
    unusedDays = 30,
  ): Promise<{ ok: boolean; freedBytes: number; affectedBooks: number; message: string }> {
    return req('/api/local-library/cache/cleanup', {
      method: 'POST',
      body: JSON.stringify({ mode, bookId, unusedDays }),
    })
  },

  rebuildIndex(): Promise<LocalLibrarySimpleResponse> {
    return req<LocalLibrarySimpleResponse>('/api/local-library/cache/rebuild-index', { method: 'POST' })
  },

  subscribeProgress(
    onProgress: (p: LocalLibraryScanProgress) => void,
    options: { onReconnect?: () => void } = {},
  ): () => void {
    if (typeof EventSource === 'undefined') return () => {}
    let es: EventSource | null = null
    let closed = false
    let retryTimer: ReturnType<typeof setTimeout> | null = null
    let retryCount = 0
    const handler = (ev: MessageEvent) => {
      try {
        const data = JSON.parse(ev.data) as LocalLibraryScanProgress
        onProgress(data)
      } catch {
        // ignore malformed event
      }
    }
    const schedule = () => {
      if (closed || retryTimer !== null) return
      const delay = Math.min(30_000, 1_000 * 2 ** Math.min(retryCount, 5))
      retryTimer = setTimeout(() => {
        retryTimer = null
        open()
      }, delay)
    }
    const open = () => {
      if (closed) return
      es?.close()
      es = new EventSource('/api/local-library/tasks/stream', { withCredentials: true })
      const current = es
      current.addEventListener('progress', handler as EventListener)
      current.onopen = () => {
        const wasRetry = retryCount > 0
        retryCount = 0
        if (wasRetry) options.onReconnect?.()
      }
      current.onerror = () => {
        if (closed || es !== current) return
        current.close()
        retryCount++
        schedule()
      }
    }
    open()
    return () => {
      closed = true
      if (retryTimer !== null) clearTimeout(retryTimer)
      retryTimer = null
      es?.removeEventListener('progress', handler as EventListener)
      es?.close()
      es = null
    }
  },
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  let v = bytes
  let i = 0
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024
    i++
  }
  return `${v >= 100 || i === 0 ? v.toFixed(0) : v.toFixed(1)} ${units[i]}`
}

export function formatWords(words: number): string {
  if (!Number.isFinite(words) || words <= 0) return '0 字'
  if (words >= 10000) return `${(words / 10000).toFixed(1)} 万字`
  return `${words} 字`
}
