import test from 'node:test'
import assert from 'node:assert/strict'
import React from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { readFileSync } from 'node:fs'
import {
  buildLocalLibraryReaderHash,
  buildPageNumbers,
  clampPage,
  defaultLocalLibraryBrowseState,
  loadLocalLibraryBrowseState,
  loadOpenInNewTabPref,
  parseJumpPage,
  parseLocalLibraryReaderHash,
  saveLocalLibraryBrowseState,
  saveOpenInNewTabPref,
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

test('local-library pagination - clampPage & parseJumpPage handle bounds and invalid input', () => {
  assert.equal(clampPage(0, 10), 1)
  assert.equal(clampPage(-5, 10), 1)
  assert.equal(clampPage(15, 10), 10)
  assert.equal(clampPage(3, 0), 1)
  assert.equal(clampPage(4.9, 10), 4)

  assert.equal(parseJumpPage('5', 20), 5)
  assert.equal(parseJumpPage(' 99 ', 20), 20)
  assert.equal(parseJumpPage('0', 20), 1)
  assert.equal(parseJumpPage('', 20), null)
  assert.equal(parseJumpPage('abc', 20), null)
  assert.equal(parseJumpPage('-2', 20), null)
  assert.equal(parseJumpPage('3.5', 20), null)
})

test('local-library pagination - buildPageNumbers folds large page counts with ellipsis', () => {
  assert.deepEqual(buildPageNumbers(1, 1), [1])
  assert.deepEqual(buildPageNumbers(3, 7), [1, 2, 3, 4, 5, 6, 7])
  assert.deepEqual(buildPageNumbers(1, 42), [1, 2, 3, 4, 5, 'ellipsis', 42])
  assert.deepEqual(buildPageNumbers(4, 42), [1, 2, 3, 4, 5, 'ellipsis', 42])
  assert.deepEqual(buildPageNumbers(10, 42), [1, 'ellipsis', 9, 10, 11, 'ellipsis', 42])
  assert.deepEqual(buildPageNumbers(40, 42), [1, 'ellipsis', 38, 39, 40, 41, 42])
  assert.deepEqual(buildPageNumbers(42, 42), [1, 'ellipsis', 38, 39, 40, 41, 42])
  // Out-of-range page input still produces valid last-page sequence
  assert.deepEqual(buildPageNumbers(99, 42), [1, 'ellipsis', 38, 39, 40, 41, 42])
})

test('local-library pagination - browse state persists and restores page, filters, sort, and folder across remounts', () => {
  const storage = createMemoryStorage()
  const state = {
    ...defaultLocalLibraryBrowseState(),
    viewMode: 'list' as const,
    showFolderTree: false,
    keyword: '诡秘',
    searchField: 'title' as const,
    category: '玄幻/奇幻',
    selectedFolder: '玄幻/完本',
    format: 'epub',
    parseStatus: 'parsed',
    readStatus: 'reading',
    favoriteFilter: 'true' as const,
    sort: 'random',
    randomSeed: 123456789,
    page: 7,
    pageSize: 96,
    hasCustomPageSize: true,
  }
  saveLocalLibraryBrowseState(state, storage)
  const restored = loadLocalLibraryBrowseState(storage)
  assert.deepEqual(restored, state)

  // Corrupted storage falls back safely
  storage.setItem('legado_local_library_browse_state_v1', '{broken-json')
  assert.deepEqual(loadLocalLibraryBrowseState(storage), defaultLocalLibraryBrowseState())

  // SSR / null storage falls back safely
  assert.deepEqual(loadLocalLibraryBrowseState(null), defaultLocalLibraryBrowseState())
})

test('local-library pagination - openInNewTab preference persists cleanly', () => {
  const storage = createMemoryStorage()
  assert.equal(loadOpenInNewTabPref(storage), false)
  saveOpenInNewTabPref(true, storage)
  assert.equal(loadOpenInNewTabPref(storage), true)
  saveOpenInNewTabPref(false, storage)
  assert.equal(loadOpenInNewTabPref(storage), false)
  assert.equal(loadOpenInNewTabPref(null), false)
})

test('local-library pagination - #reader-local/<id> hash round-trip and non-matching isolation', () => {
  const hash = buildLocalLibraryReaderHash('book-uuid-123/alpha')
  assert.equal(hash, '#reader-local/book-uuid-123%2Falpha')
  assert.equal(parseLocalLibraryReaderHash(hash), 'book-uuid-123/alpha')
  assert.equal(parseLocalLibraryReaderHash('#reader'), null)
  assert.equal(parseLocalLibraryReaderHash('#local-library'), null)
  assert.equal(parseLocalLibraryReaderHash('#reader-local/'), null)
  assert.equal(parseLocalLibraryReaderHash(''), null)
})

test('local-library pagination - LocalLibraryPage renders page bar, jump input, and 新标签阅读 toggle in SSR', () => {
  const html = renderToStaticMarkup(React.createElement(LocalLibraryPage, { onReadBook: () => undefined }))
  assert.match(html, /新标签阅读/)
  assert.match(html, /跳转到指定页码/)
  assert.match(html, />跳转</)
  assert.match(html, /class="page-num active"/)
})

test('local-library pagination - keeps viewport on page changes and renders compact top pager', () => {
  const html = renderToStaticMarkup(React.createElement(LocalLibraryPage, { onReadBook: () => undefined }))
  const pageSrc = readFileSync(new URL('../src/LocalLibraryPage.tsx', import.meta.url), 'utf8')

  // The compact pager is above the book grid and the full pager remains below it.
  assert.equal((html.match(/class="local-lib-pagination(?: compact)?"/g) ?? []).length, 2)
  assert.match(html, /class="local-lib-pagination compact"/)
  assert.match(pageSrc, /顶部提供紧凑快捷入口/)

  // Pagination must preserve the current viewport instead of scrolling the whole page.
  assert.doesNotMatch(pageSrc, /scrollBooksToTop/)
  const goToPageBlock = pageSrc.match(/const goToPage = useCallback\([\s\S]*?\n  \}, \[loadingBooks, page, pendingPage, totalPages\]\)/)?.[0] ?? ''
  assert.ok(goToPageBlock.includes('setPage(next)'))
  assert.doesNotMatch(goToPageBlock, /scrollIntoView|window\.scrollTo/)
  assert.match(pageSrc, /if \(loadingBooks \|\| pendingPage !== null\) return/)
  assert.match(pageSrc, /if \(silent && booksLoadingRef\.current\) return/)
  assert.match(pageSrc, /loadingLabel=\{pendingPage \? `正在加载第 \$\{pendingPage\} 页…`/)
})

test('local-library new-tab deep link - main.tsx resolves #reader-local/<id> into openReader without breaking #reader guard', () => {
  const mainSource = readFileSync(new URL('../src/main.tsx', import.meta.url), 'utf8')
  assert.ok(mainSource.includes('parseLocalLibraryReaderHash(location.hash)'), 'main.tsx must parse #reader-local/<id> hashes')
  assert.ok(mainSource.includes('pendingLocalBookId'), 'main.tsx must track pendingLocalBookId for new-tab loading')
  assert.ok(mainSource.includes("history.replaceState(null, '', '#local-library')"), 'Failed local deep link must fall back cleanly to #local-library')
})
