import test from 'node:test'
import assert from 'node:assert/strict'
import React from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { LocalLibraryPage } from '../src/LocalLibraryPage'
import { formatBytes, formatWords } from '../src/localLibraryApi'
import { AppHeader } from '../src/AppHeader'
import { defaultReaderSettings } from '../src/readerSettings'

test('local-library - formatBytes & formatWords helpers', () => {
  assert.equal(formatBytes(0), '0 B')
  assert.equal(formatBytes(1024 * 1024), '1.0 MB')
  assert.equal(formatWords(500), '500 字')
  assert.equal(formatWords(125000), '12.5 万字')
})

test('local-library - LocalLibraryPage renders safely in headless SSR without touching location', () => {
  const html = renderToStaticMarkup(React.createElement(LocalLibraryPage, { onReadBook: () => undefined }))
  assert.match(html, /全部书籍/)
  assert.match(html, /扫描与看板/)
  assert.match(html, /重复管理/)
  assert.match(html, /书库设置/)
  assert.match(html, /增量扫描/)
})

test('local-library - AppHeader places 本地书库 right after 书库 and before 发现', () => {
  const html = renderToStaticMarkup(
    React.createElement(AppHeader, {
      page: 'local-library',
      settings: defaultReaderSettings,
      onSettingsChange: () => undefined,
      onNavigate: () => undefined,
      onLogout: () => undefined,
    }),
  )
  const idxLibrary = html.indexOf('书库')
  const idxLocalLib = html.indexOf('本地书库')
  const idxExplore = html.indexOf('发现')
  assert.ok(idxLibrary > 0 && idxLocalLib > idxLibrary && idxExplore > idxLocalLib, 'Nav order must be 书库 | 本地书库 | 发现')
})
