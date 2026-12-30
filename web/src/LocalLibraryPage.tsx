import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Icon } from './icons'
import { toast } from './Toast'
import { GlobalSearchModal } from './GlobalSearchModal'
import type { ReaderTheme } from './readerSettings'
import { LocalLibraryFolderTree } from './LocalLibraryFolderTree'
import {
  formatBytes,
  formatWords,
  localLibraryApi,
  type LocalLibraryAnomalyListResponse,
  type LocalLibraryAnomalyType,
  type LocalLibraryBookDetail,
  type LocalLibraryBookItem,
  type LocalLibraryCategoryNode,
  type LocalLibraryDuplicateGroup,
  type LocalLibraryIntegrityReport,
  type LocalLibraryLogItem,
  type LocalLibraryScanProgress,
  type LocalLibrarySettings,
  type LocalLibraryStatsResponse,
  type LocalLibrarySubdirsResponse,
  type LocalLibraryTaskItem,
  type LocalLibraryTocPreviewResponse,
} from './localLibraryApi'
import {
  createProgressRefreshCoordinator,
  formatLibraryProgressState,
  isActiveLibraryProgress,
  isWaitingStableProgress,
} from './localLibraryProgress'
import {
  LOCAL_LIBRARY_PAGE_SIZES,
  TOC_REGEX_PRESETS,
  WORD_RANGE_OPTIONS,
  buildLocalLibraryReaderHash,
  buildPageNumbers,
  clampPage,
  hasActiveBrowseFilters,
  loadLocalLibraryBrowseState,
  loadOpenInNewTabPref,
  parseJumpPage,
  saveLocalLibraryBrowseState,
  saveOpenInNewTabPref,
  wordRangeToBounds,
  type LocalLibraryFavoriteFilter,
  type LocalLibraryInShelfFilter,
  type LocalLibrarySearchField,
  type LocalLibrarySubTab,
  type LocalLibraryViewMode,
  type LocalLibraryWordRange,
} from './localLibraryPagination'

export type LocalLibraryPageProps = {
  onReadBook: (book: LocalLibraryBookItem, startChapterIndex?: number) => Promise<void> | void
  theme?: ReaderTheme
}

type SubTab = LocalLibrarySubTab
type ViewMode = LocalLibraryViewMode

const SORT_OPTIONS: ReadonlyArray<{ value: string; label: string }> = [
  { value: 'added_desc', label: '最近添加' },
  { value: 'last_read_desc', label: '最近阅读' },
  { value: 'mtime_desc', label: '文件修改时间' },
  { value: 'size_desc', label: '文件从大到小' },
  { value: 'size_asc', label: '文件从小到大' },
  { value: 'title_asc', label: '书名排序' },
  { value: 'author_asc', label: '作者排序' },
  { value: 'words_desc', label: '字数排序' },
  { value: 'random', label: '随机排序' },
]

const PAGE_SIZES = LOCAL_LIBRARY_PAGE_SIZES

const ENCODING_OPTIONS: ReadonlyArray<{ value: string; label: string }> = [
  { value: '', label: '自动识别' },
  { value: 'UTF-8', label: 'UTF-8' },
  { value: 'GB18030', label: 'GB18030 / GBK' },
  { value: 'Big5', label: 'Big5' },
  { value: 'UTF-16LE', label: 'UTF-16LE' },
  { value: 'UTF-16BE', label: 'UTF-16BE' },
]

const PARSE_STATUS_LABELS: Record<string, string> = {
  parsed: '已解析',
  pending: '等待中',
  parsing: '解析中',
  paused: '已暂停',
  failed: '解析失败',
  canceled: '已取消',
  missing: '文件缺失',
  duplicate: '重复文件',
}

const READ_STATUS_LABELS: Record<string, string> = {
  unread: '未读',
  reading: '在读',
  finished: '已读',
}

const ANOMALY_TYPE_LABELS: Record<string, string> = {
  missing: '文件缺失',
  empty: '0字节空文件',
  oversized: '超出大小上限',
  parse_failed: '解析失败',
}

const INTEGRITY_ISSUE_LABELS: Record<string, string> = {
  missing_chapter: '疑似缺章',
  duplicate_chapter: '重复章节',
  empty_chapter: '空章节',
  garbled_text: '疑似乱码',
  unparsed: '未解析',
  unreadable_sample: '无法抽检',
}

const INTEGRITY_STATUS_LABELS: Record<string, string> = {
  healthy: '完整性正常',
  unparsed: '未解析',
  uncheckable: '无法抽检',
  partial: '部分检查',
  issues: '发现异常',
}

function matchPresetValue(pattern: string): string {
  const trimmed = pattern.trim()
  const found = TOC_REGEX_PRESETS.find(p => p.pattern === trimmed)
  return found ? found.id : '__custom__'
}

function nextRandomSeed(): number {
  return Math.floor(Math.random() * 2_000_000_000) + 1
}

function formatDuration(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return '0s'
  const sec = Math.floor(ms / 1000)
  if (sec < 60) return `${sec}s`
  const min = Math.floor(sec / 60)
  const rem = sec % 60
  if (min < 60) return `${min}m ${rem}s`
  const hr = Math.floor(min / 60)
  return `${hr}h ${min % 60}m`
}

function formatTime(ts: number): string {
  if (!ts) return '-'
  try {
    return new Date(ts).toLocaleString()
  } catch {
    return String(ts)
  }
}

type LocalLibraryCoverImageProps = {
  src?: string | null
  alt: string
  fallbackClassName?: string
  loading?: 'lazy' | 'eager'
}

/** 封面加载失败时显示和无封面一致的文本占位，避免浏览器破图影响书库浏览。 */
function LocalLibraryCoverImage({
  src,
  alt,
  fallbackClassName = 'local-lib-cover-placeholder',
  loading = 'lazy',
}: LocalLibraryCoverImageProps) {
  const [failed, setFailed] = useState(false)

  useEffect(() => {
    setFailed(false)
  }, [src])

  if (!src || failed) {
    return (
      <div className={fallbackClassName} role="img" aria-label={`${alt}封面`}>
        {alt.slice(0, 6)}
      </div>
    )
  }

  return (
    <img
      src={src}
      alt={alt}
      loading={loading}
      decoding="async"
      onError={() => setFailed(true)}
    />
  )
}

type LocalLibraryPaginationProps = {
  page: number
  total: number
  totalPages: number
  jumpInput: string
  loading: boolean
  loadingLabel: string
  compact?: boolean
  onPageChange: (targetPage: number) => void
  onJumpInputChange: (value: string) => void
  onJumpPage: () => void
}

function LocalLibraryPagination({
  page,
  total,
  totalPages,
  jumpInput,
  loading,
  loadingLabel,
  compact = false,
  onPageChange,
  onJumpInputChange,
  onJumpPage,
}: LocalLibraryPaginationProps) {
  const boundaryDisabled = loading

  return (
    <div className={`local-lib-pagination${compact ? ' compact' : ''}`} aria-busy={loading}>
      <span className="local-lib-pagination-summary" aria-live="polite">
        {loading ? loadingLabel : `共 ${total} 本 · 第 ${page} / ${totalPages} 页`}
      </span>
      <div className="pagination-buttons">
        {!compact && (
          <button type="button" aria-label="跳到第一页" disabled={boundaryDisabled || page <= 1} onClick={() => onPageChange(1)}>首页</button>
        )}
        <button type="button" aria-label="上一页" disabled={boundaryDisabled || page <= 1} onClick={() => onPageChange(page - 1)}>上一页</button>
        {compact ? (
          <span className="local-lib-pagination-current">第 {page} / {totalPages} 页</span>
        ) : (
          buildPageNumbers(page, totalPages).map((token, idx) =>
            token === 'ellipsis' ? (
              <span key={`e-${idx}`} className="page-ellipsis" aria-hidden="true">…</span>
            ) : (
              <button
                key={token}
                type="button"
                className={`page-num${token === page ? ' active' : ''}`}
                aria-current={token === page ? 'page' : undefined}
                disabled={loading || token === page}
                onClick={() => onPageChange(token)}
              >
                {token}
              </button>
            ),
          )
        )}
        <button type="button" aria-label="下一页" disabled={boundaryDisabled || page >= totalPages} onClick={() => onPageChange(page + 1)}>下一页</button>
        {!compact && (
          <button type="button" aria-label="跳到最后一页" disabled={boundaryDisabled || page >= totalPages} onClick={() => onPageChange(totalPages)}>末页</button>
        )}
        <div className="pagination-jump">
          <input
            type="number"
            min={1}
            max={totalPages}
            inputMode="numeric"
            aria-label="跳转到指定页码"
            placeholder="页码"
            value={jumpInput}
            disabled={loading}
            onChange={e => onJumpInputChange(e.target.value)}
            onKeyDown={e => {
              if (e.key === 'Enter') {
                e.preventDefault()
                onJumpPage()
              }
            }}
          />
          <button type="button" disabled={loading || totalPages <= 1} onClick={onJumpPage}>跳转</button>
        </div>
      </div>
    </div>
  )
}

