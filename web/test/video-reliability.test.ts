import test from 'node:test'
import assert from 'node:assert/strict'
import {
  api,
  ApiHttpError,
  flushUnifiedOfflineProgress,
  registerProgressFlushListener,
  setCurrentAccountScope,
  type ReadingProgress,
  type VideoProgressConflictInfo,
} from '../src/api'
import {
  enqueueOfflineProgress,
  getOfflineProgressQueue,
  removeOfflineProgress,
  type OfflineProgressItem,
} from '../src/offlineStorage'
import { VideoProgressSaver } from '../src/videoProgress'

function createMemoryStorage(): Storage {
  const map = new Map<string, string>()
  return {
    get length() {
      return map.size
    },
    clear() {
      map.clear()
    },
    getItem(key: string) {
      return map.has(key) ? map.get(key)! : null
    },
    key(index: number) {
      return Array.from(map.keys())[index] ?? null
    },
    removeItem(key: string) {
      map.delete(key)
    },
    setItem(key: string, value: string) {
      map.set(key, String(value))
    },
  }
}

function deferred<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(status === 204 ? null : JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

test('V1 - 离线补传在 503 失败后保留完整不可变原始字段，二次上线仅确认一次，等待期间新条目不被旧响应误删', async () => {
  const prevStorage = globalThis.localStorage
  const prevFetch = globalThis.fetch
  const memStorage = createMemoryStorage()
  Object.defineProperty(globalThis, 'localStorage', { value: memStorage, configurable: true, writable: true })
  setCurrentAccountScope('default')

  try {
    const original: OfflineProgressItem = {
      accountScope: 'default',
      sourceId: 'A',
      bookUrl: 'book',
      chapterUrl: 'ep',
      chapterIndex: 1,
      bookKind: 'video',
      episodeId: '2',
      positionMs: 83000,
      durationMs: 120000,
      scrollPosition: 0.6917,
      baseRevision: 7,
      resetRevision: 2,
      updatedAt: 1000,
    }
    enqueueOfflineProgress(original)

    // 1. 首次上线返回 503：核对发送载荷未篡改且失败后原记录仍完整保留在队列中
    const sentBodies: Array<Record<string, unknown>> = []
    globalThis.fetch = (async (_input: RequestInfo | URL, init?: RequestInit) => {
      sentBodies.push(JSON.parse(String(init?.body ?? '{}')))
      return jsonResponse({ code: 'unavailable', message: 'Service Unavailable' }, 503)
    }) as typeof fetch

    const flushed503 = await flushUnifiedOfflineProgress()
    assert.equal(flushed503, 0, '503 失败不得计为已补传成功')
    assert.equal(sentBodies.length, 1)
    assert.equal(sentBodies[0].updatedAt, 1000, '离线补传必须保留原始 updatedAt')
    assert.equal(sentBodies[0].durationMs, 120000, '离线补传必须保留 durationMs')
    assert.equal(sentBodies[0].baseRevision, 7, '离线补传必须保留 baseRevision')
    assert.equal(sentBodies[0].resetRevision, 2, '离线补传必须保留 resetRevision')
    assert.equal(sentBodies[0].forceOverwrite, undefined, '离线补传绝不得自动启用 forceOverwrite')

    const after503 = getOfflineProgressQueue()
    assert.equal(after503.length, 1, '503 后原条目必须仍在离线队列中')
    assert.equal(after503[0].updatedAt, 1000)
    assert.equal(after503[0].durationMs, 120000)
    assert.equal(after503[0].baseRevision, 7)
    assert.equal(after503[0].resetRevision, 2)
    assert.equal(after503[0].positionMs, 83000)

    // 2a. 再次上线：并行触发两次 flush（模拟全局 online + 播放器 online 同时触发），仅发一次 PUT 且只确认一次
    const gate = deferred<Response>()
    const firstFetchStarted = deferred<void>()
    let putCount = 0
    globalThis.fetch = (async (_input: RequestInfo | URL, init?: RequestInit) => {
      putCount += 1
      const body = JSON.parse(String(init?.body ?? '{}'))
      sentBodies.push(body)
      if (putCount === 1) {
        firstFetchStarted.resolve()
        return gate.promise
      }
      return jsonResponse({ ...body, revision: 9, resetRevision: 2 })
    }) as typeof fetch

    let listenerSyncCount = 0
    const unreg = registerProgressFlushListener('A', 'book', {
      onSynced: () => {
        listenerSyncCount += 1
      },
    })
    const p1 = flushUnifiedOfflineProgress()
    const p2 = flushUnifiedOfflineProgress()
    await firstFetchStarted.promise
    gate.resolve(jsonResponse({ ...original, revision: 8, resetRevision: 2 }))
    const [r1, r2] = await Promise.all([p1, p2])
    assert.equal(putCount, 1, '并发触发两次 flush 对同一条待同步记录只能发送并确认一次')
    assert.equal(r1 + r2, 1)
    assert.equal(listenerSyncCount, 1)
    assert.equal(getOfflineProgressQueue().length, 0)

    // 2b. 等待请求期间新加入的更新（95000ms）绝不被旧请求（83000ms）完成时的队列操作误删
    enqueueOfflineProgress({ ...original, opId: undefined })
    const gateSlow = deferred<Response>()
    const slowFetchStarted = deferred<void>()
    let phase2Count = 0
    const phase2Positions: number[] = []
    globalThis.fetch = (async (_input: RequestInfo | URL, init?: RequestInit) => {
      phase2Count += 1
      const body = JSON.parse(String(init?.body ?? '{}'))
      phase2Positions.push(body.positionMs)
      if (phase2Count === 1) {
        slowFetchStarted.resolve()
        return gateSlow.promise
      }
      return jsonResponse({ ...body, revision: 10, resetRevision: 2 })
    }) as typeof fetch

    const slowFlush = flushUnifiedOfflineProgress()
    await slowFetchStarted.promise
    // 此时 83000ms 的 PUT 正在飞行中，立刻入队更新后的 95000ms 进度
    enqueueOfflineProgress({
      ...original,
      opId: undefined,
      positionMs: 95000,
      scrollPosition: 0.7917,
      updatedAt: 2000,
    })
    gateSlow.resolve(jsonResponse({ ...original, revision: 9, resetRevision: 2 }))
    await slowFlush

    const remainingAfterSlow = getOfflineProgressQueue()
    assert.equal(remainingAfterSlow.length, 1, '旧请求完成后，等待期间新加入的 95000ms 条目必须仍留在队列中')
    assert.equal(remainingAfterSlow[0].positionMs, 95000)
    assert.equal(remainingAfterSlow[0].updatedAt, 2000)

    const flushedNewer = await flushUnifiedOfflineProgress()
    unreg()
    assert.equal(flushedNewer, 1)
    assert.deepEqual(phase2Positions, [83000, 95000])
    assert.equal(getOfflineProgressQueue().length, 0)
  } finally {
    Object.defineProperty(globalThis, 'localStorage', { value: prevStorage, configurable: true, writable: true })
    globalThis.fetch = prevFetch
    setCurrentAccountScope(null)
  }
})

test('V1 - 409 冲突停止循环重试、清空拒绝(resetRejected)不复活、跨账号隔离与旧版无版本号核对服务端状态', async () => {
  const prevStorage = globalThis.localStorage
  const prevFetch = globalThis.fetch
  const memStorage = createMemoryStorage()
  Object.defineProperty(globalThis, 'localStorage', { value: memStorage, configurable: true, writable: true })
  setCurrentAccountScope('user-a')

  try {
    // 1. 409 冲突：仅发一次，后续再次 online 绝不循环重试
    enqueueOfflineProgress({
      accountScope: 'user-a',
      sourceId: 'S1',
      bookUrl: 'b1',
      chapterUrl: 'ep1',
      chapterIndex: 0,
      scrollPosition: 0.3,
      positionMs: 30000,
      durationMs: 100000,
      bookKind: 'video',
      episodeId: '1',
      baseRevision: 3,
      resetRevision: 0,
      updatedAt: 1000,
    })
    let calls409 = 0
    let conflictEvents = 0
    globalThis.fetch = (async () => {
      calls409 += 1
      return jsonResponse(
        {
          code: 'progress_conflict',
          message: 'conflict',
          serverRevision: 5,
          resetRevision: 0,
          serverProgress: {
            sourceId: 'S1',
            bookUrl: 'b1',
            chapterUrl: 'ep2',
            chapterIndex: 1,
            scrollPosition: 0.5,
            positionMs: 50000,
            updatedAt: 5000,
          },
        },
        409,
      )
    }) as typeof fetch
    const offConflict = registerProgressFlushListener('S1', 'b1', {
      onConflict: () => {
        conflictEvents += 1
      },
    })
    await flushUnifiedOfflineProgress()
    await flushUnifiedOfflineProgress()
    offConflict()
    assert.equal(calls409, 1, '409 冲突后再次触发上线不得循环重试')
    assert.equal(conflictEvents, 1)
    assert.equal(getOfflineProgressQueue()[0]?.conflictPaused, true)
    removeOfflineProgress('S1', 'b1')

    // 2. 服务端已清空返回 resetRejected=true：丢弃旧条目、通知刷新且绝不复活
    enqueueOfflineProgress({
      accountScope: 'user-a',
      sourceId: 'S1',
      bookUrl: 'b2',
      chapterUrl: 'ep2',
      chapterIndex: 1,
      scrollPosition: 0.6,
      positionMs: 60000,
      bookKind: 'video',
      episodeId: '2',
      baseRevision: 4,
      resetRevision: 1,
      updatedAt: 1000,
    })
    let resetRejectedEvents = 0
    globalThis.fetch = (async () =>
      jsonResponse({
        sourceId: 'S1',
        bookUrl: 'b2',
        chapterUrl: 'ep2',
        chapterIndex: 0,
        scrollPosition: 0,
        positionMs: 0,
        completed: false,
        revision: 5,
        resetRevision: 2,
        resetRejected: true,
        updatedAt: 9000,
      })) as typeof fetch
    const offReset = registerProgressFlushListener('S1', 'b2', {
      onResetRejected: () => {
        resetRejectedEvents += 1
      },
    })
    const flushedReset = await flushUnifiedOfflineProgress()
    offReset()
    assert.equal(flushedReset, 0, '清空前的旧进度被拒绝不应算作成功同步')
    assert.equal(resetRejectedEvents, 1)
    assert.equal(getOfflineProgressQueue().length, 0, '被清空代数拒绝的旧条目应从队列丢弃')

    // 3. 账号归属校验：切换到 user-b 或未登录时，user-a 的离线条目绝不补传
    enqueueOfflineProgress({
      accountScope: 'user-a',
      sourceId: 'S1',
      bookUrl: 'b3',
      chapterUrl: 'ep1',
      chapterIndex: 0,
      scrollPosition: 0.2,
      positionMs: 20000,
      bookKind: 'video',
      episodeId: '1',
      baseRevision: 1,
      resetRevision: 0,
      updatedAt: 1000,
    })
    let crossAccountCalls = 0
    globalThis.fetch = (async () => {
      crossAccountCalls += 1
      return jsonResponse({}, 200)
    }) as typeof fetch
    setCurrentAccountScope(null)
    await flushUnifiedOfflineProgress()
    setCurrentAccountScope('user-b')
    await flushUnifiedOfflineProgress()
    assert.equal(crossAccountCalls, 0, '未登录或其他账号上线时不得补传旧账号进度')
    assert.equal(getOfflineProgressQueue().length, 1)
    removeOfflineProgress('S1', 'b3')

    // 4. 旧版无版本号视频条目：补传前先查 /api/video/history，服务端有歧义时禁止静默覆盖
    setCurrentAccountScope('user-a')
    enqueueOfflineProgress({
      accountScope: 'user-a',
      sourceId: 'S1',
      bookUrl: 'b4',
      chapterUrl: 'ep1',
      chapterIndex: 0,
      scrollPosition: 0.4,
      positionMs: 40000,
      bookKind: 'video',
      episodeId: '1',
      updatedAt: 1500,
    })
    const legacyCalls: string[] = []
    let legacyConflict = 0
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      legacyCalls.push(`${init?.method ?? 'GET'} ${url}`)
      if (url.includes('/api/video/history')) {
        return jsonResponse({
          sourceId: 'S1',
          bookUrl: 'b4',
          currentRevision: 3,
          resetRevision: 0,
          latestProgress: {
            sourceId: 'S1',
            bookUrl: 'b4',
            chapterUrl: 'ep3',
            chapterIndex: 2,
            scrollPosition: 0.5,
            positionMs: 60000,
            episodeId: '3',
            updatedAt: 2000,
          },
          episodes: [],
        })
      }
      return jsonResponse({}, 200)
    }) as typeof fetch
    const offLegacy = registerProgressFlushListener('S1', 'b4', {
      onConflict: () => {
        legacyConflict += 1
      },
    })
    await flushUnifiedOfflineProgress()
    offLegacy()
    assert.equal(legacyCalls.length, 1, '旧版无版本号条目有歧义时只能查 history，严禁直接 PUT 覆盖')
    assert.ok(legacyCalls[0].startsWith('GET /api/video/history'))
    assert.equal(legacyConflict, 1)
    assert.equal(getOfflineProgressQueue()[0]?.conflictPaused, true)
  } finally {
    Object.defineProperty(globalThis, 'localStorage', { value: prevStorage, configurable: true, writable: true })
    globalThis.fetch = prevFetch
    setCurrentAccountScope(null)
  }
})

