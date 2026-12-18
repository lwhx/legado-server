import test from 'node:test'
import assert from 'node:assert/strict'
import React from 'react'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { renderToStaticMarkup } from 'react-dom/server'
import '../src/i18n'
import { changeAppLanguage } from '../src/i18n'
import { ApiHttpError, type Chapter, type ReadingProgress } from '../src/api'
import {
  VideoProgressSaver,
  buildEpisodeSegments,
  computeScrollRatio,
  computeVideoRetryDelayMs,
  detectAmbiguousLegacyVideoKind,
  extractEpisodeId,
  findFirstPlayableIndex,
  findNextPlayableIndex,
  formatVideoTime,
  isRetryableVideoResolveError,
  isVolumeChapter,
  locateEpisodeSegment,
  matchProgressEpisode,
  remapVideoEpisodeAfterSourceSwitch,
  shouldOfferResumePrompt,
} from '../src/videoProgress'
import { WebDavSettingsPage } from '../src/WebDavSettingsPage'
import {
  classifyVideoMediaError,
  isAutoplayBlockedError,
  isEmbedIframeAllowed,
  isMixedContentBlockedUrl,
  isPlayAbortedError,
  selectPlaybackStrategy,
} from '../src/videoPlayback'
import { VideoDisabledScreen, VideoPlayerScreen } from '../src/VideoPlayerScreen'
import { groupSearchResults } from '../src/searchStore'
import { calculateRelevanceScore, isExactMatch, stripSearchPrefix } from '../src/searchFilters'

const here = path.dirname(fileURLToPath(import.meta.url))
const read = (relative: string) => readFileSync(path.resolve(here, relative), 'utf8')

function makeEpisodeUrl(itemId: string): string {
  const b64 = Buffer.from(JSON.stringify({ book_id: '42', item_id: itemId, tab: '短剧' }), 'utf8').toString('base64')
  return `data:;base64,${b64},{"type":"qingtian3"}`
}

const sampleChapters: Chapter[] = [
  { index: 0, title: '第一季（分卷）', url: 'vol-1', isVolume: true },
  { index: 1, title: '第 1 集', url: makeEpisodeUrl('101') },
  { index: 2, title: '第 2 集', url: makeEpisodeUrl('102') },
  { index: 3, title: '第二季（分卷）', url: 'vol-2', isVolume: true },
  { index: 4, title: '第 3 集', url: makeEpisodeUrl('103') },
]

test('videoProgress - 稳定提取单集 ID 并跳过分卷标题', () => {
  assert.equal(extractEpisodeId(makeEpisodeUrl('102')), '102')
  assert.equal(extractEpisodeId('https://video.example.invalid/watch?item_id=888'), '888')
  assert.equal(isVolumeChapter(sampleChapters[0]), true)
  assert.equal(isVolumeChapter(sampleChapters[1]), false)
  assert.equal(findFirstPlayableIndex(sampleChapters, 0), 1)
  assert.equal(findNextPlayableIndex(sampleChapters, 2, 1), 4, '下一集必须跳过分卷标题')
  assert.equal(findNextPlayableIndex(sampleChapters, 4, -1), 2, '上一集必须跳过分卷标题')
  assert.equal(findNextPlayableIndex(sampleChapters, 4, 1), null, '末集下一集为 null，绝不循环回第 1 集')
})

