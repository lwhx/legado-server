import { ApiHttpError, type Chapter, type ReadingProgress, type VideoProgressConflictInfo } from './api'

/** 播放中周期落库间隔（10 秒，与开发说明书 §05 保持一致）。 */
export const VIDEO_PROGRESS_SAVE_INTERVAL_MS = 10_000
/** 认为“接近片尾 / 有续播提示意义”的最小断点（3 秒）。 */
export const VIDEO_RESUME_MIN_MS = 3_000
/** 认为“接近播完”的尾部剩余阈值（5 秒内不再提示从断点续播）。 */
export const VIDEO_NEAR_END_MARGIN_MS = 5_000
/** 超过该集数启用分段选集标签（默认每 50 集一段）。 */
export const VIDEO_EPISODE_SEGMENT_THRESHOLD = 60
export const VIDEO_EPISODE_SEGMENT_SIZE = 50

const RATE_STORAGE_KEY = 'legado_video_playback_rate_v1'
const AUTO_NEXT_STORAGE_KEY = 'legado_video_auto_next_v1'
const PORTRAIT_SWIPE_STORAGE_KEY = 'legado_video_portrait_swipe_v1'
const NEXT_PREFETCH_STORAGE_KEY = 'legado_video_next_prefetch_v1'
export const VIDEO_RATE_PRESETS = [0.5, 0.75, 1, 1.25, 1.5, 2, 3] as const

export function loadVideoPlaybackRate(): number {
  try {
    if (typeof localStorage === 'undefined') return 1
    const raw = localStorage.getItem(RATE_STORAGE_KEY)
    const parsed = raw ? Number(raw) : 1
    if (VIDEO_RATE_PRESETS.includes(parsed as (typeof VIDEO_RATE_PRESETS)[number])) {
      return parsed
    }
  } catch {
    // ignore storage failures
  }
  return 1
}

export function saveVideoPlaybackRate(rate: number): void {
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(RATE_STORAGE_KEY, String(rate))
    }
  } catch {
    // ignore
  }
}

export function loadVideoAutoNext(): boolean {
  try {
    if (typeof localStorage === 'undefined') return true
    const raw = localStorage.getItem(AUTO_NEXT_STORAGE_KEY)
    if (raw === 'false') return false
    if (raw === 'true') return true
  } catch {
    // ignore
  }
  return true
}

export function saveVideoAutoNext(enabled: boolean): void {
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(AUTO_NEXT_STORAGE_KEY, enabled ? 'true' : 'false')
    }
  } catch {
    // ignore
  }
}

export type PortraitSwipePreference = 'auto' | 'on' | 'off'

export function loadVideoPortraitSwipePref(): PortraitSwipePreference {
  try {
    if (typeof localStorage === 'undefined') return 'auto'
    const raw = localStorage.getItem(PORTRAIT_SWIPE_STORAGE_KEY)
    if (raw === 'on' || raw === 'off' || raw === 'auto') return raw
  } catch {
    // ignore
  }
  return 'auto'
}

export function saveVideoPortraitSwipePref(pref: PortraitSwipePreference): void {
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(PORTRAIT_SWIPE_STORAGE_KEY, pref)
    }
  } catch {
    // ignore
  }
}

/** 第 3 阶段受控下一集预解析偏好（默认关闭以节省移动流量，§5.3）。 */
export function loadVideoNextPrefetch(): boolean {
  try {
    if (typeof localStorage === 'undefined') return false
    return localStorage.getItem(NEXT_PREFETCH_STORAGE_KEY) === 'true'
  } catch {
    // ignore
  }
  return false
}

export function saveVideoNextPrefetch(enabled: boolean): void {
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(NEXT_PREFETCH_STORAGE_KEY, enabled ? 'true' : 'false')
    }
  } catch {
    // ignore
  }
}

function decodeBase64Utf8(b64: string): string | null {
  try {
    const clean = b64.trim().replace(/\s+/g, '')
    if (!clean) return null
    if (typeof atob === 'function') {
      const bin = atob(clean)
      const bytes = new Uint8Array(bin.length)
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
      return new TextDecoder('utf-8').decode(bytes)
    }
    if (typeof Buffer !== 'undefined') {
      return Buffer.from(clean, 'base64').toString('utf8')
    }
  } catch {
    return null
  }
  return null
}

/**
 * 提取稳定单集标识（与服务端 `VideoEpisodeIdentity.extractEpisodeId` 对齐）：
 * 1. `data:;base64,<JSON>` 载荷中的 `item_id` / `episode_id` / `chapter_id` / `id`；
 * 2. 常见查询参数中的 `item_id` / `episode_id` / `vid`；
 * 3. 回退到归一化后的完整 `chapterUrl`。
 */
