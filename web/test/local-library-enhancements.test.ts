import test from 'node:test'
import assert from 'node:assert/strict'
import React from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { readFileSync } from 'node:fs'
import {
  TOC_REGEX_PRESETS,
  WORD_RANGE_OPTIONS,
  defaultLocalLibraryBrowseState,
  hasActiveBrowseFilters,
  loadLocalLibraryBrowseState,
  saveLocalLibraryBrowseState,
  wordRangeToBounds,
} from '../src/localLibraryPagination'
import { LocalLibraryPage } from '../src/LocalLibraryPage'

function createMemoryStorage() {
  const map = new Map<string, string>()
  return {
    getItem(key: string) {
      return map.has(key) ? map.get(key)! : null
    },
    setItem(key: string, value: string) {
      map.set(key, String(value))
    },
  }
}

test('local-library enhancements - wordRangeToBounds maps all scale buckets accurately', () => {
  assert.deepEqual(wordRangeToBounds('all'), {})
  assert.deepEqual(wordRangeToBounds('short'), { maxWords: 199_999 })
  assert.deepEqual(wordRangeToBounds('medium'), { minWords: 200_000, maxWords: 999_999 })
  assert.deepEqual(wordRangeToBounds('long'), { minWords: 1_000_000, maxWords: 2_999_999 })
  assert.deepEqual(wordRangeToBounds('epic'), { minWords: 3_000_000 })
  assert.equal(WORD_RANGE_OPTIONS.length, 5)
})

test('local-library enhancements - hasActiveBrowseFilters detects every filter dimension', () => {
  const base = defaultLocalLibraryBrowseState()
  assert.equal(hasActiveBrowseFilters(base), false)
  assert.equal(hasActiveBrowseFilters({ ...base, keyword: '  诡秘 ' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, category: '玄幻' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, selectedFolder: '玄幻/完本' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, format: 'epub' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, parseStatus: 'failed' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, readStatus: 'reading' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, favoriteFilter: 'true' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, inShelfFilter: 'false' }), true)
  assert.equal(hasActiveBrowseFilters({ ...base, wordRange: 'long' }), true)
})

test('local-library enhancements - inShelfFilter & wordRange persist and migrate cleanly from legacy state', () => {
  const storage = createMemoryStorage()
  const state = {
    ...defaultLocalLibraryBrowseState(),
    inShelfFilter: 'true' as const,
    wordRange: 'epic' as const,
    sort: 'size_asc',
    page: 3,
  }
  saveLocalLibraryBrowseState(state, storage)
  assert.deepEqual(loadLocalLibraryBrowseState(storage), state)

  // Legacy saved state without inShelfFilter/wordRange defaults safely
  storage.setItem(
    'legado_local_library_browse_state_v1',
    JSON.stringify({ keyword: '旧状态', page: 2, sort: 'size_desc' }),
  )
  const migrated = loadLocalLibraryBrowseState(storage)
  assert.equal(migrated.keyword, '旧状态')
  assert.equal(migrated.page, 2)
  assert.equal(migrated.inShelfFilter, 'all')
  assert.equal(migrated.wordRange, 'all')
})

test('local-library enhancements - TOC_REGEX_PRESETS patterns are valid regular expressions', () => {
  assert.ok(TOC_REGEX_PRESETS.length >= 5)
  assert.equal(TOC_REGEX_PRESETS[0].pattern, '')
  for (const preset of TOC_REGEX_PRESETS) {
    assert.ok(preset.label.trim().length > 0)
    if (preset.pattern) {
      const re = new RegExp(preset.pattern, 'i')
      assert.ok(re instanceof RegExp)
    }
  }
  const numericRe = new RegExp(TOC_REGEX_PRESETS.find(p => p.id === 'numeric_dot')!.pattern, 'i')
  assert.ok(numericRe.test('001. 序幕'))
  assert.ok(numericRe.test('12、决战'))
})

