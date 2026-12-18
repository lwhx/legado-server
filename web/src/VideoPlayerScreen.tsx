import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  api,
  ApiHttpError,
  flushUnifiedOfflineProgress,
  registerProgressFlushListener,
  type Chapter,
  type ReadingProgress,
  type SearchResult,
  type VideoEpisodeHistoryItem,
  type VideoMediaResponse,
  type VideoProgressConflictInfo,
  type VideoWebpageResponse,
} from './api'
import { Icon } from './icons'
import { removeOfflineProgress } from './offlineStorage'
import type { OpenBook } from './ReaderScreen'
import type { ReaderTheme } from './readerSettings'
import { SourceSwitchModal, switchBookSource } from './sourceSwitch'
import { toast } from './Toast'
import {
  VideoPlaybackController,
  type VideoMediaErrorInfo,
  isEmbedIframeAllowed,
  isMixedContentBlockedUrl,
  stopOtherMediaPlayback,
} from './videoPlayback'
import {
  VIDEO_EPISODE_SEGMENT_SIZE,
  VIDEO_EPISODE_SEGMENT_THRESHOLD,
  VIDEO_RATE_PRESETS,
  VideoProgressSaver,
  type PortraitSwipePreference,
  type VideoProgressPayload,
  type VideoSyncState,
  buildEpisodeSegments,
  computeScrollRatio,
  computeVideoRetryDelayMs,
  extractEpisodeId,
  findFirstPlayableIndex,
  findNextPlayableIndex,
  formatVideoTime,
  isRetryableVideoResolveError,
  isVolumeChapter,
  loadVideoAutoNext,
  loadVideoNextPrefetch,
  loadVideoPlaybackRate,
  loadVideoPortraitSwipePref,
  locateEpisodeSegment,
  matchProgressEpisode,
  sanitizePositionMs,
  saveVideoAutoNext,
  saveVideoNextPrefetch,
  saveVideoPlaybackRate,
  saveVideoPortraitSwipePref,
  shouldOfferResumePrompt,
} from './videoProgress'
import {
  LongPressSpeedController,
  evaluatePortraitSwipe,
  isHardwareVolumeOnlyDevice,
  isPortraitAspect,
  isSystemEdgeTouch,
  readNetworkHint,
  shouldIgnoreStageGestureTarget,
  shouldPrefetchNextEpisode,
} from './videoGestures'

export type VideoPlayerState =
  | 'idle'
  | 'resolving'
  | 'ready'
  | 'playing'
  | 'paused'
  | 'buffering'
  | 'ended'
  | 'error'
  | 'external'

export type VideoErrorView = {
  code: string
  message: string
  retryable: boolean
  needsTocRefresh?: boolean
  needsLogin?: boolean
  needsSwitchSource?: boolean
  fallbackPageUrl?: string
  showProxySettingsLink?: boolean
}

export interface VideoPlayerScreenProps {
  openBook: OpenBook
  startIndex: number
  onClose: () => void
  theme: ReaderTheme
}

function safeHostname(rawUrl: string): string {
  try {
    return new URL(rawUrl).hostname || rawUrl
  } catch {
    return rawUrl
  }
}

function isEditableElement(target: EventTarget | null): boolean {
  if (!target || !(target instanceof HTMLElement)) return false
  if (target.isContentEditable) return true
  const tag = target.tagName
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT'
}

export function VideoDisabledScreen({
  bookName,
  onClose,
  theme,
}: {
  bookName: string
  onClose: () => void
  theme: ReaderTheme
}) {
  const { t } = useTranslation()
  return (
    <div className={`reader-workspace video-workspace theme-${theme}`}>
      <header className="video-topbar">
        <div className="video-topbar-left">
          <button type="button" className="video-action-btn" onClick={onClose} aria-label={t('common.back', '返回')}>
            <Icon name="arrowLeft" />
            <span className="video-btn-label-desktop">{t('common.back', '返回')}</span>
          </button>
          <div className="video-title-stack">
            <h2 className="video-series-title">{bookName}</h2>
          </div>
        </div>
      </header>
      <div className="video-disabled-shell">
        <section className="video-disabled-card" role="status">
          <h2>{t('video.disabledTitle', '视频播放功能当前已关闭')}</h2>
          <p>{t('video.disabledDesc', '管理员已关闭视频/短剧播放开关，不会改写或删除你原有的书架条目与观看进度。开启后可随时继续观看。')}</p>
          <div className="video-overlay-actions">
            <button type="button" className="primary-button" onClick={onClose}>
              {t('common.back', '返回')}
            </button>
          </div>
        </section>
      </div>
    </div>
  )
}