export function extractEpisodeId(chapterUrl?: string | null): string {
  const raw = (chapterUrl ?? '').trim()
  if (!raw) return ''
  if (raw.startsWith('data:')) {
    const marker = 'base64,'
    const pos = raw.indexOf(marker)
    if (pos >= 0) {
      let b64 = raw.slice(pos + marker.length)
      const optIdx = b64.indexOf(',{')
      if (optIdx >= 0) b64 = b64.slice(0, optIdx)
      const decoded = decodeBase64Utf8(b64)
      if (decoded) {
        try {
          const obj = JSON.parse(decoded) as Record<string, unknown>
          for (const key of ['item_id', 'episode_id', 'chapter_id', 'vid', 'id']) {
            const val = obj[key]
            if (typeof val === 'string' && val.trim()) return val.trim()
            if (typeof val === 'number' && Number.isFinite(val)) return String(val)
          }
        } catch {
          // ignore non-json payload
        }
      }
    }
  }
  try {
    const parsed = new URL(raw)
    for (const key of ['item_id', 'episode_id', 'vid', 'ep']) {
      const val = parsed.searchParams.get(key)
      if (val && val.trim()) return val.trim()
    }
  } catch {
    // not a standard http(s) URL
  }
  return raw
}

export function isVolumeChapter(chapter?: Chapter | null): boolean {
  if (!chapter) return true
  if (chapter.isVolume === true) return true
  return !chapter.url || !chapter.url.trim()
}

export function findPlayableIndices(chapters: Chapter[]): number[] {
  const out: number[] = []
  for (let i = 0; i < chapters.length; i++) {
    if (!isVolumeChapter(chapters[i])) out.push(i)
  }
  return out
}

export function findFirstPlayableIndex(chapters: Chapter[], preferredIndex = 0): number {
  if (chapters.length === 0) return -1
  const clamped = Math.max(0, Math.min(preferredIndex, chapters.length - 1))
  if (!isVolumeChapter(chapters[clamped])) return clamped
  for (let i = clamped + 1; i < chapters.length; i++) {
    if (!isVolumeChapter(chapters[i])) return i
  }
  for (let i = clamped - 1; i >= 0; i--) {
    if (!isVolumeChapter(chapters[i])) return i
  }
  return -1
}

export function findNextPlayableIndex(
  chapters: Chapter[],
  fromIndex: number,
  direction: 1 | -1,
): number | null {
  let cursor = fromIndex + direction
  while (cursor >= 0 && cursor < chapters.length) {
    if (!isVolumeChapter(chapters[cursor])) return cursor
    cursor += direction
  }
  return null
}

function normalizeTitle(title?: string | null): string {
  return (title ?? '').replace(/\s+/g, '').trim().toLowerCase()
}

export type EpisodeMatchResult =
  | {
      kind: 'matched'
      index: number
      chapter: Chapter
      resumePositionMs: number
      completed: boolean
      reordered: boolean
    }
  | {
      kind: 'removed'
      previousTitle?: string
      previousIndex: number
    }
  | { kind: 'none' }

/**
 * 目录变更/重排后稳定匹配历史观看进度（A10 核心逻辑）：
 * 优先 `episodeId` → `chapterUrl` → 归一化标题匹配；
 * 若原剧集已明确下架，返回 `removed` 且绝不把旧秒数套到同下标的其他集上。
 */
export function matchProgressEpisode(
  chapters: Chapter[],
  progress?: ReadingProgress | null,
): EpisodeMatchResult {
  if (!progress || chapters.length === 0) return { kind: 'none' }
  const targetEpId = (progress.episodeId?.trim() || extractEpisodeId(progress.chapterUrl)).trim()
  const targetUrl = (progress.chapterUrl ?? '').trim()
  const targetTitle = normalizeTitle(progress.chapterTitle)
  const resumePositionMs = sanitizePositionMs(progress.positionMs)
  const completed = Boolean(progress.completed || (progress.scrollPosition ?? 0) >= 0.999)

  // 1. 稳定 episodeId 优先
  if (targetEpId) {
    const idx = chapters.findIndex(ch => !isVolumeChapter(ch) && extractEpisodeId(ch.url) === targetEpId)
    if (idx >= 0) {
      return {
        kind: 'matched',
        index: idx,
        chapter: chapters[idx],
        resumePositionMs,
        completed,
        reordered: idx !== progress.chapterIndex,
      }
    }
  }

  // 2. chapterUrl 精确匹配
  if (targetUrl) {
    const idx = chapters.findIndex(ch => !isVolumeChapter(ch) && ch.url === targetUrl)
    if (idx >= 0) {
      return {
        kind: 'matched',
        index: idx,
        chapter: chapters[idx],
        resumePositionMs,
        completed,
        reordered: idx !== progress.chapterIndex,
      }
    }
  }

  // 3. 归一化标题匹配（唯一命中，或取距原序号最近的命中）
  if (targetTitle) {
    const titleMatches: number[] = []
    chapters.forEach((ch, idx) => {
      if (!isVolumeChapter(ch) && normalizeTitle(ch.title) === targetTitle) {
        titleMatches.push(idx)
      }
    })
    if (titleMatches.length > 0) {
      titleMatches.sort((a, b) => Math.abs(a - progress.chapterIndex) - Math.abs(b - progress.chapterIndex))
      const idx = titleMatches[0]
      return {
        kind: 'matched',
        index: idx,
        chapter: chapters[idx],
        resumePositionMs,
        completed,
        reordered: idx !== progress.chapterIndex,
      }
    }
  }

  // 4. 若历史记录带明确的剧集身份（episodeId / chapterUrl / chapterTitle）却找不到对应项 → 判定已下架/变更
  if (targetEpId || targetUrl || targetTitle) {
    return {
      kind: 'removed',
      previousTitle: progress.chapterTitle ?? undefined,
      previousIndex: progress.chapterIndex,
    }
  }

  // 5. 纯老式下标进度兜底
  const idx = progress.chapterIndex
  if (idx >= 0 && idx < chapters.length && !isVolumeChapter(chapters[idx])) {
    return {
      kind: 'matched',
      index: idx,
      chapter: chapters[idx],
      resumePositionMs,
      completed,
      reordered: false,
    }
  }
  return { kind: 'removed', previousIndex: progress.chapterIndex }
}

