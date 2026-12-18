import test from 'node:test'
import assert from 'node:assert/strict'
import { api } from '../src/api.ts'
import { getOfflineChapter } from '../src/offlineStorage.ts'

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

function makeDeferred<T>() {
  let resolve!: (val: T) => void
  let reject!: (err: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

test('round5-p1-1a late v1 response for DIFFERENT chapter must NOT clear v2 offline cache or write stale v1 content', async () => {
  installMocks()
  const sourceId = 'loc_book'
  const bookUrl = `local://lib/race-diff-${Date.now()}`
  const ch1Url = `${bookUrl}/chapter/0`
  const ch2Url = `${bookUrl}/chapter/1`
  const origFetch = globalThis.fetch

  try {
    const v1Gate = makeDeferred<Response>()

    // 1. TOC loads v1, then ch1 (v1) is requested and hangs
    globalThis.fetch = (async (url: any, init?: RequestInit) => {
      const urlStr = String(url)
      if (urlStr.includes('/api/books/chapters')) {
        return new Response(
          JSON.stringify([
            { index: 0, title: '第一章 V1', url: ch1Url, contentVersion: 1, tocRevision: 'v1:2:aaaa' },
            { index: 1, title: '第二章 V1', url: ch2Url, contentVersion: 1, tocRevision: 'v1:2:aaaa' },
          ]),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      const body = init?.body ? JSON.parse(String(init.body)) : {}
      if (body.chapterUrl === ch1Url) {
        return v1Gate.promise
      }
      return new Response(
        JSON.stringify({ title: '第二章 V2', content: '版本2新正文内容', contentVersion: 2, tocRevision: 'v2:3:bbbb' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    await api.chapters(sourceId, `${bookUrl}/toc`)
    const pendingV1Ch1 = api.content(sourceId, ch1Url, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })

    // 2. Switch to v2 via TOC refresh, then fetch ch2 (v2) first
    globalThis.fetch = (async (url: any, init?: RequestInit) => {
      const urlStr = String(url)
      if (urlStr.includes('/api/books/chapters')) {
        return new Response(
          JSON.stringify([
            { index: 0, title: '第一章 V2', url: ch1Url, contentVersion: 2, tocRevision: 'v2:3:bbbb' },
            { index: 1, title: '第二章 V2', url: ch2Url, contentVersion: 2, tocRevision: 'v2:3:bbbb' },
          ]),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      const body = init?.body ? JSON.parse(String(init.body)) : {}
      if (body.chapterUrl === ch2Url) {
        return new Response(
          JSON.stringify({ title: '第二章 V2', content: '版本2新正文内容', contentVersion: 2, tocRevision: 'v2:3:bbbb' }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      throw new Error('unexpected fetch')
    }) as typeof fetch

    await api.chapters(sourceId, `${bookUrl}/toc`)
    const v2Ch2Res = await api.content(sourceId, ch2Url, bookUrl, undefined, { contentVersion: 2, tocRevision: 'v2:3:bbbb' })
    assert.equal(v2Ch2Res.content, '版本2新正文内容')
    const cachedV2Before = await getOfflineChapter(sourceId, bookUrl, ch2Url, { contentVersion: 2, tocRevision: 'v2:3:bbbb' })
    assert.equal(cachedV2Before?.content, '版本2新正文内容')

    // 3. Release late v1 ch1 response
    v1Gate.resolve(
      new Response(
        JSON.stringify({ title: '第一章 V1', content: '旧版本1正文内容', contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    const lateRes = await pendingV1Ch1
    await new Promise(r => setTimeout(r, 30))

    assert.equal((lateRes as any).versionMismatch, true, 'Late v1 response must be flagged as versionMismatch')
    const cachedV2After = await getOfflineChapter(sourceId, bookUrl, ch2Url, { contentVersion: 2, tocRevision: 'v2:3:bbbb' })
    assert.equal(cachedV2After?.content, '版本2新正文内容', 'v2 cached ch2 MUST survive late v1 ch1 response')
    const cachedV1After = await getOfflineChapter(sourceId, bookUrl, ch1Url, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    assert.equal(cachedV1After, null, 'Late v1 ch1 MUST NOT be written into offline cache')
  } finally {
    globalThis.fetch = origFetch
  }
})

test('round5-p1-1b late v1 response for SAME chapter must NOT overwrite v2 cached content', async () => {
  installMocks()
  const sourceId = 'loc_book'
  const bookUrl = `local://lib/race-same-${Date.now()}`
  const ch1Url = `${bookUrl}/chapter/0`
  const origFetch = globalThis.fetch

  try {
    const v1Gate = makeDeferred<Response>()
    let reqCount = 0
    globalThis.fetch = (async () => {
      reqCount++
      if (reqCount === 1) return v1Gate.promise
      return new Response(
        JSON.stringify({ title: '第一章 V2', content: '同章新版V2正文', contentVersion: 2, tocRevision: 'v2:2:bbbb' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    const p1 = api.content(sourceId, ch1Url, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    const p2 = api.content(sourceId, ch1Url, bookUrl, undefined, { contentVersion: 2, tocRevision: 'v2:2:bbbb' })
    await p2

    v1Gate.resolve(
      new Response(
        JSON.stringify({ title: '第一章 V1', content: '同章旧版V1正文', contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    await p1
    await new Promise(r => setTimeout(r, 30))

    const cachedV2 = await getOfflineChapter(sourceId, bookUrl, ch1Url, { contentVersion: 2, tocRevision: 'v2:2:bbbb' })
    assert.equal(cachedV2?.content, '同章新版V2正文', 'Same-chapter v2 cache must NOT be overwritten by late v1 response')
    const cachedV1 = await getOfflineChapter(sourceId, bookUrl, ch1Url, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    assert.equal(cachedV1, null, 'Late v1 must not replace v2 entry')
  } finally {
    globalThis.fetch = origFetch
  }
})

test('round5-p1-1c changing ONLY custom TOC regex (same contentVersion, new tocRevision) must reject late old-tocRevision response', async () => {
  installMocks()
  const sourceId = 'loc_book'
  const bookUrl = `local://lib/race-regex-${Date.now()}`
  const ch1Url = `${bookUrl}/chapter/0`
  const ch2Url = `${bookUrl}/chapter/1`
  const origFetch = globalThis.fetch

  try {
    const revAGate = makeDeferred<Response>()
    let phase = 'revA'
    globalThis.fetch = (async (url: any, init?: RequestInit) => {
      const urlStr = String(url)
      if (urlStr.includes('/api/books/chapters')) {
        const rev = phase === 'revA' ? 'v1:10:aaaa11' : 'v1:25:bbbb22'
        return new Response(
          JSON.stringify([
            { index: 0, title: '第一章', url: ch1Url, contentVersion: 1, tocRevision: rev },
            { index: 1, title: '第二章', url: ch2Url, contentVersion: 1, tocRevision: rev },
          ]),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      const body = init?.body ? JSON.parse(String(init.body)) : {}
      if (body.chapterUrl === ch1Url) return revAGate.promise
      return new Response(
        JSON.stringify({ title: '第二章 新规则', content: '新分章规则正文', contentVersion: 1, tocRevision: 'v1:25:bbbb22' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    await api.chapters(sourceId, `${bookUrl}/toc`)
    const lateOldRegexReq = api.content(sourceId, ch1Url, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:10:aaaa11' })

    // Switch TOC regex (same contentVersion=1, new tocRevision=v1:25:bbbb22)
    phase = 'revB'
    await api.chapters(sourceId, `${bookUrl}/toc`)
    await api.content(sourceId, ch2Url, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:25:bbbb22' })

    // Release old tocRevision response late
    revAGate.resolve(
      new Response(
        JSON.stringify({ title: '第一章 旧规则', content: '旧分章规则正文', contentVersion: 1, tocRevision: 'v1:10:aaaa11' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    const lateRes = await lateOldRegexReq
    await new Promise(r => setTimeout(r, 30))

    assert.equal((lateRes as any).versionMismatch, true, 'Late old-tocRevision response must report versionMismatch')
    const cachedRevB = await getOfflineChapter(sourceId, bookUrl, ch2Url, { contentVersion: 1, tocRevision: 'v1:25:bbbb22' })
    assert.equal(cachedRevB?.content, '新分章规则正文', 'New tocRevision cache must NOT be cleared by late old tocRevision response')
    const cachedRevA = await getOfflineChapter(sourceId, bookUrl, ch1Url, { contentVersion: 1, tocRevision: 'v1:10:aaaa11' })
    assert.equal(cachedRevA, null, 'Late old tocRevision chapter must NOT be written into cache')
  } finally {
    globalThis.fetch = origFetch
  }
})

test('round5-p1-1d aborted in-flight request must NOT touch active version or IndexedDB cache', async () => {
  installMocks()
  const sourceId = 'loc_book'
  const bookUrl = `local://lib/race-abort-${Date.now()}`
  const ch1Url = `${bookUrl}/chapter/0`
  const ch2Url = `${bookUrl}/chapter/1`
  const origFetch = globalThis.fetch

  try {
    const gate = makeDeferred<Response>()
    globalThis.fetch = (async (_url: any, init?: RequestInit) => {
      const body = init?.body ? JSON.parse(String(init.body)) : {}
      if (body.chapterUrl === ch2Url) {
        return new Response(
          JSON.stringify({ title: '第二章 V2', content: '有效V2正文', contentVersion: 2, tocRevision: 'v2:2:bbbb' }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      return gate.promise
    }) as typeof fetch

    await api.content(sourceId, ch2Url, bookUrl, undefined, { contentVersion: 2, tocRevision: 'v2:2:bbbb' })

    const ac = new AbortController()
    const inflight = api.content(sourceId, ch1Url, bookUrl, ac.signal, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    ac.abort()
    gate.resolve(
      new Response(
        JSON.stringify({ title: '第一章 V1', content: '被取消请求不应入库', contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )

    await assert.rejects(() => inflight, (err: any) => err?.name === 'AbortError')
    await new Promise(r => setTimeout(r, 20))

    assert.equal((await getOfflineChapter(sourceId, bookUrl, ch2Url, { contentVersion: 2, tocRevision: 'v2:2:bbbb' }))?.content, '有效V2正文')
    assert.equal(await getOfflineChapter(sourceId, bookUrl, ch1Url), null)
  } finally {
    globalThis.fetch = origFetch
  }
})

test('round5-p1-1e two browser tabs sharing localStorage/IndexedDB: Tab B switching to v2 blocks Tab A late v1 commit', async () => {
  installMocks()
  const sourceId = 'loc_book'
  const bookUrl = `local://lib/race-tabs-${Date.now()}`
  const ch1Url = `${bookUrl}/chapter/0`
  const ch2Url = `${bookUrl}/chapter/1`
  const origFetch = globalThis.fetch

  try {
    const tabAGate = makeDeferred<Response>()
    let phase = 'tabA-v1'
    globalThis.fetch = (async (url: any, init?: RequestInit) => {
      const urlStr = String(url)
      if (urlStr.includes('/api/books/chapters')) {
        if (phase === 'tabA-v1') {
          return new Response(
            JSON.stringify([{ index: 0, title: '第一章 V1', url: ch1Url, contentVersion: 1, tocRevision: 'v1:2:aaaa' }]),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          )
        }
        return new Response(
          JSON.stringify([
            { index: 0, title: '第一章 V2', url: ch1Url, contentVersion: 2, tocRevision: 'v2:4:cccc' },
            { index: 1, title: '第二章 V2', url: ch2Url, contentVersion: 2, tocRevision: 'v2:4:cccc' },
          ]),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        )
      }
      const body = init?.body ? JSON.parse(String(init.body)) : {}
      if (body.chapterUrl === ch1Url) return tabAGate.promise
      return new Response(
        JSON.stringify({ title: '第二章 V2', content: '标签页B缓存的新版正文', contentVersion: 2, tocRevision: 'v2:4:cccc' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      )
    }) as typeof fetch

    // Tab A loads v1 TOC and starts fetching ch1
    await api.chapters(sourceId, `${bookUrl}/toc`)
    const tabARequest = api.content(sourceId, ch1Url, bookUrl, undefined, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })

    // Simulate Tab B (separate JS context sharing localStorage) writing v2 registry state & caching ch2
    phase = 'tabB-v2'
    await api.chapters(sourceId, `${bookUrl}/toc`)
    await api.content(sourceId, ch2Url, bookUrl, undefined, { contentVersion: 2, tocRevision: 'v2:4:cccc' })

    // Tab A's old v1 response arrives late
    tabAGate.resolve(
      new Response(
        JSON.stringify({ title: '第一章 V1', content: '标签页A晚到的旧正文', contentVersion: 1, tocRevision: 'v1:2:aaaa' }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    const tabARes = await tabARequest
    await new Promise(r => setTimeout(r, 30))

    assert.equal((tabARes as any).versionMismatch, true, 'Tab A late v1 response must detect cross-tab version advance')
    const cachedByTabB = await getOfflineChapter(sourceId, bookUrl, ch2Url, { contentVersion: 2, tocRevision: 'v2:4:cccc' })
    assert.equal(cachedByTabB?.content, '标签页B缓存的新版正文', 'Tab B v2 cache must remain intact')
    const pollutedByTabA = await getOfflineChapter(sourceId, bookUrl, ch1Url, { contentVersion: 1, tocRevision: 'v1:2:aaaa' })
    assert.equal(pollutedByTabA, null, 'Tab A late v1 response must NOT pollute IndexedDB')
  } finally {
    globalThis.fetch = origFetch
  }
})
