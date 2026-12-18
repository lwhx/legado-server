/**
 * Offline Storage & Client-side Two-tier Cache Engine
 * Uses IndexedDB for rich structured offline chapter storage,
 * localStorage for bookshelf snapshots and offline reading progress queues.
 */

import { clearMangaManifests } from './mangaOffline'

export interface ChapterVersionMeta {
  contentVersion?: number
  tocRevision?: string
}

export interface OfflineChapterRecord {
  key: string // `${sourceId}::${bookUrl}::${chapterUrl}`
  sourceId: string
  bookUrl: string
  chapterUrl: string
  title: string | null
  content: string
  contentVersion?: number
  tocRevision?: string
  cachedAt: number
  byteSize: number
}

export interface OfflineBookStat {
  sourceId: string
  bookUrl: string
  name?: string
  chapterCount: number
  totalBytes: number
}

export interface OfflineStorageStats {
  books: OfflineBookStat[]
  totalChapters: number
  totalBytes: number
}

const DB_NAME = 'legado_offline_db'
const DB_VERSION = 1
const STORE_CHAPTERS = 'chapters'

const SNAPSHOT_SHELF_KEY = 'legado_shelf_snapshot'
const OFFLINE_PROGRESS_QUEUE_KEY = 'legado_offline_progress_queue'
const LRU_EVICT_KEY = 'legado_lru_evict_enabled'
const BOOK_VERSION_REGISTRY_KEY = 'legado_book_version_registry'

export interface ActiveBookVersionState {
  contentVersion?: number
  tocRevision?: string
  seq: number
  cleanedKey?: string
  updatedAt: number
}

interface StoredVersionRegistry {
  nextSeq: number
  books: Record<string, ActiveBookVersionState>
}

let memoryVersionRegistry: StoredVersionRegistry = { nextSeq: 0, books: {} }
let invalidationScanCount = 0
let invalidationCursorSteps = 0

export function getOfflineInvalidationDiagnostics(): { scanCount: number; cursorSteps: number } {
  return { scanCount: invalidationScanCount, cursorSteps: invalidationCursorSteps }
}

export function resetOfflineInvalidationDiagnostics(): void {
  invalidationScanCount = 0
  invalidationCursorSteps = 0
}

export function normalizeBookVersionUrl(bookUrl: string): string {
  if (bookUrl.startsWith('local://lib/')) {
    const rest = bookUrl.slice('local://lib/'.length)
    const id = rest.split('/')[0]
    if (id) return `local://lib/${id}`
  }
  return bookUrl
}

function makeBookRegistryKey(sourceId: string, bookUrl: string): string {
  return `${sourceId}::${normalizeBookVersionUrl(bookUrl)}`
}

export function versionMetaKey(meta?: ChapterVersionMeta | null): string {
  if (!meta || (meta.contentVersion === undefined && !meta.tocRevision)) return ''
  return `v${meta.contentVersion ?? ''}:${meta.tocRevision ?? ''}`
}

export function chapterVersionsEqual(
  a?: ChapterVersionMeta | null,
  b?: ChapterVersionMeta | null,
): boolean {
  return versionMetaKey(a) === versionMetaKey(b)
}

function readVersionRegistry(): StoredVersionRegistry {
  try {
    if (typeof localStorage !== 'undefined') {
      const raw = localStorage.getItem(BOOK_VERSION_REGISTRY_KEY)
      if (raw) {
        const parsed = JSON.parse(raw) as Partial<StoredVersionRegistry>
        if (parsed && typeof parsed.books === 'object' && parsed.books) {
          const merged: StoredVersionRegistry = {
            nextSeq: typeof parsed.nextSeq === 'number' ? Math.max(parsed.nextSeq, memoryVersionRegistry.nextSeq) : memoryVersionRegistry.nextSeq,
            books: { ...parsed.books },
          }
          memoryVersionRegistry = merged
          return merged
        }
      }
    }
  } catch {
    // ignore storage parse failure
  }
  return memoryVersionRegistry
}

function writeVersionRegistry(registry: StoredVersionRegistry): void {
  memoryVersionRegistry = registry
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(BOOK_VERSION_REGISTRY_KEY, JSON.stringify(registry))
    }
  } catch {
    // ignore storage quota errors
  }
}

export function getActiveBookVersion(sourceId: string, bookUrl: string): ActiveBookVersionState | null {
  const reg = readVersionRegistry()
  const key = makeBookRegistryKey(sourceId, bookUrl)
  return reg.books[key] ?? null
}

export function isBookVersionCurrent(
  sourceId: string,
  bookUrl: string,
  version?: ChapterVersionMeta | null,
  expectedSeq?: number,
): boolean {
  const active = getActiveBookVersion(sourceId, bookUrl)
  if (!active) return true
  if (expectedSeq !== undefined && active.seq !== expectedSeq) return false
  if (version && hasVersionMeta(version) && !chapterVersionsEqual(active, version)) return false
  return true
}