export function sanitizePositionMs(positionMs?: number | null, durationMs?: number | null): number {
  if (typeof positionMs !== 'number' || !Number.isFinite(positionMs) || positionMs <= 0) return 0
  const floored = Math.floor(positionMs)
  if (typeof durationMs === 'number' && Number.isFinite(durationMs) && durationMs > 0) {
    return Math.min(floored, Math.floor(durationMs))
  }
  return floored
}

/**
 * 计算写库的 `scrollPosition`（0..1）：
 * - 仅在自然播完 `completed === true` 时写 `1.0`；
 * - 播放/暂停中途封顶 `0.99`，绝不把未播完误标为已完成。
 */
export function computeScrollRatio(
  positionMs: number,
  durationMs: number | null | undefined,
  completed: boolean,
): number {
  if (completed) return 1.0
  const safePos = sanitizePositionMs(positionMs, durationMs)
  if (typeof durationMs !== 'number' || !Number.isFinite(durationMs) || durationMs <= 0) {
    return 0
  }
  const ratio = safePos / durationMs
  return Math.max(0, Math.min(0.99, Number(ratio.toFixed(4))))
}

export function shouldOfferResumePrompt(
  positionMs: number,
  durationMs?: number | null,
  completed?: boolean,
): boolean {
  if (completed) return false
  if (positionMs < VIDEO_RESUME_MIN_MS) return false
  if (typeof durationMs === 'number' && Number.isFinite(durationMs) && durationMs > VIDEO_NEAR_END_MARGIN_MS * 2) {
    if (durationMs - positionMs <= VIDEO_NEAR_END_MARGIN_MS) return false
  }
  return true
}

export function formatVideoTime(ms?: number | null): string {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms <= 0) return '00:00'
  const totalSec = Math.floor(ms / 1000)
  const hours = Math.floor(totalSec / 3600)
  const minutes = Math.floor((totalSec % 3600) / 60)
  const seconds = totalSec % 60
  const pad = (n: number) => String(n).padStart(2, '0')
  return hours > 0 ? `${hours}:${pad(minutes)}:${pad(seconds)}` : `${pad(minutes)}:${pad(seconds)}`
}

export interface EpisodeSegment {
  index: number
  start: number
  end: number
  label: string
}

export function buildEpisodeSegments(
  totalCount: number,
  segmentSize = VIDEO_EPISODE_SEGMENT_SIZE,
): EpisodeSegment[] {
  if (totalCount <= 0 || segmentSize <= 0) return []
  const segments: EpisodeSegment[] = []
  for (let start = 0; start < totalCount; start += segmentSize) {
    const end = Math.min(totalCount - 1, start + segmentSize - 1)
    segments.push({
      index: segments.length,
      start,
      end,
      label: `${start + 1}-${end + 1}`,
    })
  }
  return segments
}

export function locateEpisodeSegment(
  chapterIndex: number,
  totalCount: number,
  segmentSize = VIDEO_EPISODE_SEGMENT_SIZE,
): number {
  if (totalCount <= 0 || chapterIndex < 0) return 0
  return Math.floor(Math.min(chapterIndex, totalCount - 1) / segmentSize)
}

/** 第 2 阶段：普通超时与临时服务异常最多自动重试两次，按 1 秒、3 秒退避（§07）。 */
export const VIDEO_RETRY_BACKOFF_MS = [1000, 3000] as const

export function computeVideoRetryDelayMs(attempt: number): number | null {
  if (!Number.isInteger(attempt) || attempt < 1 || attempt > VIDEO_RETRY_BACKOFF_MS.length) {
    return null
  }
  return VIDEO_RETRY_BACKOFF_MS[attempt - 1]
}

/**
 * 判断解析错误是否允许自动退避重试（§07）：
 * - 权限拒绝（401/403）、参数/格式错误（400/404/409/422）、功能关闭（video_disabled）与用户取消（AbortError）绝不自动重试；
 * - 仅超时（408/504）、临时上游异常（502/503）与瞬时网络中断允许最多 2 次退避重试。
 */
