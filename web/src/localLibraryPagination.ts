export const LOCAL_LIBRARY_PAGE_SIZES = [24, 48, 96, 192] as const
export const LOCAL_LIBRARY_BROWSE_STATE_KEY = 'legado_local_library_browse_state_v1'
export const LOCAL_LIBRARY_OPEN_IN_NEW_TAB_KEY = 'legado_local_library_open_in_new_tab_v1'
export const LOCAL_LIBRARY_READER_HASH_PREFIX = '#reader-local/'

export type LocalLibrarySubTab = 'books' | 'tasks' | 'duplicates' | 'settings'
export type LocalLibraryViewMode = 'grid' | 'list'
export type LocalLibrarySearchField = 'all' | 'title' | 'author'
export type LocalLibraryFavoriteFilter = 'all' | 'true' | 'false'
export type LocalLibraryInShelfFilter = 'all' | 'true' | 'false'
export type LocalLibraryWordRange = 'all' | 'short' | 'medium' | 'long' | 'epic'

export type LocalLibraryTocRegexPreset = {
  id: string
  label: string
  pattern: string
  description: string
}

export const TOC_REGEX_PRESETS: ReadonlyArray<LocalLibraryTocRegexPreset> = [
  {
    id: 'builtin',
    label: '内置智能规则（留空）',
    pattern: '',
    description: '自动识别「第X章/回/节/卷」「Chapter N」「序章/楔子/番外」等常见标题',
  },
  {
    id: 'cn_standard',
    label: '标准中文「第X章/回/节」',
    pattern: '^\\s*第[0-9零一二三四五六七八九十百千万两〇]+[章回节卷集部篇幕].{0,40}$',
    description: '适合常见中文网文与古典章回体小说',
  },
  {
    id: 'cn_volume_chapter',
    label: '卷+章复合「第X卷 第Y章」',
    pattern: '^\\s*(?:第[0-9零一二三四五六七八九十百千万两〇]+[卷部篇集]\\s*)?第[0-9零一二三四五六七八九十百千万两〇]+[章回节].{0,45}$',
    description: '适合分卷分章的长篇小说',
  },
  {
    id: 'numeric_dot',
    label: '纯数字编号「1. / 001、标题」',
    pattern: '^\\s*[0-9]{1,5}[\\.、\\s\\-—:：].{1,40}$',
    description: '适合「001 第一天」「12. 决战」类编号目录',
  },
  {
    id: 'bracket_title',
    label: '括号标题「【第X章】/（一）」',
    pattern: '^\\s*[【\\[（(](?:第?[0-9零一二三四五六七八九十百千万两〇]+[章回节卷]?|序|楔子|番外|尾声)[^】\\]）)]{0,30}[】\\]）)].{0,30}$',
    description: '适合带【】/（）包裹的标题格式',
  },
  {
    id: 'en_chapter',
    label: '英文「Chapter / Part / Section」',
    pattern: '^\\s*(?:Chapter|Part|Section|Prologue|Epilogue)\\b.{0,50}$',
    description: '适合英文小说或双语译本',
  },
]

export const WORD_RANGE_OPTIONS: ReadonlyArray<{ value: LocalLibraryWordRange; label: string }> = [
  { value: 'all', label: '全部字数' },
  { value: 'short', label: '短篇（20万字以下）' },
  { value: 'medium', label: '中篇（20万~100万字）' },
  { value: 'long', label: '长篇（100万~300万字）' },
  { value: 'epic', label: '超长篇（300万字以上）' },
]

export function wordRangeToBounds(range: LocalLibraryWordRange): { minWords?: number; maxWords?: number } {
  switch (range) {
    case 'short':
      return { maxWords: 200_000 }
    case 'medium':
      return { minWords: 200_000, maxWords: 1_000_000 }
    case 'long':
      return { minWords: 1_000_000, maxWords: 3_000_000 }
    case 'epic':
      return { minWords: 3_000_000 }
    default:
      return {}
  }
}

export type LocalLibraryBrowseState = {
  subTab: LocalLibrarySubTab
  viewMode: LocalLibraryViewMode
  showFolderTree: boolean
  keyword: string
  searchField: LocalLibrarySearchField
  category: string
  selectedFolder: string
  format: string
  parseStatus: string
  readStatus: string
  favoriteFilter: LocalLibraryFavoriteFilter
  inShelfFilter: LocalLibraryInShelfFilter
  wordRange: LocalLibraryWordRange
  sort: string
  randomSeed: number | null
  page: number
  pageSize: number
  hasCustomPageSize: boolean
}

type StorageLike = Pick<Storage, 'getItem' | 'setItem'>

