import test from 'node:test'
import assert from 'node:assert/strict'
import React from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { LocalLibraryPage } from '../src/LocalLibraryPage'
import { buildFolderTree, LocalLibraryFolderTree } from '../src/LocalLibraryFolderTree'
import { formatBytes, formatWords } from '../src/localLibraryApi'
import { AppHeader } from '../src/AppHeader'
import { defaultReaderSettings } from '../src/readerSettings'

test('local-library - formatBytes & formatWords helpers', () => {
  assert.equal(formatBytes(0), '0 B')
  assert.equal(formatBytes(1024 * 1024), '1.0 MB')
  assert.equal(formatWords(500), '500 字')
  assert.equal(formatWords(125000), '12.5 万字')
})

test('local-library - buildFolderTree constructs multi-level hierarchy with missing intermediate parents', () => {
  const roots = buildFolderTree([
    { path: '玄幻', name: '玄幻', parentPath: null, bookCount: 5 },
    { path: '玄幻/东方/经典', name: '经典', parentPath: '玄幻/东方', bookCount: 2 },
    { path: '科幻/太空歌剧', name: '太空歌剧', parentPath: '科幻', bookCount: 3 },
  ])
  assert.equal(roots.length, 2)
  const xuanhuan = roots.find(r => r.path === '玄幻')
  assert.ok(xuanhuan)
  assert.equal(xuanhuan.bookCount, 5)
  assert.equal(xuanhuan.children.length, 1)
  assert.equal(xuanhuan.children[0].path, '玄幻/东方')
  assert.equal(xuanhuan.children[0].children[0].path, '玄幻/东方/经典')
  assert.equal(xuanhuan.children[0].children[0].bookCount, 2)
})

test('local-library - LocalLibraryFolderTree renders safely in SSR', () => {
  const html = renderToStaticMarkup(
    React.createElement(LocalLibraryFolderTree, {
      nodes: [
        { path: '玄幻', name: '玄幻', parentPath: null, bookCount: 4 },
        { path: '玄幻/古典', name: '古典', parentPath: '玄幻', bookCount: 2 },
      ],
      selectedFolder: '玄幻',
      totalBooks: 4,
      onSelectFolder: () => undefined,
    }),
  )
  assert.match(html, /文件夹目录/)
  assert.match(html, /全部目录/)
  assert.match(html, /玄幻/)
  assert.match(html, /展开/)
  assert.match(html, /折叠/)
})

test('local-library - LocalLibraryPage renders safely in headless SSR without touching location', () => {
  const html = renderToStaticMarkup(React.createElement(LocalLibraryPage, { onReadBook: () => undefined }))
  assert.match(html, /全部书籍/)
  assert.match(html, /扫描与看板/)
  assert.match(html, /重复管理/)
  assert.match(html, /书库设置/)
  assert.match(html, /增量扫描/)
  assert.match(html, /文件夹目录/)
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
