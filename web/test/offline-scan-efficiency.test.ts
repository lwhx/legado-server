import test from 'node:test'
import assert from 'node:assert/strict'
import { api } from '../src/api.ts'
import {
  getOfflineChapter,
  getOfflineInvalidationDiagnostics,
  resetOfflineInvalidationDiagnostics,
} from '../src/offlineStorage.ts'

class MockReq {
  result: any = null
  error: any = null
  onsuccess: ((e: any) => void) | null = null
  onerror: ((e: any) => void) | null = null
}

let rawOpenCursorCalls = 0
let rawCursorSteps = 0

class MockCursor {
  records: any[]
  idx = 0
  req: MockReq
  constructor(records: any[], req: MockReq) {
    this.records = records
    this.req = req
  }
  get value() { return this.records[this.idx] }
  get primaryKey() { return this.records[this.idx]?.key }
  delete() {
    const req = new MockReq()
    setTimeout(() => req.onsuccess?.({ target: req }), 0)
    return req
  }
  continue() {
    rawCursorSteps++
    this.idx++
    setTimeout(() => {
      this.req.result = this.idx < this.records.length ? this : null
      this.req.onsuccess?.({ target: this.req })
    }, 0)
  }
}

class MockStore {
  data = new Map<string, any>()
  put(value: any) {
    this.data.set(String(value.key), value)
    const req = new MockReq()
    req.result = value.key
    setTimeout(() => req.onsuccess?.({ target: req }), 0)
    return req
  }
  get(key: any) {
    const req = new MockReq()
    req.result = this.data.get(String(key))
    setTimeout(() => req.onsuccess?.({ target: req }), 0)
    return req
  }
  delete(key: any) {
    this.data.delete(String(key))
    const req = new MockReq()
    setTimeout(() => req.onsuccess?.({ target: req }), 0)
    return req
  }
  clear() {
    this.data.clear()
    const req = new MockReq()
    setTimeout(() => req.onsuccess?.({ target: req }), 0)
    return req
  }
  index(_name: string) {
    return {
      openCursor: (range?: any) => this.openCursor(range),
      openKeyCursor: (range?: any) => this.openCursor(range),
    }
  }
  openCursor(range?: any) {
    rawOpenCursorCalls++
    const req = new MockReq()
    let records = Array.from(this.data.values())
    if (Array.isArray(range) && range.length === 2) {
      records = records.filter(r => r.sourceId === range[0] && r.bookUrl === range[1])
    }
    setTimeout(() => {
      req.result = records.length > 0 ? new MockCursor(records, req) : null
      req.onsuccess?.({ target: req })
    }, 0)
    return req
  }
}

function installMocks() {
  if (typeof (globalThis as any).indexedDB === 'undefined') {
    const store = new MockStore()
    const db = {
      objectStoreNames: { contains: (n: string) => n === 'chapters' },
      createObjectStore: () => store,
      transaction: () => ({ objectStore: () => store }),
    }
    ;(globalThis as any).indexedDB = {
      open: () => {
        const req = new MockReq()
        req.result = db
        setTimeout(() => req.onsuccess?.({ target: req }), 0)
        return req
      },
    }
    ;(globalThis as any).IDBKeyRange = { only: (v: any) => v }
  }
  if (typeof (globalThis as any).localStorage === 'undefined') {
    const ls = new Map<string, string>()
    ;(globalThis as any).localStorage = {
      getItem: (k: string) => ls.get(k) ?? null,
      setItem: (k: string, v: string) => ls.set(k, String(v)),
      removeItem: (k: string) => ls.delete(k),
      clear: () => ls.clear(),
    }
  }
}

