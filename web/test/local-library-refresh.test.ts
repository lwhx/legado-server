import test from 'node:test'
import assert from 'node:assert/strict'
import {
  createProgressRefreshCoordinator,
  formatLibraryProgressState,
  isActiveLibraryProgress,
  isWaitingStableProgress,
} from '../src/localLibraryProgress.ts'
import type { LocalLibraryScanProgress } from '../src/localLibraryApi.ts'

function makeProgress(overrides: Partial<LocalLibraryScanProgress> = {}): LocalLibraryScanProgress {
  return {
    state: 'idle',
    totalFiles: 0,
    processedFiles: 0,
    succeededFiles: 0,
    failedFiles: 0,
    pendingParseTasks: 0,
    runningParseTasks: 0,
    pendingUploadFiles: 0,
    lowDiskSpacePaused: false,
    effectiveConcurrency: 2,
    filesPerSecond: 0,
    elapsedMs: 0,
    libraryRevision: 0,
    updatedAt: 1000,
    ...overrides,
  }
}

test('batch3-4 formatLibraryProgressState explicitly displays 等待文件稳定 when waiting_stable or pendingUploadFiles > 0', () => {
  const waiting = makeProgress({ state: 'waiting_stable', pendingUploadFiles: 7 })
  assert.equal(isWaitingStableProgress(waiting), true)
  assert.equal(isActiveLibraryProgress(waiting), true)
  assert.equal(formatLibraryProgressState(waiting), '等待文件稳定 (7)')

  const idleWithPending = makeProgress({ state: 'idle', pendingUploadFiles: 3 })
  assert.equal(isWaitingStableProgress(idleWithPending), true)
  assert.equal(formatLibraryProgressState(idleWithPending), '等待文件稳定 (3)')

  const idle = makeProgress({ state: 'idle', pendingUploadFiles: 0 })
  assert.equal(isWaitingStableProgress(idle), false)
  assert.equal(isActiveLibraryProgress(idle), false)
  assert.equal(formatLibraryProgressState(idle), '空闲')
})

test('batch3-4 progress refresh coordinator throttles rapid batch updates and always fires one final refresh on idle while preserving filters and page', () => {
  let clock = 10_000
  const scheduled: Array<{ fn: () => void; at: number; canceled: boolean }> = []
  const refreshes: Array<{ reason: string; at: number; filter: string; page: number }> = []

  // 模拟用户当前停留在第 3 页且选中目录 A_B
  const uiState = { folder: 'A_B', page: 3 }

  const coord = createProgressRefreshCoordinator({
    throttleMs: 2000,
    now: () => clock,
    scheduleTimer: (fn, delayMs) => {
      const item = { fn, at: clock + delayMs, canceled: false }
      scheduled.push(item)
      return item as unknown as ReturnType<typeof setTimeout>
    },
    clearTimer: (handle) => {
      ;(handle as unknown as { canceled: boolean }).canceled = true
    },
    onRefresh: (reason) => {
      refreshes.push({ reason, at: clock, filter: uiState.folder, page: uiState.page })
    },
  })

  // 初始事件仅同步基线，不重复刷
  coord.handleProgress(makeProgress({ state: 'idle', libraryRevision: 1 }))
  assert.equal(refreshes.length, 0)

  // 扫描开始 + 快速连推 10 条进度事件（每 200ms 一条）
  for (let i = 1; i <= 10; i++) {
    clock += 200
    coord.handleProgress(
      makeProgress({
        state: 'scanning',
        totalFiles: 100,
        processedFiles: i * 10,
        succeededFiles: i * 10,
        libraryRevision: 1 + i,
      }),
    )
    // 触发到期的模拟定时器
    for (const t of scheduled) {
      if (!t.canceled && t.at <= clock) {
        t.canceled = true
        t.fn()
      }
    }
  }
  // 2 秒内 10 条事件，节流后应仅刷新 2 次（首条立即 + 满 2000ms 后 1 次），绝不是 10 次
  assert.ok(refreshes.length >= 1 && refreshes.length <= 2, `Expected 1..2 throttled refreshes, got ${refreshes.length}`)

  // 进入等待文件稳定期
  clock += 500
  coord.handleProgress(makeProgress({ state: 'waiting_stable', pendingUploadFiles: 5, libraryRevision: 11 }))

  // 稳定后入库并完成解析，回到 idle（即使还在节流窗口内，也必须立即补做一次最终刷新！）
  clock += 300
  coord.handleProgress(makeProgress({ state: 'idle', pendingUploadFiles: 0, pendingParseTasks: 0, runningParseTasks: 0, libraryRevision: 16 }))

  const last = refreshes[refreshes.length - 1]
  assert.equal(last.reason, 'final', 'Must perform a final refresh when transitioning back to idle')
  assert.equal(last.filter, 'A_B', 'Auto refresh must preserve current folder filter')
  assert.equal(last.page, 3, 'Auto refresh must preserve current page number')

  coord.dispose()
})