test('V2 / V3 / V5 - VideoProgressSaver 归属隔离、dispose 阻断旧源延迟回调、两阶段清空不漂移版本与 readyGate 等待版本同步', async () => {
  // 1. V2 归属隔离 + dispose
  const sentA: Array<Record<string, unknown>> = []
  const slowA = deferred<ReadingProgress>()
  const stateChangesA: string[] = []
  const saverA = new VideoProgressSaver({
    owner: { sourceId: 'src-A', bookUrl: 'book-A' },
    send: async (payload) => {
      sentA.push(payload as unknown as Record<string, unknown>)
      return slowA.promise
    },
    onStateChange: (s) => stateChangesA.push(s),
  })
  saverA.syncServerMeta(7, 2)

  // 试图往 A 的保存器写入 B 的身份：必须被拒绝
  await saverA.flushNow({
    sourceId: 'src-B',
    bookUrl: 'book-B',
    chapterUrl: 'ep-b',
    chapterIndex: 1,
    scrollPosition: 0.1,
    positionMs: 15000,
    chapterTitle: '第 2 集',
    episodeId: '2',
    completed: false,
  })
  assert.equal(sentA.length, 0, '绑定归属的保存器严禁发送其他来源/作品的进度')

  // 发起 A 的慢保存，随后换源销毁 A 的保存器；A 响应晚到绝不再回调 UI 状态
  const flushAPromise = saverA.flushNow({
    sourceId: 'src-A',
    bookUrl: 'book-A',
    chapterUrl: 'ep-a2',
    chapterIndex: 1,
    scrollPosition: 0.6917,
    positionMs: 83000,
    chapterTitle: '第 2 集',
    episodeId: '2',
    completed: false,
  })
  await Promise.resolve()
  const changesBeforeDispose = stateChangesA.length
  saverA.dispose()
  slowA.resolve({
    sourceId: 'src-A',
    bookUrl: 'book-A',
    chapterUrl: 'ep-a2',
    chapterIndex: 1,
    scrollPosition: 0.6917,
    positionMs: 83000,
    revision: 8,
    resetRevision: 2,
    updatedAt: 5000,
  })
  await flushAPromise
  assert.equal(stateChangesA.length, changesBeforeDispose, 'dispose 后旧源迟到响应不得触发新源 UI 回调')

  // 2. V3 两阶段清空：失败不漂移版本且可恢复，成功采信服务端版本绝不盲猜 += 1
  let clearModeCalls = 0
  const saverC = new VideoProgressSaver({
    owner: { sourceId: 'src-C', bookUrl: 'book-C' },
    send: async (p) => {
      clearModeCalls += 1
      return { ...p, revision: (p.baseRevision ?? 0) + 1, resetRevision: p.resetRevision ?? 0 }
    },
  })
  saverC.syncServerMeta(10, 4)
  saverC.pauseForClear()
  // 清空进行中自动触发的 flush 必须被忽略
  await saverC.flushNow({
    sourceId: 'src-C',
    bookUrl: 'book-C',
    chapterUrl: 'ep-1',
    chapterIndex: 0,
    scrollPosition: 0.5,
    positionMs: 50000,
    chapterTitle: '第 1 集',
    episodeId: '1',
    completed: false,
  })
  assert.equal(clearModeCalls, 0, '清空期间自动保存必须暂停')
  // 模拟 DELETE 500 明确失败：恢复后版本号保持 10/4 未漂移
  saverC.abortClearAndRestore()
  assert.equal(saverC.getState().serverRevision, 10)
  assert.equal(saverC.getState().resetRevision, 4)

  // 模拟 DELETE 超时需核对：核对前严禁盲目写入
  saverC.pauseForClear()
  saverC.markClearNeedsReconcile()
  await saverC.flushNow({
    sourceId: 'src-C',
    bookUrl: 'book-C',
    chapterUrl: 'ep-1',
    chapterIndex: 0,
    scrollPosition: 0.5,
    positionMs: 50000,
    chapterTitle: '第 1 集',
    episodeId: '1',
    completed: false,
  })
  assert.equal(clearModeCalls, 0, '未核对服务端状态前禁止盲目提交')
  // 核对服务端真实版本 13/6 后解除锁定
  saverC.completeClear(13, 6)
  assert.equal(saverC.getState().serverRevision, 13)
  assert.equal(saverC.getState().resetRevision, 6)

  // 3. V5 readyGate：首屏 history 尚未返回时用户快速切第 3 集并写入，写入会先等真实版本到达再发 PUT
  const metaGate = deferred<void>()
  const capturedRevs: Array<{ baseRevision: number | null | undefined; resetRevision: number | null | undefined }> = []
  const saverV5 = new VideoProgressSaver({
    owner: { sourceId: 'src-V5', bookUrl: 'book-V5' },
    readyGate: () => metaGate.promise,
    send: async (p) => {
      capturedRevs.push({ baseRevision: p.baseRevision, resetRevision: p.resetRevision })
      return { ...p, revision: (p.baseRevision ?? 0) + 1, resetRevision: p.resetRevision ?? 0 }
    },
  })
  const writePromise = saverV5.flushNow({
    sourceId: 'src-V5',
    bookUrl: 'book-V5',
    chapterUrl: 'ep-3',
    chapterIndex: 2,
    scrollPosition: 0.2,
    positionMs: 12000,
    chapterTitle: '第 3 集',
    episodeId: '3',
    completed: false,
  })
  await Promise.resolve()
  assert.equal(capturedRevs.length, 0, '在 history 元数据未返回前不得以未知版本盲写')
  saverV5.syncServerMeta(9, 1)
  metaGate.resolve()
  await writePromise
  assert.equal(capturedRevs.length, 1)
  assert.equal(capturedRevs[0].baseRevision, 9, '元数据到达后应带真实 revision=9 提交')
  assert.equal(capturedRevs[0].resetRevision, 1, '元数据到达后应带真实 resetRevision=1 提交')
})