test('round5-p2-5 caching 100 consecutive chapters at same version must NOT linearly scan IndexedDB per chapter', async () => {
  installMocks()
  resetOfflineInvalidationDiagnostics()
  rawOpenCursorCalls = 0
  rawCursorSteps = 0

  const sourceId = 'loc_book'
  const bookUrl = `local://lib/scan-eff-${Date.now()}`
  const origFetch = globalThis.fetch

  try {
    let activeVer = { contentVersion: 1, tocRevision: 'v1:100:aaaa11' }
    globalThis.fetch = (async (url: any, init?: RequestInit) => {
      const urlStr = String(url)
      if (urlStr.includes('/api/books/chapters')) {
        return new Response(
          JSON.stringify(
            Array.from({ length: 100 }, (_, i) => ({
              index: i,
              title: `第${i + 1}章`,
              url: `${bookUrl}/chapter/${i}`,
              contentVersion: activeVer.contentVersion,
              tocRevision: activeVer.tocRevision,
            })),
          ),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      const body = init?.body ? JSON.parse(String(init.body)) : {}
      return new Response(
        JSON.stringify({
          title: `章节 ${body.chapterUrl}`,
          content: `版本${activeVer.contentVersion}正文 ${body.chapterUrl}`,
          contentVersion: activeVer.contentVersion,
          tocRevision: activeVer.tocRevision,
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    await api.chapters(sourceId, `${bookUrl}/toc`)

    // 连续请求 100 个不同章节（同版本 v1）
    for (let i = 0; i < 100; i++) {
      const res = await api.content(sourceId, `${bookUrl}/chapter/${i}`, bookUrl, undefined, activeVer)
      assert.equal(res.versionMismatch, false)
    }

    const diagAfter100 = getOfflineInvalidationDiagnostics()
    assert.ok(
      diagAfter100.scanCount <= 1,
      `Expected <= 1 book invalidation scan across 100 same-version chapters, got ${diagAfter100.scanCount}`,
    )
    assert.ok(
      diagAfter100.cursorSteps <= 1,
      `Expected O(1) cursor steps across 100 same-version chapters (was 4950 before fix), got ${diagAfter100.cursorSteps}`,
    )

    // 确认所有 100 章均成功落入离线缓存
    const sample0 = await getOfflineChapter(sourceId, bookUrl, `${bookUrl}/chapter/0`, activeVer)
    const sample99 = await getOfflineChapter(sourceId, bookUrl, `${bookUrl}/chapter/99`, activeVer)
    assert.ok(sample0?.content.includes('版本1正文'))
    assert.ok(sample99?.content.includes('版本1正文'))

    // 真正切换至版本 v2：只清理一次旧版本（100 条 v1），后续 50 章同版写入零清理扫描
    resetOfflineInvalidationDiagnostics()
    activeVer = { contentVersion: 2, tocRevision: 'v2:100:bbbb22' }
    await api.chapters(sourceId, `${bookUrl}/toc`)
    const diagAfterSwitch = getOfflineInvalidationDiagnostics()
    assert.equal(diagAfterSwitch.scanCount, 1, 'Switching v1->v2 should perform exactly one invalidation scan')

    for (let i = 0; i < 50; i++) {
      await api.content(sourceId, `${bookUrl}/chapter/${i}`, bookUrl, undefined, activeVer)
    }
    const diagAfterV2Reads = getOfflineInvalidationDiagnostics()
    assert.equal(
      diagAfterV2Reads.scanCount,
      1,
      `Subsequent 50 same-version v2 chapters must add 0 invalidation scans, got ${diagAfterV2Reads.scanCount}`,
    )

    // 旧版 v1 的第 99 章应已被清掉，新版 v2 的第 49 章可读
    assert.equal(await getOfflineChapter(sourceId, bookUrl, `${bookUrl}/chapter/99`, { contentVersion: 1, tocRevision: 'v1:100:aaaa11' }), null)
    assert.ok((await getOfflineChapter(sourceId, bookUrl, `${bookUrl}/chapter/49`, activeVer))?.content.includes('版本2正文'))
  } finally {
    globalThis.fetch = origFetch
  }
})