/**
 * 由当前目录（或明确的新版本）登记一本书的有效版本与目录修订号，分配单调递增序号 `seq`。
 * - 严禁 contentVersion 回退（晚到旧版绝不能改写当前版本）；
 * - 同版本不分配新序号，也不触发重复清理；
 * - 版本真正切换时记录新 `seq` 并清空 `cleanedKey`，供后续一次性清理旧版本缓存。
 */
export function setActiveBookVersion(
  sourceId: string,
  bookUrl: string,
  version?: ChapterVersionMeta | null,
  options?: { allowSameContentRevisionSwitch?: boolean },
): { state: ActiveBookVersionState | null; switched: boolean; rejectedRegression: boolean } {
  if (!hasVersionMeta(version ?? undefined)) {
    return { state: getActiveBookVersion(sourceId, bookUrl), switched: false, rejectedRegression: false }
  }
  const normalizedVersion: ChapterVersionMeta = {
    contentVersion: version!.contentVersion,
    tocRevision: version!.tocRevision,
  }
  const reg = readVersionRegistry()
  const key = makeBookRegistryKey(sourceId, bookUrl)
  const existing = reg.books[key]

  if (existing) {
    if (chapterVersionsEqual(existing, normalizedVersion)) {
      return { state: existing, switched: false, rejectedRegression: false }
    }
    if (
      existing.contentVersion !== undefined &&
      normalizedVersion.contentVersion !== undefined &&
      normalizedVersion.contentVersion < existing.contentVersion
    ) {
      return { state: existing, switched: false, rejectedRegression: true }
    }
    if (
      existing.contentVersion !== undefined &&
      normalizedVersion.contentVersion !== undefined &&
      normalizedVersion.contentVersion === existing.contentVersion &&
      !options?.allowSameContentRevisionSwitch
    ) {
      return { state: existing, switched: false, rejectedRegression: true }
    }
  }

  const nextSeq = Math.max(reg.nextSeq, existing?.seq ?? 0) + 1
  const nextState: ActiveBookVersionState = {
    contentVersion: normalizedVersion.contentVersion,
    tocRevision: normalizedVersion.tocRevision,
    seq: nextSeq,
    // 首次登记（无历史版本）且当前书籍此前无旧版时仍允许做一次清理标记，避免残留早期未版本化数据；
    // 清理完成后写入 cleanedKey，后续同版本请求完全跳过扫描。
    cleanedKey: undefined,
    updatedAt: Date.now(),
  }
  const nextReg: StoredVersionRegistry = {
    nextSeq,
    books: {
      ...reg.books,
      [key]: nextState,
    },
  }
  writeVersionRegistry(nextReg)
  return { state: nextState, switched: true, rejectedRegression: false }
}

function markActiveBookVersionCleaned(sourceId: string, bookUrl: string, expectedSeq: number, cleanedKey: string): void {
  const reg = readVersionRegistry()
  const key = makeBookRegistryKey(sourceId, bookUrl)
  const current = reg.books[key]
  if (!current || current.seq !== expectedSeq) return
  if (current.cleanedKey === cleanedKey) return
  const nextReg: StoredVersionRegistry = {
    nextSeq: reg.nextSeq,
    books: {
      ...reg.books,
      [key]: { ...current, cleanedKey },
    },
  }
  writeVersionRegistry(nextReg)
}

let dbPromise: Promise<IDBDatabase> | null = null