export function isRetryableVideoResolveError(err: unknown): boolean {
  if (!err) return false
  if (typeof err === 'object' && (err as { name?: string }).name === 'AbortError') {
    return false
  }
  if (err instanceof ApiHttpError) {
    if (err.code === 'video_disabled' || err.code === 'session_expired' || err.code === 'source_auth_required' || err.code === 'source_disabled') {
      return false
    }
    if (err.status === 400 || err.status === 401 || err.status === 403 || err.status === 404 || err.status === 409 || err.status === 422 || err.status === 429) {
      return false
    }
    return err.status === 408 || err.status === 502 || err.status === 503 || err.status === 504 || Boolean(err.retryable)
  }
  if (typeof navigator !== 'undefined' && navigator.onLine === false) {
    return false
  }
  return true
}

export interface VideoProgressPayload {
  sourceId: string
  bookUrl: string
  chapterUrl: string
  chapterIndex: number
  scrollPosition: number
  positionMs: number
  durationMs?: number | null
  chapterTitle: string
  bookKind: 'video'
  episodeId: string
  completed: boolean
  baseRevision?: number | null
  resetRevision?: number | null
  forceOverwrite?: boolean
  updatedAt: number
}

export type VideoSyncState = 'idle' | 'saving' | 'synced' | 'offline_pending' | 'error' | 'conflict'

export interface VideoProgressSaverOptions {
  /** 绑定归属作品，严禁将另一来源/作品的进度混写进当前保存器（V2）。 */
  owner?: { sourceId: string; bookUrl: string }
  saveIntervalMs?: number
  now?: () => number
  /** 首屏历史仍在加载时等待版本同步完成（V5），避免以未知版本盲写。 */
  readyGate?: () => Promise<void> | null
  send: (payload: VideoProgressPayload, options: { keepalive: boolean }) => Promise<ReadingProgress | void>
  onStateChange?: (state: VideoSyncState, lastSyncedAt: number | null) => void
  onConflict?: (conflict: VideoProgressConflictInfo, localPayload: VideoProgressPayload) => void
  onResetRejected?: (serverProgress: ReadingProgress | null) => void
}

/**
 * 视频进度串行落库器（覆盖 A05 / A06 / A09、第 2 阶段冲突与重置代数，以及 V1/V2/V3/V5 隔离与一致性）：
 * - 绑定独立作品归属（`owner`），换源销毁后绝不再影响新作品状态或混写旧源版本；
 * - 播放中按 10s 合并节流；暂停 / 拖动 / 切集 / 播完 / 切后台 / 退出立即提交；
 * - 严格单调递增 `updatedAt`，避免同毫秒或网络乱序导致旧集覆盖新集；
 * - 携带服务端 `baseRevision` 与 `resetRevision`，发生跨设备 409 冲突时暂停自动覆盖并通知用户选择；
 * - 清空记录支持两阶段确认：清空前暂停写入并保留可恢复快照，仅在服务端确认并回读真实版本后才推进水位，绝不猜测版本号；
 * - 离线或请求失败时不虚报已同步，保留待重试状态并在恢复在线后重放最新一条。
 */
export class VideoProgressSaver {
  readonly owner?: { sourceId: string; bookUrl: string }
  private readonly saveIntervalMs: number
  private readonly now: () => number
  private readonly readyGate?: VideoProgressSaverOptions['readyGate']
  private readonly send: VideoProgressSaverOptions['send']
  private readonly onStateChange?: VideoProgressSaverOptions['onStateChange']
  private readonly onConflict?: VideoProgressSaverOptions['onConflict']
  private readonly onResetRejected?: VideoProgressSaverOptions['onResetRejected']

  private lastSentAt = 0
  private lastClientTs = 0
  private clearedAt = 0
  private latestSeq = 0
  private clearEpoch = 0
  private serverRevision: number | null = null
  private resetRevision: number | null = null
  private conflictPaused = false
  private clearPaused = false
  private reconcileRequired = false
  private disposed = false
  private pending: { seq: number; payload: VideoProgressPayload; keepalive: boolean } | null = null
  private failedPayload: { seq: number; payload: VideoProgressPayload } | null = null
  private inFlight: Promise<void> | null = null
  private syncState: VideoSyncState = 'idle'
  private lastSyncedAt: number | null = null

  constructor(options: VideoProgressSaverOptions) {
    this.owner = options.owner
    this.saveIntervalMs = options.saveIntervalMs ?? VIDEO_PROGRESS_SAVE_INTERVAL_MS
    this.now = options.now ?? (() => Date.now())
    this.readyGate = options.readyGate
    this.send = options.send
    this.onStateChange = options.onStateChange
    this.onConflict = options.onConflict
    this.onResetRejected = options.onResetRejected
  }

  private matchesOwner(input: { sourceId: string; bookUrl: string }): boolean {
    if (!this.owner) return true
    return input.sourceId === this.owner.sourceId && input.bookUrl === this.owner.bookUrl
  }