test('videoProgress - 目录重排稳定命中原剧集，剧集下架绝不误套旧秒数（A10）', () => {
  const reorderedChapters: Chapter[] = [
    { index: 0, title: '第 3 集', url: makeEpisodeUrl('103') },
    { index: 1, title: '第 1 集', url: makeEpisodeUrl('101') },
    { index: 2, title: '第 2 集', url: makeEpisodeUrl('102') },
  ]
  const progressEp2: ReadingProgress = {
    sourceId: 'src-1',
    bookUrl: 'book-1',
    chapterUrl: makeEpisodeUrl('102'),
    chapterIndex: 0,
    chapterTitle: '第 2 集',
    episodeId: '102',
    scrollPosition: 0.69,
    positionMs: 83_000,
    updatedAt: 1000,
    bookKind: 'video',
    completed: false,
  }
  const matched = matchProgressEpisode(reorderedChapters, progressEp2)
  assert.equal(matched.kind, 'matched')
  if (matched.kind === 'matched') {
    assert.equal(matched.index, 2, '目录重排后按 episodeId 命中第 2 集新下标')
    assert.equal(matched.resumePositionMs, 83_000)
    assert.equal(matched.reordered, true)
  }

  // 下架场景：原第 2 集（102）已从目录删除，但下标 0 仍有别的剧集 → 绝不能把 83 秒套到别的集上
  const removedChapters: Chapter[] = [
    { index: 0, title: '第 1 集', url: makeEpisodeUrl('101') },
    { index: 1, title: '第 3 集', url: makeEpisodeUrl('103') },
  ]
  const removed = matchProgressEpisode(removedChapters, progressEp2)
  assert.equal(removed.kind, 'removed', '下架集必须返回 removed，不得静默套错秒数')
})

test('videoProgress - scrollPosition 封顶 0.99 仅播完写 1.0，支持 200+ 集分段定位', () => {
  assert.equal(computeScrollRatio(83_000, 120_000, false), 0.6917)
  assert.equal(computeScrollRatio(119_900, 120_000, false), 0.99, '未播完不得写 1.0')
  assert.equal(computeScrollRatio(120_000, 120_000, true), 1.0, '自然播完必须写 1.0')
  assert.equal(shouldOfferResumePrompt(83_000, 120_000, false), true)
  assert.equal(shouldOfferResumePrompt(1_000, 120_000, false), false)
  assert.equal(shouldOfferResumePrompt(118_000, 120_000, false), false)
  assert.equal(shouldOfferResumePrompt(83_000, 120_000, true), false)
  assert.equal(formatVideoTime(83_000), '01:23')
  assert.equal(formatVideoTime(3_665_000), '1:01:05')

  const segs = buildEpisodeSegments(220, 50)
  assert.equal(segs.length, 5)
  assert.equal(segs[0].label, '1-50')
  assert.equal(segs[4].label, '201-220')
  assert.equal(locateEpisodeSegment(135, 220, 50), 2)
})

test('VideoProgressSaver - 10s 节流、单调时间戳、离线不虚报已同步、清空水位防旧重试复活', async () => {
  let clock = 10_000
  const sent: Array<{ episodeId: string; positionMs: number; updatedAt: number; keepalive: boolean }> = []
  let failNext = false

  const saver = new VideoProgressSaver({
    saveIntervalMs: 10_000,
    now: () => clock,
    send: async (payload, options) => {
      if (failNext) {
        failNext = false
        throw new Error('offline')
      }
      sent.push({
        episodeId: payload.episodeId,
        positionMs: payload.positionMs,
        updatedAt: payload.updatedAt,
        keepalive: options.keepalive,
      })
    },
  })

  const base = {
    sourceId: 'src',
    bookUrl: 'book',
    chapterUrl: makeEpisodeUrl('101'),
    chapterIndex: 1,
    scrollPosition: 0.2,
    positionMs: 10_000,
    chapterTitle: '第 1 集',
    episodeId: '101',
    completed: false,
  }

  // 首次 tick 立即发送；5s 内第二次 tick 被节流忽略；满 10s 后发送
  await saver.reportTick(base)
  assert.equal(sent.length, 1)
  clock += 5_000
  await saver.reportTick({ ...base, positionMs: 15_000 })
  assert.equal(sent.length, 1, '10 秒内重复 tick 应合并节流')
  clock += 5_000
  await saver.reportTick({ ...base, positionMs: 20_000 })
  assert.equal(sent.length, 2)
  assert.ok(sent[1].updatedAt > sent[0].updatedAt, 'updatedAt 必须单调递增')

  // 切后台 flush 携带 keepalive = true
  await saver.flushNow({ ...base, episodeId: '102', positionMs: 83_000 }, true)
  assert.equal(sent.length, 3)
  assert.equal(sent[2].keepalive, true)

  // 发送失败时不得虚报 synced，恢复后可重放
  failNext = true
  await saver.flushNow({ ...base, episodeId: '102', positionMs: 90_000 }, false)
  assert.notEqual(saver.getState().state, 'synced')
  assert.equal(saver.getState().hasPendingRetry, true)
  await saver.retryPendingIfNeeded()
  assert.equal(saver.getState().state, 'synced')
  assert.equal(sent[3].positionMs, 90_000)

  // 失败后若用户点击清空观看记录，则后续恢复在线绝不再重放旧记录
  failNext = true
  await saver.flushNow({ ...base, episodeId: '102', positionMs: 95_000 }, false)
  saver.markCleared()
  await saver.retryPendingIfNeeded()
  assert.equal(sent.length, 4, '清空后旧失败记录必须被丢弃')
})