function openDb(): Promise<IDBDatabase> {
  if (dbPromise) return dbPromise
  dbPromise = new Promise((resolve, reject) => {
    if (typeof indexedDB === 'undefined') {
      return reject(new Error('IndexedDB not supported in current environment'))
    }
    const request = indexedDB.open(DB_NAME, DB_VERSION)
    request.onupgradeneeded = () => {
      const db = request.result
      if (!db.objectStoreNames.contains(STORE_CHAPTERS)) {
        const store = db.createObjectStore(STORE_CHAPTERS, { keyPath: 'key' })
        store.createIndex('by_book', ['sourceId', 'bookUrl'], { unique: false })
        store.createIndex('by_cached_at', 'cachedAt', { unique: false })
      }
    }
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
  return dbPromise
}

function makeChapterKey(sourceId: string, bookUrl: string, chapterUrl: string): string {
  return `${sourceId}::${normalizeBookVersionUrl(bookUrl)}::${chapterUrl}`
}

function hasVersionMeta(meta?: ChapterVersionMeta): boolean {
  return Boolean(meta && (meta.contentVersion !== undefined || Boolean(meta.tocRevision)))
}

function recordMatchesVersion(record: OfflineChapterRecord, expected?: ChapterVersionMeta): boolean {
  if (!hasVersionMeta(expected)) return true
  if (expected?.contentVersion !== undefined && record.contentVersion !== expected.contentVersion) {
    return false
  }
  if (expected?.tocRevision && record.tocRevision !== expected.tocRevision) {
    return false
  }
  return true
}

/**
 * Saves a chapter to client-side IndexedDB offline pool (carrying optional contentVersion/tocRevision metadata).
 * When expectedSeq is supplied, re-verifies the active version registry before writing so late responses never pollute cache.
 */
export async function putOfflineChapter(
  sourceId: string,
  bookUrl: string,
  chapterUrl: string,
  title: string | null,
  content: string,
  versionOrLegacy?: ChapterVersionMeta | string,
  expectedSeq?: number,
): Promise<boolean> {
  const normBookUrl = normalizeBookVersionUrl(bookUrl)
  const version = versionOrLegacy && typeof versionOrLegacy === 'object' ? versionOrLegacy : undefined
  if (expectedSeq !== undefined && !isBookVersionCurrent(sourceId, normBookUrl, version, expectedSeq)) {
    return false
  }
  const db = await openDb()
  if (expectedSeq !== undefined && !isBookVersionCurrent(sourceId, normBookUrl, version, expectedSeq)) {
    return false
  }
  const key = makeChapterKey(sourceId, normBookUrl, chapterUrl)
  const byteSize = new Blob([content]).size
  const record: OfflineChapterRecord = {
    key,
    sourceId,
    bookUrl: normBookUrl,
    chapterUrl,
    title,
    content,
    contentVersion: version?.contentVersion,
    tocRevision: version?.tocRevision,
    cachedAt: Date.now(),
    byteSize,
  }

  return new Promise((resolve, reject) => {
    try {
      if (expectedSeq !== undefined && !isBookVersionCurrent(sourceId, normBookUrl, version, expectedSeq)) {
        resolve(false)
        return
      }
      const tx = db.transaction(STORE_CHAPTERS, 'readwrite')
      const store = tx.objectStore(STORE_CHAPTERS)
      const req = store.put(record)
      req.onsuccess = () => resolve(true)
      req.onerror = () => {
        if (req.error && req.error.name === 'QuotaExceededError' && isLruEvictEnabled()) {
          // Attempt automatic LRU eviction and retry once
          void evictLruOfflineBooks(byteSize * 10).then(() => {
            if (expectedSeq !== undefined && !isBookVersionCurrent(sourceId, normBookUrl, version, expectedSeq)) {
              resolve(false)
              return
            }
            const retryTx = db.transaction(STORE_CHAPTERS, 'readwrite')
            const retryReq = retryTx.objectStore(STORE_CHAPTERS).put(record)
            retryReq.onsuccess = () => resolve(true)
            retryReq.onerror = () => reject(retryReq.error)
          }).catch(reject)
        } else {
          reject(req.error)
        }
      }
    } catch (err) {
      reject(err)
    }
  })
}

/**
 * Retrieves a chapter from client-side IndexedDB offline pool.
 * When expectedVersion is supplied, returns null if cached version/tocRevision does not match.
 */
export async function getOfflineChapter(
  sourceId: string,
  bookUrl: string,
  chapterUrl: string,
  expectedVersion?: ChapterVersionMeta
): Promise<{ title: string | null; content: string; contentVersion?: number; tocRevision?: string } | null> {
  const db = await openDb()
  const normBookUrl = normalizeBookVersionUrl(bookUrl)
  const key = makeChapterKey(sourceId, normBookUrl, chapterUrl)

  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE_CHAPTERS, 'readonly')
      const store = tx.objectStore(STORE_CHAPTERS)
      const req = store.get(key)
      req.onsuccess = () => {
        const record = req.result as OfflineChapterRecord | undefined
        if (record && record.content && recordMatchesVersion(record, expectedVersion)) {
          resolve({
            title: record.title,
            content: record.content,
            contentVersion: record.contentVersion,
            tocRevision: record.tocRevision,
          })
        } else {
          resolve(null)
        }
      }
      req.onerror = () => reject(req.error)
    } catch (err) {
      reject(err)
    }
  })
}

/**
 * Returns a Set of cached chapterUrls for a specific book in client IndexedDB
 */