  /** 换源或卸载后销毁当前保存器：禁止后续任何回调触碰新来源 UI，且不再接收新写入。 */
  dispose(): void {
    this.disposed = true
    this.pending = null
    this.failedPayload = null
    this.latestSeq++
  }

  isDisposed(): boolean {
    return this.disposed
  }

  /** 同步服务端已知的 revision / resetRevision（首屏拉取历史或采用服务端最新进度后调用）。 */
  syncServerMeta(revision?: number | null, resetRevision?: number | null): void {
    if (this.disposed) return
    if (typeof revision === 'number' && Number.isFinite(revision) && revision >= 0) {
      this.serverRevision = revision
    }
    if (typeof resetRevision === 'number' && Number.isFinite(resetRevision) && resetRevision >= 0) {
      this.resetRevision = resetRevision
    }
  }

  /** 统一离线补传成功同步到活跃播放器时，更新版本基线并消除待重试状态（不重复发 PUT）。 */
  notifyExternalSync(saved: ReadingProgress): void {
    if (this.disposed || this.clearPaused || this.reconcileRequired) return
    if (!this.matchesOwner(saved)) return
    this.syncServerMeta(saved.revision, saved.resetRevision)
    this.failedPayload = null
    this.conflictPaused = false
    this.setState('synced', this.now())
  }

  /** 统一离线补传触发跨设备 409 冲突时，挂起自动覆盖并交由页面弹窗处理。 */
  notifyExternalConflict(conflict: VideoProgressConflictInfo, localPayload: VideoProgressPayload): void {
    if (this.disposed || this.clearPaused) return
    if (!this.matchesOwner(localPayload)) return
    this.conflictPaused = true
    this.failedPayload = null
    this.setState('conflict', this.lastSyncedAt)
    this.onConflict?.(conflict, localPayload)
  }

  /** 统一离线补传被服务端清空代数拒绝时，丢弃旧队列并同步真实版本。 */
  notifyExternalResetRejected(serverProgress: ReadingProgress | null): void {
    if (this.disposed) return
    if (serverProgress) {
      this.syncServerMeta(serverProgress.revision, serverProgress.resetRevision)
    }
    this.clearedAt = this.nextTs()
    this.latestSeq++
    this.pending = null
    this.failedPayload = null
    this.conflictPaused = false
    this.setState('idle', null)
    this.onResetRejected?.(serverProgress)
  }

  /** 用户明确选择「采用另一台设备的最新进度」：推进版本基线并解除冲突挂起。 */
  adoptServerProgress(serverRevision: number, resetRevision: number): void {
    if (this.disposed) return
    this.serverRevision = serverRevision
    this.resetRevision = resetRevision
    this.conflictPaused = false
    this.reconcileRequired = false
    this.pending = null
    this.failedPayload = null
    this.latestSeq++
    this.setState('synced', this.now())
  }

  /** 用户明确选择「保留本机进度覆盖服务端」：发送 forceOverwrite=true。 */
  forceOverwriteNow(
    input: Omit<VideoProgressPayload, 'updatedAt' | 'bookKind' | 'baseRevision' | 'resetRevision' | 'forceOverwrite'>,
    serverRevision: number,
    resetRevision: number,
  ): Promise<void> {
    if (this.disposed || !this.matchesOwner(input)) return Promise.resolve()
    this.serverRevision = serverRevision
    this.resetRevision = resetRevision
    this.conflictPaused = false
    this.reconcileRequired = false
    return this.enqueue(input, { keepalive: false, forceOverwrite: true })
  }

  /**
   * V3 第一阶段：发起 DELETE 前暂停写入并推进 clearEpoch 隔离旧请求，
   * 保留当前可恢复快照与原版本号（请求失败时不漂移版本、不丢快照）。
   */
  pauseForClear(): {
    snapshot: VideoProgressPayload | null
    prevServerRevision: number | null
    prevResetRevision: number | null
  } {
    this.clearPaused = true
    this.clearEpoch++
    const snapshot = this.pending?.payload ?? this.failedPayload?.payload ?? null
    return {
      snapshot,
      prevServerRevision: this.serverRevision,
      prevResetRevision: this.resetRevision,
    }
  }

  /** V3 第二阶段（成功）：仅在 DELETE 204 并从服务端核对真实版本后推进水位与版本号，绝不猜测 += 1。 */
  completeClear(serverRevision: number | null, resetRevision: number | null): void {
    if (this.disposed) return
    this.clearedAt = this.nextTs()
    this.latestSeq++
    this.clearEpoch++
    this.clearPaused = false
    this.reconcileRequired = false
    this.conflictPaused = false
    this.pending = null
    this.failedPayload = null
    this.lastSentAt = 0
    if (typeof serverRevision === 'number' && Number.isFinite(serverRevision) && serverRevision >= 0) {
      this.serverRevision = serverRevision
    }
    if (typeof resetRevision === 'number' && Number.isFinite(resetRevision) && resetRevision >= 0) {
      this.resetRevision = resetRevision
    }
    this.setState('idle', null)
  }

