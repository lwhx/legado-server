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
  saveIntervalMs?: number
  now?: () => number
  send: (payload: VideoProgressPayload, options: { keepalive: boolean }) => Promise<ReadingProgress | void>
  onStateChange?: (state: VideoSyncState, lastSyncedAt: number | null) => void
  onConflict?: (conflict: VideoProgressConflictInfo, localPayload: VideoProgressPayload) => void
}

/**
 * 视频进度串行落库器（覆盖 A05 / A06 / A09 及第 2 阶段跨设备冲突与重置代数）：
 * - 播放中按 10s 合并节流；暂停 / 拖动 / 切集 / 播完 / 切后台 / 退出立即提交；
 * - 严格单调递增 `updatedAt`，避免同毫秒或网络乱序导致旧集覆盖新集；
 * - 携带服务端 `baseRevision` 与 `resetRevision`，发生跨设备 409 冲突时暂停自动覆盖并通知用户选择；
 * - 清空记录或切到更新集后，丢弃更早的待发/重试任务；
 * - 离线或请求失败时不虚报已同步，保留待重试状态并在恢复在线后重放最新一条。
 */
export class VideoProgressSaver {
  private readonly saveIntervalMs: number
  private readonly now: () => number
  private readonly send: VideoProgressSaverOptions['send']
  private readonly onStateChange?: VideoProgressSaverOptions['onStateChange']
  private readonly onConflict?: VideoProgressSaverOptions['onConflict']

  private lastSentAt = 0
  private lastClientTs = 0
  private clearedAt = 0
  private latestSeq = 0
  private serverRevision: number | null = null
  private resetRevision: number | null = null
  private conflictPaused = false
  private pending: { seq: number; payload: VideoProgressPayload; keepalive: boolean } | null = null
  private failedPayload: { seq: number; payload: VideoProgressPayload } | null = null
  private inFlight: Promise<void> | null = null
  private syncState: VideoSyncState = 'idle'
  private lastSyncedAt: number | null = null

  constructor(options: VideoProgressSaverOptions) {
    this.saveIntervalMs = options.saveIntervalMs ?? VIDEO_PROGRESS_SAVE_INTERVAL_MS
    this.now = options.now ?? (() => Date.now())
    this.send = options.send
    this.onStateChange = options.onStateChange
    this.onConflict = options.onConflict
  }

  /** 同步服务端已知的 revision / resetRevision（首屏拉取历史或采用服务端最新进度后调用）。 */
  syncServerMeta(revision?: number | null, resetRevision?: number | null): void {
    if (typeof revision === 'number' && Number.isFinite(revision) && revision >= 0) {
      this.serverRevision = revision
    }
    if (typeof resetRevision === 'number' && Number.isFinite(resetRevision) && resetRevision >= 0) {
      this.resetRevision = resetRevision
    }
  }

  /** 用户明确选择「采用另一台设备的最新进度」：推进版本基线并解除冲突挂起。 */
  adoptServerProgress(serverRevision: number, resetRevision: number): void {
    this.serverRevision = serverRevision
    this.resetRevision = resetRevision
    this.conflictPaused = false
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
    this.serverRevision = serverRevision
    this.resetRevision = resetRevision
    this.conflictPaused = false
    return this.enqueue(input, { keepalive: false, forceOverwrite: true })
  }

  private nextTs(): number {
    const ts = Math.max(this.now(), this.lastClientTs + 1)
    this.lastClientTs = ts
    return ts
  }

  private setState(next: VideoSyncState, syncedAt: number | null = this.lastSyncedAt): void {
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
  } {
    return {
      state: this.syncState,
      lastSyncedAt: this.lastSyncedAt,
      hasPendingRetry: Boolean(this.failedPayload || this.pending),
      serverRevision: this.serverRevision,
      resetRevision: this.resetRevision,
    }
  }

  /**
   * 播放中的周期上报：未满节流间隔不发送网络请求；存在未决跨设备冲突时暂停自动覆写。
   */
  reportTick(input: Omit<VideoProgressPayload, 'updatedAt' | 'bookKind'>): Promise<void> {
    if (this.conflictPaused) return Promise.resolve()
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
   * 网络恢复时重试最近一次失败的进度（前提：未被更新的提交或清空操作覆盖，且未处于冲突挂起）。
   */
  retryPendingIfNeeded(): Promise<void> {
    if (!this.failedPayload || this.conflictPaused) return Promise.resolve()
    if (this.failedPayload.seq < this.latestSeq || this.failedPayload.payload.updatedAt <= this.clearedAt) {
      this.failedPayload = null
      return Promise.resolve()
    }
    this.pending = { seq: this.failedPayload.seq, payload: this.failedPayload.payload, keepalive: false }
    this.failedPayload = null
    return this.drain()
  }

  /**
   * 清空观看记录：丢弃一切待发/失败队列，推进清理水位与重置代数阻止更早请求覆盖。
   */
  markCleared(): void {
    this.clearedAt = this.nextTs()
    this.latestSeq++
    this.conflictPaused = false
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
        const job = this.pending
        this.pending = null
        if (job.seq < this.latestSeq || job.payload.updatedAt <= this.clearedAt) {
          continue
        }
        this.setState('saving')
        const outboundPayload: VideoProgressPayload = {
          ...job.payload,
          baseRevision: job.payload.baseRevision !== undefined ? job.payload.baseRevision : this.serverRevision,
          resetRevision: job.payload.resetRevision !== undefined ? job.payload.resetRevision : this.resetRevision,
        }
        try {
          const saved = await this.send(outboundPayload, { keepalive: job.keepalive })
          if (saved && typeof saved === 'object') {
            this.syncServerMeta(saved.revision, saved.resetRevision)
          }
          if (job.seq === this.latestSeq && job.payload.updatedAt > this.clearedAt) {
            this.conflictPaused = false
            this.setState('synced', this.now())
          }
        } catch (err) {
          if (job.seq === this.latestSeq && job.payload.updatedAt > this.clearedAt) {
            if (err instanceof ApiHttpError && err.status === 409 && err.code === 'progress_conflict' && err.conflict) {
              this.conflictPaused = true
              this.failedPayload = null
              this.setState('conflict', this.lastSyncedAt)
              this.onConflict?.(err.conflict, outboundPayload)
              return
            }
            this.failedPayload = { seq: job.seq, payload: job.payload }
            const offline = typeof navigator !== 'undefined' && navigator.onLine === false
            this.setState(offline ? 'offline_pending' : 'error', this.lastSyncedAt)
          }
        }
      }
    }
    this.inFlight = run().finally(() => {
      this.inFlight = null
      if (this.pending && !this.conflictPaused) {
        void this.drain()
      }
    })
    return this.inFlight
  }
}