const VALID_SUB_TABS = new Set<LocalLibrarySubTab>(['books', 'tasks', 'duplicates', 'settings'])
const VALID_VIEW_MODES = new Set<LocalLibraryViewMode>(['grid', 'list'])
const VALID_SEARCH_FIELDS = new Set<LocalLibrarySearchField>(['all', 'title', 'author'])
const VALID_FAVORITES = new Set<LocalLibraryFavoriteFilter>(['all', 'true', 'false'])
const VALID_IN_SHELF = new Set<LocalLibraryInShelfFilter>(['all', 'true', 'false'])
const VALID_WORD_RANGES = new Set<LocalLibraryWordRange>(['all', 'short', 'medium', 'long', 'epic'])
const VALID_SORTS = new Set([
  'added_desc',
  'last_read_desc',
  'mtime_desc',
  'size_desc',
  'size_asc',
  'title_asc',
  'author_asc',
  'words_desc',
  'random',
])
const VALID_PAGE_SIZES = new Set<number>(LOCAL_LIBRARY_PAGE_SIZES)

export function defaultLocalLibraryBrowseState(): LocalLibraryBrowseState {
  return {
    subTab: 'books',
    viewMode: 'grid',
    showFolderTree: true,
    keyword: '',
    searchField: 'all',
    category: '',
    selectedFolder: '',
    format: 'all',
    parseStatus: 'all',
    readStatus: 'all',
    favoriteFilter: 'all',
    inShelfFilter: 'all',
    wordRange: 'all',
    sort: 'added_desc',
    randomSeed: null,
    page: 1,
    pageSize: 48,
    hasCustomPageSize: false,
  }
}

export function hasActiveBrowseFilters(
  state: Pick<
    LocalLibraryBrowseState,
    | 'keyword'
    | 'category'
    | 'selectedFolder'
    | 'format'
    | 'parseStatus'
    | 'readStatus'
    | 'favoriteFilter'
    | 'inShelfFilter'
    | 'wordRange'
  >,
): boolean {
  return Boolean(
    state.keyword.trim() ||
      state.category ||
      state.selectedFolder ||
      state.format !== 'all' ||
      state.parseStatus !== 'all' ||
      state.readStatus !== 'all' ||
      state.favoriteFilter !== 'all' ||
      state.inShelfFilter !== 'all' ||
      state.wordRange !== 'all',
  )
}

export function clampPage(page: number, totalPages: number): number {
  const safeTotal = Number.isFinite(totalPages) ? Math.max(1, Math.trunc(totalPages)) : 1
  if (!Number.isFinite(page)) return 1
  const intPage = Math.trunc(page)
  if (intPage < 1) return 1
  if (intPage > safeTotal) return safeTotal
  return intPage
}

export function parseJumpPage(raw: string, totalPages: number): number | null {
  const trimmed = raw.trim()
  if (!/^\d+$/.test(trimmed)) return null
  const num = Number.parseInt(trimmed, 10)
  if (!Number.isFinite(num)) return null
  return clampPage(num, totalPages)
}

export type PageToken = number | 'ellipsis'

/**
 * 构建带省略号的紧凑数字页码条：
 * - 总页数 <= 7 时完整显示 1..totalPages；
 * - 总页数 > 7 时始终保留首页 1 与末页 totalPages，中间展示当前页邻域窗口并用 'ellipsis' 折叠。
 */
export function buildPageNumbers(
  currentPage: number,
  totalPages: number,
  siblingCount = 1,
): PageToken[] {
  const safeTotal = Number.isFinite(totalPages) ? Math.max(1, Math.trunc(totalPages)) : 1
  const current = clampPage(currentPage, safeTotal)
  const siblings = Math.max(1, Math.trunc(siblingCount))

  const fullThreshold = siblings * 2 + 5
  if (safeTotal <= fullThreshold) {
    return Array.from({ length: safeTotal }, (_, i) => i + 1)
  }

  const leftSibling = Math.max(current - siblings, 1)
  const rightSibling = Math.min(current + siblings, safeTotal)
  const showLeftEllipsis = leftSibling > 3
  const showRightEllipsis = rightSibling < safeTotal - 2

  const tokens: PageToken[] = []
  if (!showLeftEllipsis && showRightEllipsis) {
    const leftCount = siblings * 2 + 3
    for (let i = 1; i <= leftCount; i++) tokens.push(i)
    tokens.push('ellipsis', safeTotal)
    return tokens
  }
  if (showLeftEllipsis && !showRightEllipsis) {
    const rightCount = siblings * 2 + 3
    tokens.push(1, 'ellipsis')
    for (let i = safeTotal - rightCount + 1; i <= safeTotal; i++) tokens.push(i)
    return tokens
  }
  tokens.push(1, 'ellipsis')
  for (let i = leftSibling; i <= rightSibling; i++) tokens.push(i)
  tokens.push('ellipsis', safeTotal)
  return tokens
}

function getDefaultSessionStorage(): StorageLike | null {
  if (typeof sessionStorage === 'undefined') return null
  return sessionStorage
}

function getDefaultLocalStorage(): StorageLike | null {
  if (typeof localStorage === 'undefined') return null
  return localStorage
}