  /** V3 第二阶段（明确失败）：恢复写入能力与原版本，不错误递增版本号。 */
  abortClearAndRestore(): void {
    if (this.disposed) return
    this.clearPaused = false
  }

  /** V3 第二阶段（超时或回读版本失败）：在重新核对服务端真实状态前禁止盲目提交。 */
  markClearNeedsReconcile(): void {
    if (this.disposed) return
    this.clearPaused = false
    this.reconcileRequired = true
    this.clearEpoch++
    this.latestSeq++
    this.pending = null
    this.failedPayload = null
    this.setState('error', this.lastSyncedAt)
  }

  /** 核对服务端真实版本后解除清空后的核对锁定。 */
  reconcileServerState(serverRevision: number, resetRevision: number): void {
    if (this.disposed) return
    this.serverRevision = serverRevision
    this.resetRevision = resetRevision
    this.reconcileRequired = false
    this.clearPaused = false
  }

  isReconcileRequired(): boolean {
    return this.reconcileRequired
  }

  /** 等待当前正在飞行中的保存（如换源前等待旧源最后一次保存落定）。 */
  waitForIdle(): Promise<void> {
    return this.inFlight ? this.inFlight.catch(() => undefined) : Promise.resolve()
  }

  private nextTs(): number {
    const ts = Math.max(this.now(), this.lastClientTs + 1)
    this.lastClientTs = ts
    return ts
  }

  private setState(next: VideoSyncState, syncedAt: number | null = this.lastSyncedAt): void {
    if (this.disposed) return
    this.syncState = next
    this.lastSyncedAt = syncedAt
    this.onStateChange?.(next, syncedAt)
  }

  getState(): {
    state: VideoSyncState
    lastSyncedAt: number | null
    hasPendingRetry: boolean
    serverRevision: number | null
    resetRevision: number | null
    reconcileRequired: boolean
    clearPaused: boolean
  } {
    return {
      state: this.syncState,
      lastSyncedAt: this.lastSyncedAt,
      hasPendingRetry: Boolean(this.failedPayload || this.pending),
      serverRevision: this.serverRevision,
      resetRevision: this.resetRevision,
      reconcileRequired: this.reconcileRequired,
      clearPaused: this.clearPaused,
    }
  }

  /**
   * 播放中的周期上报：未满节流间隔不发送网络请求；存在未决跨设备冲突或清空锁定时暂停自动覆写。
   */
  reportTick(input: Omit<VideoProgressPayload, 'updatedAt' | 'bookKind'>): Promise<void> {
    if (this.disposed || this.conflictPaused || this.clearPaused || this.reconcileRequired) return Promise.resolve()
    if (!this.matchesOwner(input)) return Promise.resolve()
    const currentNow = this.now()
    if (this.lastSentAt > 0 && currentNow - this.lastSentAt < this.saveIntervalMs) {
      return Promise.resolve()
    }
    return this.flushNow(input, false)
  }

  /**
   * 关键节点立即上报（pause / seeked / switch / ended / pagehide / close）。
   */
  flushNow(
    input: Omit<VideoProgressPayload, 'updatedAt' | 'bookKind'>,
    keepalive = false,
  ): Promise<void> {
    if (this.disposed || this.clearPaused || this.reconcileRequired) return Promise.resolve()
    if (!this.matchesOwner(input)) return Promise.resolve()
    if (this.conflictPaused && !input.forceOverwrite) {
      return Promise.resolve()
    }
    return this.enqueue(input, { keepalive, forceOverwrite: Boolean(input.forceOverwrite) })
  }

  private enqueue(
    input: Omit<VideoProgressPayload, 'updatedAt' | 'bookKind'>,
    opts: { keepalive: boolean; forceOverwrite: boolean },
  ): Promise<void> {
    const ts = this.nextTs()
    this.lastSentAt = ts
    const seq = ++this.latestSeq
    const payload: VideoProgressPayload = {
      ...input,
      bookKind: 'video',
      forceOverwrite: opts.forceOverwrite,
      updatedAt: ts,
    }
    this.pending = { seq, payload, keepalive: opts.keepalive }
    this.failedPayload = null
    return this.drain()
  }

  /**
   * 网络恢复时重试最近一次失败的进度（前提：未被更新的提交或清空操作覆盖，且未处于冲突/清空挂起）。
   */
  retryPendingIfNeeded(): Promise<void> {
    if (this.disposed || !this.failedPayload || this.conflictPaused || this.clearPaused || this.reconcileRequired) {
      return Promise.resolve()
    }
    if (this.failedPayload.seq < this.latestSeq || this.failedPayload.payload.updatedAt <= this.clearedAt) {
      this.failedPayload = null
      return Promise.resolve()
    }
    this.pending = { seq: this.failedPayload.seq, payload: this.failedPayload.payload, keepalive: false }
    this.failedPayload = null
    return this.drain()
  }