export async function getOfflineChaptersSet(
  sourceId: string,
  bookUrl: string,
  expectedVersion?: ChapterVersionMeta
): Promise<Set<string>> {
  const db = await openDb()
  const normBookUrl = normalizeBookVersionUrl(bookUrl)

  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE_CHAPTERS, 'readonly')
      const store = tx.objectStore(STORE_CHAPTERS)
      const index = store.index('by_book')
      const range = IDBKeyRange.only([sourceId, normBookUrl])
      const req = index.openCursor(range)
      const result = new Set<string>()

      req.onsuccess = () => {
        const cursor = req.result
        if (cursor) {
          const record = cursor.value as OfflineChapterRecord
          if (record && record.chapterUrl && recordMatchesVersion(record, expectedVersion)) {
            result.add(record.chapterUrl)
          }
          cursor.continue()
        } else {
          resolve(result)
        }
      }
      req.onerror = () => reject(req.error)
    } catch (err) {
      reject(err)
    }
  })
}

/**
 * Removes cached chapters of a book whose stored contentVersion/tocRevision does not match the active version.
 * - Guarded by monotonic `seq` so late cleaners never wipe a newer version;
 * - Skips IndexedDB cursor scan completely when the current version has already been cleaned (`cleanedKey` matches).
 */
export async function invalidateOfflineBookIfVersionChanged(
  sourceId: string,
  bookUrl: string,
  activeVersion?: ChapterVersionMeta,
  expectedSeq?: number,
): Promise<number> {
  if (!hasVersionMeta(activeVersion)) return 0
  const normBookUrl = normalizeBookVersionUrl(bookUrl)
  const vKey = versionMetaKey(activeVersion)

  let active = getActiveBookVersion(sourceId, normBookUrl)
  if (!active) {
    active = setActiveBookVersion(sourceId, normBookUrl, activeVersion, { allowSameContentRevisionSwitch: true }).state
  } else if (!chapterVersionsEqual(active, activeVersion)) {
    // 严禁旧版本触发清库；只有非倒退的显式切换才能推进
    if (expectedSeq !== undefined && active.seq !== expectedSeq) {
      return 0
    }
    const res = setActiveBookVersion(sourceId, normBookUrl, activeVersion, {
      allowSameContentRevisionSwitch: expectedSeq === undefined,
    })
    if (res.rejectedRegression) return 0
    active = res.state
  }

  if (!active) return 0
  const targetSeq = expectedSeq ?? active.seq
  if (active.seq !== targetSeq || !chapterVersionsEqual(active, activeVersion)) {
    return 0
  }
  // 本版本已经清理过且版本未切换：零游标扫描直接返回
  if (active.cleanedKey === vKey) {
    return 0
  }

  const db = await openDb()
  if (!isBookVersionCurrent(sourceId, normBookUrl, activeVersion, targetSeq)) {
    return 0
  }
  invalidationScanCount++

  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE_CHAPTERS, 'readwrite')
      const store = tx.objectStore(STORE_CHAPTERS)
      const index = store.index('by_book')
      const range = IDBKeyRange.only([sourceId, normBookUrl])
      const req = index.openCursor(range)
      const staleKeys: IDBValidKey[] = []

      req.onsuccess = () => {
        const cursor = req.result
        if (cursor) {
          invalidationCursorSteps++
          const record = cursor.value as OfflineChapterRecord
          if (record && !recordMatchesVersion(record, activeVersion)) {
            staleKeys.push(cursor.primaryKey ?? record.key)
          }
          cursor.continue()
        } else {
          // 真正删除前复核序号：若期间已切到更高序号，绝不删除任何记录
          if (!isBookVersionCurrent(sourceId, normBookUrl, activeVersion, targetSeq)) {
            resolve(0)
            return
          }
          for (const key of staleKeys) {
            store.delete(key)
          }
          markActiveBookVersionCleaned(sourceId, normBookUrl, targetSeq, vKey)
          resolve(staleKeys.length)
        }
      }
      req.onerror = () => reject(req.error)
    } catch (err) {
      reject(err)
    }
  })
}

/**
 * Calculates storage stats across all offline books
 */
export async function getOfflineStorageStats(): Promise<OfflineStorageStats> {
  const db = await openDb()

  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE_CHAPTERS, 'readonly')
      const store = tx.objectStore(STORE_CHAPTERS)
      const req = store.openCursor()
      const bookMap = new Map<string, OfflineBookStat>()
      let totalChapters = 0
      let totalBytes = 0

      req.onsuccess = () => {
        const cursor = req.result
        if (cursor) {
          const record = cursor.value as OfflineChapterRecord
          const bookKey = `${record.sourceId}::${record.bookUrl}`
          const stat = bookMap.get(bookKey) || {
            sourceId: record.sourceId,
            bookUrl: record.bookUrl,
            chapterCount: 0,
            totalBytes: 0,
          }
          stat.chapterCount += 1
          const bytes = record.byteSize || (record.content?.length || 0) * 2
          stat.totalBytes += bytes
          bookMap.set(bookKey, stat)

          totalChapters += 1
          totalBytes += bytes
          cursor.continue()
        } else {
          resolve({
            books: Array.from(bookMap.values()),
            totalChapters,
            totalBytes,
          })
        }
      }
      req.onerror = () => reject(req.error)
    } catch (err) {
      reject(err)
    }
  })
}