export function VideoPlayerScreen({ openBook, startIndex, onClose, theme }: VideoPlayerScreenProps) {
  const { t } = useTranslation()
  const [book, setBook] = useState<OpenBook>(openBook)

  // 解析历史进度匹配（支持目录重排与单集下架识别，绝不把旧秒数套错集）
  const initialMatch = useMemo(
    () => matchProgressEpisode(openBook.chapters, openBook.progress),
    [openBook.chapters, openBook.progress],
  )

  const initialSelectedIndex = useMemo(() => {
    if (initialMatch.kind === 'matched') {
      return initialMatch.index
    }
    const candidate = findFirstPlayableIndex(openBook.chapters, startIndex)
    return candidate >= 0 ? candidate : 0
  }, [initialMatch, openBook.chapters, startIndex])

  const [selectedIndex, setSelectedIndex] = useState<number>(initialSelectedIndex)
  const [playerState, setPlayerState] = useState<VideoPlayerState>('idle')
  const [resolvedMedia, setResolvedMedia] = useState<VideoMediaResponse | null>(null)
  const [externalWebpage, setExternalWebpage] = useState<VideoWebpageResponse | null>(null)
  const [embedMode, setEmbedMode] = useState<'card' | 'iframe'>('card')
  const [embedFailed, setEmbedFailed] = useState(false)
  const [errorView, setErrorView] = useState<VideoErrorView | null>(null)
  const [autoplayBlocked, setAutoplayBlocked] = useState(false)

  // 播放时间与画面适配
  const [currentSec, setCurrentSec] = useState(0)
  const [durationSec, setDurationSec] = useState(0)
  const [playbackRate, setPlaybackRate] = useState<number>(() => loadVideoPlaybackRate())
  const [autoNext, setAutoNext] = useState<boolean>(() => loadVideoAutoNext())
  const [fitMode, setFitMode] = useState<'contain' | 'cover'>('contain')
  // 第 3 阶段：竖屏手势、长按 2x、画中画（不支持自动隐藏）、受控预解析与无障碍播报
  const [isPortraitVideo, setIsPortraitVideo] = useState(false)
  const [portraitSwipePref, setPortraitSwipePref] = useState<PortraitSwipePreference>(() => loadVideoPortraitSwipePref())
  const [nextPrefetchEnabled, setNextPrefetchEnabled] = useState<boolean>(() => loadVideoNextPrefetch())
  const [pipSupported, setPipSupported] = useState(false)
  const [inPip, setInPip] = useState(false)
  const [longPressBoosted, setLongPressBoosted] = useState(false)
  const [swipeCue, setSwipeCue] = useState<'next' | 'prev' | null>(null)
  const [liveAnnouncement, setLiveAnnouncement] = useState('')
  const hardwareVolumeOnly = useMemo(() => isHardwareVolumeOnlyDevice(), [])
  const portraitSwipeActive = portraitSwipePref === 'on' || (portraitSwipePref === 'auto' && isPortraitVideo)

  // 选集栏与弹窗状态（桌面默认展开右侧栏，窄屏默认收起）
  const [episodePanelOpen, setEpisodePanelOpen] = useState<boolean>(() => {
    if (typeof window === 'undefined') return true
    return window.innerWidth > 768
  })
  const [activeSegment, setActiveSegment] = useState<number>(() =>
    locateEpisodeSegment(initialSelectedIndex, openBook.chapters.length, VIDEO_EPISODE_SEGMENT_SIZE),
  )
  const [showSourceSwitch, setShowSourceSwitch] = useState(false)
  const [inShelf, setInShelf] = useState<boolean | null>(null)
  const [shelfBusy, setShelfBusy] = useState(false)
  const [refreshingToc, setRefreshingToc] = useState(false)

  // 续播提示 / 已播完提示 / 目录变更提示
  const [resumePrompt, setResumePrompt] = useState<{
    index: number
    episodeId: string
    title: string
    positionMs: number
    completed: boolean
  } | null>(() => {
    if (initialMatch.kind !== 'matched') return null
    if (initialMatch.completed) {
      return {
        index: initialMatch.index,
        episodeId: extractEpisodeId(initialMatch.chapter.url),
        title: initialMatch.chapter.title,
        positionMs: initialMatch.resumePositionMs,
        completed: true,
      }
    }
    if (shouldOfferResumePrompt(initialMatch.resumePositionMs, undefined, false)) {
      return {
        index: initialMatch.index,
        episodeId: extractEpisodeId(initialMatch.chapter.url),
        title: initialMatch.chapter.title,
        positionMs: initialMatch.resumePositionMs,
        completed: false,
      }
    }
    return null
  })

  const [tocNotice, setTocNotice] = useState<'removed' | 'reordered' | null>(() => {
    if (initialMatch.kind === 'removed') return 'removed'
    if (initialMatch.kind === 'matched' && initialMatch.reordered) return 'reordered'
    return null
  })

  const [syncState, setSyncState] = useState<VideoSyncState>('idle')
  const [lastSyncedAt, setLastSyncedAt] = useState<number | null>(null)
  const [episodeHistory, setEpisodeHistory] = useState<Record<string, VideoEpisodeHistoryItem>>({})
  const [progressConflict, setProgressConflict] = useState<{
    conflict: VideoProgressConflictInfo
    localPayload: VideoProgressPayload
  } | null>(null)
  const [retryStatusText, setRetryStatusText] = useState<string | null>(null)

  // Refs：并发控制、单集隔离、过期单次刷新、退避重试取消、第 3 阶段手势与受控预解析
  const artMountRef = useRef<HTMLDivElement | null>(null)
  const controllerRef = useRef<VideoPlaybackController | null>(null)
  const resolveAbortRef = useRef<AbortController | null>(null)
  const prefetchAbortRef = useRef<AbortController | null>(null)
  const prefetchedNextRef = useRef<{ key: string; response: VideoMediaResponse; cachedAt: number } | null>(null)
  const retryTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const expiryRefreshedEpisodeRef = useRef<string | null>(null)
  const stagePointerRef = useRef<{ pointerId: number; startX: number; startY: number } | null>(null)
  const longPressRef = useRef<LongPressSpeedController | null>(null)
  const episodeToggleBtnRef = useRef<HTMLButtonElement | null>(null)
  const episodeDrawerCloseRef = useRef<HTMLButtonElement | null>(null)
  const wasMobileDrawerOpenRef = useRef(false)
  const requestSeqRef = useRef(0)
  // V5：统一用户操作序号（首屏初始化、手动选集、换源、清空、目录刷新、退出共享同一单调时钟）
  const userIntentSeqRef = useRef(0)
  // V6：按「加载序号 + 播放周期」去重 ended，重播推进新周期后可再次正常响应结束事件
  const endedHandledCycleRef = useRef<{ requestSeq: number; cycleId: number } | null>(null)
  const initAbortRef = useRef<AbortController | null>(null)
  // V3：清空观看记录两阶段状态锁与「等待用户再次真实播放」守卫
  const clearingInFlightRef = useRef(false)
  const clearedAwaitingPlayRef = useRef(false)
  const clearResetUserPlayedRef = useRef(true)
  const pendingSeekSecRef = useRef<number>(
    initialMatch.kind === 'matched' && shouldOfferResumePrompt(initialMatch.resumePositionMs, undefined, initialMatch.completed)
      ? Math.floor(initialMatch.resumePositionMs / 1000)
      : 0,
  )
  // V4：严格分离「加载中尝试（activeAttemptRef）」与「已确认真实播放（confirmedEpisodeRef）」
  const activeAttemptRef = useRef<{
    sourceId: string
    bookUrl: string
    chapter: Chapter
    index: number
    episodeId: string
    requestSeq: number
    playbackCycleId: number
    initialSeekTargetSec: number
    initialSeekPending: boolean
    hasPlayingEvent: boolean
    playingStartSec: number
    confirmed: boolean
    currentSec: number
    durationSec: number
    completed: boolean
  } | null>(null)
  // 仅保存最后一次「真正进入 playing 且获得有效画面或时间推进并完成必要续播定位」的不可变快照
  const confirmedEpisodeRef = useRef<{
    sourceId: string
    bookUrl: string
    chapter: Chapter
    index: number
    episodeId: string
    requestSeq: number
    currentSec: number
    durationSec: number
    completed: boolean
  } | null>(null)

  const playbackRateRef = useRef(playbackRate)
  playbackRateRef.current = playbackRate
  const autoNextRef = useRef(autoNext)
  autoNextRef.current = autoNext
  const bookRef = useRef(book)
  bookRef.current = book
  const selectedIndexRef = useRef(selectedIndex)
  selectedIndexRef.current = selectedIndex

  // V5：首屏/换源历史元数据同步闸门——用户提前点选剧集时立即起播，但首次写入会先等版本信息返回（最多等 4s）
  const historyMetaGateRef = useRef<{ promise: Promise<void>; resolve: () => void } | null>(null)
  const createHistoryMetaGate = useCallback(() => {
    let resolveFn: () => void = () => undefined
    const p = new Promise<void>((resolve) => {
      resolveFn = resolve
    })
    const timer = setTimeout(() => resolveFn(), 4000)
    const wrappedResolve = () => {
      clearTimeout(timer)
      resolveFn()
    }
    const gate = { promise: p, resolve: wrappedResolve }
    historyMetaGateRef.current = gate
    return gate
  }, [])
  if (!historyMetaGateRef.current) {
    createHistoryMetaGate()
  }

  // V2：为每个（sourceId, bookUrl）创建独立绑定归属的串行进度保存器，严禁跨源复用旧版本与状态
  const saverRef = useRef<VideoProgressSaver | null>(null)
  const createSaverForBook = useCallback((sourceId: string, bookUrl: string) => {
    return new VideoProgressSaver({
      owner: { sourceId, bookUrl },
      readyGate: () => historyMetaGateRef.current?.promise ?? null,
      send: async (payload, options) => api.saveVideoProgress(payload, options),
      onStateChange: (next, syncedAt) => {
        setSyncState(next)
        setLastSyncedAt(syncedAt)
      },
      onConflict: (conflict, localPayload) => {
        setProgressConflict({ conflict, localPayload })
      },
      onResetRejected: () => {
        clearedAwaitingPlayRef.current = true
        clearResetUserPlayedRef.current = false
        confirmedEpisodeRef.current = null
        setEpisodeHistory({})
        setResumePrompt(null)
        setProgressConflict(null)
        void api.videoHistory(sourceId, bookUrl).then((hist) => {
          if (bookRef.current.details.sourceId !== sourceId || bookRef.current.bookUrl !== bookUrl) return
          saverRef.current?.syncServerMeta(hist.currentRevision, hist.resetRevision)
          const map: Record<string, VideoEpisodeHistoryItem> = {}
          for (const ep of hist.episodes) map[ep.episodeId] = ep
          setEpisodeHistory(map)
        }).catch(() => undefined)
      },
    })
  }, [])
  if (!saverRef.current) {
    saverRef.current = createSaverForBook(openBook.details.sourceId, openBook.bookUrl)
  }

  // 第 3 阶段：长按临时 2x 倍速控制器（松手/取消/失焦/切后台严格恢复原倍速）
  if (!longPressRef.current) {
    longPressRef.current = new LongPressSpeedController({
      onBoostStart: (rate) => {
        setLongPressBoosted(true)
        controllerRef.current?.setPlaybackRate(rate)
        setLiveAnnouncement(t('video.longPressBoostActive', '长按 2x 快进中'))
      },
      onBoostEnd: (restoredRate) => {
        setLongPressBoosted(false)
        controllerRef.current?.setPlaybackRate(restoredRate)
        setLiveAnnouncement(t('video.longPressBoostEnded', { rate: restoredRate, defaultValue: `已恢复 ${restoredRate}x 倍速` }))
      },
    })
  }

  const currentChapter = book.chapters[selectedIndex] ?? null
  const prevPlayableIndex = useMemo(
    () => findNextPlayableIndex(book.chapters, selectedIndex, -1),
    [book.chapters, selectedIndex],
  )
  const nextPlayableIndex = useMemo(
    () => findNextPlayableIndex(book.chapters, selectedIndex, 1),
    [book.chapters, selectedIndex],
  )

  const segments = useMemo(
    () => (book.chapters.length > VIDEO_EPISODE_SEGMENT_THRESHOLD
      ? buildEpisodeSegments(book.chapters.length, VIDEO_EPISODE_SEGMENT_SIZE)
      : []),
    [book.chapters.length],
  )

  const visibleChapters = useMemo(() => {
    if (segments.length === 0) {
      return book.chapters.map((chapter, idx) => ({ chapter, idx }))
    }
    const seg = segments[Math.min(activeSegment, segments.length - 1)] ?? segments[0]
    const slice: Array<{ chapter: Chapter; idx: number }> = []
    for (let idx = seg.start; idx <= seg.end && idx < book.chapters.length; idx++) {
      slice.push({ chapter: book.chapters[idx], idx })
    }
    return slice
  }, [book.chapters, segments, activeSegment])

  // V4 + V3：仅当当前尝试进入 playing、完成必要初始定位、且获得有效画面或媒体时间推进时，才晋升为已确认播放快照
  const tryConfirmActiveAttempt = useCallback((info: {
    currentSec: number
    durationSec: number
    readyState: number
    videoWidth: number
    videoHeight: number
    initialSeekPending: boolean
  }): boolean => {
    const attempt = activeAttemptRef.current
    if (!attempt) return false
    if (attempt.requestSeq !== requestSeqRef.current) return false
    const curBook = bookRef.current
    if (attempt.sourceId !== curBook.details.sourceId || attempt.bookUrl !== curBook.bookUrl) return false
    if (clearingInFlightRef.current) return false
    if (clearedAwaitingPlayRef.current && !clearResetUserPlayedRef.current) return false
    if (!attempt.hasPlayingEvent) return false
    if (info.initialSeekPending || attempt.initialSeekPending) return false

    const hasValidFrame = info.readyState >= 2 && info.videoWidth > 0 && info.videoHeight > 0
    const hasTimeProgress = info.currentSec > attempt.playingStartSec + 0.05 || info.currentSec > 0.05
    if (!hasValidFrame && !hasTimeProgress) return false

    if (clearedAwaitingPlayRef.current) {
      // 清空后用户再次真实起播：若之前清空/核对失败，先从服务端核对版本再允许写入
      const saver = saverRef.current
      if (saver?.isReconcileRequired()) {
        const sId = attempt.sourceId
        const bUrl = attempt.bookUrl
        void api.videoHistory(sId, bUrl).then((hist) => {
          if (saverRef.current === saver && !saver.isDisposed()) {
            saver.reconcileServerState(hist.currentRevision, hist.resetRevision)
          }
        }).catch(() => undefined)
      }
      clearedAwaitingPlayRef.current = false
    }

    attempt.confirmed = true
    attempt.currentSec = info.currentSec
    if (info.durationSec > 0) attempt.durationSec = info.durationSec
    confirmedEpisodeRef.current = {
      sourceId: attempt.sourceId,
      bookUrl: attempt.bookUrl,
      chapter: attempt.chapter,
      index: attempt.index,
      episodeId: attempt.episodeId,
      requestSeq: attempt.requestSeq,
      currentSec: attempt.currentSec,
      durationSec: attempt.durationSec,
      completed: attempt.completed,
    }
    return true
  }, [])

  // V2 + V3 + V4：统一提交入口——仅允许提交已确认真实播放的快照，且严格绑定快照自身的 (sourceId, bookUrl)
  const flushLoadedProgress = useCallback((
    mode: 'tick' | 'flush',
    options?: {
      completed?: boolean
      keepalive?: boolean
      onlyIfRequestSeq?: number
    },
  ): Promise<void> => {
    if (clearingInFlightRef.current || clearedAwaitingPlayRef.current) return Promise.resolve()
    const confirmed = confirmedEpisodeRef.current
    const saver = saverRef.current
    if (!confirmed || !saver || saver.isDisposed()) return Promise.resolve()
    if (options?.onlyIfRequestSeq !== undefined && confirmed.requestSeq !== options.onlyIfRequestSeq) {
      return Promise.resolve()
    }
    if (saver.owner && (saver.owner.sourceId !== confirmed.sourceId || saver.owner.bookUrl !== confirmed.bookUrl)) {
      return Promise.resolve()
    }
    // 末集或已播完状态在退出/暂停/隐藏时绝不被降级覆盖为未完成
    const isCompleted = options?.completed !== undefined ? options.completed : confirmed.completed
    const durationMs = confirmed.durationSec > 0 ? Math.round(confirmed.durationSec * 1000) : null
    const rawPosMs = isCompleted && durationMs
      ? durationMs
      : sanitizePositionMs(Math.round(confirmed.currentSec * 1000), durationMs)
    const scrollPosition = computeScrollRatio(rawPosMs, durationMs, isCompleted)
    const input = {
      sourceId: confirmed.sourceId,
      bookUrl: confirmed.bookUrl,
      chapterUrl: confirmed.chapter.url,
      chapterIndex: confirmed.chapter.index,
      scrollPosition,
      positionMs: rawPosMs,
      durationMs,
      chapterTitle: confirmed.chapter.title,
      episodeId: confirmed.episodeId,
      completed: isCompleted,
    }
    if (
      bookRef.current.details.sourceId === confirmed.sourceId &&
      bookRef.current.bookUrl === confirmed.bookUrl
    ) {
      setEpisodeHistory(prev => ({
        ...prev,
        [confirmed.episodeId]: {
          episodeId: confirmed.episodeId,
          chapterIndex: confirmed.chapter.index,
          chapterTitle: confirmed.chapter.title,
          chapterUrl: confirmed.chapter.url,
          positionMs: rawPosMs,
          durationMs,
          completed: isCompleted,
          revision: prev[confirmed.episodeId]?.revision ?? 0,
          resetRevision: prev[confirmed.episodeId]?.resetRevision ?? 0,
          updatedAt: Date.now(),
        },
      }))
    }
    if (mode === 'tick') {
      return saver.reportTick(input)
    }
    return saver.flushNow(input, Boolean(options?.keepalive))
  }, [])

  const formatApiError = useCallback((err: unknown): VideoErrorView => {
    if (err instanceof ApiHttpError) {
      switch (err.code) {
        case 'session_expired':
          return { code: err.code, message: err.message || t('video.errSessionExpired', '登录会话已失效，请重新登录'), retryable: false, needsLogin: true }
        case 'video_disabled':
          return { code: err.code, message: err.message || t('video.disabledTitle', '视频播放功能当前已关闭'), retryable: false }
        case 'episode_changed':
          return { code: err.code, message: err.message || t('video.errEpisodeChanged', '剧集目录已更新，请刷新目录后重试'), retryable: true, needsTocRefresh: true }
        case 'episode_not_found':
          return { code: err.code, message: err.message || t('video.errEpisodeNotFound', '该剧集已下架或不存在，请刷新目录或换源'), retryable: false, needsTocRefresh: true, needsSwitchSource: true }
        case 'invalid_episode':
          return { code: err.code, message: err.message || t('video.errInvalidEpisode', '当前条目不可播放，请选择具体剧集'), retryable: false }
        case 'source_auth_required':
          return { code: err.code, message: err.message || t('video.errSourceAuth', '来源要求先完成书源登录或授权后才能播放'), retryable: false, needsSwitchSource: true }
        case 'source_disabled':
          return { code: err.code, message: err.message || t('video.errSourceDisabled', '该书源当前已停用，请启用或切换其他来源'), retryable: false, needsSwitchSource: true }
        case 'video_busy':
          return { code: err.code, message: err.message || t('video.errBusy', '当前切换或刷新过于频繁，请稍后再试'), retryable: true }
        case 'source_timeout':
          return { code: err.code, message: err.message || t('video.errTimeout', '解析该剧集超时，请稍后重试或换源'), retryable: true, needsSwitchSource: true }
        case 'unsupported_format':
        case 'no_playable_media':
          return { code: err.code, message: err.message || t('video.errNoPlayable', '当前剧集未解析到可播放视频，请尝试换源'), retryable: true, needsSwitchSource: true }
        default:
          return { code: err.code || 'resolve_failed', message: err.message || t('video.errResolveFailed', '解析视频地址失败，请重试或换源'), retryable: err.retryable ?? true, needsSwitchSource: true }
      }
    }
    const offline = typeof navigator !== 'undefined' && navigator.onLine === false
    if (offline) {
      return { code: 'offline', message: t('video.errOffline', '当前网络已断开，恢复连接后点击重试'), retryable: true }
    }
    const message = err instanceof Error ? err.message : t('video.errResolveFailed', '解析视频地址失败，请重试或换源')
    return { code: 'network_error', message, retryable: true, needsSwitchSource: true }
  }, [t])

  const formatMediaError = useCallback((info: VideoMediaErrorInfo): VideoErrorView => {
    switch (info.kind) {
      case 'offline':
        return { code: 'offline', message: t('video.errOffline', '当前网络已断开，恢复连接后点击重试'), retryable: true }
      case 'expired':
        return { code: 'media_expired', message: t('video.errExpired', '播放地址已过期或失效，请重试刷新地址或换源'), retryable: true, needsSwitchSource: true }
      case 'decode':
        return { code: 'decode_error', message: t('video.errDecode', '视频解码失败，可能是编码格式不兼容或分片损坏，请重试或换源'), retryable: true, needsSwitchSource: true }
      case 'unsupported':
        return { code: 'unsupported_format', message: t('video.errUnsupported', '当前浏览器无法播放此视频流，请尝试换源或使用其他浏览器'), retryable: false, needsSwitchSource: true }
      default:
        return { code: 'playback_network', message: t('video.errPlaybackNetwork', '视频加载中断或网络异常，请重试或换源'), retryable: true, needsSwitchSource: true }
    }
  }, [t])

  const clearPendingRetryTimer = useCallback(() => {
    if (retryTimerRef.current !== null) {
      clearTimeout(retryTimerRef.current)
      retryTimerRef.current = null
    }
    setRetryStatusText(null)
  }, [])

  // 加载并解析单集（严格并发隔离：仅最新 seq 允许挂载播放与更新状态；支持过期单次自动续签与 1s/3s 退避重试）
  const loadEpisode = useCallback(async (
    targetIndex: number,
    options?: {
      forceRefresh?: boolean
      seekSec?: number
      autoPlay?: boolean
      preserveResumePrompt?: boolean
      isExpiryRefresh?: boolean
      retryAttempt?: number
      /** 用户主动触发的选集/切集/重试：推进 userIntentSeqRef 使延迟初始化失效，并允许清空后重新记录新播放。 */
      userInitiated?: boolean
      /** 换源等已提前落库场景：跳过再次刷旧集。 */
      skipFlushPrevious?: boolean
      /** 期望的意图序号：若中途已被更新的用户操作覆盖则立即放弃。 */
      expectedIntentSeq?: number
    },
  ) => {
    if (options?.expectedIntentSeq !== undefined && options.expectedIntentSeq !== userIntentSeqRef.current) {
      return
    }
    if (options?.userInitiated) {
      userIntentSeqRef.current += 1
      clearResetUserPlayedRef.current = true
    }
    const myIntentSeq = userIntentSeqRef.current

    const curBook = bookRef.current
    const bookSourceId = curBook.details.sourceId
    const bookUrl = curBook.bookUrl
    const chapter = curBook.chapters[targetIndex]
    if (!chapter || isVolumeChapter(chapter)) {
      setErrorView({
        code: 'invalid_episode',
        message: t('video.errInvalidEpisode', '当前条目不可播放，请选择具体剧集'),
        retryable: false,
      })
      setPlayerState('error')
      return
    }

    const retryAttempt = options?.retryAttempt ?? 0
    const episodeKey = `${bookSourceId}\u0000${bookUrl}\u0000${extractEpisodeId(chapter.url)}`
    if (!options?.isExpiryRefresh && retryAttempt === 0) {
      expiryRefreshedEpisodeRef.current = null
    }

    // V4：切集前仅同步「此前已确认真实播放过」的剧集最新位置（同一作品且目标集不同）
    if (
      !options?.skipFlushPrevious &&
      confirmedEpisodeRef.current &&
      confirmedEpisodeRef.current.sourceId === bookSourceId &&
      confirmedEpisodeRef.current.bookUrl === bookUrl &&
      confirmedEpisodeRef.current.chapter.url !== chapter.url
    ) {
      void flushLoadedProgress('flush')
    }

    // 取消上一个未完成请求、挂起重试定时器、预解析请求、长按倍速并销毁当前播放器实例
    clearPendingRetryTimer()
    longPressRef.current?.cancel()
    stagePointerRef.current = null
    setSwipeCue(null)
    prefetchAbortRef.current?.abort()
    prefetchAbortRef.current = null
    resolveAbortRef.current?.abort()
    const abortCtrl = new AbortController()
    resolveAbortRef.current = abortCtrl
    const mySeq = ++requestSeqRef.current
    endedHandledCycleRef.current = null
    activeAttemptRef.current = null

    controllerRef.current?.teardownMedia()
    setSelectedIndex(targetIndex)
    setPlayerState('resolving')
    setResolvedMedia(null)
    setExternalWebpage(null)
    setEmbedMode('card')
    setEmbedFailed(false)
    setErrorView(null)
    setAutoplayBlocked(false)
    setPipSupported(false)
    setInPip(false)
    if (!options?.preserveResumePrompt) {
      setResumePrompt(null)
    }
    setCurrentSec(0)
    setDurationSec(0)

    if (curBook.chapters.length > VIDEO_EPISODE_SEGMENT_THRESHOLD) {
      setActiveSegment(locateEpisodeSegment(targetIndex, curBook.chapters.length, VIDEO_EPISODE_SEGMENT_SIZE))
    }

    const initialSeekSec = options?.seekSec ?? pendingSeekSecRef.current
    pendingSeekSecRef.current = 0

    try {
      // 若第 3 阶段已对本集做过受控预解析且尚未过期，则单次复用并清掉缓存
      let result: VideoMediaResponse | VideoWebpageResponse
      const cachedPrefetch = prefetchedNextRef.current
      const prefetchValid = !options?.forceRefresh
        && cachedPrefetch !== null
        && cachedPrefetch.key === episodeKey
        && Date.now() - cachedPrefetch.cachedAt < 45_000
        && (!cachedPrefetch.response.expiresAt || Date.now() < cachedPrefetch.response.expiresAt - 15_000)
      if (prefetchValid && cachedPrefetch) {
        prefetchedNextRef.current = null
        result = cachedPrefetch.response
      } else {
        prefetchedNextRef.current = null
        result = await api.resolveVideo(
          {
            sourceId: bookSourceId,
            bookUrl,
            chapterUrl: chapter.url,
            chapterIndex: chapter.index,
            forceRefresh: Boolean(options?.forceRefresh),
          },
          abortCtrl.signal,
        )
      }
      if (
        abortCtrl.signal.aborted ||
        mySeq !== requestSeqRef.current ||
        myIntentSeq !== userIntentSeqRef.current ||
        bookRef.current.details.sourceId !== bookSourceId ||
        bookRef.current.bookUrl !== bookUrl
      ) {
        return
      }

      if (result.kind === 'webpage') {
        // 网页外链入口：绝不覆盖 confirmedEpisodeRef 中的最近有效进度
        activeAttemptRef.current = null
        setExternalWebpage(result)
        setEmbedMode('card')
        setEmbedFailed(false)
        setPlayerState('external')
        return
      }

      // §07 HTTPS 混合内容显式前置检测：HTTPS 页面挂载明文 HTTP 直链会被浏览器拦截，提前明确提示并引导转发/来源页/换源
      if (isMixedContentBlockedUrl(result.playUrl, result.transport)) {
        activeAttemptRef.current = null
        setErrorView({
          code: 'mixed_content_blocked',
          message: t(
            'video.errMixedContent',
            '当前页面通过 HTTPS 访问，浏览器会拦截明文 HTTP 视频直链。请前往设置页为该书源启用受控媒体转发，或打开来源播放页 / 换源观看。',
          ),
          retryable: true,
          needsSwitchSource: true,
          fallbackPageUrl: result.fallbackPageUrl ?? undefined,
          showProxySettingsLink: true,
        })
        setPlayerState('error')
        return
      }

      setResolvedMedia(result)
      const mountEl = artMountRef.current
      if (!mountEl) return
      if (!controllerRef.current) {
        controllerRef.current = new VideoPlaybackController()
      }

      // V4：仅写入「加载中尝试」状态，绝不在此处改写 confirmedEpisodeRef
      const resolvedEpId = result.episodeId || extractEpisodeId(chapter.url)
      activeAttemptRef.current = {
        sourceId: bookSourceId,
        bookUrl,
        chapter,
        index: targetIndex,
        episodeId: resolvedEpId,
        requestSeq: mySeq,
        playbackCycleId: 0,
        initialSeekTargetSec: initialSeekSec,
        initialSeekPending: initialSeekSec > 0.25,
        hasPlayingEvent: false,
        playingStartSec: initialSeekSec,
        confirmed: false,
        currentSec: initialSeekSec,
        durationSec: 0,
        completed: false,
      }

      setPlayerState('ready')
      await controllerRef.current.mount({
        container: mountEl,
        playUrl: result.playUrl,
        format: result.format,
        playbackRate: playbackRateRef.current,
        initialSeekSec,
        autoPlay: options?.autoPlay !== false,
        onMetadata: (durSec, width, height) => {
          if (mySeq !== requestSeqRef.current) return
          setDurationSec(durSec)
          setIsPortraitVideo(isPortraitAspect(width, height))
          setPipSupported(Boolean(controllerRef.current?.isPipSupported()))
          if (activeAttemptRef.current && activeAttemptRef.current.requestSeq === mySeq) {
            activeAttemptRef.current.durationSec = durSec
            // 若视频极短导致初始定位被省略，解除 initialSeekPending
            if (durSec > 0 && Math.min(initialSeekSec, Math.max(0, durSec - 1)) <= 0.25) {
              activeAttemptRef.current.initialSeekPending = false
            }
          }
          if (confirmedEpisodeRef.current && confirmedEpisodeRef.current.requestSeq === mySeq && durSec > 0) {
            confirmedEpisodeRef.current = { ...confirmedEpisodeRef.current, durationSec: durSec }
          }
        },
        onPipChange: (activePip) => {
          if (mySeq !== requestSeqRef.current) return
          setInPip(activePip)
          setLiveAnnouncement(
            activePip
              ? t('video.pipEntered', '已进入画中画模式')
              : t('video.pipExited', '已退出画中画模式'),
          )
        },
        onPlaying: (playInfo) => {
          if (mySeq !== requestSeqRef.current) return
          setAutoplayBlocked(false)
          setPlayerState('playing')
          const attempt = activeAttemptRef.current
          if (attempt && attempt.requestSeq === mySeq) {
            attempt.hasPlayingEvent = true
            attempt.initialSeekPending = playInfo.initialSeekPending
            // V6：若进入新的播放周期（如用户从播完状态重播），同步新周期并重置 completed
            if (playInfo.playbackCycleId !== attempt.playbackCycleId) {
              attempt.playbackCycleId = playInfo.playbackCycleId
              attempt.completed = false
              attempt.playingStartSec = playInfo.currentSec
            }
            if (!attempt.confirmed) {
              attempt.playingStartSec = playInfo.currentSec
            }
            const confirmedNow = tryConfirmActiveAttempt({
              currentSec: playInfo.currentSec,
              durationSec: playInfo.durationSec,
              readyState: playInfo.readyState,
              videoWidth: playInfo.videoWidth,
              videoHeight: playInfo.videoHeight,
              initialSeekPending: playInfo.initialSeekPending,
            })
            if (confirmedNow && confirmedEpisodeRef.current?.requestSeq === mySeq) {
              confirmedEpisodeRef.current = {
                ...confirmedEpisodeRef.current,
                currentSec: playInfo.currentSec,
                durationSec: playInfo.durationSec > 0 ? playInfo.durationSec : confirmedEpisodeRef.current.durationSec,
                completed: attempt.completed,
              }
            }
          }
        },
        onPaused: () => {
          if (mySeq !== requestSeqRef.current) return
          setPlayerState('paused')
          const attempt = activeAttemptRef.current
          if (attempt && attempt.requestSeq === mySeq && attempt.confirmed) {
            void flushLoadedProgress('flush', { onlyIfRequestSeq: mySeq })
          }
        },
        onBuffering: () => {
          if (mySeq !== requestSeqRef.current) return
          setPlayerState('buffering')
        },
        onTimeUpdate: (cur, dur, timeInfo) => {
          if (mySeq !== requestSeqRef.current) return
          setCurrentSec(cur)
          if (dur > 0) setDurationSec(dur)
          const attempt = activeAttemptRef.current
          if (!attempt || attempt.requestSeq !== mySeq) return
          attempt.currentSec = cur
          if (dur > 0) attempt.durationSec = dur
          attempt.initialSeekPending = timeInfo.initialSeekPending

          if (!attempt.confirmed) {
            if (!timeInfo.paused) {
              tryConfirmActiveAttempt({
                currentSec: cur,
                durationSec: dur,
                readyState: timeInfo.readyState,
                videoWidth: timeInfo.videoWidth,
                videoHeight: timeInfo.videoHeight,
                initialSeekPending: timeInfo.initialSeekPending,
              })
            }
          } else if (confirmedEpisodeRef.current?.requestSeq === mySeq) {
            confirmedEpisodeRef.current = {
              ...confirmedEpisodeRef.current,
              currentSec: cur,
              durationSec: dur > 0 ? dur : confirmedEpisodeRef.current.durationSec,
            }
          }
          if (attempt.confirmed) {
            void flushLoadedProgress('tick', { onlyIfRequestSeq: mySeq })
          }
        },
        onSeeked: (cur, dur, seekInfo) => {
          if (mySeq !== requestSeqRef.current) return
          setCurrentSec(cur)
          if (dur > 0) setDurationSec(dur)
          const attempt = activeAttemptRef.current
          if (!attempt || attempt.requestSeq !== mySeq) return
          attempt.currentSec = cur
          if (dur > 0) attempt.durationSec = dur
          if (seekInfo.initialSeekCompleted) {
            attempt.initialSeekPending = false
            attempt.playingStartSec = cur
          }
          // V3 + V4：自动续播定位与清空归零属于程序性定位，绝不作为用户拖动上报进度
          if (seekInfo.programmatic) return
          if (!attempt.confirmed) return
          attempt.completed = false
          if (confirmedEpisodeRef.current?.requestSeq === mySeq) {
            confirmedEpisodeRef.current = {
              ...confirmedEpisodeRef.current,
              currentSec: cur,
              durationSec: dur > 0 ? dur : confirmedEpisodeRef.current.durationSec,
              completed: false,
            }
          }
          void flushLoadedProgress('flush', { completed: false, onlyIfRequestSeq: mySeq })
        },
        onAutoplayBlocked: () => {
          if (mySeq !== requestSeqRef.current) return
          // 自动播放被拦截：绝不晋升 confirmedEpisodeRef，保留上一已播剧集位置
          setAutoplayBlocked(true)
          setPlayerState('paused')
        },
        onEnded: ({ playbackCycleId }) => {
          if (mySeq !== requestSeqRef.current) return
          if (
            endedHandledCycleRef.current &&
            endedHandledCycleRef.current.requestSeq === mySeq &&
            endedHandledCycleRef.current.cycleId === playbackCycleId
          ) {
            return
          }
          endedHandledCycleRef.current = { requestSeq: mySeq, cycleId: playbackCycleId }

          const attempt = activeAttemptRef.current
          if (attempt && attempt.requestSeq === mySeq) {
            attempt.completed = true
            attempt.confirmed = true
            if (attempt.durationSec > 0) {
              attempt.currentSec = attempt.durationSec
            }
            if (!clearedAwaitingPlayRef.current || clearResetUserPlayedRef.current) {
              clearedAwaitingPlayRef.current = false
              confirmedEpisodeRef.current = {
                sourceId: attempt.sourceId,
                bookUrl: attempt.bookUrl,
                chapter: attempt.chapter,
                index: attempt.index,
                episodeId: attempt.episodeId,
                requestSeq: attempt.requestSeq,
                currentSec: attempt.currentSec,
                durationSec: attempt.durationSec,
                completed: true,
              }
            }
          }
          void flushLoadedProgress('flush', { completed: true, onlyIfRequestSeq: mySeq })

          const nextIdx = findNextPlayableIndex(bookRef.current.chapters, targetIndex, 1)
          if (autoNextRef.current && nextIdx !== null) {
            setResumePrompt(null)
            void loadEpisode(nextIdx, { seekSec: 0, autoPlay: true, skipFlushPrevious: true })
          } else {
            setPlayerState('ended')
          }
        },
        onError: (mediaErr) => {
          if (mySeq !== requestSeqRef.current) return
          const nearOrPastExpiry = typeof result.expiresAt === 'number' && result.expiresAt > 0 && Date.now() >= result.expiresAt - 15_000
          const looksExpired = mediaErr.kind === 'expired' || (mediaErr.kind === 'network' && nearOrPastExpiry)
          // 第 2 阶段：明确过期时按原集仅自动重解析一次，并恢复原播放秒数
          if (looksExpired && expiryRefreshedEpisodeRef.current !== episodeKey) {
            expiryRefreshedEpisodeRef.current = episodeKey
            const attemptSec = activeAttemptRef.current?.requestSeq === mySeq ? activeAttemptRef.current.currentSec : initialSeekSec
            const resumeSec = Math.max(0, Math.floor(attemptSec))
            toast.info(t('video.refreshingExpiredUrl', '播放地址已过期，正在自动刷新并恢复原进度…'))
            void loadEpisode(targetIndex, {
              forceRefresh: true,
              seekSec: resumeSec,
              autoPlay: true,
              isExpiryRefresh: true,
              skipFlushPrevious: true,
            })
            return
          }
          // 媒体加载/解码失败：保留最后一次已确认播放快照，绝不以本集覆盖
          activeAttemptRef.current = null
          setErrorView({
            ...formatMediaError(mediaErr),
            fallbackPageUrl: result.fallbackPageUrl ?? undefined,
          })
          setPlayerState('error')
        },
      })
    } catch (err) {
      if (abortCtrl.signal.aborted || mySeq !== requestSeqRef.current || myIntentSeq !== userIntentSeqRef.current) return
      // 第 2 阶段：普通超时/临时上游故障最多自动重试 2 次（1s / 3s 退避）；权限/登录/用户取消绝不循环重试
      const nextAttempt = retryAttempt + 1
      const retryDelay = isRetryableVideoResolveError(err) ? computeVideoRetryDelayMs(nextAttempt) : null
      if (retryDelay !== null) {
        setRetryStatusText(
          t('video.autoRetrying', {
            attempt: nextAttempt,
            max: 2,
            seconds: Math.round(retryDelay / 1000),
            defaultValue: `请求暂时异常，${Math.round(retryDelay / 1000)} 秒后自动重试（第 ${nextAttempt}/2 次）…`,
          }),
        )
        retryTimerRef.current = setTimeout(() => {
          if (mySeq !== requestSeqRef.current || myIntentSeq !== userIntentSeqRef.current) return
          retryTimerRef.current = null
          setRetryStatusText(null)
          void loadEpisode(targetIndex, {
            forceRefresh: Boolean(options?.forceRefresh),
            seekSec: initialSeekSec,
            autoPlay: options?.autoPlay,
            preserveResumePrompt: options?.preserveResumePrompt,
            isExpiryRefresh: options?.isExpiryRefresh,
            retryAttempt: nextAttempt,
            skipFlushPrevious: true,
            expectedIntentSeq: myIntentSeq,
          })
        }, retryDelay)
        return
      }
      setErrorView(formatApiError(err))
      setPlayerState('error')
    }
  }, [clearPendingRetryTimer, flushLoadedProgress, formatApiError, formatMediaError, t, tryConfirmActiveAttempt])

  // V5：初次进入先向服务端拉取最新进度与版本元数据；若用户等待期间已手动选集/换源/清空/离开，
  // 旧历史绝不能主动切集、跳秒或重现续播弹窗，但作品身份仍一致时仍单独同步 revision 元数据避免盲写。
  useEffect(() => {
    stopOtherMediaPlayback()
    let active = true
    const initAbort = new AbortController()
    initAbortRef.current = initAbort
    const bootIntentSeq = userIntentSeqRef.current
    const bootSourceId = openBook.details.sourceId
    const bootBookUrl = openBook.bookUrl
    const metaGate = historyMetaGateRef.current ?? createHistoryMetaGate()

    const bootstrap = async () => {
      let targetIdx = initialSelectedIndex
      let seekSec = pendingSeekSecRef.current
      pendingSeekSecRef.current = 0

      try {
        const historyResp = await api.videoHistory(bootSourceId, bootBookUrl, initAbort.signal).catch(() => null)
        if (!active || initAbort.signal.aborted) {
          metaGate.resolve()
          return
        }
        const sameBook = bookRef.current.details.sourceId === bootSourceId && bookRef.current.bookUrl === bootBookUrl
        if (historyResp && sameBook) {
          // 作品身份仍一致且未处于清空态时，同步服务端 revision/resetRevision 与逐集标签（不覆盖更新的本地记录）
          if (!clearingInFlightRef.current && !clearedAwaitingPlayRef.current) {
            saverRef.current?.syncServerMeta(historyResp.currentRevision, historyResp.resetRevision)
            setEpisodeHistory((prev) => {
              const merged: Record<string, VideoEpisodeHistoryItem> = { ...prev }
              for (const ep of historyResp.episodes) {
                const existing = merged[ep.episodeId]
                if (!existing || ep.updatedAt >= existing.updatedAt) {
                  merged[ep.episodeId] = ep
                }
              }
              return merged
            })
          }
        }
        metaGate.resolve()

        // 若用户在等待 history 返回期间已经执行过手动选集、换源、清空等操作，立即终止自动导航
        if (!sameBook || userIntentSeqRef.current !== bootIntentSeq) return

        const fresh = historyResp?.latestProgress
          ?? (await api.progress(bootSourceId, bootBookUrl, initAbort.signal))
        if (!active || initAbort.signal.aborted) return
        const stillSameBook = bookRef.current.details.sourceId === bootSourceId && bookRef.current.bookUrl === bootBookUrl
        if (!stillSameBook) return
        if (fresh && !clearingInFlightRef.current && !clearedAwaitingPlayRef.current) {
          saverRef.current?.syncServerMeta(fresh.revision, fresh.resetRevision)
        }
        if (userIntentSeqRef.current !== bootIntentSeq) return

        if (fresh && (!openBook.progress || fresh.updatedAt > openBook.progress.updatedAt)) {
          const freshMatch = matchProgressEpisode(openBook.chapters, fresh)
          if (freshMatch.kind === 'matched') {
            targetIdx = freshMatch.index
            seekSec = shouldOfferResumePrompt(freshMatch.resumePositionMs, undefined, freshMatch.completed)
              ? Math.floor(freshMatch.resumePositionMs / 1000)
              : 0
            setTocNotice(freshMatch.reordered ? 'reordered' : null)
            if (freshMatch.completed) {
              setResumePrompt({
                index: freshMatch.index,
                episodeId: extractEpisodeId(freshMatch.chapter.url),
                title: freshMatch.chapter.title,
                positionMs: freshMatch.resumePositionMs,
                completed: true,
              })
            } else if (shouldOfferResumePrompt(freshMatch.resumePositionMs, undefined, false)) {
              setResumePrompt({
                index: freshMatch.index,
                episodeId: extractEpisodeId(freshMatch.chapter.url),
                title: freshMatch.chapter.title,
                positionMs: freshMatch.resumePositionMs,
                completed: false,
              })
            } else {
              setResumePrompt(null)
            }
          } else if (freshMatch.kind === 'removed') {
            setTocNotice('removed')
            setResumePrompt(null)
            const firstPlayable = findFirstPlayableIndex(openBook.chapters, 0)
            targetIdx = firstPlayable >= 0 ? firstPlayable : 0
            seekSec = 0
          }
        }
      } catch {
        metaGate.resolve()
        // 离线或拉取失败时平滑回退到开书快照里的进度
      }
      if (!active || initAbort.signal.aborted) return
      if (userIntentSeqRef.current !== bootIntentSeq) return
      if (bookRef.current.details.sourceId !== bootSourceId || bookRef.current.bookUrl !== bootBookUrl) return
      void loadEpisode(targetIdx, {
        seekSec,
        autoPlay: true,
        preserveResumePrompt: true,
        expectedIntentSeq: bootIntentSeq,
      })
    }

    void bootstrap()
    return () => {
      active = false
      userIntentSeqRef.current += 1
      metaGate.resolve()
      initAbort.abort()
      clearPendingRetryTimer()
      longPressRef.current?.cancel()
      prefetchAbortRef.current?.abort()
      resolveAbortRef.current?.abort()
      requestSeqRef.current++
      void flushLoadedProgress('flush', { keepalive: true })
      saverRef.current?.dispose()
      controllerRef.current?.destroy()
      controllerRef.current = null
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  // 查询书架收藏状态
  useEffect(() => {
    let active = true
    void api.bookshelf()
      .then(items => {
        if (!active) return
        const exists = items.some(it => it.sourceId === book.details.sourceId && it.bookUrl === book.bookUrl)
        setInShelf(exists)
      })
      .catch(() => {
        if (active) setInShelf(false)
      })
    return () => {
      active = false
    }
  }, [book.details.sourceId, book.bookUrl])

  // V1：将当前打开作品绑定到统一离线补传监听器，online 恢复走统一单飞调度器（不再双轨竞态提交）
  useEffect(() => {
    const sId = book.details.sourceId
    const bUrl = book.bookUrl
    return registerProgressFlushListener(sId, bUrl, {
      onSynced: (_item, saved) => {
        saverRef.current?.notifyExternalSync(saved)
      },
      onConflict: (item, conflict) => {
        if (!conflict) return
        saverRef.current?.notifyExternalConflict(conflict, {
          sourceId: item.sourceId,
          bookUrl: item.bookUrl,
          chapterUrl: item.chapterUrl,
          chapterIndex: item.chapterIndex,
          scrollPosition: item.scrollPosition,
          positionMs: item.positionMs ?? 0,
          durationMs: item.durationMs ?? null,
          chapterTitle: item.chapterTitle ?? '',
          bookKind: 'video',
          episodeId: item.episodeId ?? extractEpisodeId(item.chapterUrl),
          completed: Boolean(item.completed),
          baseRevision: item.baseRevision,
          resetRevision: item.resetRevision,
          forceOverwrite: false,
          updatedAt: item.updatedAt,
        })
      },
      onResetRejected: (_item, serverProgress) => {
        saverRef.current?.notifyExternalResetRejected(serverProgress)
      },
    })
  }, [book.details.sourceId, book.bookUrl])

  // 切后台 / 关闭页 / 网络恢复 / 窗口失焦事件监听（同时取消长按加速与受控预解析）
  useEffect(() => {
    if (typeof window === 'undefined') return
    const onVisibility = () => {
      if (document.visibilityState === 'hidden') {
        longPressRef.current?.cancel()
        prefetchAbortRef.current?.abort()
        void flushLoadedProgress('flush', { keepalive: true })
      }
    }
    const onBlur = () => {
      longPressRef.current?.cancel()
      stagePointerRef.current = null
      setSwipeCue(null)
    }
    const onPageHide = () => {
      longPressRef.current?.cancel()
      prefetchAbortRef.current?.abort()
      void flushLoadedProgress('flush', { keepalive: true })
    }
    const onOnline = () => {
      void flushUnifiedOfflineProgress({
        onlyBook: { sourceId: bookRef.current.details.sourceId, bookUrl: bookRef.current.bookUrl },
      })
    }
    document.addEventListener('visibilitychange', onVisibility)
    window.addEventListener('blur', onBlur)
    window.addEventListener('pagehide', onPageHide)
    window.addEventListener('online', onOnline)
    return () => {
      document.removeEventListener('visibilitychange', onVisibility)
      window.removeEventListener('blur', onBlur)
      window.removeEventListener('pagehide', onPageHide)
      window.removeEventListener('online', onOnline)
    }
  }, [flushLoadedProgress])

  // 第 3 阶段：受控下一集元信息预解析（仅在用户开启、非省流、非弱网、页面可见且稳定播放中触发；绝不改动进度/书架/触发外跳）
  useEffect(() => {
    if (nextPlayableIndex === null) return
    const nextChapter = book.chapters[nextPlayableIndex]
    if (!nextChapter || isVolumeChapter(nextChapter)) return
    const nextKey = `${book.details.sourceId}\u0000${book.bookUrl}\u0000${extractEpisodeId(nextChapter.url)}`
    const net = readNetworkHint()
    const allowed = shouldPrefetchNextEpisode({
      userEnabled: nextPrefetchEnabled,
      documentHidden: typeof document !== 'undefined' && document.visibilityState === 'hidden',
      saveData: net.saveData,
      effectiveType: net.effectiveType,
      playerState,
      hasNextEpisode: true,
      alreadyPrefetched: prefetchedNextRef.current?.key === nextKey,
    })
    if (!allowed) {
      if (playerState === 'buffering' || playerState === 'error') {
        prefetchAbortRef.current?.abort()
        prefetchAbortRef.current = null
      }
      return
    }
    const ctrl = new AbortController()
    prefetchAbortRef.current?.abort()
    prefetchAbortRef.current = ctrl
    const timer = setTimeout(() => {
      void api.resolveVideo(
        {
          sourceId: book.details.sourceId,
          bookUrl: book.bookUrl,
          chapterUrl: nextChapter.url,
          chapterIndex: nextChapter.index,
          forceRefresh: false,
        },
        ctrl.signal,
      ).then(res => {
        if (ctrl.signal.aborted) return
        if (res.kind === 'media') {
          prefetchedNextRef.current = { key: nextKey, response: res, cachedAt: Date.now() }
        }
      }).catch(() => {
        // 预解析失败静默忽略，不影响当前播放
      })
    }, 2000)
    return () => {
      clearTimeout(timer)
      ctrl.abort()
    }
  }, [book.bookUrl, book.chapters, book.details.sourceId, nextPlayableIndex, nextPrefetchEnabled, playerState])

  // 第 3 阶段无障碍：移动端抽屉打开聚焦关闭键，关闭后焦点归还顶栏选集按钮
  useEffect(() => {
    if (typeof window === 'undefined') return
    const isNarrow = window.innerWidth <= 768
    if (episodePanelOpen && isNarrow) {
      wasMobileDrawerOpenRef.current = true
      episodeDrawerCloseRef.current?.focus()
    } else if (!episodePanelOpen && wasMobileDrawerOpenRef.current) {
      wasMobileDrawerOpenRef.current = false
      episodeToggleBtnRef.current?.focus()
    }
  }, [episodePanelOpen])

  // 键盘快捷键：Space 播放/暂停、左右 ±10s、Esc 分层退出
  useEffect(() => {
    if (typeof window === 'undefined') return
    const onKeyDown = (event: KeyboardEvent) => {
      if (isEditableElement(event.target)) return
      if (event.key === 'Escape') {
        if (showSourceSwitch) {
          setShowSourceSwitch(false)
          return
        }
        if (typeof window !== 'undefined' && window.innerWidth <= 768 && episodePanelOpen) {
          setEpisodePanelOpen(false)
          return
        }
        if (controllerRef.current?.isFullscreen()) {
          controllerRef.current.exitFullscreen()
          return
        }
        flushLoadedProgress('flush')
        onClose()
        return
      }
      if (playerState === 'external' || playerState === 'error' || playerState === 'resolving') return
      if (event.code === 'Space' || event.key === ' ') {
        event.preventDefault()
        clearResetUserPlayedRef.current = true
        void controllerRef.current?.togglePlay()
      } else if (event.key === 'ArrowLeft') {
        event.preventDefault()
        controllerRef.current?.seekBy(-10)
      } else if (event.key === 'ArrowRight') {
        event.preventDefault()
        controllerRef.current?.seekBy(10)
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [episodePanelOpen, flushLoadedProgress, onClose, playerState, showSourceSwitch])

  const handleClose = () => {
    flushLoadedProgress('flush')
    onClose()
  }

  const handleOpenProxySettings = () => {
    flushLoadedProgress('flush')
    onClose()
    if (typeof window !== 'undefined') {
      window.location.hash = '#webdav'
    }
  }

  const handleToggleShelf = async () => {
    if (shelfBusy) return
    setShelfBusy(true)
    try {
      if (inShelf) {
        await api.removeFromBookshelf(book.details.sourceId, book.bookUrl)
        setInShelf(false)
        toast.info(t('shelf.removedFromShelfToast', { name: book.details.name, defaultValue: `《${book.details.name}》已移出书架` }))
      } else {
        await api.addToBookshelf({
          sourceId: book.details.sourceId,
          bookUrl: book.bookUrl,
          name: book.details.name,
          author: book.details.author,
          tocUrl: book.details.tocUrl,
          coverUrl: book.details.coverUrl,
          bookKind: 'video',
          alternateSources: book.details.alternateSources,
        })
        setInShelf(true)
        toast.success(t('shelf.addedToShelfToast', { name: book.details.name, defaultValue: `《${book.details.name}》已加入书架` }))
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('shelf.toggleShelfFailed', '操作书架失败'))
    } finally {
      setShelfBusy(false)
    }
  }

  // V3：清空观看记录——两阶段服务端确认，不猜测版本号，失败可恢复，成功后忽略 seeked/pause/hide/unmount 自动写回
  const handleClearProgress = async () => {
    if (clearingInFlightRef.current) return
    if (typeof window !== 'undefined') {
      const ok = window.confirm(
        t('video.clearProgressConfirm', '确定清空这部短剧的观看记录吗？书架收藏会保留。'),
      )
      if (!ok) return
    }
    const curBook = bookRef.current
    const targetSourceId = curBook.details.sourceId
    const targetBookUrl = curBook.bookUrl
    const targetSaver = saverRef.current
    clearingInFlightRef.current = true
    userIntentSeqRef.current += 1
    controllerRef.current?.pause()
    targetSaver?.pauseForClear()

    const applyClearConfirmed = async () => {
      removeOfflineProgress(targetSourceId, targetBookUrl)
      try {
        const freshHist = await api.videoHistory(targetSourceId, targetBookUrl)
        if (saverRef.current === targetSaver && !targetSaver?.isDisposed()) {
          targetSaver?.completeClear(freshHist.currentRevision, freshHist.resetRevision)
        }
      } catch {
        // 删除成功但取版本失败：禁止盲目猜测版本号，等待下次核对服务端真实版本后再恢复写入
        if (saverRef.current === targetSaver && !targetSaver?.isDisposed()) {
          targetSaver?.markClearNeedsReconcile()
        }
      }
      if (bookRef.current.details.sourceId !== targetSourceId || bookRef.current.bookUrl !== targetBookUrl) {
        return
      }
      clearedAwaitingPlayRef.current = true
      clearResetUserPlayedRef.current = false
      confirmedEpisodeRef.current = null
      if (activeAttemptRef.current) {
        activeAttemptRef.current.confirmed = false
        activeAttemptRef.current.hasPlayingEvent = false
        activeAttemptRef.current.currentSec = 0
        activeAttemptRef.current.completed = false
      }
      setEpisodeHistory({})
      setProgressConflict(null)
      setResumePrompt(null)
      setTocNotice(null)
      setCurrentSec(0)
      controllerRef.current?.seekTo(0, { programmatic: true })
      toast.success(t('video.clearProgressSuccess', '已清空观看记录'))
    }

    try {
      await api.deleteProgress(targetSourceId, targetBookUrl)
      await applyClearConfirmed()
    } catch (err) {
      const definiteServerReject = err instanceof ApiHttpError && err.status >= 400
      if (definiteServerReject) {
        // 明确失败（如 500/403）：不递增版本、不清空本地可恢复快照、明确提示重试
        targetSaver?.abortClearAndRestore()
        toast.error(err instanceof Error ? err.message : t('video.clearProgressFailed', '清空观看记录失败'))
      } else {
        // 超时或断网（不确定服务端是否已执行删除）：先核对服务端真实状态，绝不盲写旧记录
        try {
          const checkHist = await api.videoHistory(targetSourceId, targetBookUrl)
          const serverStillHasHistory = Boolean(checkHist.latestProgress) || checkHist.episodes.length > 0
          if (!serverStillHasHistory) {
            await applyClearConfirmed()
          } else {
            targetSaver?.syncServerMeta(checkHist.currentRevision, checkHist.resetRevision)
            targetSaver?.abortClearAndRestore()
            toast.error(err instanceof Error ? err.message : t('video.clearProgressFailed', '清空观看记录失败'))
          }
        } catch {
          targetSaver?.markClearNeedsReconcile()
          toast.error(err instanceof Error ? err.message : t('video.clearProgressFailed', '清空观看记录失败，请检查网络后重试'))
        }
      }
    } finally {
      clearingInFlightRef.current = false
    }
  }

  const handleRefreshToc = async () => {
    if (refreshingToc) return
    setRefreshingToc(true)
    try {
      let fresh = await api.chapters(book.details.sourceId, book.details.tocUrl, undefined, { forceRefresh: true })
      if (fresh.length === 0 && book.bookUrl !== book.details.tocUrl) {
        fresh = await api.chapters(book.details.sourceId, book.bookUrl, undefined, { forceRefresh: true })
      }
      if (fresh.length === 0) {
        toast.warning(t('video.emptyEpisodes', '未获取到有效剧集列表'))
        return
      }
      const prevChapter = book.chapters[selectedIndex]
      const syntheticProgress: ReadingProgress | null = prevChapter
        ? {
            sourceId: book.details.sourceId,
            bookUrl: book.bookUrl,
            chapterUrl: prevChapter.url,
            chapterIndex: prevChapter.index,
            chapterTitle: prevChapter.title,
            episodeId: extractEpisodeId(prevChapter.url),
            scrollPosition: 0,
            positionMs: Math.round(currentSec * 1000),
            updatedAt: Date.now(),
            bookKind: 'video',
          }
        : null
      const matched = matchProgressEpisode(fresh, syntheticProgress)
      const nextBook: OpenBook = { ...book, chapters: fresh }
      bookRef.current = nextBook
      setBook(nextBook)

      if (matched.kind === 'matched') {
        setTocNotice(matched.reordered ? 'reordered' : null)
        void loadEpisode(matched.index, {
          forceRefresh: true,
          seekSec: Math.floor(matched.resumePositionMs / 1000),
          autoPlay: true,
          userInitiated: true,
        })
      } else {
        setTocNotice('removed')
        const firstPlayable = findFirstPlayableIndex(fresh, 0)
        if (firstPlayable >= 0) {
          void loadEpisode(firstPlayable, { forceRefresh: true, seekSec: 0, autoPlay: true, userInitiated: true })
        }
      }
      toast.success(t('video.tocRefreshed', '剧集目录已刷新'))
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('video.tocRefreshFailed', '刷新目录失败'))
    } finally {
      setRefreshingToc(false)
    }
  }

  // V2：换源严格隔离新旧作品身份、保存器、版本与历史——失败保留 A 原状，成功重置并仅按 B 自己的历史恢复确认集
  const handleSourceSwitch = async (chosen: { result: SearchResult; chapters: Chapter[]; targetChapterIndex: number }) => {
    const prevBook = bookRef.current
    const prevSaver = saverRef.current
    try {
      // 1. 换源前暂停旧源播放并将 A 的已确认进度按 A 自己的身份落库（失败则保留在 A 的离线队列中）
      controllerRef.current?.pause()
      await flushLoadedProgress('flush')
      await prevSaver?.waitForIdle()

      // 2. 调用换源接口；若失败，A 的播放器、bookRef 与 saverRef 保持完好可用
      const switched = await switchBookSource(prevBook, chosen, t('common.unknownBook', '未知书名'))
      const nextBook: OpenBook = {
        ...prevBook,
        ...switched.book,
        bookKind: 'video',
        details: { ...switched.book.details, bookKind: 'video' },
      }
      const targetIndex = findFirstPlayableIndex(nextBook.chapters, switched.targetChapterIndex)

      // 3. 换源已落库：彻底隔离并销毁 A 的异步任务与保存器（绝不让 A 的延迟响应覆盖 B）
      const myIntentSeq = ++userIntentSeqRef.current
      requestSeqRef.current += 1
      initAbortRef.current?.abort()
      resolveAbortRef.current?.abort()
      prefetchAbortRef.current?.abort()
      clearPendingRetryTimer()
      controllerRef.current?.teardownMedia()
      prevSaver?.dispose()

      activeAttemptRef.current = null
      confirmedEpisodeRef.current = null
      endedHandledCycleRef.current = null
      expiryRefreshedEpisodeRef.current = null
      prefetchedNextRef.current = null
      clearedAwaitingPlayRef.current = false
      clearResetUserPlayedRef.current = true

      // 4. 为 B 创建全新的独立保存器与元数据闸门，重置冲突、历史、重试状态
      const nextMetaGate = createHistoryMetaGate()
      const nextSaver = createSaverForBook(nextBook.details.sourceId, nextBook.bookUrl)
      saverRef.current = nextSaver
      bookRef.current = nextBook
      setBook(nextBook)
      setShowSourceSwitch(false)
      setEpisodeHistory({})
      setProgressConflict(null)
      setRetryStatusText(null)
      setResumePrompt(null)
      setTocNotice(null)
      setSyncState('idle')
      setLastSyncedAt(null)

      // 5. 读取 B 自己的 revision / resetRevision 与逐集历史；仅当确认为用户选定的同一集才恢复 B 的秒数
      let targetSeekSec = 0
      try {
        const bHistory = await api.videoHistory(nextBook.details.sourceId, nextBook.bookUrl)
        if (
          myIntentSeq === userIntentSeqRef.current &&
          bookRef.current.details.sourceId === nextBook.details.sourceId &&
          bookRef.current.bookUrl === nextBook.bookUrl
        ) {
          nextSaver.syncServerMeta(bHistory.currentRevision, bHistory.resetRevision)
          const bMap: Record<string, VideoEpisodeHistoryItem> = {}
          for (const ep of bHistory.episodes) {
            bMap[ep.episodeId] = ep
          }
          setEpisodeHistory(bMap)
          const targetChapter = targetIndex >= 0 ? nextBook.chapters[targetIndex] : undefined
          if (targetChapter) {
            const targetEpId = extractEpisodeId(targetChapter.url)
            const matchedEp = bMap[targetEpId]
              ?? (bHistory.latestProgress &&
                (bHistory.latestProgress.episodeId === targetEpId || bHistory.latestProgress.chapterUrl === targetChapter.url)
                ? {
                    episodeId: targetEpId,
                    chapterIndex: bHistory.latestProgress.chapterIndex,
                    chapterTitle: bHistory.latestProgress.chapterTitle,
                    chapterUrl: bHistory.latestProgress.chapterUrl,
                    positionMs: bHistory.latestProgress.positionMs ?? 0,
                    durationMs: bHistory.latestProgress.durationMs ?? null,
                    completed: Boolean(bHistory.latestProgress.completed),
                    revision: bHistory.currentRevision,
                    resetRevision: bHistory.resetRevision,
                    updatedAt: bHistory.latestProgress.updatedAt,
                  }
                : null)
            if (matchedEp && !matchedEp.completed && shouldOfferResumePrompt(matchedEp.positionMs, matchedEp.durationMs ?? undefined, false)) {
              targetSeekSec = Math.floor(matchedEp.positionMs / 1000)
            }
          }
        }
      } catch {
        // 离线或拉取 B 历史失败：B 从头播放
      } finally {
        nextMetaGate.resolve()
      }

      if (myIntentSeq !== userIntentSeqRef.current) return
      if (targetIndex >= 0) {
        void loadEpisode(targetIndex, {
          forceRefresh: true,
          seekSec: targetSeekSec,
          autoPlay: true,
          skipFlushPrevious: true,
          expectedIntentSeq: myIntentSeq,
        })
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : t('common.failed', '操作失败'))
    }
  }

  const handleRateChange = (nextRate: number) => {
    setPlaybackRate(nextRate)
    saveVideoPlaybackRate(nextRate)
    controllerRef.current?.setPlaybackRate(nextRate)
  }

  const handleAutoNextToggle = (checked: boolean) => {
    setAutoNext(checked)
    saveVideoAutoNext(checked)
  }

  const handleTogglePortraitSwipe = () => {
    const next: PortraitSwipePreference = portraitSwipeActive ? 'off' : 'on'
    setPortraitSwipePref(next)
    saveVideoPortraitSwipePref(next)
    setLiveAnnouncement(
      next === 'on'
        ? t('video.portraitSwipeEnabledToast', '已开启竖屏上下滑切集')
        : t('video.portraitSwipeDisabledToast', '已关闭竖屏上下滑切集'),
    )
  }

  const handleToggleNextPrefetch = (checked: boolean) => {
    setNextPrefetchEnabled(checked)
    saveVideoNextPrefetch(checked)
    if (!checked) {
      prefetchAbortRef.current?.abort()
      prefetchedNextRef.current = null
    }
  }

  const handleTogglePip = async () => {
    const active = await controllerRef.current?.togglePip()
    if (typeof active === 'boolean') {
      setInPip(active)
    }
  }

  const handleStagePointerDown = (e: React.PointerEvent<HTMLElement>) => {
    if (!resolvedMedia || playerState === 'resolving' || playerState === 'external' || playerState === 'error') return
    if (e.pointerType === 'mouse' && e.button !== 0) return
    if (shouldIgnoreStageGestureTarget(e.target)) return
    stagePointerRef.current = { pointerId: e.pointerId, startX: e.clientX, startY: e.clientY }
    longPressRef.current?.start(e.clientX, e.clientY, playbackRateRef.current)
  }

  const handleStagePointerMove = (e: React.PointerEvent<HTMLElement>) => {
    const tracked = stagePointerRef.current
    if (!tracked || tracked.pointerId !== e.pointerId) return
    longPressRef.current?.move(e.clientX, e.clientY)
    if (!portraitSwipeActive || longPressRef.current?.isBoosted()) {
      setSwipeCue(null)
      return
    }
    const vw = typeof window !== 'undefined' ? window.innerWidth : 0
    const vh = typeof window !== 'undefined' ? window.innerHeight : 0
    if (isSystemEdgeTouch(tracked.startX, tracked.startY, vw, vh)) {
      setSwipeCue(null)
      return
    }
    const dx = e.clientX - tracked.startX
    const dy = e.clientY - tracked.startY
    if (Math.abs(dy) >= 40 && Math.abs(dy) >= Math.abs(dx) * 1.4) {
      setSwipeCue(dy < 0 ? 'next' : 'prev')
    } else {
      setSwipeCue(null)
    }
  }

  const handleStagePointerUp = (e: React.PointerEvent<HTMLElement>) => {
    const tracked = stagePointerRef.current
    if (!tracked || tracked.pointerId !== e.pointerId) return
    stagePointerRef.current = null
    setSwipeCue(null)
    const wasBoosted = longPressRef.current?.end() ?? false
    if (!portraitSwipeActive || wasBoosted) return
    const vw = typeof window !== 'undefined' ? window.innerWidth : 0
    const vh = typeof window !== 'undefined' ? window.innerHeight : 0
    const dir = evaluatePortraitSwipe({
      startX: tracked.startX,
      startY: tracked.startY,
      endX: e.clientX,
      endY: e.clientY,
      viewportWidth: vw,
      viewportHeight: vh,
      wasLongPressBoosted: wasBoosted,
    })
    if (dir === 'next') {
      if (nextPlayableIndex !== null) {
        const nextTitle = bookRef.current.chapters[nextPlayableIndex]?.title ?? ''
        setLiveAnnouncement(t('video.switchingToEpisode', { title: nextTitle, defaultValue: `切换到 ${nextTitle}` }))
        void loadEpisode(nextPlayableIndex, { seekSec: 0, autoPlay: true, userInitiated: true })
      } else {
        toast.info(t('video.alreadyLastEpisode', '已是最后一集'))
      }
    } else if (dir === 'prev') {
      if (prevPlayableIndex !== null) {
        const prevTitle = bookRef.current.chapters[prevPlayableIndex]?.title ?? ''
        setLiveAnnouncement(t('video.switchingToEpisode', { title: prevTitle, defaultValue: `切换到 ${prevTitle}` }))
        void loadEpisode(prevPlayableIndex, { seekSec: 0, autoPlay: true, userInitiated: true })
      } else {
        toast.info(t('video.alreadyFirstEpisode', '已是第一集'))
      }
    }
  }

  const handleStagePointerCancel = (e: React.PointerEvent<HTMLElement>) => {
    const tracked = stagePointerRef.current
    if (tracked && tracked.pointerId !== e.pointerId) return
    stagePointerRef.current = null
    setSwipeCue(null)
    longPressRef.current?.cancel()
  }

  const handleManualPlayAfterAutoplayBlock = async () => {
    userIntentSeqRef.current += 1
    clearResetUserPlayedRef.current = true
    const res = await controllerRef.current?.play()
    if (res === 'playing') {
      setAutoplayBlocked(false)
    }
  }

  // V6：统一重播入口（横幅「重新播放」与播完遮罩「重新播放」共用），推进播放周期并复位完成态，使新一轮播完再次生效
  const handleReplayEpisode = async () => {
    userIntentSeqRef.current += 1
    clearResetUserPlayedRef.current = true
    setResumePrompt(null)
    const ctrl = controllerRef.current
    const attempt = activeAttemptRef.current
    if (ctrl && ctrl.getVideo() && attempt && attempt.requestSeq === requestSeqRef.current) {
      const { status, playbackCycleId } = await ctrl.replay()
      attempt.playbackCycleId = playbackCycleId
      attempt.completed = false
      attempt.currentSec = 0
      attempt.initialSeekPending = false
      attempt.playingStartSec = 0
      setCurrentSec(0)
      if (status === 'blocked') {
        setAutoplayBlocked(true)
        setPlayerState('paused')
      } else if (status === 'playing') {
        setAutoplayBlocked(false)
        setPlayerState('playing')
        if (confirmedEpisodeRef.current && confirmedEpisodeRef.current.requestSeq === attempt.requestSeq) {
          confirmedEpisodeRef.current = {
            ...confirmedEpisodeRef.current,
            currentSec: 0,
            completed: false,
          }
        }
      }
      return
    }
    void loadEpisode(selectedIndexRef.current, { seekSec: 0, autoPlay: true, userInitiated: true })
  }

  const handleLocateCurrent = () => {
    if (segments.length > 0) {
      setActiveSegment(locateEpisodeSegment(selectedIndex, book.chapters.length, VIDEO_EPISODE_SEGMENT_SIZE))
    }
    if (typeof document !== 'undefined') {
      const el = document.querySelector(`[data-video-episode-index="${selectedIndex}"]`)
      el?.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
    }
  }

  const syncLabel = useMemo(() => {
    switch (syncState) {
      case 'saving':
        return t('video.syncSaving', '保存中')
      case 'synced':
        return lastSyncedAt ? t('video.syncSaved', '进度已同步') : ''
      case 'offline_pending':
        return t('video.syncOfflinePending', '离线待同步')
      case 'error':
        return t('video.syncFailed', '同步失败，将重试')
      case 'conflict':
        return t('video.syncConflict', '进度冲突待确认')
      default:
        return ''
    }
  }, [lastSyncedAt, syncState, t])

  return (
    <div className={`reader-workspace video-workspace theme-${theme}`}>
      {/* 顶部栏 */}
      <header className="video-topbar">
        <div className="video-topbar-left">
          <button type="button" className="video-action-btn" onClick={handleClose} aria-label={t('common.back', '返回')}>
            <Icon name="arrowLeft" />
            <span className="video-btn-label-desktop">{t('common.back', '返回')}</span>
          </button>
          <div className="video-title-stack">
            <h2 className="video-series-title" title={book.details.name}>{book.details.name}</h2>
            <span className="video-episode-subtitle" title={currentChapter?.title ?? ''}>
              {currentChapter ? currentChapter.title : t('video.noEpisodeSelected', '未选择剧集')}
            </span>
          </div>
        </div>

        <div className="video-topbar-actions">
          <button
            type="button"
            className={`video-action-btn ${inShelf ? 'active' : ''}`}
            onClick={() => void handleToggleShelf()}
            disabled={shelfBusy || inShelf === null}
            title={inShelf ? t('shelf.removeFromShelf', '移出书架') : t('shelf.addToShelf', '加入书架')}
          >
            <Icon name={inShelf ? 'check' : 'plus'} />
            <span className="video-btn-label-desktop">{inShelf ? t('shelf.inShelf', '已在书架') : t('shelf.addToShelf', '加入书架')}</span>
          </button>

          <button
            type="button"
            className="video-action-btn"
            onClick={() => setShowSourceSwitch(true)}
            title={t('source.switchSourceTitle', '切换书源')}
          >
            <Icon name="sliders" />
            <span className="video-btn-label-desktop">{t('video.switchSource', '换源')}</span>
          </button>

          <button
            type="button"
            className="video-action-btn danger"
            onClick={() => void handleClearProgress()}
            title={t('video.clearProgress', '清空观看记录')}
          >
            <Icon name="trash" />
            <span className="video-btn-label-desktop">{t('video.clearProgress', '清记录')}</span>
          </button>

          <button
            ref={episodeToggleBtnRef}
            type="button"
            className={`video-action-btn ${episodePanelOpen ? 'active' : ''}`}
            onClick={() => setEpisodePanelOpen(v => !v)}
            aria-expanded={episodePanelOpen}
            title={t('video.episodes', '选集')}
          >
            <Icon name="list" />
            <span className="video-btn-label-desktop">{t('video.episodes', '选集')}</span>
          </button>
        </div>
      </header>

      {/* 续播 / 目录变更提示条 */}
      {resumePrompt && (
        <div className="video-banner" role="status">
          <span>
            {resumePrompt.completed
              ? t('video.completedPrompt', { title: resumePrompt.title, defaultValue: `上次已看完「${resumePrompt.title}」` })
              : t('video.resumePrompt', {
                  title: resumePrompt.title,
                  time: formatVideoTime(resumePrompt.positionMs),
                  defaultValue: `上次观看到「${resumePrompt.title}」${formatVideoTime(resumePrompt.positionMs)}`,
                })}
          </span>
          <div className="video-banner-actions">
            {resumePrompt.completed ? (
              <>
                {nextPlayableIndex !== null && (
                  <button
                    type="button"
                    className="primary-button"
                    onClick={() => {
                      setResumePrompt(null)
                      void loadEpisode(nextPlayableIndex, { seekSec: 0, autoPlay: true, userInitiated: true })
                    }}
                  >
                    {t('video.nextEpisode', '下一集')}
                  </button>
                )}
                <button
                  type="button"
                  className="subtle-button"
                  onClick={() => void handleReplayEpisode()}
                >
                  {t('video.replayEpisode', '重新播放')}
                </button>
              </>
            ) : (
              <>
                <button
                  type="button"
                  className="primary-button"
                  onClick={() => {
                    userIntentSeqRef.current += 1
                    clearResetUserPlayedRef.current = true
                    const sec = Math.floor(resumePrompt.positionMs / 1000)
                    setResumePrompt(null)
                    controllerRef.current?.seekTo(sec, { programmatic: true })
                    void controllerRef.current?.play()
                  }}
                >
                  {t('video.resumeAt', {
                    time: formatVideoTime(resumePrompt.positionMs),
                    defaultValue: `继续观看 ${formatVideoTime(resumePrompt.positionMs)}`,
                  })}
                </button>
                <button
                  type="button"
                  className="subtle-button"
                  onClick={() => {
                    void handleReplayEpisode()
                  }}
                >
                  {t('video.restartFromBeginning', '从头播放')}
                </button>
              </>
            )}
          </div>
        </div>
      )}

      {tocNotice && (
        <div className="video-banner" role="status">
          <span>
            {tocNotice === 'removed'
              ? t('video.episodeRemovedNotice', '上次观看的剧集已变更或下架，已为你重新定位选集（未套用旧断点）')
              : t('video.episodeReorderedNotice', '剧集目录顺序已更新，已自动定位到上次观看的对应剧集')}
          </span>
          <button type="button" className="subtle-button" onClick={() => setTocNotice(null)}>
            {t('common.close', '关闭')}
          </button>
        </div>
      )}

      {/* 第 2 阶段：跨设备进度冲突提示条（绝不强行按最大集数或最大秒数静默覆盖） */}
      {progressConflict && (
        <div className="video-banner" role="alert">
          <span>
            {progressConflict.conflict.serverProgress
              ? t('video.conflictPrompt', {
                  title: progressConflict.conflict.serverProgress.chapterTitle || `#${progressConflict.conflict.serverProgress.chapterIndex + 1}`,
                  time: formatVideoTime(progressConflict.conflict.serverProgress.positionMs),
                  defaultValue: `另一台设备已更新进度至「${progressConflict.conflict.serverProgress.chapterTitle || `#${progressConflict.conflict.serverProgress.chapterIndex + 1}`}」${formatVideoTime(progressConflict.conflict.serverProgress.positionMs)}`,
                })
              : t('video.conflictPromptGeneric', '另一台设备已更新或清空了这部短剧的观看进度，请选择处理方式')}
          </span>
          <div className="video-banner-actions">
            <button
              type="button"
              className="primary-button"
              onClick={() => {
                const { conflict } = progressConflict
                saverRef.current?.adoptServerProgress(conflict.serverRevision, conflict.resetRevision)
                setProgressConflict(null)
                if (conflict.serverProgress) {
                  const matched = matchProgressEpisode(book.chapters, conflict.serverProgress)
                  if (matched.kind === 'matched') {
                    const seekSec = matched.completed ? 0 : Math.floor(matched.resumePositionMs / 1000)
                    void loadEpisode(matched.index, { seekSec, autoPlay: true, userInitiated: true })
                  }
                }
              }}
            >
              {t('video.adoptRemoteProgress', '采用最新进度')}
            </button>
            <button
              type="button"
              className="subtle-button"
              onClick={() => {
                const { conflict, localPayload } = progressConflict
                setProgressConflict(null)
                void saverRef.current?.forceOverwriteNow(
                  {
                    sourceId: localPayload.sourceId,
                    bookUrl: localPayload.bookUrl,
                    chapterUrl: localPayload.chapterUrl,
                    chapterIndex: localPayload.chapterIndex,
                    scrollPosition: localPayload.scrollPosition,
                    positionMs: localPayload.positionMs,
                    durationMs: localPayload.durationMs,
                    chapterTitle: localPayload.chapterTitle,
                    episodeId: localPayload.episodeId,
                    completed: localPayload.completed,
                  },
                  conflict.serverRevision,
                  conflict.resetRevision,
                )
              }}
            >
              {t('video.keepLocalProgress', '保留本机进度')}
            </button>
          </div>
        </div>
      )}

      {/* 无障碍屏幕阅读器实时播报区 */}
      <div className="video-sr-only" aria-live="polite" aria-atomic="true">
        {liveAnnouncement}
      </div>

      {/* 主体：左播放区 + 右/底选集栏 */}
      <div className="video-body">
        <div className="video-stage-column">
          <section
            className={`video-player-stage ${portraitSwipeActive ? 'portrait-swipe-active' : ''}`}
            aria-label={t('video.playerRegion', '视频播放器')}
            onPointerDown={handleStagePointerDown}
            onPointerMove={handleStagePointerMove}
            onPointerUp={handleStagePointerUp}
            onPointerCancel={handleStagePointerCancel}
          >
            <div
              ref={artMountRef}
              className={`video-art-mount ${fitMode === 'cover' ? 'fit-cover' : 'fit-contain'}`}
            />

            {/* 第 3 阶段：长按临时 2x 倍速浮标 */}
            {longPressBoosted && (
              <div className="video-gesture-pill" role="status">
                {t('video.longPressBoostActive', '长按 2x 快进中')}
              </div>
            )}

            {/* 第 3 阶段：竖屏滑动切集方向提示 */}
            {!longPressBoosted && swipeCue && (
              <div className="video-gesture-pill" role="status">
                {swipeCue === 'next'
                  ? (nextPlayableIndex !== null ? t('video.swipeReleaseNext', '松手切换下一集') : t('video.alreadyLastEpisode', '已是最后一集'))
                  : (prevPlayableIndex !== null ? t('video.swipeReleasePrev', '松手切换上一集') : t('video.alreadyFirstEpisode', '已是第一集'))}
              </div>
            )}

            {/* 解析加载中 */}
            {playerState === 'resolving' && (
              <div className="video-overlay-card" role="status">
                <h3>{t('video.resolvingTitle', '正在解析剧集地址...')}</h3>
                <p>{retryStatusText || currentChapter?.title || ''}</p>
              </div>
            )}

            {/* 自动播放被浏览器策略拦截：明确显示大播放键，绝不死循环 play() */}
            {autoplayBlocked && playerState !== 'error' && playerState !== 'external' && playerState !== 'resolving' && (
              <div className="video-overlay-card" role="status">
                <h3>{t('video.autoplayBlockedTitle', '浏览器已暂停自动播放')}</h3>
                <p>{t('video.autoplayBlockedDesc', '点击下方按钮开始播放当前剧集。')}</p>
                <div className="video-overlay-actions">
                  <button
                    type="button"
                    className="video-autoplay-play-btn"
                    onClick={() => void handleManualPlayAfterAutoplayBlock()}
                  >
                    <Icon name="play" width={18} height={18} />
                    <span>{t('video.tapToPlay', '点击开始播放')}</span>
                  </button>
                </div>
              </div>
            )}

            {/* 播完提示（末集或关闭自动连播时，绝不偷偷循环回第 1 集） */}
            {playerState === 'ended' && (
              <div className="video-overlay-card" role="status">
                <h3>{nextPlayableIndex === null ? t('video.seriesEndedTitle', '已播完') : t('video.episodeEndedTitle', '本集已播完')}</h3>
                <p>
                  {nextPlayableIndex === null
                    ? t('video.seriesEndedDesc', '这已是当前目录的最后一集。')
                    : t('video.episodeEndedDesc', '当前未开启自动连播，可选择播放下一集或重播。')}
                </p>
                <div className="video-overlay-actions">
                  {nextPlayableIndex !== null && (
                    <button
                      type="button"
                      className="primary-button"
                      onClick={() => void loadEpisode(nextPlayableIndex, { seekSec: 0, autoPlay: true, userInitiated: true })}
                    >
                      {t('video.nextEpisode', '下一集')}
                    </button>
                  )}
                  <button
                    type="button"
                    className="subtle-button"
                    onClick={() => void handleReplayEpisode()}
                  >
                    {t('video.replayEpisode', '重新播放')}
                  </button>
                  <button type="button" className="subtle-button" onClick={() => setEpisodePanelOpen(true)}>
                    {t('video.episodes', '选集')}
                  </button>
                </div>
              </div>
            )}

            {/* 网页播放器入口（默认独立标签页；仅对后端明确验证允许嵌入的来源提供隔离 iframe，绝不开启 allow-same-origin，不伪造进度） */}
            {playerState === 'external' && externalWebpage && (() => {
              const canUseIsolatedIframe = isEmbedIframeAllowed(externalWebpage) && !embedFailed
              if (canUseIsolatedIframe && embedMode === 'iframe') {
                return (
                  <div className="video-isolated-embed-wrap" role="region" aria-label={t('video.externalEntry', '来源网页入口')}>
                    <div className="video-isolated-embed-bar">
                      <span>
                        {t('video.isolatedEmbedNotice', {
                          domain: safeHostname(externalWebpage.pageUrl),
                          defaultValue: `隔离预览模式 · 目标域名：${safeHostname(externalWebpage.pageUrl)}（不共享本站登录态，不自动同步秒数）`,
                        })}
                      </span>
                      <div className="video-overlay-actions">
                        <a
                          href={externalWebpage.pageUrl}
                          target="_blank"
                          rel="noopener noreferrer"
                          className="primary-button"
                        >
                          {externalWebpage.scope === 'series'
                            ? t('video.openSeriesPage', '打开整剧播放页')
                            : t('video.openEpisodePage', '打开来源播放页')}
                        </a>
                        <button type="button" className="subtle-button" onClick={() => setEmbedMode('card')}>
                          {t('video.exitIsolatedEmbed', '退出内嵌')}
                        </button>
                        <button type="button" className="subtle-button" onClick={() => setShowSourceSwitch(true)}>
                          {t('video.switchSource', '换源')}
                        </button>
                      </div>
                    </div>
                    <iframe
                      className="video-isolated-iframe"
                      src={externalWebpage.pageUrl}
                      title={externalWebpage.title || book.details.name}
                      sandbox="allow-scripts allow-forms allow-presentation"
                      referrerPolicy="no-referrer"
                      allow="fullscreen; autoplay"
                      onError={() => {
                        setEmbedFailed(true)
                        setEmbedMode('card')
                      }}
                    />
                  </div>
                )
              }
              return (
                <div className="video-overlay-card" role="region" aria-label={t('video.externalEntry', '来源网页入口')}>
                  <h3>
                    {externalWebpage.scope === 'series'
                      ? t('video.externalSeriesTitle', '来源仅提供整剧网页播放器')
                      : t('video.externalEpisodeTitle', '来源仅提供单集网页播放页')}
                  </h3>
                  <p>
                    {externalWebpage.scope === 'series'
                      ? t('video.externalSeriesDesc', '该来源返回的是整剧级网页入口，无法直接定位当前单集，也不会自动同步站内观看秒数。')
                      : t('video.externalEpisodeDesc', '该来源未返回可站内直播的视频流，请在新标签页打开来源播放页观看（外部页面无法自动同步秒数）。')}
                  </p>
                  <div className="video-overlay-meta">
                    {t('video.externalDomain', { domain: safeHostname(externalWebpage.pageUrl), defaultValue: `目标域名：${safeHostname(externalWebpage.pageUrl)}` })}
                  </div>
                  <div className="video-overlay-actions">
                    <a
                      href={externalWebpage.pageUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="primary-button"
                    >
                      {externalWebpage.scope === 'series'
                        ? t('video.openSeriesPage', '打开整剧播放页')
                        : t('video.openEpisodePage', '打开来源播放页')}
                    </a>
                    {canUseIsolatedIframe && (
                      <button
                        type="button"
                        className="subtle-button"
                        onClick={() => setEmbedMode('iframe')}
                      >
                        {t('video.openIsolatedEmbed', '站内隔离预览')}
                      </button>
                    )}
                    <button
                      type="button"
                      className="subtle-button"
                      onClick={() => void loadEpisode(selectedIndex, { forceRefresh: true, userInitiated: true })}
                    >
                      {t('common.retry', '重试')}
                    </button>
                    <button type="button" className="subtle-button" onClick={() => setShowSourceSwitch(true)}>
                      {t('video.switchSource', '换源')}
                    </button>
                  </div>
                </div>
              )
            })()}

            {/* 明确失败卡（始终可见、绝不静默黑屏） */}
            {playerState === 'error' && errorView && (
              <div className="video-overlay-card" role="alert">
                <h3>{t('video.playErrorTitle', '当前剧集无法播放')}</h3>
                <p>{errorView.message}</p>
                <div className="video-overlay-actions">
                  {errorView.fallbackPageUrl && (
                    <a
                      href={errorView.fallbackPageUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="primary-button"
                    >
                      {t('video.openEpisodePage', '打开来源播放页')}
                    </a>
                  )}
                  {errorView.showProxySettingsLink && (
                    <button
                      type="button"
                      className="subtle-button"
                      onClick={handleOpenProxySettings}
                    >
                      {t('video.openProxySettings', '受控转发设置')}
                    </button>
                  )}
                  {errorView.retryable && (
                    <button
                      type="button"
                      className={errorView.fallbackPageUrl ? 'subtle-button' : 'primary-button'}
                      onClick={() => void loadEpisode(selectedIndex, { forceRefresh: true, seekSec: Math.floor(currentSec), userInitiated: true })}
                    >
                      {t('common.retry', '重试')}
                    </button>
                  )}
                  {errorView.needsTocRefresh && (
                    <button
                      type="button"
                      className="subtle-button"
                      disabled={refreshingToc}
                      onClick={() => void handleRefreshToc()}
                    >
                      {t('video.refreshEpisodes', '刷新目录')}
                    </button>
                  )}
                  {errorView.needsSwitchSource && (
                    <button type="button" className="subtle-button" onClick={() => setShowSourceSwitch(true)}>
                      {t('video.switchSource', '换源')}
                    </button>
                  )}
                  {nextPlayableIndex !== null && (
                    <button
                      type="button"
                      className="subtle-button"
                      onClick={() => void loadEpisode(nextPlayableIndex, { seekSec: 0, autoPlay: true, userInitiated: true })}
                    >
                      {t('video.nextEpisode', '下一集')}
                    </button>
                  )}
                  <button type="button" className="subtle-button" onClick={handleClose}>
                    {t('common.back', '返回')}
                  </button>
                </div>
              </div>
            )}
          </section>

          {/* 底部控制条：切集 / 播放暂停 / 快退快进 / 倍速 / 自动连播 / 适配 / 全屏 */}
          <footer className="video-control-bar">
            <div className="video-control-group">
              <button
                type="button"
                className="video-action-btn"
                disabled={prevPlayableIndex === null}
                onClick={() => prevPlayableIndex !== null && void loadEpisode(prevPlayableIndex, { seekSec: 0, autoPlay: true, userInitiated: true })}
                title={t('video.prevEpisode', '上一集')}
                aria-label={t('video.prevEpisode', '上一集')}
              >
                <Icon name="skipBack" />
                <span className="video-btn-label-desktop">{t('video.prevEpisode', '上一集')}</span>
              </button>

              <button
                type="button"
                className="video-action-btn"
                disabled={!resolvedMedia || playerState === 'resolving' || playerState === 'external'}
                onClick={() => {
                  clearResetUserPlayedRef.current = true
                  void controllerRef.current?.togglePlay()
                }}
                title={playerState === 'playing' ? t('common.pause', '暂停') : t('video.play', '播放')}
                aria-label={playerState === 'playing' ? t('common.pause', '暂停') : t('video.play', '播放')}
              >
                <Icon name={playerState === 'playing' ? 'pause' : 'play'} />
              </button>

              <button
                type="button"
                className="video-action-btn"
                disabled={!resolvedMedia || playerState === 'resolving' || playerState === 'external'}
                onClick={() => controllerRef.current?.seekBy(-10)}
                title={t('video.seekBack10', '快退 10 秒')}
              >
                -10s
              </button>

              <button
                type="button"
                className="video-action-btn"
                disabled={!resolvedMedia || playerState === 'resolving' || playerState === 'external'}
                onClick={() => controllerRef.current?.seekBy(10)}
                title={t('video.seekForward10', '快进 10 秒')}
              >
                +10s
              </button>

              <button
                type="button"
                className="video-action-btn"
                disabled={nextPlayableIndex === null}
                onClick={() => nextPlayableIndex !== null && void loadEpisode(nextPlayableIndex, { seekSec: 0, autoPlay: true, userInitiated: true })}
                title={t('video.nextEpisode', '下一集')}
                aria-label={t('video.nextEpisode', '下一集')}
              >
                <span className="video-btn-label-desktop">{t('video.nextEpisode', '下一集')}</span>
                <Icon name="skipForward" />
              </button>

              <span className="video-time-readout" aria-live="off">
                {formatVideoTime(currentSec * 1000)} / {formatVideoTime(durationSec * 1000)}
              </span>
              {syncLabel && (
                <span className={`video-sync-badge ${syncState === 'offline_pending' || syncState === 'error' || syncState === 'conflict' ? 'warn' : ''}`}>
                  {syncLabel}
                </span>
              )}
            </div>

            <div className="video-control-group">
              <label className="video-toggle-label">
                <input
                  type="checkbox"
                  checked={autoNext}
                  onChange={e => handleAutoNextToggle(e.target.checked)}
                />
                <span>{t('video.autoNext', '自动连播')}</span>
              </label>

              <label className="video-toggle-label" title={t('video.prefetchNextHint', '仅预解析下一集元信息，省流模式、弱网或卡顿时自动停用')}>
                <input
                  type="checkbox"
                  checked={nextPrefetchEnabled}
                  onChange={e => handleToggleNextPrefetch(e.target.checked)}
                />
                <span>{t('video.prefetchNext', '预解析下集')}</span>
              </label>

              <select
                className="video-rate-select"
                aria-label={t('video.playbackRate', '倍速')}
                value={playbackRate}
                onChange={e => handleRateChange(Number(e.target.value))}
              >
                {VIDEO_RATE_PRESETS.map(r => (
                  <option key={r} value={r}>{r}x</option>
                ))}
              </select>

              {(isPortraitVideo || portraitSwipePref === 'on') && (
                <button
                  type="button"
                  className={`video-action-btn ${portraitSwipeActive ? 'active' : ''}`}
                  onClick={handleTogglePortraitSwipe}
                  aria-pressed={portraitSwipeActive}
                  title={t('video.portraitSwipeTitle', '竖屏上下滑动切换上一集/下一集')}
                >
                  <span>{t('video.portraitSwipe', '滑切')}</span>
                </button>
              )}

              <button
                type="button"
                className={`video-action-btn ${fitMode === 'cover' ? 'active' : ''}`}
                onClick={() => setFitMode(m => (m === 'contain' ? 'cover' : 'contain'))}
                title={fitMode === 'contain' ? t('video.fitContain', '完整画面') : t('video.fitCover', '铺满画面')}
              >
                <span>{fitMode === 'contain' ? t('video.fitContain', '完整') : t('video.fitCover', '铺满')}</span>
              </button>

              {pipSupported && resolvedMedia && (
                <button
                  type="button"
                  className={`video-action-btn ${inPip ? 'active' : ''}`}
                  onClick={() => void handleTogglePip()}
                  aria-pressed={inPip}
                  title={inPip ? t('video.exitPip', '退出画中画') : t('video.enterPip', '画中画')}
                >
                  <span>{inPip ? t('video.exitPip', '退画中画') : t('video.enterPip', '画中画')}</span>
                </button>
              )}

              {hardwareVolumeOnly && (
                <span className="video-sync-badge" title={t('video.hardwareVolumeHint', '当前设备请使用物理音量键调节音量')}>
                  {t('video.hardwareVolumeShort', '实体音量键')}
                </span>
              )}

              <button
                type="button"
                className="video-action-btn"
                disabled={!resolvedMedia}
                onClick={() => controllerRef.current?.toggleFullscreen()}
                title={t('video.fullscreen', '全屏')}
              >
                <span>{t('video.fullscreen', '全屏')}</span>
              </button>
            </div>
          </footer>
        </div>

        {/* 选集栏（桌面右侧可折叠；移动端底部抽屉） */}
        {episodePanelOpen && (
          <>
            <div className="video-drawer-backdrop" onClick={() => setEpisodePanelOpen(false)} />
            <aside
              className="video-episode-panel"
              role={typeof window !== 'undefined' && window.innerWidth <= 768 ? 'dialog' : undefined}
              aria-modal={typeof window !== 'undefined' && window.innerWidth <= 768 ? true : undefined}
              aria-label={t('video.episodes', '选集')}
            >
              <header className="video-episode-panel-header">
                <h3>
                  {t('video.episodesWithCount', {
                    count: book.chapters.filter(c => !isVolumeChapter(c)).length,
                    defaultValue: `选集（${book.chapters.filter(c => !isVolumeChapter(c)).length} 集）`,
                  })}
                </h3>
                <div className="video-topbar-actions">
                  <button
                    type="button"
                    className="video-action-btn"
                    onClick={handleLocateCurrent}
                    title={t('video.locateCurrent', '定位当前集')}
                  >
                    <span>{t('video.locateCurrent', '定位')}</span>
                  </button>
                  <button
                    type="button"
                    className="video-action-btn"
                    disabled={refreshingToc}
                    onClick={() => void handleRefreshToc()}
                    title={t('video.refreshEpisodes', '刷新目录')}
                    aria-label={t('video.refreshEpisodes', '刷新目录')}
                  >
                    <Icon name="refresh" />
                  </button>
                  <button
                    ref={episodeDrawerCloseRef}
                    type="button"
                    className="video-action-btn"
                    onClick={() => setEpisodePanelOpen(false)}
                    aria-label={t('common.close', '关闭')}
                  >
                    <Icon name="close" />
                  </button>
                </div>
              </header>

              {segments.length > 1 && (
                <div className="video-episode-segments" role="tablist" aria-label={t('video.episodeRanges', '剧集分段')}>
                  {segments.map(seg => (
                    <button
                      type="button"
                      role="tab"
                      key={seg.index}
                      aria-selected={activeSegment === seg.index}
                      className={`video-segment-tab ${activeSegment === seg.index ? 'active' : ''}`}
                      onClick={() => setActiveSegment(seg.index)}
                    >
                      {seg.label}
                    </button>
                  ))}
                </div>
              )}

              <div className="video-episode-list" role="list">
                {visibleChapters.map(({ chapter, idx }) => {
                  if (isVolumeChapter(chapter)) {
                    return (
                      <div key={`vol-${idx}-${chapter.title}`} className="video-episode-volume">
                        {chapter.title}
                      </div>
                    )
                  }
                  const active = idx === selectedIndex
                  const epId = extractEpisodeId(chapter.url)
                  const watched = episodeHistory[epId]
                  const watchedTag = watched
                    ? (watched.completed
                        ? t('video.episodeWatchedDone', '已看完')
                        : watched.positionMs >= 3000
                          ? t('video.episodeWatchedAt', { time: formatVideoTime(watched.positionMs), defaultValue: `看到 ${formatVideoTime(watched.positionMs)}` })
                          : '')
                    : ''
                  return (
                    <button
                      type="button"
                      key={`${chapter.url}-${idx}`}
                      data-video-episode-index={idx}
                      className={`video-episode-item ${active ? 'active' : ''}`}
                      aria-current={active ? 'true' : undefined}
                      onClick={() => {
                        setResumePrompt(null)
                        void loadEpisode(idx, { seekSec: 0, autoPlay: true, userInitiated: true })
                        if (typeof window !== 'undefined' && window.innerWidth <= 768) {
                          setEpisodePanelOpen(false)
                        }
                      }}
                    >
                      <span className="video-episode-item-title">{chapter.title}</span>
                      {active ? (
                        <span className="video-episode-item-tag">
                          {playerState === 'playing'
                            ? t('video.playingNow', '播放中')
                            : t('video.currentEpisode', '当前')}
                        </span>
                      ) : watchedTag ? (
                        <span className="video-episode-item-tag">{watchedTag}</span>
                      ) : null}
                    </button>
                  )
                })}
              </div>
            </aside>
          </>
        )}
      </div>

      {/* 换源弹窗（复用既有统一组件，留在主题容器内；视频开启不确定集数切换确认） */}
      {showSourceSwitch && (
        <SourceSwitchModal
          bookName={book.details.name}
          author={book.details.author}
          currentSourceId={book.details.sourceId}
          currentBookUrl={book.bookUrl}
          currentChapterTitle={currentChapter?.title}
          currentChapterIndex={selectedIndex}
          currentChapterUrl={currentChapter?.url}
          confirmUncertainRemap={true}
          knownAlternateSources={book.details.alternateSources}
          onSwitch={handleSourceSwitch}
          onClose={() => setShowSourceSwitch(false)}
        />
      )}
    </div>
  )
}

export default VideoPlayerScreen