export function loadLocalLibraryBrowseState(
  storage: StorageLike | null = getDefaultSessionStorage(),
): LocalLibraryBrowseState {
  const base = defaultLocalLibraryBrowseState()
  if (!storage) return base
  try {
    const raw = storage.getItem(LOCAL_LIBRARY_BROWSE_STATE_KEY)
    if (!raw) return base
    const parsed = JSON.parse(raw) as Partial<LocalLibraryBrowseState> | null
    if (!parsed || typeof parsed !== 'object') return base

    const page = typeof parsed.page === 'number' && Number.isFinite(parsed.page)
      ? Math.max(1, Math.trunc(parsed.page))
      : base.page
    const pageSize = typeof parsed.pageSize === 'number' && VALID_PAGE_SIZES.has(parsed.pageSize)
      ? parsed.pageSize
      : base.pageSize
    const randomSeed = typeof parsed.randomSeed === 'number' && Number.isFinite(parsed.randomSeed) && parsed.randomSeed > 0
      ? Math.trunc(parsed.randomSeed)
      : null

    return {
      subTab: parsed.subTab && VALID_SUB_TABS.has(parsed.subTab) ? parsed.subTab : base.subTab,
      viewMode: parsed.viewMode && VALID_VIEW_MODES.has(parsed.viewMode) ? parsed.viewMode : base.viewMode,
      showFolderTree: typeof parsed.showFolderTree === 'boolean' ? parsed.showFolderTree : base.showFolderTree,
      keyword: typeof parsed.keyword === 'string' ? parsed.keyword : base.keyword,
      searchField: parsed.searchField && VALID_SEARCH_FIELDS.has(parsed.searchField) ? parsed.searchField : base.searchField,
      category: typeof parsed.category === 'string' ? parsed.category : base.category,
      selectedFolder: typeof parsed.selectedFolder === 'string' ? parsed.selectedFolder : base.selectedFolder,
      format: typeof parsed.format === 'string' && parsed.format ? parsed.format : base.format,
      parseStatus: typeof parsed.parseStatus === 'string' && parsed.parseStatus ? parsed.parseStatus : base.parseStatus,
      readStatus: typeof parsed.readStatus === 'string' && parsed.readStatus ? parsed.readStatus : base.readStatus,
      favoriteFilter: parsed.favoriteFilter && VALID_FAVORITES.has(parsed.favoriteFilter) ? parsed.favoriteFilter : base.favoriteFilter,
      inShelfFilter: parsed.inShelfFilter && VALID_IN_SHELF.has(parsed.inShelfFilter) ? parsed.inShelfFilter : base.inShelfFilter,
      wordRange: parsed.wordRange && VALID_WORD_RANGES.has(parsed.wordRange) ? parsed.wordRange : base.wordRange,
      sort: typeof parsed.sort === 'string' && VALID_SORTS.has(parsed.sort) ? parsed.sort : base.sort,
      randomSeed,
      page,
      pageSize,
      hasCustomPageSize: Boolean(parsed.hasCustomPageSize),
    }
  } catch {
    return base
  }
}

export function saveLocalLibraryBrowseState(
  state: LocalLibraryBrowseState,
  storage: StorageLike | null = getDefaultSessionStorage(),
): void {
  if (!storage) return
  try {
    storage.setItem(LOCAL_LIBRARY_BROWSE_STATE_KEY, JSON.stringify(state))
  } catch {
    // 隐私模式或配额受限时静默降级
  }
}

export function loadOpenInNewTabPref(
  storage: StorageLike | null = getDefaultLocalStorage(),
): boolean {
  if (!storage) return false
  try {
    return storage.getItem(LOCAL_LIBRARY_OPEN_IN_NEW_TAB_KEY) === '1'
  } catch {
    return false
  }
}

export function saveOpenInNewTabPref(
  enabled: boolean,
  storage: StorageLike | null = getDefaultLocalStorage(),
): void {
  if (!storage) return
  try {
    storage.setItem(LOCAL_LIBRARY_OPEN_IN_NEW_TAB_KEY, enabled ? '1' : '0')
  } catch {
    // ignore
  }
}

/** 构造本地书库书籍的新标签页阅读深链（独立于 `#reader`，兼容 SPA 静态托管与刷新恢复）。 */
export function buildLocalLibraryReaderHash(bookId: string): string {
  return `${LOCAL_LIBRARY_READER_HASH_PREFIX}${encodeURIComponent(bookId.trim())}`
}

/** 解析 `#reader-local/<bookId>` 深链；非本地书深链返回 null。 */
export function parseLocalLibraryReaderHash(hash: string): string | null {
  if (!hash || !hash.startsWith(LOCAL_LIBRARY_READER_HASH_PREFIX)) return null
  const raw = hash.slice(LOCAL_LIBRARY_READER_HASH_PREFIX.length).split('?')[0].trim()
  if (!raw) return null
  try {
    const decoded = decodeURIComponent(raw).trim()
    return decoded.length > 0 ? decoded : null
  } catch {
    return null
  }
}