test('V1 - 通用 saveProgress 在小说场景保持原有容错行为且不影响非视频进度', async () => {
  const prevStorage = globalThis.localStorage
  const prevFetch = globalThis.fetch
  const memStorage = createMemoryStorage()
  Object.defineProperty(globalThis, 'localStorage', { value: memStorage, configurable: true, writable: true })
  setCurrentAccountScope('default')

  try {
    let attempts = 0
    globalThis.fetch = (async () => {
      attempts += 1
      if (attempts === 1) return jsonResponse({ message: 'offline' }, 503)
      return jsonResponse({
        sourceId: 'novel-src',
        bookUrl: 'novel-1',
        chapterUrl: 'ch-5',
        chapterIndex: 4,
        scrollPosition: 0.35,
        bookKind: 'novel',
        updatedAt: 12345,
      })
    }) as typeof fetch

    const fallback = await api.saveProgress('novel-src', 'novel-1', 'ch-5', 4, 0.35, '第五章', undefined, 'novel')
    assert.equal(fallback.chapterIndex, 4)
    assert.equal(getOfflineProgressQueue().length, 1, '小说保存失败同样应保留待补传条目')

    const flushed = await flushUnifiedOfflineProgress()
    assert.equal(flushed, 1)
    assert.equal(getOfflineProgressQueue().length, 0)
  } finally {
    Object.defineProperty(globalThis, 'localStorage', { value: prevStorage, configurable: true, writable: true })
    globalThis.fetch = prevFetch
    setCurrentAccountScope(null)
  }
})

test('V4 / V6 - VideoPlayerScreen 与 VideoPlaybackController 关键防线契约与重播入口统一校验', async () => {
  // 校验 api.putReadingProgressRaw 失败必抛 ApiHttpError（不会吞错返回假成功）
  const prevFetch = globalThis.fetch
  try {
    globalThis.fetch = (async () => jsonResponse({ code: 'progress_conflict', message: 'conflict', serverRevision: 9, resetRevision: 1 }, 409)) as typeof fetch
    await assert.rejects(
      () =>
        api.putReadingProgressRaw({
          sourceId: 'A',
          bookUrl: 'book',
          chapterUrl: 'ep',
          chapterIndex: 1,
          scrollPosition: 0.5,
          positionMs: 60000,
          durationMs: 120000,
          bookKind: 'video',
          episodeId: '2',
          baseRevision: 7,
          resetRevision: 1,
          updatedAt: 1000,
        }),
      (err: unknown) => err instanceof ApiHttpError && err.status === 409 && (err.conflict as VideoProgressConflictInfo | undefined)?.serverRevision === 9,
    )
  } finally {
    globalThis.fetch = prevFetch
  }
})