test('local-library enhancements - LocalLibraryPage renders new filter selects and sort options in SSR', () => {
  const html = renderToStaticMarkup(React.createElement(LocalLibraryPage, { onReadBook: () => undefined, theme: 'night' }))
  assert.match(html, /全部书架状态/)
  assert.match(html, /已加书架/)
  assert.match(html, /全部字数/)
  assert.match(html, /文件从小到大/)
  assert.match(html, /文件从大到小/)
})

test('local-library enhancements - source contracts for in-book search, TOC preview, anomaly cleanup, and explicit button types', () => {
  const pageSrc = readFileSync(new URL('../src/LocalLibraryPage.tsx', import.meta.url), 'utf8')
  const apiSrc = readFileSync(new URL('../src/localLibraryApi.ts', import.meta.url), 'utf8')

  // In-book search reuses GlobalSearchModal with content + toc modes
  assert.match(pageSrc, /<GlobalSearchModal[\s\S]*?modes=\{\['content', 'toc'\]\}/)
  assert.match(pageSrc, /书内搜索/)

  // Read-only TOC preview wired
  assert.match(pageSrc, /localLibraryApi\.previewBookToc\(/)
  assert.match(pageSrc, /试分章预览/)
  assert.match(apiSrc, /\/api\/local-library\/books\/\$\{encodeURIComponent\(id\)\}\/preview-toc/)

  // Anomaly governance & DB-only missing cleanup wired
  assert.match(pageSrc, /异常与失效记录治理/)
  assert.match(pageSrc, /localLibraryApi\.listAnomalies\(/)
  assert.match(pageSrc, /localLibraryApi\.cleanupMissing\(/)
  assert.match(apiSrc, /\/api\/local-library\/anomalies\/cleanup-missing/)

  // Book-list polish keeps actions consistent and covers resilient
  assert.match(pageSrc, /LocalLibraryCoverImage/)
  assert.match(pageSrc, /decoding="async"/)
  assert.ok(pageSrc.includes('onError={() => setFailed(true)}'))
  assert.ok(pageSrc.includes("aria-label={`${book.isFavorite ? '取消收藏' : '收藏'} ${book.title}`}"))
  assert.ok(pageSrc.includes('aria-label={`选择 ${book.title}`}'))

  // Mobile filter collapse and stale-list loading/error recovery
  assert.match(pageSrc, /local-lib-filter-toggle/)
  assert.match(pageSrc, /aria-controls="local-library-advanced-filters"/)
  assert.match(pageSrc, /local-lib-loading-overlay/)
  assert.match(pageSrc, /local-lib-error-banner/)
  assert.match(pageSrc, /setSearchField\(e\.target\.value as 'all' \| 'title' \| 'author'\)[\s\S]*?setPage\(1\)/)

  // Every <button> tag in LocalLibraryPage.tsx must declare an explicit type attribute
  const buttonTags = pageSrc.match(/<button\b[^>]*>/g) ?? []
  assert.ok(buttonTags.length > 0)
  const missingType = buttonTags.filter(tag => !/\btype=/.test(tag))
  assert.deepEqual(missingType, [], `Buttons missing explicit type attribute: ${missingType.join(', ')}`)
})

test('local-library enhancements - request and progress race guards stay wired', () => {
  const pageSrc = readFileSync(new URL('../src/LocalLibraryPage.tsx', import.meta.url), 'utf8')
  const apiSrc = readFileSync(new URL('../src/localLibraryApi.ts', import.meta.url), 'utf8')

  assert.match(apiSrc, /new AbortController\(\)/)
  assert.match(apiSrc, /timeoutMs \?\? 30_000/)
  assert.match(apiSrc, /onReconnect\?\./)
  assert.match(apiSrc, /retryCount/)
  assert.match(pageSrc, /booksRequestIdRef/)
  assert.match(pageSrc, /booksAbortRef\.current\?\.abort\(\)/)
  assert.match(pageSrc, /pendingMutationIdsRef/)
  assert.match(pageSrc, /sseRefreshRef\.current\('final'\)/)
})