test('videoPlayback - 策略选择（无后缀 HLS 走 hls.js / Safari 回退原生）与准确错误归类', () => {
  assert.equal(selectPlaybackStrategy('mp4', { canNativeHls: false, hlsJsSupported: true }), 'native-mp4')
  assert.equal(selectPlaybackStrategy('hls', { canNativeHls: false, hlsJsSupported: true }), 'hls-js')
  assert.equal(selectPlaybackStrategy('hls', { canNativeHls: true, hlsJsSupported: false }), 'native-hls')
  assert.equal(selectPlaybackStrategy('hls', { canNativeHls: false, hlsJsSupported: false }), 'unsupported')

  assert.equal(classifyVideoMediaError(2, null, true).kind, 'offline')
  assert.equal(classifyVideoMediaError(2, null, false).kind, 'network')
  assert.equal(classifyVideoMediaError(3, null, false).kind, 'decode')
  assert.equal(classifyVideoMediaError(4, null, false).kind, 'unsupported')
  assert.equal(classifyVideoMediaError(null, 'mediaError', false).kind, 'decode')
  assert.equal(isAutoplayBlockedError({ name: 'NotAllowedError' }), true)
  assert.equal(isPlayAbortedError({ name: 'AbortError' }), true)
})

test('VideoPlayerScreen & VideoDisabledScreen - 三套主题无头 SSR 渲染、分卷不可点击、200+ 集分段与续播条', async () => {
  try {
    await changeAppLanguage('zh-CN')
    const manyChapters: Chapter[] = [
      { index: 0, title: '第一季（分卷）', url: 'vol-1', isVolume: true },
      ...Array.from({ length: 205 }, (_, i) => ({
        index: i + 1,
        title: `第 ${i + 1} 集`,
        url: makeEpisodeUrl(String(1000 + i)),
      })),
    ]
    const openBook = {
      details: {
        sourceId: 'fixture-video-agg',
        name: '测试长篇短剧',
        author: '测试导演',
        tocUrl: 'toc-1',
        bookKind: 'video',
      },
      bookUrl: 'book-1',
      bookKind: 'video',
      chapters: manyChapters,
      progress: {
        sourceId: 'fixture-video-agg',
        bookUrl: 'book-1',
        chapterUrl: makeEpisodeUrl('1001'),
        chapterIndex: 2,
        chapterTitle: '第 2 集',
        episodeId: '1001',
        scrollPosition: 0.69,
        positionMs: 83_000,
        updatedAt: Date.now(),
        bookKind: 'video',
        completed: false,
      },
    }

    for (const theme of ['light', 'paper', 'dark'] as const) {
      const html = renderToStaticMarkup(
        React.createElement(VideoPlayerScreen, { openBook, startIndex: 2, onClose: () => {}, theme }),
      )
      assert.ok(html.includes(`reader-workspace video-workspace theme-${theme}`), `根节点必须带 theme-${theme}`)
      assert.ok(html.includes('继续观看 01:23'), '必须渲染续播提示与格式化时间')
      assert.ok(html.includes('从头播放'), '必须提供从头播放入口')
      assert.ok(html.includes('video-episode-volume'), '分卷标题必须以不可播样式渲染')
      assert.ok(html.includes('1-50') && html.includes('201-206'), '超过 60 集必须出现分段选集标签')
    }

    const disabledHtml = renderToStaticMarkup(
      React.createElement(VideoDisabledScreen, { bookName: '已收藏短剧', onClose: () => {}, theme: 'dark' }),
    )
    assert.ok(disabledHtml.includes('视频播放功能当前已关闭'))
    assert.ok(disabledHtml.includes('已收藏短剧'))
  } finally {
    await changeAppLanguage('zh-CN')
  }
})