/**
 * Clears offline chapters for a specific book
 */
export async function clearOfflineBook(sourceId: string, bookUrl: string): Promise<number> {
  const normBookUrl = normalizeBookVersionUrl(bookUrl)
  // 漫画的清单快照也要一起清：否则用户点了"清除本机缓存"，漫画那边还留着元数据，
  // 表现为「清不干净」（而且要等下一个人来问为什么）。SW 里的图片字节由 SW 自己的配额策略负责。
  void clearMangaManifests(sourceId, bookUrl)
  if (normBookUrl !== bookUrl) void clearMangaManifests(sourceId, normBookUrl)
  const db = await openDb()

  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE_CHAPTERS, 'readwrite')
      const store = tx.objectStore(STORE_CHAPTERS)
      const index = store.index('by_book')
      const range = IDBKeyRange.only([sourceId, normBookUrl])
      const req = index.openKeyCursor(range)
      const keysToDelete: IDBValidKey[] = []

      req.onsuccess = () => {
        const cursor = req.result
        if (cursor) {
          keysToDelete.push(cursor.primaryKey)
          cursor.continue()
        } else {
          for (const key of keysToDelete) {
            store.delete(key)
          }
          resolve(keysToDelete.length)
        }
      }
      req.onerror = () => reject(req.error)
    } catch (err) {
      reject(err)
    }
  })
}

/**
 * Clears all offline chapters
 */
export async function clearAllOffline(): Promise<void> {
  // 同 clearOfflineBook：本机"全部清空"必须把漫画清单快照一起带走
  void clearMangaManifests()
  const db = await openDb()

  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE_CHAPTERS, 'readwrite')
      const store = tx.objectStore(STORE_CHAPTERS)
      const req = store.clear()
      req.onsuccess = () => resolve()
      req.onerror = () => reject(req.error)
    } catch (err) {
      reject(err)
    }
  })
}

/**
 * Automatic LRU Eviction: Removes oldest cached books when storage is tight
 */
export async function evictLruOfflineBooks(targetBytesToFree = 10 * 1024 * 1024): Promise<number> {
  const stats = await getOfflineStorageStats()
  if (stats.books.length <= 1) return 0

  let freed = 0
  for (const book of stats.books) {
    if (freed >= targetBytesToFree) break
    const count = await clearOfflineBook(book.sourceId, book.bookUrl)
    if (count > 0) {
      freed += book.totalBytes
    }
  }
  return freed
}

export function isLruEvictEnabled(): boolean {
  try {
    return localStorage.getItem(LRU_EVICT_KEY) === 'true'
  } catch {
    return false
  }
}

export function setLruEvictEnabled(enabled: boolean): void {
  try {
    localStorage.setItem(LRU_EVICT_KEY, enabled ? 'true' : 'false')
  } catch {
    // ignore
  }
}

/**
 * Bookshelf Snapshot for instant offline display
 */
export function saveShelfSnapshot(items: any[]): void {
  try {
    localStorage.setItem(SNAPSHOT_SHELF_KEY, JSON.stringify({
      items,
      updatedAt: Date.now(),
    }))
  } catch {
    // ignore
  }
}

export function getShelfSnapshot(): any[] | null {
  try {
    const raw = localStorage.getItem(SNAPSHOT_SHELF_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw)
    return Array.isArray(parsed?.items) ? parsed.items : null
  } catch {
    return null
  }
}

/**
 * Offline Reading Progress Queue
 */
export interface OfflineProgressItem {
  opId?: string
  accountScope?: string | null
  sourceId: string
  bookUrl: string
  chapterUrl: string
  chapterIndex: number
  scrollPosition: number
  updatedAt: number
  chapterTitle?: string
  positionMs?: number | null
  bookKind?: string
  episodeId?: string | null
  completed?: boolean | null
  durationMs?: number | null
  baseRevision?: number | null
  resetRevision?: number | null
  forceOverwrite?: boolean
  retryCount?: number
  conflictPaused?: boolean
}

export interface OfflineProgressServerVideoState {
  currentRevision: number
  resetRevision: number
  latestProgress?: {
    chapterUrl: string
    chapterIndex: number
    chapterTitle?: string
    scrollPosition: number
    positionMs?: number | null
    episodeId?: string | null
    completed?: boolean | null
    updatedAt: number
  } | null
}