  /**
   * 兼容既有单测的同步清空水位接口；在线 UI 请使用 pauseForClear + DELETE + GET /api/video/history + completeClear。
   */
  markCleared(): void {
    this.clearedAt = this.nextTs()
    this.latestSeq++
    this.clearEpoch++
    this.conflictPaused = false
    this.clearPaused = false
    this.reconcileRequired = false
    this.pending = null
    this.failedPayload = null
    this.lastSentAt = 0
    if (this.resetRevision !== null) {
      this.resetRevision += 1
    }
    if (this.serverRevision !== null) {
      this.serverRevision += 1
    }
    this.setState('idle', null)
  }

  private drain(): Promise<void> {
    if (this.inFlight) return this.inFlight
    const run = async (): Promise<void> => {
      while (this.pending) {
        if (this.disposed || this.clearPaused || this.reconcileRequired) {
          return
        }
        const gate = this.readyGate?.()
        if (gate) {
          await gate.catch(() => undefined)
          if (this.disposed || this.clearPaused || this.reconcileRequired) return
        }
        const job = this.pending
        if (!job) break
        this.pending = null
        if (job.seq < this.latestSeq || job.payload.updatedAt <= this.clearedAt) {
          continue
        }
        const myClearEpoch = this.clearEpoch
        this.setState('saving')
        const outboundPayload: VideoProgressPayload = {
          ...job.payload,
          baseRevision: job.payload.baseRevision !== undefined ? job.payload.baseRevision : this.serverRevision,
          resetRevision: job.payload.resetRevision !== undefined ? job.payload.resetRevision : this.resetRevision,
        }
        try {
          const saved = await this.send(outboundPayload, { keepalive: job.keepalive })
          if (this.disposed || myClearEpoch !== this.clearEpoch) {
            return
          }
          if (saved && typeof saved === 'object') {
            this.syncServerMeta(saved.revision, saved.resetRevision)
            if (saved.resetRejected === true) {
              this.clearedAt = this.nextTs()
              this.latestSeq++
              this.pending = null
              this.failedPayload = null
              this.conflictPaused = false
              this.setState('idle', null)
              this.onResetRejected?.(saved)
              return
            }
          }
          if (job.seq === this.latestSeq && job.payload.updatedAt > this.clearedAt) {
            this.conflictPaused = false
            this.setState('synced', this.now())
          }
        } catch (err) {
          if (this.disposed || myClearEpoch !== this.clearEpoch) {
            return
          }
          if (job.seq === this.latestSeq && job.payload.updatedAt > this.clearedAt) {
            if (err instanceof ApiHttpError && err.status === 409 && err.code === 'progress_conflict' && err.conflict) {
              this.conflictPaused = true
              this.failedPayload = null
              this.setState('conflict', this.lastSyncedAt)
              this.onConflict?.(err.conflict, outboundPayload)
              return
            }
            // 保留包含原始版本号与时间的完整载荷以便重试
            this.failedPayload = { seq: job.seq, payload: outboundPayload }
            const offline = typeof navigator !== 'undefined' && navigator.onLine === false
            this.setState(offline ? 'offline_pending' : 'error', this.lastSyncedAt)
          }
        }
      }
    }
    this.inFlight = run().finally(() => {
      this.inFlight = null
      if (this.pending && !this.disposed && !this.conflictPaused && !this.clearPaused && !this.reconcileRequired) {
        void this.drain()
      }
    })
    return this.inFlight
  }
}

/**
 * 解码 Legado 聚合载荷 `data:;base64,<JSON>,{...}` 中的 JSON 对象（失败静默返回 null，避免二次解码）。
 */
export function decodeBookPayloadObject(rawUrl?: string | null): Record<string, unknown> | null {
  const raw = (rawUrl ?? '').trim()
  if (!raw) return null
  const anchor = raw.indexOf('eyJ')
  if (anchor < 0) return null
  let end = anchor
  while (end < raw.length && /[A-Za-z0-9+/=]/.test(raw[end])) end++
  const b64 = raw.slice(anchor, end)
  const decoded = decodeBase64Utf8(b64)
  if (!decoded) return null
  try {
    const parsed = JSON.parse(decoded) as unknown
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null
  } catch {
    return null
  }
}

export type LegacyVideoKindSuggestion = {
  suggested: 'video'
  signal: 'tab' | 'channel'
  value: string
}

/**
 * §03 历史书架类型确认辅助：
 * 当既有书架条目为 `novel`（或空）、未由用户手动锁定类型、非本地书，
 * 但载荷包含明确视频信号（`tab="短剧"/"视频"` 或命中经人工确证的无 tab 视频频道白名单）时，
 * 返回建议由用户二次确认是否切换为视频播放器打开并更新书架类型，绝不静默全表覆盖手选类型。
 */