export function LocalLibraryPage({ onReadBook, theme = 'paper' }: LocalLibraryPageProps) {
  const initialBrowse = useMemo(() => loadLocalLibraryBrowseState(), [])
  const [subTab, setSubTab] = useState<SubTab>(initialBrowse.subTab)
  const [viewMode, setViewMode] = useState<ViewMode>(initialBrowse.viewMode)
  const [showFolderTree, setShowFolderTree] = useState(initialBrowse.showFolderTree)
  const [openInNewTab, setOpenInNewTab] = useState<boolean>(() => loadOpenInNewTabPref())

  // 查询条件与分页状态（持久化至 sessionStorage，从阅读器返回或刷新后保留）
  const [keyword, setKeyword] = useState(initialBrowse.keyword)
  const [searchInput, setSearchInput] = useState(initialBrowse.keyword)
  const [searchField, setSearchField] = useState<LocalLibrarySearchField>(initialBrowse.searchField)
  const [category, setCategory] = useState(initialBrowse.category)
  const [selectedFolder, setSelectedFolder] = useState(initialBrowse.selectedFolder)
  const [format, setFormat] = useState(initialBrowse.format)
  const [parseStatus, setParseStatus] = useState(initialBrowse.parseStatus)
  const [readStatus, setReadStatus] = useState(initialBrowse.readStatus)
  const [favoriteFilter, setFavoriteFilter] = useState<LocalLibraryFavoriteFilter>(initialBrowse.favoriteFilter)
  const [inShelfFilter, setInShelfFilter] = useState<LocalLibraryInShelfFilter>(initialBrowse.inShelfFilter)
  const [wordRange, setWordRange] = useState<LocalLibraryWordRange>(initialBrowse.wordRange)
  const [sort, setSort] = useState(initialBrowse.sort)
  const [randomSeed, setRandomSeed] = useState<number | null>(initialBrowse.randomSeed)
  const [page, setPage] = useState(initialBrowse.page)
  const [pageSize, setPageSize] = useState<number>(initialBrowse.pageSize)
  const [hasCustomPageSize, setHasCustomPageSize] = useState<boolean>(initialBrowse.hasCustomPageSize)
  const [jumpInput, setJumpInput] = useState('')
  const [pendingPage, setPendingPage] = useState<number | null>(null)
  const [showAdvancedFilters, setShowAdvancedFilters] = useState(() => {
    if (typeof window === 'undefined') return true
    return !window.matchMedia('(max-width: 640px)').matches
  })

  // 数据状态
  const [books, setBooks] = useState<LocalLibraryBookItem[]>([])
  const [total, setTotal] = useState(0)
  const [totalPages, setTotalPages] = useState(1)
  const [loadingBooks, setLoadingBooks] = useState(false)
  const [booksError, setBooksError] = useState<string | null>(null)
  const booksAbortRef = useRef<AbortController | null>(null)
  const booksRequestIdRef = useRef(0)
  const booksLoadingRef = useRef(false)
  const pendingMutationIdsRef = useRef<Set<string>>(new Set())
  const [categories, setCategories] = useState<LocalLibraryCategoryNode[]>([])
  const [folders, setFolders] = useState<LocalLibraryCategoryNode[]>([])
  const [subdirs, setSubdirs] = useState<LocalLibrarySubdirsResponse | null>(null)
  const skipNextFetchForClampedPageRef = useRef<number | null>(null)
  const hasAppliedDefaultPageSizeRef = useRef<boolean>(initialBrowse.hasCustomPageSize)

  // 批量选择
  const [selectMode, setSelectMode] = useState(false)
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set())
  const [batchEncoding, setBatchEncoding] = useState('')
  const [openingId, setOpeningId] = useState<string | null>(null)

  // 任务、进度、统计、日志、异常治理
  const [progress, setProgress] = useState<LocalLibraryScanProgress | null>(null)
  const [stats, setStats] = useState<LocalLibraryStatsResponse | null>(null)
  const [tasks, setTasks] = useState<LocalLibraryTaskItem[]>([])
  const [logs, setLogs] = useState<LocalLibraryLogItem[]>([])
  const [showLogs, setShowLogs] = useState(false)
  const [scanSubDir, setScanSubDir] = useState('')
  const [anomalies, setAnomalies] = useState<LocalLibraryAnomalyListResponse | null>(null)
  const [anomalyFilter, setAnomalyFilter] = useState<'all' | LocalLibraryAnomalyType>('all')
  const [loadingAnomalies, setLoadingAnomalies] = useState(false)
  const [cleaningMissing, setCleaningMissing] = useState(false)
  const [removeMissingFromShelf, setRemoveMissingFromShelf] = useState(true)
  const anomalyPanelRef = useRef<HTMLDivElement | null>(null)

  // 重复书籍
  const [duplicates, setDuplicates] = useState<LocalLibraryDuplicateGroup[]>([])
  const [loadingDups, setLoadingDups] = useState(false)

  // 设置与缓存
  const [settings, setSettings] = useState<LocalLibrarySettings | null>(null)
  const [savingSettings, setSavingSettings] = useState(false)
  const [unusedDays, setUnusedDays] = useState(30)

  // 书籍详情 / 编辑 / 完整性检测 / 试分章预览 / 书内搜索弹窗
  const [detailModal, setDetailModal] = useState<LocalLibraryBookDetail | null>(null)
  const [editTitle, setEditTitle] = useState('')
  const [editAuthor, setEditAuthor] = useState('')
  const [editCategory, setEditCategory] = useState('')
  const [editVersionTag, setEditVersionTag] = useState('')
  const [editIntro, setEditIntro] = useState('')
  const [editEncoding, setEditEncoding] = useState('')
  const [editRegex, setEditRegex] = useState('')
  const [savingEdit, setSavingEdit] = useState(false)
  const [integrityReport, setIntegrityReport] = useState<LocalLibraryIntegrityReport | null>(null)
  const [checkingIntegrity, setCheckingIntegrity] = useState(false)
  const [tocPreview, setTocPreview] = useState<LocalLibraryTocPreviewResponse | null>(null)
  const [previewingToc, setPreviewingToc] = useState(false)
  const [searchBookModal, setSearchBookModal] = useState<LocalLibraryBookItem | null>(null)
  const coverInputRef = useRef<HTMLInputElement | null>(null)

  const filtersActive = useMemo(
    () =>
      hasActiveBrowseFilters({
        keyword,
        category,
        selectedFolder,
        format,
        parseStatus,
        readStatus,
        favoriteFilter,
        inShelfFilter,
        wordRange,
      }),
    [keyword, category, selectedFolder, format, parseStatus, readStatus, favoriteFilter, inShelfFilter, wordRange],
  )

  // 持久化当前标签、筛选条件、排序与页码，确保从阅读器返回或刷新后原地恢复
  useEffect(() => {
    saveLocalLibraryBrowseState({
      subTab,
      viewMode,
      showFolderTree,
      keyword,
      searchField,
      category,
      selectedFolder,
      format,
      parseStatus,
      readStatus,
      favoriteFilter,
      inShelfFilter,
      wordRange,
      sort,
      randomSeed,
      page,
      pageSize,
      hasCustomPageSize,
    })
  }, [
    subTab,
    viewMode,
    showFolderTree,
    keyword,
    searchField,
    category,
    selectedFolder,
    format,
    parseStatus,
    readStatus,
    favoriteFilter,
    inShelfFilter,
    wordRange,
    sort,
    randomSeed,
    page,
    pageSize,
    hasCustomPageSize,
  ])

  // 选择范围只绑定当前查询页，切换筛选或分页时清理不可见选择，避免批量操作误命中旧页面。
  useEffect(() => {
    setSelectedIds(new Set())
  }, [keyword, searchField, category, selectedFolder, format, parseStatus, readStatus, favoriteFilter, inShelfFilter, wordRange, sort, page, pageSize])

  useEffect(() => () => {
    booksAbortRef.current?.abort()
  }, [])

  // 翻页时保留当前滚动位置，避免用户点击底部“下一页”后被强制带回列表顶部。
  const goToPage = useCallback((targetPage: number) => {
    if (loadingBooks || pendingPage !== null) return
    const next = clampPage(targetPage, totalPages)
    if (next === page) return
    setPendingPage(next)
    setPage(next)
  }, [loadingBooks, page, pendingPage, totalPages])

  const loadBooks = useCallback(async (opts?: { silent?: boolean }) => {
    const silent = Boolean(opts?.silent)
    // 后台 SSE 刷新不得中断用户主动翻页请求，否则旧请求的 finally 不会收起 loading 状态。
    if (silent && booksLoadingRef.current) return
    const requestId = ++booksRequestIdRef.current
    booksAbortRef.current?.abort()
    const controller = new AbortController()
    booksAbortRef.current = controller
    if (!silent) {
      booksLoadingRef.current = true
      setBooksError(null)
      setLoadingBooks(true)
    }
    try {
      const wordBounds = wordRangeToBounds(wordRange)
      const res = await localLibraryApi.listBooks({
        q: keyword || undefined,
        field: searchField,
        category: category || undefined,
        folder: selectedFolder || undefined,
        format,
        parseStatus,
        readStatus,
        favorite: favoriteFilter === 'all' ? undefined : favoriteFilter === 'true',
        inShelf: inShelfFilter === 'all' ? undefined : inShelfFilter === 'true',
        minWords: wordBounds.minWords,
        maxWords: wordBounds.maxWords,
        sort,
        randomSeed: sort === 'random' ? (randomSeed ?? undefined) : undefined,
        page,
        pageSize,
      }, { signal: controller.signal })
      if (requestId !== booksRequestIdRef.current || controller.signal.aborted) return
      const safeTotalPages = Math.max(1, res.totalPages || 1)
      const clampedPage = clampPage(res.page, safeTotalPages)
      setBooksError(null)
      setBooks(res.items)
      setTotal(res.total)
      setTotalPages(safeTotalPages)
      if (clampedPage !== page) {
        skipNextFetchForClampedPageRef.current = clampedPage
        setPage(clampedPage)
      }
      if (sort === 'random' && res.randomSeed && randomSeed === null) {
        setRandomSeed(res.randomSeed)
      }
    } catch (err) {
      if (controller.signal.aborted || requestId !== booksRequestIdRef.current) return
      if (!silent) setBooksError(err instanceof Error ? err.message : '加载本地书库失败')
      if (!silent) {
        toast.error(err instanceof Error ? err.message : '加载本地书库失败')
      }
    } finally {
      if (requestId === booksRequestIdRef.current && !silent) {
        booksLoadingRef.current = false
        setLoadingBooks(false)
        setPendingPage(null)
      }
    }
  }, [keyword, searchField, category, selectedFolder, format, parseStatus, readStatus, favoriteFilter, inShelfFilter, wordRange, sort, randomSeed, page, pageSize])

  const loadCategoriesAndSubdirs = useCallback(async () => {
    try {
      const [cats, flds, subs] = await Promise.all([
        localLibraryApi.listCategories(),
        localLibraryApi.listFolders(),
        localLibraryApi.listSubdirs(),
      ])
      setCategories(cats)
      setFolders(flds)
      setSubdirs(subs)
    } catch {
      // ignore
    }
  }, [])

  const loadStatsAndTasks = useCallback(async (opts?: { silent?: boolean }) => {
    try {
      const [s, t] = await Promise.all([
        localLibraryApi.getStats(),
        localLibraryApi.listTasks(50),
      ])
      setStats(s)
      setProgress(s.progress)
      setTasks(t)
    } catch (err) {
      if (!opts?.silent) {
        toast.error(err instanceof Error ? err.message : '加载统计信息失败')
      }
    }
  }, [])

  const loadAnomalies = useCallback(async (filterType: 'all' | LocalLibraryAnomalyType = anomalyFilter, opts?: { silent?: boolean }) => {
    const silent = Boolean(opts?.silent)
    if (!silent) setLoadingAnomalies(true)
    try {
      const resp = await localLibraryApi.listAnomalies(filterType, 200)
      setAnomalies(resp)
    } catch (err) {
      if (!silent) {
        toast.error(err instanceof Error ? err.message : '加载异常清单失败')
      }
    } finally {
      if (!silent) setLoadingAnomalies(false)
    }
  }, [anomalyFilter])

  const loadLogs = useCallback(async () => {
    try {
      const l = await localLibraryApi.listLogs(120)
      setLogs(l)
    } catch {
      // ignore
    }
  }, [])

  const loadDuplicates = useCallback(async () => {
    setLoadingDups(true)
    try {
      const d = await localLibraryApi.listDuplicates()
      setDuplicates(d)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '加载重复书籍失败')
    } finally {
      setLoadingDups(false)
    }
  }, [])

  const loadSettings = useCallback(async () => {
    try {
      const s = await localLibraryApi.getSettings()
      setSettings(s)
      // 仅在用户尚未手动切换本会话每页数量时应用服务端默认配置，避免切到设置页时覆盖工具栏选择
      if (!hasAppliedDefaultPageSizeRef.current) {
        hasAppliedDefaultPageSizeRef.current = true
        const defSize = s.defaultPageSize || 48
        setPageSize(prev => (prev === defSize ? prev : defSize))
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '加载书库配置失败')
    }
  }, [])

  // 初始加载配置与目录
  useEffect(() => {
    void loadSettings()
    void loadCategoriesAndSubdirs()
  }, [loadSettings, loadCategoriesAndSubdirs])

  // 保存最新刷新闭包：SSE 节流/结束刷新时严格保持当前筛选条件、目录选中与页码不变
  const sseRefreshRef = useRef<(reason?: 'throttled' | 'final') => void>(() => undefined)
  useEffect(() => {
    sseRefreshRef.current = (reason = 'throttled') => {
      void loadBooks({ silent: true })
      if (reason === 'final') void loadCategoriesAndSubdirs()
      if (subTab === 'tasks' || subTab === 'settings') {
        void loadStatsAndTasks({ silent: true })
      }
      if (subTab === 'tasks') {
        void loadAnomalies(anomalyFilter, { silent: true })
      }
    }
  }, [loadBooks, loadCategoriesAndSubdirs, loadStatsAndTasks, loadAnomalies, anomalyFilter, subTab])

  // 订阅 SSE 实时扫描进度：分批入库后节流刷新书籍/目录/计数，结束回到 idle 时补做一次最终刷新
  useEffect(() => {
    const coordinator = createProgressRefreshCoordinator({
      throttleMs: 2000,
      onRefresh: reason => {
        sseRefreshRef.current(reason)
      },
    })
    const unsub = localLibraryApi.subscribeProgress(p => {
      setProgress(p)
      coordinator.handleProgress(p)
    }, {
      onReconnect: () => {
        // 断线期间可能错过 idle 事件，恢复连接后直接拉取当前进度并补一次列表刷新。
        void localLibraryApi.getProgress().then(p => {
          setProgress(p)
          coordinator.handleProgress(p)
          sseRefreshRef.current('final')
        }).catch(() => undefined)
      },
    })
    return () => {
      unsub()
      coordinator.dispose()
    }
  }, [])

  // 书库列表刷新
  useEffect(() => {
    if (subTab === 'books') {
      if (skipNextFetchForClampedPageRef.current === page) {
        skipNextFetchForClampedPageRef.current = null
        return
      }
      void loadBooks()
    }
  }, [subTab, loadBooks, page])

  useEffect(() => {
    if (subTab === 'tasks') {
      void loadStatsAndTasks()
      void loadAnomalies(anomalyFilter)
      if (showLogs) void loadLogs()
      const timer = setInterval(() => {
        void loadStatsAndTasks({ silent: true })
        void loadAnomalies(anomalyFilter, { silent: true })
        if (showLogs) void loadLogs()
      }, 4000)
      return () => clearInterval(timer)
    }
    if (subTab === 'duplicates') {
      void loadDuplicates()
    }
    if (subTab === 'settings') {
      void loadSettings()
      void loadStatsAndTasks()
    }
    return undefined
  }, [subTab, showLogs, anomalyFilter, loadStatsAndTasks, loadAnomalies, loadLogs, loadDuplicates, loadSettings])

  const handleSearchSubmit = (e: React.FormEvent) => {
    e.preventDefault()
    setPage(1)
    setKeyword(searchInput.trim())
  }

  const handleResetFilters = () => {
    setSearchInput('')
    setKeyword('')
    setSearchField('all')
    setCategory('')
    setSelectedFolder('')
    setFormat('all')
    setParseStatus('all')
    setReadStatus('all')
    setFavoriteFilter('all')
    setInShelfFilter('all')
    setWordRange('all')
    setPage(1)
  }

  const handleSortChange = (nextSort: string) => {
    setSort(nextSort)
    if (nextSort === 'random') {
      setRandomSeed(nextRandomSeed())
    }
    setPage(1)
  }

  const handleShuffleRandom = () => {
    setRandomSeed(nextRandomSeed())
    setPage(1)
  }

  const handleJumpPage = () => {
    if (loadingBooks) return
    const target = parseJumpPage(jumpInput, totalPages)
    if (target === null) {
      toast.info(`请输入 1 到 ${totalPages} 之间的页码`)
      return
    }
    setJumpInput('')
    goToPage(target)
  }

  const handleQuickScan = async (mode: 'incremental' | 'full' | 'subdir' | 'rebuild') => {
    try {
      const res = await localLibraryApi.startScan(mode, mode === 'subdir' ? scanSubDir : undefined)
      if (res.ok) {
        toast.success(res.message || '已启动扫描')
        void loadStatsAndTasks()
      } else {
        toast.error(res.message || '启动扫描失败')
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '启动扫描失败')
    }
  }

  const handleTaskControl = async (action: 'pause' | 'resume' | 'resume_pending' | 'cancel' | 'retry') => {
    try {
      const res =
        action === 'pause'
          ? await localLibraryApi.pauseTasks()
          : action === 'resume'
            ? await localLibraryApi.resumeTasks()
            : action === 'resume_pending'
              ? await localLibraryApi.resumePendingTasks()
              : action === 'cancel'
                ? await localLibraryApi.cancelTasks()
                : await localLibraryApi.retryFailed()
      toast.success(res.message || '操作已执行')
      void loadStatsAndTasks()
      if (subTab === 'tasks') void loadAnomalies(anomalyFilter, { silent: true })
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '任务控制失败')
    }
  }

  const handleCleanupMissing = async (bookIds?: string[]) => {
    const targetDesc = bookIds && bookIds.length === 1 ? '这条文件缺失的失效索引记录' : '全部确认已缺失的失效索引记录'
    const shelfHint = removeMissingFromShelf ? '（同时移除书架上指向该失效书的孤立条目）' : '（保留书架条目不变）'
    if (
      !confirm(
        `确定清理${targetDesc}吗？${shelfHint}\n\n安全说明：此操作仅清理数据库中的失效索引记录与可重建缓存，绝不删除或修改当前扫描目录中的任何原始文件；若磁盘文件已重新出现会自动跳过。`,
      )
    ) {
      return
    }
    setCleaningMissing(true)
    try {
      const res = await localLibraryApi.cleanupMissing({
        bookIds,
        removeFromShelf: removeMissingFromShelf,
      })
      toast.success(res.message || '清理完成')
      void loadAnomalies(anomalyFilter)
      void loadStatsAndTasks({ silent: true })
      void loadBooks({ silent: true })
      void loadCategoriesAndSubdirs()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '清理失效记录失败')
    } finally {
      setCleaningMissing(false)
    }
  }

  const jumpToAnomalies = (filter: 'all' | LocalLibraryAnomalyType) => {
    setAnomalyFilter(filter)
    if (typeof window !== 'undefined' && anomalyPanelRef.current && typeof anomalyPanelRef.current.scrollIntoView === 'function') {
      anomalyPanelRef.current.scrollIntoView({ behavior: 'smooth', block: 'start' })
    }
  }

  const handleOpenBook = async (book: LocalLibraryBookItem, startChapterIndex?: number) => {
    if (book.parseStatus === 'missing') {
      toast.error('原始文件已缺失，无法阅读')
      return
    }
    setOpeningId(book.id)
    try {
      await onReadBook(book, startChapterIndex)
    } finally {
      setOpeningId(null)
    }
  }

  const handleBookLinkClick = (e: React.MouseEvent<HTMLAnchorElement>, book: LocalLibraryBookItem) => {
    if (book.parseStatus === 'missing') {
      e.preventDefault()
      toast.error('原始文件已缺失，无法阅读')
      return
    }
    // 开启「新标签阅读」或按下修饰键/中键时，直接交给浏览器原生地在新标签页打开 #reader-local/<id>
    if (openInNewTab || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) {
      return
    }
    e.preventDefault()
    void handleOpenBook(book)
  }

  const handleToggleShelf = async (book: LocalLibraryBookItem) => {
    if (pendingMutationIdsRef.current.has(`shelf:${book.id}`)) return
    pendingMutationIdsRef.current.add(`shelf:${book.id}`)
    try {
      if (book.inBookshelf) {
        await localLibraryApi.removeFromShelf(book.id)
        toast.success('已移出书架（保留本地书库记录）')
      } else {
        await localLibraryApi.addToShelf(book.id)
        toast.success('已加入书架')
      }
      await loadBooks({ silent: true })
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '操作失败')
    } finally {
      pendingMutationIdsRef.current.delete(`shelf:${book.id}`)
    }
  }

  const handleToggleFavorite = async (book: LocalLibraryBookItem) => {
    if (pendingMutationIdsRef.current.has(`favorite:${book.id}`)) return
    pendingMutationIdsRef.current.add(`favorite:${book.id}`)
    try {
      await localLibraryApi.setFavorite(book.id, !book.isFavorite)
      await loadBooks({ silent: true })
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '收藏操作失败')
    } finally {
      pendingMutationIdsRef.current.delete(`favorite:${book.id}`)
    }
  }

  const handleBatch = async (action: string, encoding?: string) => {
    const ids = Array.from(selectedIds)
    if (ids.length === 0) {
      toast.info('请先选择书籍')
      return
    }
    if (action === 'clear_progress' && !confirm(`确定清空选中的 ${ids.length} 本书籍的阅读记录吗？书籍本身、收藏、封面与原文件将保留。`)) {
      return
    }
    try {
      const res = await localLibraryApi.batchAction(ids, action, encoding)
      toast.success(res.message)
      setSelectedIds(new Set())
      void loadBooks()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '批量操作失败')
    }
  }

  const openDetailModalById = async (bookId: string) => {
    try {
      const detail = await localLibraryApi.getBookDetail(bookId)
      setDetailModal(detail)
      setIntegrityReport(null)
      setTocPreview(null)
      setEditTitle(detail.book.title)
      setEditAuthor(detail.book.author)
      setEditCategory(detail.book.category)
      setEditVersionTag(detail.book.versionTag)
      setEditIntro(detail.book.intro ?? '')
      setEditEncoding(detail.book.manualEncoding ? detail.book.encoding : '')
      setEditRegex(detail.book.customTocRegex ?? '')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '获取详情失败')
    }
  }

  const openDetailModal = (book: LocalLibraryBookItem) => openDetailModalById(book.id)

  const handlePreviewToc = async () => {
    if (!detailModal) return
    setPreviewingToc(true)
    try {
      const preview = await localLibraryApi.previewBookToc(detailModal.book.id, {
        encoding: editEncoding || 'auto',
        customTocRegex: editRegex,
        maxChapters: 30,
      })
      setTocPreview(preview)
      if (!preview.ok) {
        toast.error(preview.errorMessage || '试分章预览失败')
      } else {
        toast.success(`试分章预览完成：共识别 ${preview.totalChapters} 章（未修改数据库与原文件）`)
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '试分章预览失败')
    } finally {
      setPreviewingToc(false)
    }
  }

  const handleCheckIntegrity = async () => {
    if (!detailModal) return
    setCheckingIntegrity(true)
    try {
      const report = await localLibraryApi.checkIntegrity(detailModal.book.id)
      setIntegrityReport(report)
      if (report.healthy) {
        toast.success('完整性检测通过，未发现明显异常')
      } else {
        toast.info(`完整性检测发现 ${report.issues.length} 条提示（仅提示，不修改原文件）`)
      }
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '完整性检测失败')
    } finally {
      setCheckingIntegrity(false)
    }
  }

  const handleSaveEdit = async () => {
    if (!detailModal) return
    setSavingEdit(true)
    try {
      const updated = await localLibraryApi.editBook(detailModal.book.id, {
        title: editTitle,
        author: editAuthor,
        category: editCategory,
        versionTag: editVersionTag,
        intro: editIntro,
        encoding: editEncoding,
        customTocRegex: editRegex,
      })
      setDetailModal({ ...detailModal, book: updated })
      await loadBooks({ silent: true })
      void loadCategoriesAndSubdirs()
      toast.success('书籍信息已保存（后续扫描不会覆盖手动修改）')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '保存失败')
    } finally {
      setSavingEdit(false)
    }
  }

  const handleReparseFromModal = async (forceRedetect = false) => {
    if (!detailModal) return
    try {
      const res = await localLibraryApi.reparseBook(detailModal.book.id, {
        encoding: forceRedetect ? undefined : (editEncoding || undefined),
        redetectEncoding: forceRedetect || !editEncoding,
        customTocRegex: editRegex,
        priority: 95,
      })
      toast.success(res.message || '已提交重新解析')
      if (forceRedetect) setEditEncoding('')
      await loadBooks({ silent: true })
      const refreshed = await localLibraryApi.getBookDetail(detailModal.book.id).catch(() => null)
      if (refreshed) setDetailModal(refreshed)
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '提交重解析失败')
    }
  }

  const handleClearProgressFromModal = async () => {
    if (!detailModal) return
    if (!confirm(`确定清空《${detailModal.book.title}》的阅读记录吗？书籍、收藏、封面与原文件将保留。`)) return
    try {
      const res = await localLibraryApi.clearProgress(detailModal.book.id)
      toast.success(res.message || '已清空阅读记录')
      const updated: LocalLibraryBookItem = {
        ...detailModal.book,
        readStatus: 'unread',
        lastReadAt: 0,
        lastChapterIndex: 0,
        lastChapterName: '',
        readProgress: 0,
      }
      setDetailModal({ ...detailModal, book: updated })
      setBooks(prev => prev.map(b => (b.id === updated.id ? updated : b)))
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '清空阅读记录失败')
    }
  }

  const handleUploadCover = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (!file || !detailModal) return
    try {
      const updated = await localLibraryApi.uploadCover(detailModal.book.id, file)
      setDetailModal({ ...detailModal, book: updated })
      setBooks(prev => prev.map(b => (b.id === updated.id ? updated : b)))
      toast.success('封面已更新')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '上传封面失败')
    } finally {
      e.target.value = ''
    }
  }

  const handleDuplicateAction = async (groupKey: string, bookId: string, action: 'set_primary' | 'hide' | 'unhide' | 'unlink') => {
    try {
      await localLibraryApi.duplicateAction(groupKey, bookId, action)
      toast.success(action === 'unlink' ? '已取消重复关联并加入永久忽略' : '已更新重复关联')
      void loadDuplicates()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '操作失败')
    }
  }

  const handleSaveSettings = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!settings) return
    setSavingSettings(true)
    try {
      const saved = await localLibraryApi.saveSettings(settings)
      setSettings(saved)
      hasAppliedDefaultPageSizeRef.current = true
      setHasCustomPageSize(false)
      if (saved.defaultPageSize !== pageSize) {
        setPageSize(saved.defaultPageSize)
        setPage(1)
      }
      toast.success('本地书库设置已保存并实时生效')
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '保存设置失败')
    } finally {
      setSavingSettings(false)
    }
  }

  const handleCleanupCache = async (mode: 'all' | 'unused') => {
    try {
      const res = await localLibraryApi.cleanupCache(mode, undefined, unusedDays)
      toast.success(`${res.message}，释放 ${formatBytes(res.freedBytes)}`)
      void loadStatsAndTasks()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '清理缓存失败')
    }
  }

  const handleRebuildAllIndexes = async () => {
    try {
      const res = await localLibraryApi.rebuildIndex()
      toast.success(res.message)
      void loadStatsAndTasks()
    } catch (err) {
      toast.error(err instanceof Error ? err.message : '重建索引失败')
    }
  }

  const toggleSelectId = (id: string) => {
    setSelectedIds(prev => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const isScanningOrParsing = useMemo(() => isActiveLibraryProgress(progress), [progress])
  const isWaitingStable = useMemo(() => isWaitingStableProgress(progress), [progress])

  const isLowDiskPaused = Boolean(progress?.lowDiskSpacePaused || stats?.lowDiskSpacePaused)
  const pendingUploadCount = progress?.pendingUploadFiles ?? stats?.pendingUploadFiles ?? 0

  return (
    <section className="local-library-page">
      {/* 顶部子导航栏 + 快捷扫描按钮 */}
      <div className="local-lib-topbar">
        <div className="local-lib-tabs" role="tablist" aria-label="本地书库功能区">
          <button type="button" role="tab" aria-selected={subTab === 'books'} className={subTab === 'books' ? 'active' : ''} onClick={() => setSubTab('books')}>
            全部书籍 {total > 0 ? `(${total})` : ''}
          </button>
          <button type="button" role="tab" aria-selected={subTab === 'tasks'} className={subTab === 'tasks' ? 'active' : ''} onClick={() => setSubTab('tasks')}>
            扫描与看板 {isScanningOrParsing ? '●' : ''}
          </button>
          <button type="button" role="tab" aria-selected={subTab === 'duplicates'} className={subTab === 'duplicates' ? 'active' : ''} onClick={() => setSubTab('duplicates')}>
            重复管理
          </button>
          <button type="button" role="tab" aria-selected={subTab === 'settings'} className={subTab === 'settings' ? 'active' : ''} onClick={() => setSubTab('settings')}>
            书库设置
          </button>
        </div>

        <div className="local-lib-quick-actions">
          <button type="button" className="btn-primary-sm" onClick={() => void handleQuickScan('incremental')}>
            <Icon name="refresh" /> 增量扫描
          </button>
          {isWaitingStable && (
            <button type="button" className="btn-ghost-sm" onClick={() => setSubTab('tasks')}>
              等待文件稳定 ({pendingUploadCount})
            </button>
          )}
          {isScanningOrParsing && !isWaitingStable && (
            <button type="button" className="btn-ghost-sm" onClick={() => setSubTab('tasks')}>
              {formatLibraryProgressState(progress)} ({progress?.processedFiles ?? 0}/{progress?.totalFiles ?? 0})
            </button>
          )}
        </div>
      </div>

      {/* ==================== 1. 书库浏览页 ==================== */}
      {subTab === 'books' && (
        <div className="local-lib-books-view">
          {/* 搜索与多维筛选栏 */}
          <form className="local-lib-filter-bar" onSubmit={handleSearchSubmit}>
            <div className="local-lib-search-group">
              <select
                aria-label="搜索字段"
                value={searchField}
                onChange={e => {
                  setSearchField(e.target.value as 'all' | 'title' | 'author')
                  setPage(1)
                }}
              >
                <option value="all">全部字段</option>
                <option value="title">仅书名</option>
                <option value="author">仅作者</option>
              </select>
              <input
                type="text"
                value={searchInput}
                onChange={e => setSearchInput(e.target.value)}
                placeholder="搜索本地书名、作者或分类..."
              />
              <button type="submit" className="btn-primary-sm">搜索</button>
              {keyword && (
                <button
                  type="button"
                  className="btn-ghost-sm"
                  onClick={() => {
                    setSearchInput('')
                    setKeyword('')
                    setPage(1)
                  }}
                >
                  清空
                </button>
              )}
              <button
                type="button"
                className="btn-ghost-sm local-lib-filter-toggle"
                aria-expanded={showAdvancedFilters}
                aria-controls="local-library-advanced-filters"
                onClick={() => setShowAdvancedFilters(prev => !prev)}
              >
                {showAdvancedFilters ? '收起筛选' : '更多筛选'}
                {!showAdvancedFilters && filtersActive ? ' · 已启用' : ''}
              </button>
            </div>

            <div
              id="local-library-advanced-filters"
              className={`local-lib-filters-row${showAdvancedFilters ? ' expanded' : ' collapsed'}`}
            >
              <select aria-label="文件夹分类" value={category} onChange={e => { setCategory(e.target.value); setPage(1) }}>
                <option value="">全部分类</option>
                <option value="__uncategorized__">未分类</option>
                {categories.map(c => (
                  <option key={c.path} value={c.path}>
                    {c.path} ({c.bookCount})
                  </option>
                ))}
              </select>

              <select aria-label="文件格式" value={format} onChange={e => { setFormat(e.target.value); setPage(1) }}>
                <option value="all">全部格式</option>
                <option value="txt">TXT</option>
                <option value="epub">EPUB</option>
              </select>

              <select aria-label="解析状态" value={parseStatus} onChange={e => { setParseStatus(e.target.value); setPage(1) }}>
                <option value="all">全部解析状态</option>
                <option value="parsed">已解析</option>
                <option value="pending">待解析</option>
                <option value="parsing">解析中</option>
                <option value="failed">解析失败</option>
                <option value="missing">文件缺失</option>
              </select>

              <select aria-label="阅读状态" value={readStatus} onChange={e => { setReadStatus(e.target.value); setPage(1) }}>
                <option value="all">全部阅读状态</option>
                <option value="unread">未读</option>
                <option value="reading">在读</option>
                <option value="finished">已读</option>
              </select>

              <select aria-label="收藏状态" value={favoriteFilter} onChange={e => { setFavoriteFilter(e.target.value as 'all' | 'true' | 'false'); setPage(1) }}>
                <option value="all">全部收藏</option>
                <option value="true">仅已收藏</option>
                <option value="false">未收藏</option>
              </select>

              <select aria-label="书架状态" value={inShelfFilter} onChange={e => { setInShelfFilter(e.target.value as LocalLibraryInShelfFilter); setPage(1) }}>
                <option value="all">全部书架状态</option>
                <option value="true">已加书架</option>
                <option value="false">未加书架</option>
              </select>

              <select aria-label="字数规模" value={wordRange} onChange={e => { setWordRange(e.target.value as LocalLibraryWordRange); setPage(1) }}>
                {WORD_RANGE_OPTIONS.map(opt => (
                  <option key={opt.value} value={opt.value}>{opt.label}</option>
                ))}
              </select>

              <select aria-label="排序方式" value={sort} onChange={e => handleSortChange(e.target.value)}>
                {SORT_OPTIONS.map(opt => (
                  <option key={opt.value} value={opt.value}>{opt.label}</option>
                ))}
              </select>

              {sort === 'random' && (
                <button type="button" className="btn-ghost-sm" onClick={handleShuffleRandom}>
                  换一批
                </button>
              )}

              {filtersActive && (
                <button type="button" className="btn-ghost-sm" onClick={handleResetFilters}>
                  重置筛选
                </button>
              )}

              <select
                aria-label="每页数量"
                value={pageSize}
                onChange={e => {
                  const nextSize = Number(e.target.value)
                  hasAppliedDefaultPageSizeRef.current = true
                  setHasCustomPageSize(true)
                  setPageSize(nextSize)
                  setPage(1)
                }}
              >
                {PAGE_SIZES.map(sz => (
                  <option key={sz} value={sz}>每页 {sz} 本</option>
                ))}
              </select>

              <div className="local-lib-view-toggles">
                <button
                  type="button"
                  className={showFolderTree ? 'active' : ''}
                  onClick={() => setShowFolderTree(v => !v)}
                >
                  目录树
                </button>
                <button type="button" className={viewMode === 'grid' ? 'active' : ''} onClick={() => setViewMode('grid')}>网格</button>
                <button type="button" className={viewMode === 'list' ? 'active' : ''} onClick={() => setViewMode('list')}>列表</button>
                <button
                  type="button"
                  className={openInNewTab ? 'active' : ''}
                  title="开启后点击书籍封面、书名或阅读按钮将直接在新标签页打开，保留当前列表与筛选条件"
                  onClick={() => {
                    setOpenInNewTab(prev => {
                      const next = !prev
                      saveOpenInNewTabPref(next)
                      return next
                    })
                  }}
                >
                  新标签阅读
                </button>
                <button
                  type="button"
                  className={selectMode ? 'active' : ''}
                  onClick={() => {
                    setSelectMode(prev => !prev)
                    setSelectedIds(new Set())
                  }}
                >
                  {selectMode ? '退出批量' : '批量操作'}
                </button>
              </div>
            </div>
          </form>

          <LocalLibraryPagination
            compact
            page={page}
            total={total}
            totalPages={totalPages}
            jumpInput={jumpInput}
            loading={loadingBooks}
            loadingLabel={pendingPage ? `正在加载第 ${pendingPage} 页…` : '正在更新书库…'}
            onPageChange={goToPage}
            onJumpInputChange={setJumpInput}
            onJumpPage={handleJumpPage}
          />

          {/* 批量操作条 */}
          {selectMode && (
            <div className="local-lib-batch-bar">
              <span>已选 {selectedIds.size} 本</span>
              <button type="button" onClick={() => setSelectedIds(new Set(books.map(b => b.id)))}>全选本页</button>
              <button type="button" onClick={() => setSelectedIds(new Set())}>取消全选</button>
              <button type="button" onClick={() => void handleBatch('add_shelf')}>加入书架</button>
              <button type="button" onClick={() => void handleBatch('remove_shelf')}>移出书架</button>
              <button type="button" onClick={() => void handleBatch('favorite')}>收藏</button>
              <button type="button" onClick={() => void handleBatch('mark_read')}>标记已读</button>
              <button type="button" onClick={() => void handleBatch('clear_progress')}>清空阅读记录</button>
              <button type="button" onClick={() => void handleBatch('reparse')}>重新解析</button>
              <select
                aria-label="批量重识编码方式"
                value={batchEncoding}
                onChange={e => setBatchEncoding(e.target.value)}
              >
                {ENCODING_OPTIONS.map(opt => (
                  <option key={opt.value} value={opt.value}>{opt.label}</option>
                ))}
              </select>
              <button type="button" onClick={() => void handleBatch('redetect_encoding', batchEncoding)}>
                重识编码并重析
              </button>
              <button type="button" onClick={() => void handleBatch('clear_cache')}>清理缓存</button>
            </div>
          )}

          {/* 文件夹树 + 书籍内容双栏布局 */}
          <div className="local-lib-books-layout">
            {showFolderTree && (
              <LocalLibraryFolderTree
                nodes={folders}
                selectedFolder={selectedFolder}
                totalBooks={stats?.totalBooks ?? total}
                onSelectFolder={fp => {
                  setSelectedFolder(fp)
                  setPage(1)
                }}
              />
            )}

            <div className="local-lib-books-main">
              {selectedFolder && (
                <div className="local-lib-active-folder-bar">
                  <span>当前目录：<strong>{selectedFolder}</strong></span>
                  <button
                    type="button"
                    className="btn-ghost-xs"
                    onClick={() => {
                      setSelectedFolder('')
                      setPage(1)
                    }}
                  >
                    清除目录筛选
                  </button>
                </div>
              )}

              {/* 书籍内容区 */}
              <div className={`local-lib-books-results${loadingBooks ? ' is-loading' : ''}`} aria-busy={loadingBooks}>
                {loadingBooks && books.length > 0 && (
                  <div className="local-lib-loading-overlay" role="status" aria-live="polite">
                    正在更新书库列表...
                  </div>
                )}
                {booksError && books.length > 0 && (
                  <div className="local-lib-error-banner" role="alert">
                    <span>{booksError}</span>
                    <button type="button" className="btn-ghost-xs" onClick={() => void loadBooks()}>
                      重试
                    </button>
                  </div>
                )}
                {loadingBooks && books.length === 0 ? (
                  <div className="local-lib-empty" role="status" aria-live="polite">正在加载本地书库...</div>
                ) : booksError && books.length === 0 ? (
                  <div className="local-lib-empty local-lib-error-state" role="alert">
                    <p>{booksError}</p>
                    <button type="button" className="btn-ghost-sm" onClick={() => void loadBooks()}>
                      重试
                    </button>
                  </div>
              ) : books.length === 0 ? (
                <div className="local-lib-empty">
                  <p>当前条件下暂无本地小说。</p>
                  {filtersActive ? (
                    <button type="button" className="btn-ghost-sm" onClick={handleResetFilters}>
                      重置所有筛选条件
                    </button>
                  ) : (
                    <p className="muted-tip">
                      请将 TXT / EPUB 小说文件放入当前扫描目录 <code>{settings?.scanRootDir || '/books'}</code> 后点击右上角「增量扫描」。
                    </p>
                  )}
                </div>
                ) : viewMode === 'grid' ? (
                <div className="local-lib-grid">
                  {books.map(book => {
                    const readerHref = buildLocalLibraryReaderHash(book.id)
                    const isMissing = book.parseStatus === 'missing'
                    return (
                      <article key={book.id} className={`local-lib-card ${selectedIds.has(book.id) ? 'selected' : ''}`}>
                        {selectMode && (
                          <label className="local-lib-checkbox">
                            <input
                              type="checkbox"
                              checked={selectedIds.has(book.id)}
                              aria-label={`选择 ${book.title}`}
                              onChange={() => toggleSelectId(book.id)}
                            />
                          </label>
                        )}
                        <a
                          className="local-lib-cover-link"
                          href={isMissing ? undefined : readerHref}
                          target={openInNewTab && !isMissing ? '_blank' : undefined}
                          rel={openInNewTab && !isMissing ? 'noopener noreferrer' : undefined}
                          onClick={e => handleBookLinkClick(e, book)}
                        >
                          <div className="local-lib-cover">
                            <LocalLibraryCoverImage src={book.coverUrl} alt={book.title} />
                            <span className={`local-lib-badge fmt-${book.format}`}>{book.format.toUpperCase()}</span>
                            <span className={`local-lib-status status-${book.parseStatus}`}>
                              {PARSE_STATUS_LABELS[book.parseStatus] || book.parseStatus}
                            </span>
                          </div>
                        </a>
                        <div className="local-lib-card-body">
                          <h3 className="local-lib-title" title={book.title}>
                            <a
                              className="local-lib-title-link"
                              href={isMissing ? undefined : readerHref}
                              target={openInNewTab && !isMissing ? '_blank' : undefined}
                              rel={openInNewTab && !isMissing ? 'noopener noreferrer' : undefined}
                              onClick={e => handleBookLinkClick(e, book)}
                            >
                              {book.title}
                            </a>
                          </h3>
                          <div className="local-lib-meta-line">
                            <span>{book.author || '未知作者'}</span>
                            {book.category && <span className="local-lib-cat-tag">{book.category}</span>}
                          </div>
                          <div className="local-lib-stats-line">
                            <span>{formatBytes(book.fileSize)}</span>
                            <span>{book.chapterCount > 0 ? `${book.chapterCount}章` : '未分章'}</span>
                            <span>{book.wordCount > 0 ? formatWords(book.wordCount) : '-'}</span>
                          </div>
                          <div className="local-lib-progress-line">
                            <span>{READ_STATUS_LABELS[book.readStatus] || book.readStatus}</span>
                            <span>{Math.round(book.readProgress * 100)}%</span>
                          </div>
                          <div className="local-lib-card-actions">
                            <a
                              href={isMissing ? undefined : readerHref}
                              target={openInNewTab && !isMissing ? '_blank' : undefined}
                              rel={openInNewTab && !isMissing ? 'noopener noreferrer' : undefined}
                              className={`btn-primary-xs${openingId === book.id || isMissing ? ' disabled' : ''}`}
                              aria-disabled={openingId === book.id || isMissing}
                              onClick={e => handleBookLinkClick(e, book)}
                            >
                              {openingId === book.id ? '打开中...' : book.readStatus === 'reading' ? '继续阅读' : '阅读'}
                            </a>
                            {!isMissing && (
                              <a
                                href={readerHref}
                                target="_blank"
                                rel="noopener noreferrer"
                                className="btn-ghost-xs local-lib-newtab-link"
                                title="在新标签页中阅读"
                                aria-label={`在新标签页中阅读 ${book.title}`}
                              >
                                新标签↗
                              </a>
                            )}
                            {!isMissing && (
                              <button
                                type="button"
                                className="btn-ghost-xs"
                                title="搜索本书正文与目录"
                                aria-label={`书内搜索 ${book.title}`}
                                onClick={() => setSearchBookModal(book)}
                              >
                                搜书
                              </button>
                            )}
                            <button type="button" className="btn-ghost-xs" onClick={() => void handleToggleShelf(book)}>
                              {book.inBookshelf ? '移出书架' : '加书架'}
                            </button>
                            <button
                              type="button"
                              className="btn-ghost-xs"
                              title={book.isFavorite ? '取消收藏' : '收藏'}
                              aria-label={`${book.isFavorite ? '取消收藏' : '收藏'} ${book.title}`}
                              onClick={() => void handleToggleFavorite(book)}
                            >
                              {book.isFavorite ? '★' : '☆'}
                            </button>
                            <button type="button" className="btn-ghost-xs" onClick={() => void openDetailModal(book)}>
                              详情
                            </button>
                          </div>
                        </div>
                      </article>
                    )
                  })}
                </div>
              ) : (
                <div className="local-lib-list-table-wrap">
                  <table className="local-lib-list-table">
                    <thead>
                      <tr>
                        {selectMode && <th style={{ width: 32 }}>选</th>}
                        <th>书名 / 分类</th>
                        <th>作者</th>
                        <th>格式</th>
                        <th>大小</th>
                        <th>章节 / 字数</th>
                        <th>进度</th>
                        <th>解析状态</th>
                        <th>操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {books.map(book => {
                        const readerHref = buildLocalLibraryReaderHash(book.id)
                        const isMissing = book.parseStatus === 'missing'
                        return (
                          <tr key={book.id}>
                            {selectMode && (
                              <td>
                                <input
                                  type="checkbox"
                                  checked={selectedIds.has(book.id)}
                                  aria-label={`选择 ${book.title}`}
                                  onChange={() => toggleSelectId(book.id)}
                                />
                              </td>
                            )}
                            <td>
                              <a
                                className="link-btn local-lib-title-link"
                                href={isMissing ? undefined : readerHref}
                                target={openInNewTab && !isMissing ? '_blank' : undefined}
                                rel={openInNewTab && !isMissing ? 'noopener noreferrer' : undefined}
                                onClick={e => handleBookLinkClick(e, book)}
                              >
                                {book.title}
                              </a>
                              {book.category && <span className="local-lib-cat-tag">{book.category}</span>}
                            </td>
                            <td>{book.author || '未知作者'}</td>
                            <td>{book.format.toUpperCase()}</td>
                            <td>{formatBytes(book.fileSize)}</td>
                            <td>{book.chapterCount}章 / {formatWords(book.wordCount)}</td>
                            <td>{READ_STATUS_LABELS[book.readStatus]} ({Math.round(book.readProgress * 100)}%)</td>
                            <td>
                              <span className={`local-lib-status-pill status-${book.parseStatus}`}>
                                {PARSE_STATUS_LABELS[book.parseStatus] || book.parseStatus}
                              </span>
                            </td>
                            <td className="local-lib-row-actions">
                              <a
                                href={isMissing ? undefined : readerHref}
                                target={openInNewTab && !isMissing ? '_blank' : undefined}
                                rel={openInNewTab && !isMissing ? 'noopener noreferrer' : undefined}
                                className={`btn-primary-xs${openingId === book.id || isMissing ? ' disabled' : ''}`}
                                aria-disabled={openingId === book.id || isMissing}
                                onClick={e => handleBookLinkClick(e, book)}
                              >
                                {openingId === book.id ? '打开中...' : '阅读'}
                              </a>
                              {!isMissing && (
                                <a
                                  href={readerHref}
                                  target="_blank"
                                  rel="noopener noreferrer"
                                  className="btn-ghost-xs local-lib-newtab-link"
                                  title="在新标签页中阅读"
                                  aria-label={`在新标签页中阅读 ${book.title}`}
                                >
                                  新标签↗
                                </a>
                              )}
                              {!isMissing && (
                                <button
                                  type="button"
                                  className="btn-ghost-xs"
                                  title="搜索本书正文与目录"
                                  aria-label={`书内搜索 ${book.title}`}
                                  onClick={() => setSearchBookModal(book)}
                                >
                                  搜书
                                </button>
                              )}
                              <button type="button" className="btn-ghost-xs" onClick={() => void handleToggleShelf(book)}>
                                {book.inBookshelf ? '移出书架' : '加书架'}
                              </button>
                              <button
                                type="button"
                                className="btn-ghost-xs"
                                title={book.isFavorite ? '取消收藏' : '收藏'}
                                aria-label={`${book.isFavorite ? '取消收藏' : '收藏'} ${book.title}`}
                                onClick={() => void handleToggleFavorite(book)}
                              >
                                {book.isFavorite ? '★ 已收藏' : '☆ 收藏'}
                              </button>
                              <button type="button" className="btn-ghost-xs" onClick={() => void openDetailModal(book)}>
                                编辑
                              </button>
                            </td>
                          </tr>
                        )
                      })}
                    </tbody>
                  </table>
                </div>
                )}
              </div>

              {/* 服务端分页控件保留完整数字页码，顶部提供紧凑快捷入口。 */}
              <LocalLibraryPagination
                page={page}
                total={total}
                totalPages={totalPages}
                jumpInput={jumpInput}
                loading={loadingBooks}
                loadingLabel={pendingPage ? `正在加载第 ${pendingPage} 页…` : '正在更新书库…'}
                onPageChange={goToPage}
                onJumpInputChange={setJumpInput}
                onJumpPage={handleJumpPage}
              />
            </div>
          </div>
        </div>
      )}

      {/* ==================== 2. 扫描进度与统计看板 ==================== */}
      {subTab === 'tasks' && (
        <div className="local-lib-dashboard">
          {isLowDiskPaused && (
            <div className="local-lib-warning-banner" role="alert">
              磁盘剩余空间低于保护阈值（{settings?.minFreeDiskGb ?? stats?.minFreeDiskGb ?? 10} GB），已暂停新增后台解析与缓存写入；正常阅读功能不受影响，释放空间后自动恢复。
            </div>
          )}

          {/* 任务控制面板 */}
          <div className="local-lib-panel">
            <h3>扫描与任务控制</h3>
            <div className="local-lib-control-row">
              <button type="button" className="btn-primary-sm" onClick={() => void handleQuickScan('incremental')}>增量扫描</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleQuickScan('full')}>全量扫描</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleQuickScan('rebuild')}>全量重建</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleTaskControl('pause')}>暂停任务</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleTaskControl('resume')}>继续任务</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleTaskControl('resume_pending')}>补全未解析任务</button>
              <button type="button" className="btn-danger-sm" onClick={() => void handleTaskControl('cancel')}>取消任务</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleTaskControl('retry')}>重试失败</button>
              <button type="button" className="btn-ghost-sm" onClick={() => { setShowLogs(v => !v); void loadLogs() }}>
                {showLogs ? '隐藏日志' : '查看日志'}
              </button>
            </div>

            {subdirs && subdirs.subdirs.length > 0 && (
              <div className="local-lib-subdir-scan">
                <select value={scanSubDir} onChange={e => setScanSubDir(e.target.value)} aria-label="选择扫描子目录">
                  <option value="">选择指定子目录扫描...</option>
                  {subdirs.subdirs.map(d => (
                    <option key={d} value={d}>{d}</option>
                  ))}
                </select>
                <button
                  type="button"
                  className="btn-ghost-sm"
                  disabled={!scanSubDir}
                  onClick={() => void handleQuickScan('subdir')}
                >
                  扫描此子目录
                </button>
              </div>
            )}

            {/* 实时进度卡片 */}
            <div className="local-lib-progress-box">
              <div className="progress-meta">
                <span>状态：<strong>{formatLibraryProgressState(progress)}</strong></span>
                <span>文件进度：{progress?.processedFiles ?? 0} / {progress?.totalFiles ?? 0}</span>
                <span>待解析队列：{progress?.pendingParseTasks ?? 0}（运行中 {progress?.runningParseTasks ?? 0}）</span>
                <span>等待上传稳定：{pendingUploadCount}</span>
                {progress?.effectiveConcurrency !== undefined && (
                  <span>当前后台并发：{progress.effectiveConcurrency}</span>
                )}
                <span>速度：{(progress?.filesPerSecond ?? 0).toFixed(1)} 文件/秒</span>
                <span>耗时：{formatDuration(progress?.elapsedMs ?? 0)}</span>
                {progress?.etaMs ? <span>预计剩余：{formatDuration(progress.etaMs)}</span> : null}
              </div>
              {progress?.currentFile && (
                <div className="progress-current">当前处理：{progress.currentFile}</div>
              )}
              <div className="progress-bar-track">
                <div
                  className="progress-bar-fill"
                  style={{
                    width: progress && progress.totalFiles > 0
                      ? `${Math.min(100, Math.round((progress.processedFiles / progress.totalFiles) * 100))}%`
                      : '0%',
                  }}
                />
              </div>
            </div>
          </div>

          {/* 核心统计指标网格 */}
          {stats && (
            <div className="local-lib-stats-grid">
              <div className="stat-card"><label>小说总数</label><strong>{stats.totalBooks}</strong><span>TXT {stats.txtCount} / EPUB {stats.epubCount}</span></div>
              <div className="stat-card"><label>原始小说容量</label><strong>{formatBytes(stats.totalOriginalBytes)}</strong><span>只读引用零复制</span></div>
              <div className="stat-card">
                <label>解析状态</label>
                <strong>已解析 {stats.parsedCount}</strong>
                <span>待解析 {stats.pendingCount} / 失败 {stats.failedCount}</span>
                {stats.failedCount > 0 && (
                  <button type="button" className="stat-card-link" onClick={() => jumpToAnomalies('parse_failed')}>
                    查看失败记录 ↓
                  </button>
                )}
              </div>
              <div className="stat-card">
                <label>重复 / 缺失</label>
                <strong>重复 {stats.duplicateCount}</strong>
                <span>文件缺失 {stats.missingCount}</span>
                {stats.missingCount > 0 && (
                  <button type="button" className="stat-card-link" onClick={() => jumpToAnomalies('missing')}>
                    去清理失效记录 ↓
                  </button>
                )}
              </div>
              <div className="stat-card"><label>阅读进度</label><strong>已读/在读 {stats.readCount}</strong><span>未读 {stats.unreadCount} / 书架 {stats.inShelfCount}</span></div>
              <div className="stat-card"><label>数据库 & 缓存</label><strong>DB {formatBytes(stats.databaseBytes)}</strong><span>EPUB缓存 {formatBytes(stats.epubCacheBytes)} / 封面 {formatBytes(stats.coverCacheBytes)}</span></div>
              <div className="stat-card">
                <label>书库卷剩余 ({stats.booksRootPath})</label>
                <strong>{stats.booksRootAccessible ? formatBytes(stats.booksDiskUsableBytes) : '未挂载/不可访问'}</strong>
                <span>总容量 {formatBytes(stats.booksDiskTotalBytes)}</span>
              </div>
              <div className="stat-card">
                <label>数据卷剩余 (/data)</label>
                <strong>{formatBytes(stats.dataDiskUsableBytes)}</strong>
                <span>总容量 {formatBytes(stats.dataDiskTotalBytes)} · 保护阈值 {stats.minFreeDiskGb ?? 10} GB</span>
              </div>
            </div>
          )}

          {/* 异常与失效记录治理面板（缺失文件仅清理数据库索引与缓存，绝不删除磁盘原文件） */}
          <div className="local-lib-panel" ref={anomalyPanelRef}>
            <div className="panel-header-row">
              <h3>异常与失效记录治理（仅操作索引，绝不删除磁盘原文件）</h3>
              <div className="local-lib-control-row">
                <button type="button" className="btn-ghost-sm" onClick={() => void loadAnomalies(anomalyFilter)}>
                  刷新异常
                </button>
                {((anomalies?.summary.emptyCount ?? 0) + (anomalies?.summary.oversizedCount ?? 0) + (anomalies?.summary.parseFailedCount ?? 0)) > 0 && (
                  <button type="button" className="btn-ghost-sm" onClick={() => void handleTaskControl('retry')}>
                    重试全部失败
                  </button>
                )}
                <button
                  type="button"
                  className="btn-danger-sm"
                  disabled={cleaningMissing || (anomalies?.summary.missingCount ?? stats?.missingCount ?? 0) === 0}
                  onClick={() => void handleCleanupMissing()}
                >
                  {cleaningMissing
                    ? '清理中...'
                    : `清理全部失效记录 (${anomalies?.summary.missingCount ?? stats?.missingCount ?? 0})`}
                </button>
              </div>
            </div>

            <div className="anomaly-filter-pills" role="group" aria-label="异常类型筛选">
              <button
                type="button"
                className={anomalyFilter === 'all' ? 'active' : ''}
                onClick={() => setAnomalyFilter('all')}
              >
                全部 ({anomalies?.summary.totalCount ?? ((stats?.missingCount ?? 0) + (stats?.failedCount ?? 0))})
              </button>
              <button
                type="button"
                className={anomalyFilter === 'missing' ? 'active' : ''}
                onClick={() => setAnomalyFilter('missing')}
              >
                文件缺失 ({anomalies?.summary.missingCount ?? stats?.missingCount ?? 0})
              </button>
              <button
                type="button"
                className={anomalyFilter === 'empty' ? 'active' : ''}
                onClick={() => setAnomalyFilter('empty')}
              >
                0字节空文件 ({anomalies?.summary.emptyCount ?? stats?.emptyFileCount ?? 0})
              </button>
              <button
                type="button"
                className={anomalyFilter === 'oversized' ? 'active' : ''}
                onClick={() => setAnomalyFilter('oversized')}
              >
                超出大小上限 ({anomalies?.summary.oversizedCount ?? 0})
              </button>
              <button
                type="button"
                className={anomalyFilter === 'parse_failed' ? 'active' : ''}
                onClick={() => setAnomalyFilter('parse_failed')}
              >
                解析失败 ({anomalies?.summary.parseFailedCount ?? 0})
              </button>
            </div>

            <div className="anomaly-cleanup-options">
              <label className="setting-check">
                <input
                  type="checkbox"
                  checked={removeMissingFromShelf}
                  onChange={e => setRemoveMissingFromShelf(e.target.checked)}
                />
                <span>清理文件缺失记录时同步移出书架孤立条目</span>
              </label>
              <span className="muted-tip">清理前会实时复核挂载目录与磁盘状态：若文件已恢复会自动跳过，原文件永不被触碰。</span>
            </div>

            {loadingAnomalies && !anomalies ? (
              <p className="muted-tip">正在加载异常清单...</p>
            ) : !anomalies || anomalies.items.length === 0 ? (
              <p className="muted-tip">当前筛选条件下无异常或失效记录。</p>
            ) : (
              <div className="local-lib-list-table-wrap">
                <table className="local-lib-list-table">
                  <thead>
                    <tr>
                      <th>书名 / 格式</th>
                      <th>异常类型</th>
                      <th>相对路径</th>
                      <th>状态说明</th>
                      <th>更新时间</th>
                      <th>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {anomalies.items.map(item => (
                      <tr key={`${item.bookId}:${item.anomalyType}`}>
                        <td>
                          {item.title}
                          <span className="local-lib-cat-tag">{item.format.toUpperCase()}</span>
                          {item.inBookshelf && <span className="local-lib-cat-tag">在书架</span>}
                        </td>
                        <td>
                          <span className={`anomaly-badge type-${item.anomalyType}`}>
                            {ANOMALY_TYPE_LABELS[item.anomalyType] || item.anomalyType}
                          </span>
                        </td>
                        <td className="path-cell">{item.relativePath || '-'}</td>
                        <td className="error-cell">{item.errorMessage || (item.anomalyType === 'missing' ? '磁盘原文件已消失' : '-')}</td>
                        <td>{formatTime(item.updatedAt)}</td>
                        <td className="local-lib-row-actions">
                          {item.anomalyType === 'missing' && (
                            <button
                              type="button"
                              className="btn-danger-xs"
                              disabled={cleaningMissing}
                              onClick={() => void handleCleanupMissing([item.bookId])}
                            >
                              清理记录
                            </button>
                          )}
                          <button type="button" className="btn-ghost-xs" onClick={() => void openDetailModalById(item.bookId)}>
                            详情
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>

          {/* 后台任务列表 */}
          <div className="local-lib-panel">
            <h3>近期后台任务</h3>
            {tasks.length === 0 ? (
              <p className="muted-tip">暂无后台任务记录</p>
            ) : (
              <div className="local-lib-list-table-wrap">
                <table className="local-lib-list-table">
                  <thead>
                    <tr>
                      <th>类型</th>
                      <th>目标</th>
                      <th>状态</th>
                      <th>进度</th>
                      <th>重试</th>
                      <th>更新时间</th>
                      <th>错误信息</th>
                    </tr>
                  </thead>
                  <tbody>
                    {tasks.map(t => {
                      const statusLabel = (() => {
                        if (t.status === 'waiting_stable') return `等待文件稳定 (${t.waitingItems ?? 0})`
                        if (t.status === 'completed' && t.stage === 'ingested') return '已入库（解析中）'
                        if (t.status === 'completed' && t.stage === 'parse_completed') return '解析完成'
                        if (t.status === 'running' && t.stage === 'scanning') return '遍历扫描中'
                        return t.status
                      })()
                      const extraCounts = [
                        `成 ${t.succeededItems}`,
                        (t.duplicateItems ?? 0) > 0 ? `副本 ${t.duplicateItems}` : null,
                        `败 ${t.failedItems}`,
                        (t.waitingItems ?? 0) > 0 ? `待稳 ${t.waitingItems}` : null,
                      ].filter(Boolean).join(' / ')
                      return (
                        <tr key={t.id}>
                          <td>{t.taskType}</td>
                          <td>{t.targetName || t.targetId || '-'}</td>
                          <td>{statusLabel}</td>
                          <td>{t.processedItems}/{t.totalItems || 1} ({extraCounts})</td>
                          <td>{t.retryCount}/{t.maxRetries}</td>
                          <td>{formatTime(t.updatedAt)}</td>
                          <td className="error-cell">{t.errorMessage || '-'}</td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              </div>
            )}
          </div>

          {/* 扫描日志 */}
          {showLogs && (
            <div className="local-lib-panel">
              <h3>扫描与解析日志</h3>
              <div className="local-lib-log-list">
                {logs.map(l => (
                  <div key={l.id} className={`log-line log-${l.level}`}>
                    <span className="log-time">{formatTime(l.createdAt)}</span>
                    <span className="log-level">[{l.level.toUpperCase()}]</span>
                    <span className="log-msg">{l.message}</span>
                  </div>
                ))}
              </div>
            </div>
          )}
        </div>
      )}

      {/* ==================== 3. 重复书籍管理 ==================== */}
      {subTab === 'duplicates' && (
        <div className="local-lib-panel">
          <div className="panel-header-row">
            <h3>重复书籍管理（绝不自动删除原始文件）</h3>
            <button type="button" className="btn-ghost-sm" onClick={() => void loadDuplicates()}>刷新</button>
          </div>
          {loadingDups ? (
            <div className="local-lib-empty">加载中...</div>
          ) : duplicates.length === 0 ? (
            <div className="local-lib-empty">未发现重复书籍。</div>
          ) : (
            <div className="local-lib-dup-list">
              {duplicates.map(group => (
                <div key={group.groupKey} className="dup-group-card">
                  <div className="dup-group-header">
                    <strong>{group.dupType === 'exact' ? '精确重复（内容一致）' : '疑似重复'}</strong>
                    <span>{group.members.length} 个版本</span>
                  </div>
                  <div className="local-lib-list-table-wrap">
                    <table className="local-lib-list-table">
                      <thead>
                        <tr>
                          <th>书名 / 作者</th>
                          <th>文件路径</th>
                          <th>大小</th>
                          <th>章节 / 字数</th>
                          <th>原因</th>
                          <th>操作</th>
                        </tr>
                      </thead>
                      <tbody>
                        {group.members.map((m, idx) => (
                          <tr key={`${m.book.id}-${idx}`}>
                            <td>
                              {m.book.title} / {m.book.author || '未知作者'}
                              {m.isPrimary && <span className="local-lib-cat-tag">优先版本</span>}
                              {m.isHidden && <span className="local-lib-cat-tag">已隐藏</span>}
                            </td>
                            <td className="path-cell">{m.book.relativePath || '-'}</td>
                            <td>{formatBytes(m.book.fileSize)}</td>
                            <td>{m.book.chapterCount}章 / {formatWords(m.book.wordCount)}</td>
                            <td>{m.reason || '-'}</td>
                            <td className="local-lib-row-actions">
                              {group.dupType === 'suspected' && (
                                <>
                                  <button type="button" className="btn-ghost-xs" onClick={() => void handleDuplicateAction(group.groupKey, m.book.id, 'set_primary')}>设为优先</button>
                                  <button type="button" className="btn-ghost-xs" onClick={() => void handleDuplicateAction(group.groupKey, m.book.id, m.isHidden ? 'unhide' : 'hide')}>
                                    {m.isHidden ? '取消隐藏' : '隐藏'}
                                  </button>
                                  <button type="button" className="btn-ghost-xs" onClick={() => void handleDuplicateAction(group.groupKey, m.book.id, 'unlink')}>取消关联</button>
                                </>
                              )}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* ==================== 4. 网页后台配置中心 & 缓存管理 ==================== */}
      {subTab === 'settings' && settings && (
        <div className="local-lib-settings-wrap">
          <form className="local-lib-panel local-lib-settings-form" onSubmit={handleSaveSettings}>
            <h3>设置 → 本地书库（保存后实时生效）</h3>
            <div className="settings-grid">
              <label className="setting-check">
                <input type="checkbox" checked={settings.enabled} onChange={e => setSettings({ ...settings, enabled: e.target.checked })} />
                <span>开启本地书库</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.scanOnStartup} onChange={e => setSettings({ ...settings, scanOnStartup: e.target.checked })} />
                <span>启动时自动扫描</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.autoScanEnabled} onChange={e => setSettings({ ...settings, autoScanEnabled: e.target.checked })} />
                <span>定时自动扫描</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.recursiveScan} onChange={e => setSettings({ ...settings, recursiveScan: e.target.checked })} />
                <span>递归扫描子目录</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.incrementalScan} onChange={e => setSettings({ ...settings, incrementalScan: e.target.checked })} />
                <span>增量扫描（跳过未变文件）</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.autoDeduplicate} onChange={e => setSettings({ ...settings, autoDeduplicate: e.target.checked })} />
                <span>自动去重</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.autoCategorize} onChange={e => setSettings({ ...settings, autoCategorize: e.target.checked })} />
                <span>按文件夹自动分类</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.autoExtractCover} onChange={e => setSettings({ ...settings, autoExtractCover: e.target.checked })} />
                <span>自动提取/生成封面</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={settings.autoAddToShelf} onChange={e => setSettings({ ...settings, autoAddToShelf: e.target.checked })} />
                <span>扫描后自动加入书架（建议关闭）</span>
              </label>

              <label className="setting-check">
                <input type="checkbox" checked={true} disabled />
                <span>保留原始文件（强制开启，只读安全）</span>
              </label>

              <label className="setting-field">
                <span>扫描根目录（仅限已授权挂载目录）</span>
                <input type="text" value={settings.scanRootDir} onChange={e => setSettings({ ...settings, scanRootDir: e.target.value })} />
              </label>

              <label className="setting-field">
                <span>解析模式</span>
                <select value={settings.parseMode} onChange={e => setSettings({ ...settings, parseMode: e.target.value as LocalLibrarySettings['parseMode'] })}>
                  <option value="hybrid">混合模式（推荐：先索引后后台解析，按负载调并发，打开即优先）</option>
                  <option value="full">全量解析（扫描后全并发后台解析）</option>
                  <option value="on_demand">按需解析（首次打开阅读时解析）</option>
                </select>
              </label>

              <label className="setting-field">
                <span>解析并发数 (1 ~ 4)</span>
                <input type="number" min={1} max={4} value={settings.parseConcurrency} onChange={e => setSettings({ ...settings, parseConcurrency: Number(e.target.value) })} />
              </label>

              <label className="setting-field">
                <span>单本文件大小上限 (MB)</span>
                <input type="number" min={1} max={2048} value={settings.maxFileSizeMb} onChange={e => setSettings({ ...settings, maxFileSizeMb: Number(e.target.value) })} />
              </label>

              <label className="setting-field">
                <span>自动扫描间隔 (分钟)</span>
                <input type="number" min={1} max={1440} value={settings.autoScanIntervalMinutes} onChange={e => setSettings({ ...settings, autoScanIntervalMinutes: Number(e.target.value) })} />
              </label>

              <label className="setting-field">
                <span>文件上传稳定等待时间 (秒)</span>
                <input type="number" min={0} max={600} value={settings.fileStableWaitSeconds} onChange={e => setSettings({ ...settings, fileStableWaitSeconds: Number(e.target.value) })} />
              </label>

              <label className="setting-field">
                <span>解析失败重试次数</span>
                <input type="number" min={0} max={10} value={settings.maxRetries} onChange={e => setSettings({ ...settings, maxRetries: Number(e.target.value) })} />
              </label>

              <label className="setting-field">
                <span>缓存容量上限 (GB)</span>
                <input type="number" min={0.5} max={500} step={0.5} value={settings.cacheQuotaGb} onChange={e => setSettings({ ...settings, cacheQuotaGb: Number(e.target.value) })} />
              </label>

              <label className="setting-field">
                <span>最低磁盘剩余空间保护 (GB，默认 10)</span>
                <input type="number" min={0} max={500} step={0.5} value={settings.minFreeDiskGb ?? 10} onChange={e => setSettings({ ...settings, minFreeDiskGb: Number(e.target.value) })} />
              </label>

              <label className="setting-field">
                <span>默认每页显示数量</span>
                <select value={settings.defaultPageSize} onChange={e => setSettings({ ...settings, defaultPageSize: Number(e.target.value) })}>
                  {PAGE_SIZES.map(sz => (
                    <option key={sz} value={sz}>{sz} 本/页</option>
                  ))}
                </select>
              </label>

              <label className="setting-field setting-field-wide">
                <span>默认自定义章节正则（留空使用内置智能规则）</span>
                <div className="modal-regex-row">
                  <select
                    aria-label="默认分章正则模板"
                    value={matchPresetValue(settings.customTocRegex)}
                    onChange={e => {
                      const preset = TOC_REGEX_PRESETS.find(p => p.id === e.target.value)
                      if (preset) {
                        setSettings({ ...settings, customTocRegex: preset.pattern })
                      }
                    }}
                  >
                    {TOC_REGEX_PRESETS.map(p => (
                      <option key={p.id} value={p.id}>{p.label}</option>
                    ))}
                    <option value="__custom__">自定义正则</option>
                  </select>
                  <input
                    type="text"
                    value={settings.customTocRegex}
                    onChange={e => setSettings({ ...settings, customTocRegex: e.target.value })}
                    placeholder="例如：^第[0-9一二三四五六七八九十百千万]+[章回].*"
                  />
                </div>
              </label>
            </div>

            <div className="settings-footer">
              <button type="submit" className="btn-primary-sm" disabled={savingSettings}>
                {savingSettings ? '保存中...' : '保存配置'}
              </button>
            </div>
          </form>

          {/* 缓存管理面板 */}
          <div className="local-lib-panel">
            <h3>存储与缓存管理（清理缓存不影响原始小说、进度、书签和收藏）</h3>
            {stats && (
              <div className="cache-summary-row">
                <span>原始小说容量：<strong>{formatBytes(stats.totalOriginalBytes)}</strong></span>
                <span>数据库大小：<strong>{formatBytes(stats.databaseBytes)}</strong></span>
                <span>EPUB 缓存：<strong>{formatBytes(stats.epubCacheBytes)}</strong></span>
                <span>封面占用：<strong>{formatBytes(stats.coverCacheBytes)}</strong></span>
              </div>
            )}
            <div className="local-lib-control-row">
              <label className="inline-input-label">
                清理超过
                <input type="number" min={1} max={365} value={unusedDays} onChange={e => setUnusedDays(Number(e.target.value))} style={{ width: 64 }} />
                天未阅读的缓存
              </label>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleCleanupCache('unused')}>清理长期未读缓存</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleCleanupCache('all')}>清理全部可重建缓存</button>
              <button type="button" className="btn-primary-sm" onClick={() => void handleRebuildAllIndexes()}>一键重建章节索引</button>
            </div>
          </div>
        </div>
      )}

      {/* ==================== 单书详情 / 编辑 / 重析 / 试分章预览 / 完整性检测弹窗 ==================== */}
      {detailModal && (
        <div className="local-lib-modal-backdrop" onClick={() => setDetailModal(null)}>
          <div className="local-lib-modal" onClick={e => e.stopPropagation()}>
            <div className="modal-header">
              <h3>{detailModal.book.title}</h3>
              <button type="button" className="btn-ghost-xs" onClick={() => setDetailModal(null)}>关闭</button>
            </div>
            <div className="modal-body">
              <div className="modal-top-meta">
                <div className="modal-cover-col">
                  <LocalLibraryCoverImage
                    src={detailModal.book.coverUrl}
                    alt={detailModal.book.title}
                    fallbackClassName="modal-cover-placeholder"
                    loading="eager"
                  />
                  <input ref={coverInputRef} type="file" accept="image/*" style={{ display: 'none' }} onChange={e => void handleUploadCover(e)} />
                  <button type="button" className="btn-ghost-xs" onClick={() => coverInputRef.current?.click()}>修改封面</button>
                </div>
                <div className="modal-form-col">
                  <label>书名 <input type="text" value={editTitle} onChange={e => setEditTitle(e.target.value)} /></label>
                  <label>作者 <input type="text" value={editAuthor} onChange={e => setEditAuthor(e.target.value)} placeholder="未知作者" /></label>
                  <label>分类 <input type="text" value={editCategory} onChange={e => setEditCategory(e.target.value)} /></label>
                  <label>版本标签 <input type="text" value={editVersionTag} onChange={e => setEditVersionTag(e.target.value)} placeholder="如：精校版" /></label>
                  <label>
                    文件编码（当前：{detailModal.book.encoding || '未识别'} · {detailModal.book.manualEncoding ? '手动指定' : '自动识别'}）
                    <select value={editEncoding} onChange={e => { setEditEncoding(e.target.value); setTocPreview(null) }}>
                      {ENCODING_OPTIONS.map(opt => (
                        <option key={opt.value} value={opt.value}>{opt.label}</option>
                      ))}
                    </select>
                  </label>
                  <label>
                    分章正则模板
                    <select
                      aria-label="分章正则模板"
                      value={matchPresetValue(editRegex)}
                      onChange={e => {
                        const preset = TOC_REGEX_PRESETS.find(p => p.id === e.target.value)
                        if (preset) {
                          setEditRegex(preset.pattern)
                          setTocPreview(null)
                        }
                      }}
                    >
                      {TOC_REGEX_PRESETS.map(p => (
                        <option key={p.id} value={p.id}>{p.label}</option>
                      ))}
                      <option value="__custom__">自定义正则</option>
                    </select>
                  </label>
                  <label>
                    自定义章节正则
                    <div className="modal-regex-row">
                      <input
                        type="text"
                        value={editRegex}
                        onChange={e => { setEditRegex(e.target.value); setTocPreview(null) }}
                        placeholder="留空使用默认规则"
                      />
                      <button
                        type="button"
                        className="btn-ghost-sm"
                        disabled={previewingToc || detailModal.book.parseStatus === 'missing'}
                        onClick={() => void handlePreviewToc()}
                      >
                        {previewingToc ? '试分章中...' : '试分章预览'}
                      </button>
                    </div>
                  </label>
                  <label>简介 <textarea rows={3} value={editIntro} onChange={e => setEditIntro(e.target.value)} /></label>
                </div>
              </div>

              {tocPreview && (
                <div className="modal-toc-preview">
                  {!tocPreview.ok ? (
                    <div className="parse-error-banner">
                      {tocPreview.errorMessage || '试分章预览失败'}
                    </div>
                  ) : (
                    <>
                      <div className="toc-preview-summary">
                        <span>
                          <strong>只读试分章结果：</strong>
                          共识别 <strong>{tocPreview.totalChapters}</strong> 章 · 总字数 {formatWords(tocPreview.totalWordCount)} · 编码 {tocPreview.detectedEncoding || '-'}
                        </span>
                        <button
                          type="button"
                          className="btn-primary-xs"
                          onClick={() => void handleReparseFromModal(false)}
                        >
                          应用规则并重析
                        </button>
                      </div>
                      <div className="muted-tip">
                        以下为前 {tocPreview.previewChapters.length} 章只读试解析结果，尚未修改数据库索引、缓存或原文件。
                      </div>
                      <ol className="toc-preview-list">
                        {tocPreview.previewChapters.map(ch => (
                          <li key={ch.index} className="toc-preview-item">
                            <span className="toc-preview-title">
                              {ch.index + 1}. {ch.title}
                            </span>
                            <span className="toc-preview-words">{formatWords(ch.wordCount)}</span>
                          </li>
                        ))}
                      </ol>
                    </>
                  )}
                </div>
              )}

              <div className="modal-files-info">
                <h4>关联原始文件（只读）</h4>
                {detailModal.files.map(f => (
                  <div key={f.id} className="file-info-row">
                    <span>{f.relativePath}</span>
                    <span>{formatBytes(f.fileSize)}</span>
                    <span>{f.status}</span>
                  </div>
                ))}
                {detailModal.book.parseError && (
                  <div className="parse-error-banner">最近解析错误：{detailModal.book.parseError}</div>
                )}
              </div>

              {integrityReport && (
                <div className="modal-integrity-report">
                  <div className="integrity-summary-row">
                    <span className={integrityReport.healthy ? 'integrity-badge-ok' : 'integrity-badge-warn'}>
                      {integrityReport.healthy
                        ? '完整性正常'
                        : (INTEGRITY_STATUS_LABELS[integrityReport.status || 'issues'] || `发现 ${integrityReport.issues.length} 条提示`)}
                    </span>
                    <span>
                      总章节 {integrityReport.totalChapters}（抽检 {integrityReport.checkedSampleChapters}
                      {integrityReport.attemptedSampleChapters ? `/${integrityReport.attemptedSampleChapters}` : ''}）
                    </span>
                    {(integrityReport.unreadableSampleChapters ?? 0) > 0 && (
                      <span>无法读取 {integrityReport.unreadableSampleChapters}</span>
                    )}
                    <span>缺章 {integrityReport.missingChapterCount}</span>
                    <span>重复 {integrityReport.duplicateChapterCount}</span>
                    <span>空章 {integrityReport.emptyChapterCount}</span>
                    <span>疑似乱码 {integrityReport.garbledChapterCount}</span>
                  </div>
                  {integrityReport.statusMessage && (
                    <div className="muted-tip">{integrityReport.statusMessage}</div>
                  )}
                  <div className="muted-tip">仅提供只读检测提示，绝不修改任何原始小说文件。</div>
                  {integrityReport.issues.length > 0 && (
                    <ul className="integrity-issue-list">
                      {integrityReport.issues.map((iss, idx) => (
                        <li key={idx}>
                          <strong>[{INTEGRITY_ISSUE_LABELS[iss.type] || iss.type}]</strong>{' '}
                          {iss.chapterTitle ? `${iss.chapterTitle}：` : ''}{iss.detail}
                        </li>
                      ))}
                    </ul>
                  )}
                </div>
              )}
            </div>
            <div className="modal-footer">
              <button type="button" className="btn-primary-sm" disabled={savingEdit} onClick={() => void handleSaveEdit()}>
                {savingEdit ? '保存中...' : '保存修改'}
              </button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleReparseFromModal(false)}>重新解析</button>
              <button type="button" className="btn-ghost-sm" onClick={() => void handleReparseFromModal(true)}>自动重识编码</button>
              <button type="button" className="btn-ghost-sm" disabled={checkingIntegrity} onClick={() => void handleCheckIntegrity()}>
                {checkingIntegrity ? '检测中...' : '完整性检测'}
              </button>
              {detailModal.book.parseStatus !== 'missing' && (
                <button
                  type="button"
                  className="btn-ghost-sm"
                  onClick={() => {
                    const target = detailModal.book
                    setDetailModal(null)
                    setSearchBookModal(target)
                  }}
                >
                  书内搜索
                </button>
              )}
              <button type="button" className="btn-ghost-sm" onClick={() => void handleClearProgressFromModal()}>清空阅读记录</button>
              {detailModal.book.parseStatus !== 'missing' && (
                <a
                  href={buildLocalLibraryReaderHash(detailModal.book.id)}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn-ghost-sm"
                >
                  新标签页阅读↗
                </a>
              )}
              <a
                href={detailModal.book.parseStatus === 'missing' ? undefined : buildLocalLibraryReaderHash(detailModal.book.id)}
                target={openInNewTab && detailModal.book.parseStatus !== 'missing' ? '_blank' : undefined}
                rel={openInNewTab && detailModal.book.parseStatus !== 'missing' ? 'noopener noreferrer' : undefined}
                className={`btn-ghost-sm${detailModal.book.parseStatus === 'missing' ? ' disabled' : ''}`}
                onClick={e => handleBookLinkClick(e, detailModal.book)}
              >
                立即阅读
              </a>
            </div>
          </div>
        </div>
      )}

      {/* ==================== 书内全文与目录搜索弹窗（复用 GlobalSearchModal） ==================== */}
      {searchBookModal && (
        <GlobalSearchModal
          theme={theme}
          modes={['content', 'toc']}
          scope={{ sourceId: searchBookModal.sourceId, bookUrl: searchBookModal.bookUrl }}
          onClose={() => setSearchBookModal(null)}
          onPick={hit => {
            const targetBook = searchBookModal
            setSearchBookModal(null)
            void handleOpenBook(targetBook, typeof hit.chapterIndex === 'number' ? hit.chapterIndex : undefined)
          }}
        />
      )}
    </section>
  )
}
