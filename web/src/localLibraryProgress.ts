import type { LocalLibraryScanProgress } from './localLibraryApi'

export type ProgressRefreshReason = 'throttled' | 'final'

export function isWaitingStableProgress(progress: LocalLibraryScanProgress | null | undefined): boolean {
  if (!progress) return false
  return progress.state === 'waiting_stable' || ((progress.pendingUploadFiles ?? 0) > 0 && progress.state === 'idle')
}

export function isActiveLibraryProgress(progress: LocalLibraryScanProgress | null | undefined): boolean {
  if (!progress) return false
  return (
    progress.state === 'scanning' ||
    progress.state === 'parsing' ||
    progress.state === 'waiting_stable' ||
    progress.runningParseTasks > 0 ||
    progress.pendingParseTasks > 0 ||
    (progress.pendingUploadFiles ?? 0) > 0
  )
}

export function formatLibraryProgressState(progress: LocalLibraryScanProgress | null | undefined): string {
  if (!progress) return '空闲'
  if (isWaitingStableProgress(progress)) {
    const count = progress.pendingUploadFiles ?? 0
    return count > 0 ? `等待文件稳定 (${count})` : '等待文件稳定'
  }
  switch (progress.state) {
    case 'scanning':
      return '扫描中'
    case 'parsing':
      return '解析中'
    case 'paused':
      return '已暂停'
    case 'disk_low':
      return '磁盘保护暂停'
    case 'idle':
    default:
      return '空闲'
  }
}

export interface ProgressRefreshCoordinatorOptions {
  throttleMs?: number
  now?: () => number
  scheduleTimer?: (fn: () => void, delayMs: number) => ReturnType<typeof setTimeout>
  clearTimer?: (handle: ReturnType<typeof setTimeout>) => void
  onRefresh: (reason: ProgressRefreshReason) => void
}

/**
 * 协调 SSE 进度推送触发的书库列表/目录/计数刷新：
 * - 分批入库或解析推进时按 `throttleMs` 节流刷新；
 * - 活跃状态（扫描/解析/等待文件稳定）全部结束回到空闲时，必定补发一次最终刷新；
 * - 刷新回调本身仅按当前筛选与页码静默拉取，绝不重置用户筛选或页码。
 */
export function createProgressRefreshCoordinator(options: ProgressRefreshCoordinatorOptions) {
  const throttleMs = options.throttleMs ?? 2000
  const now = options.now ?? (() => Date.now())
  const scheduleTimer = options.scheduleTimer ?? ((fn, ms) => setTimeout(fn, ms))
  const clearTimer = options.clearTimer ?? ((h) => clearTimeout(h))

  let initialized = false
  let wasActive = false
  let lastRevision: number | undefined
  let lastProcessed = 0
  let lastSucceeded = 0
  let lastFailed = 0
  let lastPendingParse = 0
  let lastRunningParse = 0
  let lastPendingUpload = 0
  let lastRefreshAt = -Infinity
  let trailingTimer: ReturnType<typeof setTimeout> | null = null

  const cancelTrailing = () => {
    if (trailingTimer !== null) {
      clearTimer(trailingTimer)
      trailingTimer = null
    }
  }

  const fire = (reason: ProgressRefreshReason) => {
    cancelTrailing()
    lastRefreshAt = now()
    options.onRefresh(reason)
  }

  return {
    handleProgress(p: LocalLibraryScanProgress) {
      const active = isActiveLibraryProgress(p)
      const pendingUpload = p.pendingUploadFiles ?? 0
      const revision = p.libraryRevision

      if (!initialized) {
        initialized = true
        wasActive = active
        lastRevision = revision
        lastProcessed = p.processedFiles
        lastSucceeded = p.succeededFiles
        lastFailed = p.failedFiles
        lastPendingParse = p.pendingParseTasks
        lastRunningParse = p.runningParseTasks
        lastPendingUpload = pendingUpload
        return
      }

      const dataChanged =
        (revision !== undefined && revision !== lastRevision) ||
        p.processedFiles !== lastProcessed ||
        p.succeededFiles !== lastSucceeded ||
        p.failedFiles !== lastFailed ||
        p.pendingParseTasks !== lastPendingParse ||
        p.runningParseTasks !== lastRunningParse ||
        pendingUpload !== lastPendingUpload

      const becameIdle = wasActive && !active

      wasActive = active
      lastRevision = revision
      lastProcessed = p.processedFiles
      lastSucceeded = p.succeededFiles
      lastFailed = p.failedFiles
      lastPendingParse = p.pendingParseTasks
      lastRunningParse = p.runningParseTasks
      lastPendingUpload = pendingUpload

      if (becameIdle) {
        // 批次彻底结束（扫描/稳定等待/解析全部完成）时立即补做一次最终刷新
        fire('final')
        return
      }

      if (!dataChanged) return

      const elapsed = now() - lastRefreshAt
      if (elapsed >= throttleMs) {
        fire('throttled')
      } else if (trailingTimer === null) {
        trailingTimer = scheduleTimer(() => {
          trailingTimer = null
          fire('throttled')
        }, Math.max(0, throttleMs - elapsed))
      }
    },
    dispose() {
      cancelTrailing()
    },
  }
}