test('搜索聚合与前缀评分 - 同名小说与短剧不合并，d:/d：前缀评分与精确匹配准确', () => {
  const groups = groupSearchResults([
    { sourceId: 'agg', name: '重生风云', author: '作者甲', bookUrl: 'u-novel', bookKind: 'novel' },
    { sourceId: 'agg', name: '重生风云', author: '作者甲', bookUrl: 'u-video', bookKind: 'video' },
    { sourceId: 'agg', name: '重生风云', author: '作者甲', bookUrl: 'u-comic', bookKind: 'comic' },
  ])
  assert.equal(groups.length, 3, '同源同名不同类型（小说/短剧/漫画）严禁合并成同一组')
  assert.ok(groups.some(g => g.bookKind === 'video'))
  assert.ok(groups.some(g => g.bookKind === 'comic'))
  assert.ok(groups.some(g => !g.bookKind))

  assert.equal(stripSearchPrefix('d:重生风云'), '重生风云')
  assert.equal(stripSearchPrefix('d：重生风云'), '重生风云')
  assert.equal(stripSearchPrefix('x:测试小说'), '测试小说')
  const videoGroup = groups.find(g => g.bookKind === 'video')!
  assert.equal(isExactMatch(videoGroup, 'd:重生风云'), true)
  assert.equal(isExactMatch(videoGroup, 'd：重生风云'), true)
  assert.equal(calculateRelevanceScore(videoGroup, 'd:重生风云'), calculateRelevanceScore(videoGroup, '重生风云'))
})

