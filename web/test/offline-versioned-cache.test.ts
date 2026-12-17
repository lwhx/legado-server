import test from 'node:test'
import assert from 'node:assert/strict'
import { api } from '../src/api.ts'
import {
  clearAllOffline,
  getOfflineChapter,
  putOfflineChapter,
} from '../src/offlineStorage.ts'

// Lightweight in-memory IndexedDB mock for Node test runner
class MockReq {
  result: any = null
  error: any = null
  onsuccess: ((e: any) => void) | null = null
  onerror: ((e: any) => void) | null = null
}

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

test('batch2-7 api.content must NOT fall back to cached v1 on HTTP 404, 500, or AbortError, and must enforce contentVersion/tocRevision on offline fallback', async () => {
  installMocks()

  const sourceId = 'loc_book'
  const bookUrl = `local://lib/book-ver-${Date.now()}`
  const chapterUrl = `${bookUrl}/chapter/0`
  const origFetch = globalThis.fetch

  try {
    // 1. 正常拉取版本 1 并缓存到本机离线池
    globalThis.fetch = (async () =>
      new Response(
        JSON.stringify({ title: '第一章 V1', content: '版本1正文内容', contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )) as typeof fetch

    const v1Res = await api.content(sourceId, chapterUrl, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    assert.equal(v1Res.content, '版本1正文内容')
    await new Promise(r => setTimeout(r, 20))

    // 2. HTTP 404 明确服务错误：绝不能静默回退到版本 1！
    globalThis.fetch = (async () =>
      new Response(JSON.stringify({ code: 'not_found', message: '章节不存在' }), {
        status: 404,
        headers: { 'Content-Type': 'application/json' },
      })) as typeof fetch
    await assert.rejects(
      () => api.content(sourceId, chapterUrl, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
      /章节不存在/,
      'HTTP 404 must surface error instead of falling back to cached v1',
    )

    // 3. HTTP 500 明确服务错误：绝不能静默回退到版本 1！
    globalThis.fetch = (async () =>
      new Response(JSON.stringify({ code: 'internal_error', message: '服务器内部错误' }), {
        status: 500,
        headers: { 'Content-Type': 'application/json' },
      })) as typeof fetch
    await assert.rejects(
      () => api.content(sourceId, chapterUrl, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
      /服务器内部错误/,
      'HTTP 500 must surface error instead of falling back to cached v1',
    )

    // 4. 主动取消（AbortController）：必须直接终止，绝不能回退到版本 1！
    const ac = new AbortController()
    globalThis.fetch = (async (_url: any, init?: RequestInit) => {
      if (init?.signal?.aborted) {
        const err = new Error('The operation was aborted.')
        err.name = 'AbortError'
        throw err
      }
      throw new Error('unexpected')
    }) as typeof fetch
    ac.abort()
    await assert.rejects(
      () => api.content(sourceId, chapterUrl, bookUrl, ac.signal, { contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
      (err: any) => err?.name === 'AbortError',
      'Aborted request must reject with AbortError without offline fallback',
    )

    // 5. 同版本断网（TypeError: Failed to fetch）：允许回退到已缓存版本 1，并标记 fromOfflineCache=true
    globalThis.fetch = (async () => {
      throw new TypeError('Failed to fetch')
    }) as typeof fetch
    const offlineSameVer = await api.content(sourceId, chapterUrl, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    assert.equal(offlineSameVer.content, '版本1正文内容')
    assert.equal(offlineSameVer.fromOfflineCache, true, 'Offline fallback must indicate fromOfflineCache=true')

    // 6. 换版后断网（文件替换 contentVersion=2 或换分章规则 tocRevision 变了）：绝不能返回旧版 v1！
    await assert.rejects(
      () => api.content(sourceId, chapterUrl, bookUrl, undefined, { contentVersion: 2, tocRevision: 'v2:3:bbbb' }),
      TypeError,
      'Offline fallback with newer contentVersion must NOT return stale v1 content',
    )
    await assert.rejects(
      () => api.content(sourceId, chapterUrl, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:5:cccc' }),
      TypeError,
      'Offline fallback with changed tocRevision (e.g. new TOC regex) must NOT return stale v1 content',
    )

    // 7. 正常请求返回版本 2：写入版本 2 并自动让该书旧版本离线缓存失效
    await putOfflineChapter(sourceId, bookUrl, `${bookUrl}/chapter/1`, '第二章 V1', '旧版第二章', { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    globalThis.fetch = (async () =>
      new Response(
        JSON.stringify({ title: '第一章 V2', content: '版本2全新正文', contentVersion: 2, tocRevision: 'v2:3:bbbb' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )) as typeof fetch
    const v2Res = await api.content(sourceId, chapterUrl, bookUrl, undefined, { contentVersion: 2, tocRevision: 'v2:3:bbbb' })
    assert.equal(v2Res.content, '版本2全新正文')
    await new Promise(r => setTimeout(r, 30))

    // 旧版 chapter/1 必须已被失效清除
    const staleCh1 = await getOfflineChapter(sourceId, bookUrl, `${bookUrl}/chapter/1`)
    assert.equal(staleCh1, null, 'Stale chapters from previous version must be invalidated when v2 takes effect')
  } finally {
    globalThis.fetch = origFetch
  }
})