export interface FlushOfflineProgressOptions {
  /** 当前已登录账号标识；传 null 表示未登录（暂停补传），传 string 时跳过不属于该账号的记录。 */
  accountScope?: string | null
  /** 单条待同步记录的自动重试上限（默认 5 次，避免 5xx/429 无限循环）。 */
  maxRetries?: number
  /** 仅补传指定作品（默认补传队列中全部符合条件的记录）。 */
  onlyBook?: { sourceId: string; bookUrl: string }
  /** 无版本号的旧版视频条目在补传前先核对服务端状态，有歧义时禁止静默覆盖。 */
  inspectServerVideoState?: (sourceId: string, bookUrl: string) => Promise<OfflineProgressServerVideoState | null>
  onSynced?: (item: OfflineProgressItem, response: unknown) => void
  onConflict?: (item: OfflineProgressItem, errorOrInfo: unknown) => void
  onResetRejected?: (item: OfflineProgressItem, serverResponse: unknown) => void
}

let offlineProgressOpSeq = 0
const serializedProgressChains = new Map<string, Promise<unknown>>()

function nextOfflineProgressOpId(): string {
  offlineProgressOpSeq += 1
  return `op-${Date.now()}-${offlineProgressOpSeq}-${Math.random().toString(36).slice(2, 7)}`
}

export function progressSerializationKey(
  sourceId: string,
  bookUrl: string,
  accountScope?: string | null,
): string {
  return `${accountScope ?? 'default'}\u0000${sourceId}\u0000${bookUrl}`
}

/**
 * 同一（账号 + 来源 + 作品）单飞串行调度：
 * 保证在线保存、全局 online 恢复、播放器补传不会并发交错提交同一作品。
 */
export async function runSerializedProgressOp<T>(
  key: string,
  task: () => Promise<T>,
): Promise<T> {
  const prev = serializedProgressChains.get(key) ?? Promise.resolve()
  const next = prev.catch(() => undefined).then(() => task())
  const marker = next.then(() => undefined, () => undefined)
  serializedProgressChains.set(key, marker)
  try {
    return await next
  } finally {
    if (serializedProgressChains.get(key) === marker) {
      serializedProgressChains.delete(key)
    }
  }
}

export function getOfflineProgressQueue(): OfflineProgressItem[] {
  try {
    const raw = localStorage.getItem(OFFLINE_PROGRESS_QUEUE_KEY)
    if (!raw) return []
    const parsed = JSON.parse(raw)
    return Array.isArray(parsed) ? (parsed as OfflineProgressItem[]) : []
  } catch {
    return []
  }
}

function writeOfflineProgressQueue(queue: OfflineProgressItem[]): void {
  try {
    if (queue.length > 0) {
      localStorage.setItem(OFFLINE_PROGRESS_QUEUE_KEY, JSON.stringify(queue))
    } else {
      localStorage.removeItem(OFFLINE_PROGRESS_QUEUE_KEY)
    }
  } catch {
    // ignore storage quota errors
  }
}

function sameOfflineBookEntry(
  a: Pick<OfflineProgressItem, 'sourceId' | 'bookUrl' | 'accountScope'>,
  b: Pick<OfflineProgressItem, 'sourceId' | 'bookUrl' | 'accountScope'>,
): boolean {
  if (a.sourceId !== b.sourceId || a.bookUrl !== b.bookUrl) return false
  if (a.accountScope && b.accountScope && a.accountScope !== b.accountScope) return false
  return true
}

export function enqueueOfflineProgress(progress: OfflineProgressItem): OfflineProgressItem {
  const normalized: OfflineProgressItem = {
    ...progress,
    opId: progress.opId || nextOfflineProgressOpId(),
    retryCount: progress.retryCount ?? 0,
    conflictPaused: Boolean(progress.conflictPaused),
  }
  try {
    const queue = getOfflineProgressQueue()
    const filtered = queue.filter((item) => !sameOfflineBookEntry(item, normalized))
    filtered.push(normalized)
    writeOfflineProgressQueue(filtered)
  } catch {
    // ignore
  }
  return normalized
}

export function removeOfflineProgress(
  sourceId: string,
  bookUrl: string,
  options?: { expectedOpId?: string; accountScope?: string | null },
): void {
  try {
    const queue = getOfflineProgressQueue()
    if (!queue.length) return
    const filtered = queue.filter((item) => {
      if (item.sourceId !== sourceId || item.bookUrl !== bookUrl) return true
      if (options?.accountScope && item.accountScope && item.accountScope !== options.accountScope) {
        return true
      }
      if (options?.expectedOpId !== undefined) {
        // 仅删除已确认的那一条操作，绝不误删等待期间新入队的更新
        return item.opId !== options.expectedOpId
      }
      return false
    })
    writeOfflineProgressQueue(filtered)
  } catch {
    // ignore
  }
}