test('静态约束 - video-player.css 零写死颜色、无 createPortal、SW 排除视频接口、main.tsx 惰性加载且不进小说阅读器', () => {
  const css = read('../src/video-player.css')
  assert.ok(!/#[0-9a-fA-F]{3,8}\b/.test(css), 'video-player.css 严禁硬编码十六进制颜色')
  assert.ok(!/\brgba?\(/.test(css), 'video-player.css 严禁硬编码 rgb/rgba 颜色')

  const screenSrc = read('../src/VideoPlayerScreen.tsx')
  assert.ok(!screenSrc.includes('createPortal'), 'VideoPlayerScreen 不得使用 createPortal 逃逸主题容器')

  const viteSrc = read('../vite.config.ts')
  assert.ok(viteSrc.includes("'/api/books/video'") && viteSrc.includes("'/api/video/'"), 'PWA SW 必须显式排除视频解析与代理路由')

  const mainSrc = read('../src/main.tsx')
  assert.ok(mainSrc.includes("lazy(() => import('./VideoPlayerEntry'))"), 'VideoPlayerScreen 必须使用 React.lazy 惰性加载')
  const videoBranchIdx = mainSrc.indexOf("if (reader.book.bookKind === 'video')")
  const readerReturnIdx = mainSrc.indexOf('<ReaderScreen', videoBranchIdx)
  assert.ok(videoBranchIdx > 0 && readerReturnIdx > videoBranchIdx, '视频分支必须在 ReaderScreen 之前分派')
  assert.ok(mainSrc.includes("if (effectiveBookKind !== 'video')"), '视频作品必须跳过小说进度文件 mergeProgress')
})

test('第 2 阶段 - 退避重试判定、过期错误识别、跨设备 409 冲突仲裁与设置页无头渲染', async () => {
  // 1. 退避时间：1s, 3s，超过 2 次返回 null
  assert.equal(computeVideoRetryDelayMs(1), 1000)
  assert.equal(computeVideoRetryDelayMs(2), 3000)
  assert.equal(computeVideoRetryDelayMs(3), null)
  assert.equal(computeVideoRetryDelayMs(0), null)

  // 2. 禁止对 401/403/422/video_disabled/AbortError 自动循环重试；允许 502/504/临时异常重试
  assert.equal(isRetryableVideoResolveError(new ApiHttpError('timeout', 504, 'source_timeout', true)), true)
  assert.equal(isRetryableVideoResolveError(new ApiHttpError('bad gw', 502, 'source_failed', true)), true)
  assert.equal(isRetryableVideoResolveError(new ApiHttpError('expired', 401, 'session_expired', false)), false)
  assert.equal(isRetryableVideoResolveError(new ApiHttpError('auth', 403, 'source_auth_required', false)), false)
  assert.equal(isRetryableVideoResolveError(new ApiHttpError('disabled', 503, 'video_disabled', false)), false)
  assert.equal(isRetryableVideoResolveError(new ApiHttpError('unsupported', 422, 'unsupported_format', false)), false)
  const abortErr = new Error('aborted')
  abortErr.name = 'AbortError'
  assert.equal(isRetryableVideoResolveError(abortErr), false)

  // 3. HTTP 410/403 媒体错误准确归类为 expired（用于触发单次自动续签）
  assert.equal(classifyVideoMediaError(null, 'networkError', false, 410).kind, 'expired')
  assert.equal(classifyVideoMediaError(null, 'networkError', false, 403).kind, 'expired')

  // 4. VideoProgressSaver 跨设备冲突检测与显式抉择
  let now = 50_000
  let conflictSeen = false
  let forceWrites = 0
  const saver = new VideoProgressSaver({
    now: () => now,
    send: async (payload) => {
      if (payload.forceOverwrite) {
        forceWrites++
        return {
          ...payload,
          revision: 5,
          resetRevision: 0,
        }
      }
      throw new ApiHttpError('conflict', 409, 'progress_conflict', false, 'req-c1', {
        serverRevision: 4,
        resetRevision: 0,
        serverProgress: {
          sourceId: payload.sourceId,
          bookUrl: payload.bookUrl,
          chapterUrl: makeEpisodeUrl('103'),
          chapterIndex: 2,
          chapterTitle: '第 3 集',
          scrollPosition: 0.5,
          positionMs: 15_000,
          updatedAt: 49_000,
          bookKind: 'video',
          episodeId: '103',
          completed: false,
          revision: 4,
          resetRevision: 0,
        },
      })
    },
    onConflict: (c) => {
      conflictSeen = c.serverRevision === 4 && c.serverProgress?.episodeId === '103'
    },
  })
  saver.syncServerMeta(2, 0)
  await saver.flushNow({
    sourceId: 's',
    bookUrl: 'b',
    chapterUrl: makeEpisodeUrl('102'),
    chapterIndex: 1,
    scrollPosition: 0.7,
    positionMs: 84_000,
    durationMs: 120_000,
    chapterTitle: '第 2 集',
    episodeId: '102',
    completed: false,
  })
  assert.equal(conflictSeen, true, '409 progress_conflict 必须触发 onConflict 回调而非静默吞掉')
  assert.equal(saver.getState().state, 'conflict', '冲突挂起时状态应为 conflict')

  // 冲突挂起期间周期 tick 不得擅自覆写
  now += 15_000
  await saver.reportTick({
    sourceId: 's',
    bookUrl: 'b',
    chapterUrl: makeEpisodeUrl('102'),
    chapterIndex: 1,
    scrollPosition: 0.75,
    positionMs: 90_000,
    durationMs: 120_000,
    chapterTitle: '第 2 集',
    episodeId: '102',
    completed: false,
  })
  assert.equal(forceWrites, 0)

  // 用户明确选择「保留本机进度」-> 发送 forceOverwrite=true 并推进 revision
  await saver.forceOverwriteNow(
    {
      sourceId: 's',
      bookUrl: 'b',
      chapterUrl: makeEpisodeUrl('102'),
      chapterIndex: 1,
      scrollPosition: 0.75,
      positionMs: 90_000,
      durationMs: 120_000,
      chapterTitle: '第 2 集',
      episodeId: '102',
      completed: false,
    },
    4,
    0,
  )
  assert.equal(forceWrites, 1)
  assert.equal(saver.getState().state, 'synced')
  assert.equal(saver.getState().serverRevision, 5)

  // 4b. 同一设备连续触发 seeked + pause 两次 flushNow 时，第二条必须在发送时取到最新 serverRevision，绝不产生自冲突
  let serverRev = 10
  const seenBaseRevs: Array<number | null | undefined> = []
  let selfConflict = false
  const serialSaver = new VideoProgressSaver({
    now: () => (now += 10),
    send: async (payload) => {
      seenBaseRevs.push(payload.baseRevision)
      await new Promise(r => setTimeout(r, 15))
      if (payload.baseRevision !== null && payload.baseRevision !== undefined && payload.baseRevision < serverRev) {
        throw new ApiHttpError('self conflict', 409, 'progress_conflict', false, 'req-sc', {
          serverRevision: serverRev,
          resetRevision: 0,
          serverProgress: null,
        })
      }
      serverRev += 1
      return { ...payload, revision: serverRev, resetRevision: 0 }
    },
    onConflict: () => {
      selfConflict = true
    },
  })
  serialSaver.syncServerMeta(10, 0)
  const pA = serialSaver.flushNow({
    sourceId: 's', bookUrl: 'b', chapterUrl: makeEpisodeUrl('102'), chapterIndex: 1,
    scrollPosition: 0.25, positionMs: 30_000, durationMs: 120_000, chapterTitle: '第 2 集', episodeId: '102', completed: false,
  })
  const pB = serialSaver.flushNow({
    sourceId: 's', bookUrl: 'b', chapterUrl: makeEpisodeUrl('102'), chapterIndex: 1,
    scrollPosition: 0.25, positionMs: 30_000, durationMs: 120_000, chapterTitle: '第 2 集', episodeId: '102', completed: false,
  })
  await Promise.all([pA, pB])
  assert.equal(selfConflict, false, '同设备连续保存绝不得触发自冲突')
  assert.deepEqual(seenBaseRevs, [10, 11], '第二条待发请求必须在发送时刻使用第一条返回的最新 revision')

  // 5. WebDavSettingsPage 无头渲染包含受控转发设置区
  const settingsHtml = renderToStaticMarkup(React.createElement(WebDavSettingsPage))
  assert.ok(settingsHtml.includes('视频与短剧受控转发'), '后台设置页必须包含视频受控转发配置区')
})

test('Video polish - HTTPS 混合内容前置拦截、隔离 iframe 严禁 allow-same-origin、历史书架确认与跨源不确定重映射', () => {
  // 1. HTTPS 混合内容显式检测（§07）
  assert.equal(isMixedContentBlockedUrl('http://cdn.example.invalid/ep1.mp4', 'direct', 'https:'), true)
  assert.equal(isMixedContentBlockedUrl('HTTP://cdn.example.invalid/ep1.m3u8', 'direct', 'https:'), true)
  assert.equal(isMixedContentBlockedUrl('/api/video/media/tok123', 'proxy', 'https:'), false, '同源受控代理不得触发混合内容拦截')
  assert.equal(isMixedContentBlockedUrl('https://cdn.example.invalid/ep1.mp4', 'direct', 'https:'), false)
  assert.equal(isMixedContentBlockedUrl('http://cdn.example.invalid/ep1.mp4', 'direct', 'http:'), false)

  // 2. 隔离 iframe 预览守卫与安全静态断言（§04.1 + AGENTS.md）
  assert.equal(isEmbedIframeAllowed({ pageUrl: 'https://player.example.invalid/v/1', embedAllowed: false }, 'https:'), false)
  assert.equal(isEmbedIframeAllowed({ pageUrl: 'https://player.example.invalid/v/1', embedAllowed: true }, 'https:'), true)
  assert.equal(isEmbedIframeAllowed({ pageUrl: 'http://player.example.invalid/v/1', embedAllowed: true }, 'https:'), false, 'HTTPS 页面禁止内嵌明文 HTTP iframe')
  assert.equal(isEmbedIframeAllowed({ pageUrl: 'javascript:alert(1)', embedAllowed: true }, 'https:'), false)

  const screenSource = read('../src/VideoPlayerScreen.tsx')
  const sandboxMatches = [...screenSource.matchAll(/sandbox\s*=\s*["']([^"']+)["']/g)].map(m => m[1])
  assert.ok(sandboxMatches.length > 0, '隔离 iframe 必须显式声明 sandbox 属性')
  for (const attr of sandboxMatches) {
    assert.ok(attr.includes('allow-scripts'), 'sandbox 应允许脚本运行播放器')
    assert.equal(attr.includes('allow-same-origin'), false, '隔离 iframe sandbox 严禁开启 allow-same-origin')
  }

  // 3. 跨来源切换剧集重映射与不确定判定（§03）
  const newSourceChapters: Chapter[] = [
    { index: 0, title: '第一季（分卷）', url: 'vol-a', isVolume: true },
    { index: 1, title: 'EP01', url: makeEpisodeUrl('501') },
    { index: 2, title: 'EP02', url: makeEpisodeUrl('502') },
    { index: 3, title: 'EP03', url: makeEpisodeUrl('503') },
  ]
  const byId = remapVideoEpisodeAfterSourceSwitch(newSourceChapters, { url: makeEpisodeUrl('502'), title: '不同标题' }, 0)
  assert.equal(byId.confidence, 'exact')
  assert.equal(byId.reason, 'episode_id')
  assert.equal(byId.index, 2)

  const byNum = remapVideoEpisodeAfterSourceSwitch(newSourceChapters, { url: 'https://other.invalid/2', title: '第 2 集' }, 0)
  assert.equal(byNum.confidence, 'exact')
  assert.equal(byNum.reason, 'episode_number')
  assert.equal(byNum.index, 2, '纯集号「第 2 集」应精确对齐新源 EP02')

  const mismatchedChapters: Chapter[] = [
    { index: 0, title: '分卷', url: '', isVolume: true },
    { index: 1, title: '预告片', url: 'https://alt.invalid/trailer' },
    { index: 2, title: '番外花絮', url: 'https://alt.invalid/extra' },
  ]
  const uncertain = remapVideoEpisodeAfterSourceSwitch(mismatchedChapters, { url: makeEpisodeUrl('999'), title: '第 5 集' }, 2)
  assert.equal(uncertain.confidence, 'uncertain', '无法精确匹配时必须返回 uncertain 要求用户确认')
  assert.equal(uncertain.index, 2)

  // 4. 历史书架类型二次确认与无 tab 窄范围确证频道（§03）
  const tabDramaUrl = `data:;base64,${Buffer.from(JSON.stringify({ book_id: '7', sources: 'fixture', tab: '短剧' }), 'utf8').toString('base64')},{"type":"qingtian"}`
  const noTabChannelUrl = `data:;base64,${Buffer.from(JSON.stringify({ book_id: '8', sources: '毒舌影视', url: '' }), 'utf8').toString('base64')},{"type":"qingtian"}`

  const legacyTab = detectAmbiguousLegacyVideoKind({ sourceId: 'agg', bookUrl: tabDramaUrl, bookKind: 'novel', bookKindManual: false })
  assert.deepEqual(legacyTab, { suggested: 'video', signal: 'tab', value: '短剧' })

  assert.equal(
    detectAmbiguousLegacyVideoKind({ sourceId: 'agg', bookUrl: tabDramaUrl, bookKind: 'novel', bookKindManual: true }),
    null,
    '用户手选锁定为 novel 时不得反复弹出类型切换确认',
  )
  assert.equal(
    detectAmbiguousLegacyVideoKind({ sourceId: 'loc_book', bookUrl: 'local://123', bookKind: 'novel' }),
    null,
    '本地书绝不误判为视频',
  )
  assert.equal(
    detectAmbiguousLegacyVideoKind({ sourceId: 'agg', bookUrl: noTabChannelUrl, bookKind: 'novel' }, []),
    null,
    '无 tab 频道未在确证名单中时绝不误判为视频',
  )
  assert.deepEqual(
    detectAmbiguousLegacyVideoKind({ sourceId: 'agg', bookUrl: noTabChannelUrl, bookKind: 'novel' }, ['毒舌影视']),
    { suggested: 'video', signal: 'channel', value: '毒舌影视' },
  )
})