export function detectAmbiguousLegacyVideoKind(
  item: { sourceId: string; bookUrl: string; bookKind?: string; bookKindManual?: boolean },
  verifiedVideoChannels: readonly string[] = [],
): LegacyVideoKindSuggestion | null {
  if (item.bookKindManual) return null
  if (item.sourceId === 'loc_book' || item.bookUrl.startsWith('local://')) return null
  const kind = (item.bookKind ?? '').trim().toLowerCase()
  if (kind && kind !== 'novel') return null

  const payload = decodeBookPayloadObject(item.bookUrl)
  if (!payload) return null

  const tab = typeof payload.tab === 'string' ? payload.tab.trim() : ''
  if (tab === '短剧' || tab === '视频') {
    return { suggested: 'video', signal: 'tab', value: tab }
  }
  if (!tab && verifiedVideoChannels.length > 0) {
    const rawChannel = typeof payload.sources === 'string'
      ? payload.sources.trim()
      : (typeof payload.source === 'string' ? payload.source.trim() : '')
    if (rawChannel && rawChannel !== '卷') {
      const matched = verifiedVideoChannels.find(ch => ch.trim().toLowerCase() === rawChannel.toLowerCase())
      if (matched) {
        return { suggested: 'video', signal: 'channel', value: rawChannel }
      }
    }
  }
  return null
}

/** 从剧集标题提取明确集号（如 `第 2 集` / `第2话` / `EP02` / `E2` / `02`），提取不到返回 null。 */
export function extractVideoEpisodeNumber(title?: string | null): number | null {
  const clean = (title ?? '').trim()
  if (!clean) return null
  const patterns = [
    /第\s*0*(\d+)\s*[集话期話回]/i,
    /\bep\.?\s*0*(\d+)\b/i,
    /^e0*(\d+)$/i,
    /^0*(\d+)$/,
  ]
  for (const re of patterns) {
    const m = clean.match(re)
    if (m) {
      const n = Number(m[1])
      if (Number.isInteger(n) && n > 0) return n
    }
  }
  return null
}

export type VideoSourceRemapResult = {
  index: number
  title: string
  confidence: 'exact' | 'uncertain'
  reason: 'episode_id' | 'exact_title' | 'episode_number' | 'index_fallback' | 'empty'
}

/**
 * §03 跨来源切换剧集重映射（视频专用）：
 * 1. 稳定单集 ID（非 URL 兜底）精确命中 → `exact`；
 * 2. 原始标题归一化唯一命中 → `exact`；
 * 3. 集号（如「第 2 集」/「EP02」）唯一命中 → `exact`；
 * 4. 无法确定（目录结构不同、多个候选同名或只能按下标猜测）→ `uncertain`，供弹窗要求用户确认。
 */
export function remapVideoEpisodeAfterSourceSwitch(
  chapters: Chapter[],
  currentChapter?: { url?: string; title?: string } | null,
  currentIndex = 0,
): VideoSourceRemapResult {
  const playableIndices = findPlayableIndices(chapters)
  if (playableIndices.length === 0) {
    return { index: 0, title: '', confidence: 'uncertain', reason: 'empty' }
  }

  // 1. 稳定单集 ID（仅当确实解析出独立 item_id / episode_id，而非退化回整个 URL 时才跨源比对）
  const curUrl = (currentChapter?.url ?? '').trim()
  const curEpId = curUrl ? extractEpisodeId(curUrl) : ''
  const hasStableId = Boolean(curEpId && curEpId !== curUrl)
  if (hasStableId) {
    const matches = playableIndices.filter(i => {
      const u = chapters[i].url.trim()
      const id = extractEpisodeId(u)
      return id && id !== u && id === curEpId
    })
    if (matches.length === 1) {
      const idx = matches[0]
      return { index: idx, title: chapters[idx].title, confidence: 'exact', reason: 'episode_id' }
    }
  }

  // 2. 原始标题忽略空白与大小写唯一命中
  const curNormTitle = normalizeTitle(currentChapter?.title)
  if (curNormTitle) {
    const titleMatches = playableIndices.filter(i => normalizeTitle(chapters[i].title) === curNormTitle)
    if (titleMatches.length === 1) {
      const idx = titleMatches[0]
      return { index: idx, title: chapters[idx].title, confidence: 'exact', reason: 'exact_title' }
    }
  }

  // 3. 集号唯一命中（如「第 2 集」对齐「EP02」或「第02集」）
  const curEpNum = extractVideoEpisodeNumber(currentChapter?.title)
  if (curEpNum !== null) {
    const numMatches = playableIndices.filter(i => extractVideoEpisodeNumber(chapters[i].title) === curEpNum)
    if (numMatches.length === 1) {
      const idx = numMatches[0]
      return { index: idx, title: chapters[idx].title, confidence: 'exact', reason: 'episode_number' }
    }
  }

  // 4. 兜底回退到最接近的可播放集，但明确标为 uncertain 要求用户确认
  const fallback = findFirstPlayableIndex(chapters, currentIndex)
  const safeIdx = fallback >= 0 ? fallback : playableIndices[0]
  return {
    index: safeIdx,
    title: chapters[safeIdx]?.title ?? '',
    confidence: 'uncertain',
    reason: 'index_fallback',
  }
}