export function updateOfflineProgressItem(
  sourceId: string,
  bookUrl: string,
  expectedOpId: string,
  patch: Partial<Pick<OfflineProgressItem, 'retryCount' | 'conflictPaused'>>,
): void {
  try {
    const queue = getOfflineProgressQueue()
    let changed = false
    const updated = queue.map((item) => {
      if (item.sourceId === sourceId && item.bookUrl === bookUrl && item.opId === expectedOpId) {
        changed = true
        return { ...item, ...patch }
      }
      return item
    })
    if (changed) {
      writeOfflineProgressQueue(updated)
    }
  } catch {
    // ignore
  }
}

export async function flushOfflineProgress(
  sendProgressApi: (item: OfflineProgressItem) => Promise<any>,
  options?: FlushOfflineProgressOptions,
): Promise<number> {
  try {
    if (options && 'accountScope' in options && options.accountScope === null) {
      return 0
    }
    const snapshot = getOfflineProgressQueue()
    if (!snapshot.length) return 0

    const maxRetries = options?.maxRetries ?? 5
    let flushedCount = 0

    for (const entry of snapshot) {
      if (
        options?.onlyBook &&
        (entry.sourceId !== options.onlyBook.sourceId || entry.bookUrl !== options.onlyBook.bookUrl)
      ) {
        continue
      }
      if (options?.accountScope && entry.accountScope && entry.accountScope !== options.accountScope) {
        continue
      }
      const key = progressSerializationKey(entry.sourceId, entry.bookUrl, entry.accountScope ?? options?.accountScope)
      await runSerializedProgressOp(key, async () => {
        // 每次在串行锁内重读最新队列，防止旧快照覆盖等待期间的新条目
        const latestQueue = getOfflineProgressQueue()
        const latest = latestQueue.find((q) => sameOfflineBookEntry(q, entry))
        if (!latest) return
        if (options?.accountScope && latest.accountScope && latest.accountScope !== options.accountScope) {
          return
        }
        if (latest.conflictPaused) return
        const currentRetries = latest.retryCount ?? 0
        if (currentRetries >= maxRetries) return

        // 兜底给早年未带 opId 的历史缓存条目补一个稳定标识
        let activeOpId = latest.opId
        if (!activeOpId) {
          const reEnqueued = enqueueOfflineProgress(latest)
          activeOpId = reEnqueued.opId!
        }

        // 旧版无版本号视频条目：先核对服务端状态，有歧义时禁止静默覆盖
        const isLegacyUnversionedVideo =
          latest.bookKind === 'video' &&
          latest.baseRevision == null &&
          latest.resetRevision == null
        if (isLegacyUnversionedVideo && options?.inspectServerVideoState) {
          let serverState: OfflineProgressServerVideoState | null = null
          try {
            serverState = await options.inspectServerVideoState(latest.sourceId, latest.bookUrl)
          } catch {
            // 服务端不可达，保留原条目等待下次上线
            updateOfflineProgressItem(latest.sourceId, latest.bookUrl, activeOpId, {
              retryCount: currentRetries + 1,
            })
            return
          }
          if (serverState) {
            const serverLatest = serverState.latestProgress ?? null
            if (serverState.resetRevision > 0 && (!serverLatest || serverLatest.updatedAt >= latest.updatedAt)) {
              removeOfflineProgress(latest.sourceId, latest.bookUrl, {
                expectedOpId: activeOpId,
                accountScope: latest.accountScope,
              })
              options.onResetRejected?.(latest, serverLatest)
              return
            }
            if (serverState.currentRevision > 0 && serverLatest) {
              const sameEpisode =
                (serverLatest.episodeId ?? '') === (latest.episodeId ?? '') &&
                serverLatest.chapterUrl === latest.chapterUrl
              const samePos = (serverLatest.positionMs ?? 0) === (latest.positionMs ?? 0)
              if (sameEpisode && samePos && serverLatest.updatedAt >= latest.updatedAt) {
                removeOfflineProgress(latest.sourceId, latest.bookUrl, {
                  expectedOpId: activeOpId,
                  accountScope: latest.accountScope,
                })
                options.onSynced?.(latest, serverLatest)
                return
              }
              // 服务端已推进或处于另一集/位置：存在歧义，停止自动覆盖并交由冲突处理
              updateOfflineProgressItem(latest.sourceId, latest.bookUrl, activeOpId, {
                conflictPaused: true,
              })
              options.onConflict?.(latest, {
                status: 409,
                code: 'progress_conflict',
                conflict: {
                  serverRevision: serverState.currentRevision,
                  resetRevision: serverState.resetRevision,
                  serverProgress: serverLatest,
                },
              })
              return
            }
          }
        }

        // 离线补传复用原始完整不可变字段，绝不自动启用 forceOverwrite
        const outbound: OfflineProgressItem = {
          ...latest,
          opId: activeOpId,
          forceOverwrite: false,
        }

        try {
          const res = await sendProgressApi(outbound)
          // 仅删除本次已确认的 opId，绝不删除等待期间新入队的更新
          removeOfflineProgress(latest.sourceId, latest.bookUrl, {
            expectedOpId: activeOpId,
            accountScope: latest.accountScope,
          })
          if (res && typeof res === 'object' && (res as { resetRejected?: boolean }).resetRejected === true) {
            options?.onResetRejected?.(latest, res)
          } else {
            flushedCount += 1
            options?.onSynced?.(latest, res)
          }
        } catch (err) {
          const status = err && typeof err === 'object' ? (err as { status?: number }).status : undefined
          if (status === 409) {
            // 跨设备冲突：停止自动重试，交由冲突处理
            updateOfflineProgressItem(latest.sourceId, latest.bookUrl, activeOpId, {
              conflictPaused: true,
            })
            options?.onConflict?.(latest, err)
            return
          }
          if (status === 401 || status === 403) {
            // 鉴权失效：保留原条目不动，等待重新登录确认账号后再补传
            return
          }
          if (status === 400 || status === 404 || status === 422) {
            // 永久无效载荷：丢弃本条避免阻塞队列
            removeOfflineProgress(latest.sourceId, latest.bookUrl, {
              expectedOpId: activeOpId,
              accountScope: latest.accountScope,
            })
            return
          }
          // 网络错误 / 5xx / 429：保留原始条目（含原始 updatedAt/durationMs/版本号），有限递增重试次数
          updateOfflineProgressItem(latest.sourceId, latest.bookUrl, activeOpId, {
            retryCount: currentRetries + 1,
          })
        }
      })
    }

    return flushedCount
  } catch {
    return 0
  }
}

/**
 * 4-concurrency sliding window offline chapter downloader
 */
export async function downloadChaptersToOffline(
  sourceId: string,
  bookUrl: string,
  chapters: Array<{ index: number; title: string; url: string; contentVersion?: number; tocRevision?: string }>,
  fetchChapterContent: (chapterUrl: string) => Promise<{ title?: string | null; content: string; contentVersion?: number; tocRevision?: string; versionMismatch?: boolean }>,
  onProgress?: (completed: number, total: number) => void,
  signal?: AbortSignal
): Promise<{ successful: number; failed: number }> {
  const normBookUrl = normalizeBookVersionUrl(bookUrl)
  const firstVer: ChapterVersionMeta | undefined = chapters[0] && (chapters[0].contentVersion !== undefined || chapters[0].tocRevision)
    ? { contentVersion: chapters[0].contentVersion, tocRevision: chapters[0].tocRevision }
    : undefined
  let activeSeq: number | undefined
  if (firstVer) {
    const reg = setActiveBookVersion(sourceId, normBookUrl, firstVer, { allowSameContentRevisionSwitch: true })
    activeSeq = reg.state?.seq
    if (!reg.rejectedRegression && reg.state) {
      await invalidateOfflineBookIfVersionChanged(sourceId, normBookUrl, firstVer, reg.state.seq).catch(() => 0)
    }
  }
  const existingSet = await getOfflineChaptersSet(sourceId, normBookUrl, firstVer)
  const remaining = chapters.filter((c) => !existingSet.has(c.url))
  const total = remaining.length

  if (total === 0) {
    onProgress?.(chapters.length, chapters.length)
    return { successful: 0, failed: 0 }
  }

  const CONCURRENCY = 4
  let completed = 0
  let successful = 0
  let failed = 0
  let currentIndex = 0

  const runWorker = async (): Promise<void> => {
    while (currentIndex < remaining.length) {
      if (signal?.aborted) break
      const item = remaining[currentIndex++]
      if (!item) break

      try {
        const result = await fetchChapterContent(item.url)
        if (signal?.aborted) break
        if (result && result.content && !result.versionMismatch) {
          const ver: ChapterVersionMeta | undefined =
            (result.contentVersion ?? item.contentVersion) !== undefined || (result.tocRevision ?? item.tocRevision)
              ? {
                  contentVersion: result.contentVersion ?? item.contentVersion,
                  tocRevision: result.tocRevision ?? item.tocRevision,
                }
              : undefined
          const wrote = await putOfflineChapter(sourceId, normBookUrl, item.url, result.title || item.title, result.content, ver, activeSeq)
          if (wrote) successful++
          else failed++
        } else {
          failed++
        }
      } catch (err) {
        if (signal?.aborted) break
        failed++
      } finally {
        completed++
        onProgress?.(existingSet.size + completed, chapters.length)
      }
    }
  }

  const workers = Array.from({ length: Math.min(CONCURRENCY, remaining.length) }, () => runWorker())
  await Promise.all(workers)

  return { successful, failed }
}
