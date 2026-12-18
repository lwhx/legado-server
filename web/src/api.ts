import {
  putOfflineChapter,
  getOfflineChapter,
  invalidateOfflineBookIfVersionChanged,
  getActiveBookVersion,
  setActiveBookVersion,
  chapterVersionsEqual,
  isBookVersionCurrent,
  normalizeBookVersionUrl,
  type ChapterVersionMeta,
  saveShelfSnapshot,
  getShelfSnapshot,
  enqueueOfflineProgress,
  removeOfflineProgress,
  updateOfflineProgressItem,
  flushOfflineProgress,
  runSerializedProgressOp,
  progressSerializationKey,
  type OfflineProgressItem,
} from './offlineStorage'
import i18n, { getCurrentLocale } from './i18n'

export type SourceSummary = { id: string; name: string; url: string; group?: string; enabled: boolean; isJsSource: boolean; hasLogin: boolean; updatedAt: number; version: number }
export type SourceRecord = { id: string; json: string; version: number; updatedAt: number }
export type SearchResult = { sourceId: string; name: string; author?: string; bookUrl: string; coverUrl?: string; intro?: string; bookKind?: string }
/**
 * 全局搜索的三种模式：书架 / 目录 / 正文。
 *
 * 与 [SearchResult]（跑书源规则去外网抓的全网搜索）**是两件事**：
 * 这里搜的全是本地库（`/api/search/local`）。
 */
export type LocalSearchMode = 'shelf' | 'toc' | 'content'
/** 一条本地库搜索命中；字段按 `kind` 解释（shelf 无章节、content 多 snippet）。 */
export type LocalSearchHit = {
  kind: LocalSearchMode | string
  sourceId: string
  bookUrl: string
  bookName: string
  bookAuthor?: string | null
  coverKey?: string | null
  chapterIndex?: number | null
  chapterTitle?: string | null
  chapterUrl?: string | null
  snippet?: string | null
}
export type LocalSearchResponse = { items: LocalSearchHit[]; total: number; truncated: boolean }
export type ExploreSourceItem = { id: string; name: string; group?: string | null; enabled: boolean }
export type ExploreCategory = { title: string; url?: string | null; subCategories: ExploreCategory[] }
export type BookDetails = { sourceId: string; name: string; author?: string; intro?: string; coverUrl?: string; tocUrl: string; bookKind?: string; alternateSources?: SearchResult[]; variables?: Record<string, string> }
export type Chapter = { index: number; title: string; url: string; contentVersion?: number; tocRevision?: string; isVolume?: boolean }
export type ChapterContentResponse = {
  title?: string
  content: string
  contentVersion?: number
  tocRevision?: string
  fromOfflineCache?: boolean
  versionMismatch?: boolean
  staleVersion?: boolean
  versionSeq?: number
}
export type ReadingProgress = {
  sourceId: string
  bookUrl: string
  chapterUrl: string
  chapterIndex: number
  scrollPosition: number
  updatedAt: number
  chapterTitle?: string
  positionMs?: number | null
  bookKind?: string
  episodeId?: string | null
  completed?: boolean | null
  durationMs?: number | null
  revision?: number | null
  baseRevision?: number | null
  resetRevision?: number | null
  forceOverwrite?: boolean
  resetRejected?: boolean | null
}
export type VideoResolveRequest = { sourceId: string; bookUrl: string; chapterUrl: string; chapterIndex: number; forceRefresh?: boolean }
export type VideoMediaResponse = { kind: 'media'; episodeId: string; chapterIndex: number; title: string; format: 'mp4' | 'hls'; transport: 'direct' | 'proxy'; playUrl: string; expiresAt?: number | null; requestId: string; fallbackPageUrl?: string | null }
export type VideoWebpageResponse = { kind: 'webpage'; scope: 'episode' | 'series'; title: string; pageUrl: string; requestId: string; embedAllowed?: boolean }
export type VideoResolveResponse = VideoMediaResponse | VideoWebpageResponse
export type VideoEpisodeHistoryItem = {
  episodeId: string
  chapterIndex: number
  chapterTitle?: string | null
  chapterUrl: string
  positionMs: number
  durationMs?: number | null
  completed: boolean
  revision: number
  resetRevision: number
  updatedAt: number
}
export type VideoWatchHistoryResponse = {
  sourceId: string
  bookUrl: string
  currentRevision: number
  resetRevision: number
  latestProgress?: ReadingProgress | null
  episodes: VideoEpisodeHistoryItem[]
}
export type VideoProgressConflictInfo = {
  serverRevision: number
  resetRevision: number
  serverProgress?: ReadingProgress | null
}
export type VideoProxySourcePolicy = {
  sourceId: string
  enabled: boolean
  allowedDomains: string[]
  allowedPorts: number[]
  allowedSchemes: string[]
  allowReferer: boolean
  customReferer?: string | null
  customUserAgent?: string | null
  allowUpstreamCookies: boolean
}
export type VideoEmbedSourcePolicy = {
  sourceId: string
  enabled: boolean
  allowedDomains: string[]
}
export type VideoProxySettings = {
  enabled: boolean
  envOverrideEnabled?: boolean | null
  effectiveEnabled: boolean
  maxActiveStreamsPerSession: number
  maxHlsSegmentConcurrency: number
  sourcePolicies: VideoProxySourcePolicy[]
  androidCompatSourceIds?: string[]
  envAndroidCompatSourceIds?: string[]
  verifiedVideoChannels?: string[]
  envVerifiedVideoChannels?: string[]
  embedPolicies?: VideoEmbedSourcePolicy[]
}
export type VideoDiagnosticsResponse = {
  proxyEnabled: boolean
  activeStreams: number
  activeHandles: number
  totalRequests: number
  forwardedBytes: number
  cacheHits: number
  cacheMisses: number
  averageFirstByteMs: number
  failuresByCategory: Record<string, number>
}
/**
 * 一条书签（与备份包 `bookmark.json` 同构）。
 *
 * `chapterPos` 是**章内字符偏移**（不是比例），`bookText` 是书签处的一小段原文、
 * `content` 是用户备注；`createdAt` 与备份里的 `time` 同义（毫秒时间戳）。
 */
export type BookmarkRecord = {
  id: number
  bookName: string
  bookAuthor?: string | null
  chapterIndex: number
  chapterName?: string | null
  chapterPos: number
  bookText?: string | null
  content?: string | null
  createdAt: number
}

/** 新增书签的请求体（唯一键 = 书名+作者+章序号+章内偏移 ⇒ 重复添加只原地更新）。 */
export type BookmarkSaveRequest = {
  bookName: string
  bookAuthor?: string | null
  chapterIndex: number
  chapterName?: string | null
  chapterPos: number
  bookText?: string | null
  content?: string | null
}

/**
 * 「书签」页左栏的一本书（服务端按书名+作者聚合）。
 *
 * 书**不要求**在书架上：不在书架时 `coverKey`/`coverUrl` 为 null，界面显示文字占位。
 */
export type BookmarkBook = {
  bookName: string
  bookAuthor?: string | null
  count: number
  lastCreatedAt: number
  coverKey?: string | null
  coverUrl?: string | null
  /** 已抓满 5 次仍没找到封面 ⇒ 停止自动重试（界面打标记）。 */
  coverMissing?: boolean
  coverAttempts?: number
}

/** 某本书的封面状态（上传/抓取后回显）。 */
export type BookCoverState = {
  bookName: string
  bookAuthor?: string | null
  coverKey?: string | null
  coverMissing?: boolean
  coverAttempts?: number
}

/** 书源搜出来的封面候选（手动设置封面时列出来给用户挑）。 */
export type BookCoverCandidate = {
  sourceId: string
  bookUrl: string
  name: string
  author?: string | null
  coverUrl?: string | null
}

/** 批量请求封面的结果。 */
export type BookCoverRefreshResult = {
  fetched: number
  failed: number
  skipped: number
  marked: number
}

/** 手机端进度文件（bookProgress/*.json）同步配置 */
export type ProgressSyncSettings = { directoryName: string; directoryPath?: string; available: boolean; fileCount: number }

/**
 * 备份导出设置。
 *
 * `exportDir` 是 **WebDAV 根目录下的相对目录**（空串 = 根目录），这样导出的 zip 会直接出现在
 * 「文件管理」列表里；`deviceName` 是设备名后缀，拼在日期之后（`backup2026-09-30-CD_Watch_A.zip`），
 * 为空则不加后缀。
 */
export type BackupExportSettings = {
  /** WebDAV 根目录下的相对目录，空串 = 根目录。默认 legado。 */
  exportDir: string
  /** 设备名后缀，拼在日期之后。默认 web。 */
  deviceName: string
  /** **总开关**：关掉时下面三个子开关一律不生效。 */
  autoExport: boolean
  /** 关闭网页时自动导出一次。 */
  exportOnPageClose: boolean
  /** 关闭正在阅读的书时自动导出一次。 */
  exportOnBookClose: boolean
  /** 定时导出。 */
  scheduledExport: boolean
  /** 定时时刻，`HH:mm`（24 小时制）。 */
  scheduledTime: string
}

/** 自动导出触发点。开关由**服务端**判定，前端只负责上报「发生了触发」。 */
export type BackupAutoExportTrigger = 'page' | 'book'

/** 自动导出结果：`exported=false` 属正常（开关没开），不是错误。 */
export type BackupAutoExportResult = {
  exported: boolean
  reason?: string
  fileName?: string
  path?: string
  size: number
}

/** 导出结果：文件名、相对 WebDAV 根的路径、字节数与各部分条数。 */
export type BackupExportResult = {
  fileName: string
  path: string
  size: number
  books: number
  sources: number
  bookmarks: number
  groups: number
}

/**
 * 自动缓存设置（文件页里的小说 / 漫画 / 有声三组，各自独立）。
 *
 * 服务端存 `app_setting`，键名固定（`auto_cache_<kind>_*`）。三组**完全独立**：
 * 开哪一组只影响那一组。只有漫画与有声有 `ignoreQuota`（= 忽略内存大小限制，
 * 落地为既有的 pinned 免 GC），小说的正文缓存不占图/音配额，因此没有这一项。
 */
export type AutoCacheSettings = {
  /** 小说：是否参与自动缓存。默认关。 */
  novelEnabled: boolean
  /** 小说：每隔多少分钟跑一轮（1..1440），默认 60。 */
  novelIntervalHours: number
  /** 小说：每轮最多入队几本（>=1，无上限），默认 1。 */
  novelBooksPerRound: number
  comicEnabled: boolean
  comicIntervalHours: number
  comicBooksPerRound: number
  /** 漫画：忽略内存大小限制（pinned 免 GC）。 */
  comicIgnoreQuota: boolean
  audioEnabled: boolean
  audioIntervalHours: number
  audioBooksPerRound: number
  /** 有声：忽略内存大小限制（pinned 免 GC）。 */
  audioIgnoreQuota: boolean
}

/** 手动跑一轮自动缓存的结果（`POST /api/auto-cache/run-now`，主要用于验收）。 */
export type AutoCacheRunResult = {
  novelQueued: number
  comicQueued: number
  audioQueued: number
}
export type ProgressMergeResponse = { source: 'file' | 'database'; progress?: ReadingProgress; fileFound: boolean; alignedIndex?: number }
export type BookshelfItem = { sourceId: string; bookUrl: string; name: string; author?: string; tocUrl: string; coverKey?: string; coverUrl?: string; chapterIndex?: number; scrollPosition?: number; lastReadAt: number; cachedChapters: number; totalChapters: number; cacheState: 'idle' | 'caching' | 'ready' | 'failed'; cacheError?: string; completed: boolean; alternateSources?: SearchResult[]; groupName?: string; bookKind?: string; variable?: string; bookKindManual?: boolean }
export type BookshelfWrite = { sourceId: string; bookUrl: string; name: string; author?: string; tocUrl: string; coverUrl?: string; alternateSources?: SearchResult[]; groupName?: string; bookKind?: string }

/** 漫画清单项（P1）：**只有服务端 key**，上游地址留在服务端（防前端绕过缓存直连）。 */
export type MangaImageStatus = 'pending' | 'ready' | 'failed'
export type MangaImageItem = { index: number; key: string; status: MangaImageStatus; width?: number | null; height?: number | null }
export type MangaChapterManifest = { sourceId: string; bookUrl: string; chapterUrl: string; title?: string | null; chapterIndex: number; total: number; ready: number; state: string; images: MangaImageItem[] }
export type MangaCacheBookStat = { sourceId: string; bookUrl: string; name?: string | null; imageCount: number; totalBytes: number; chapterCount: number; readyChapterCount: number; pinned: boolean }
export type MangaCacheStats = { totalBytes: number; quotaBytes: number; imageCount: number; diskBytes: number; books: MangaCacheBookStat[] }
/** 预取受理结果（P2）：`queued=false` 不是错误（开关关了/区间为空）。目录未缓存时也会受理并自己去抓。 */
export type MangaPrefetchResponse = { queued: boolean; chapters: number; reason?: string | null }
/**
 * 漫画预取进度。
 *
 * ⚠️ **单位**：`done`/`planned` 是**章**（`done` 只统计整章图片全部落盘的章），
 * `doneImages`/`plannedImages` 才是**图片张数**。文案里写"章"就必须用前两个，
 * 展示图片张数要单独说明单位（历史上把图片张数当"章"显示过：51 章显示成 83/136）。
 * `failed`/`lastError` 是本任务内的失败张数与首条原因（不静默）。
 */
export type MangaPrefetchStatus = {
  sourceId: string
  bookUrl: string
  running: boolean
  /** 已完成**章节**数 */
  done: number
  /** 规划**章节**数 */
  planned: number
  currentChapterIndex: number
  /** 已落盘**图片**张数（细节口径） */
  doneImages?: number
  /** 已解析出的**图片**张数（细节口径） */
  plannedImages?: number
  /** 本任务失败图片张数 */
  failed?: number
  /** 首条失败原因 */
  lastError?: string | null
}

// ---------------------------------------------------------------------------
// 有声书（方案 G2）—— 与漫画清单**同构**，只把「张」换成「段」
// ---------------------------------------------------------------------------
export type AudioTrackStatus = 'pending' | 'ready' | 'failed'
export type AudioTrackItem = { index: number; key: string; segmentIndex: number; status: AudioTrackStatus; durationMs: number; byteSize: number }
export type AudioChapterManifest = {
  sourceId: string
  bookUrl: string
  chapterUrl: string
  chapterIndex: number
  total: number
  ready: number
  /** pending | partial | ready | failed | empty（empty = 规则没提取到任何音频地址） */
  state: string
  tracks: AudioTrackItem[]
}
export type AudioCacheBookStat = { sourceId: string; bookUrl: string; name?: string | null; trackCount: number; totalBytes: number; chapterCount: number; readyChapterCount: number; pinned: boolean }
export type AudioCacheStats = { totalBytes: number; quotaBytes: number; trackCount: number; diskBytes: number; books: AudioCacheBookStat[] }
export type AudioPrefetchResponse = { queued: boolean; chapters: number; reason?: string | null }
/**
 * 有声书缓存进度。
 *
 * ⚠️ **单位**（与 `MangaPrefetchStatus` 同源）：`done`/`planned` 是**章**，
 * `doneTracks`/`plannedTracks` 才是**分段**数。"章"的文案只能用前两个。
 * `failed`/`lastError` 是本任务内失败分段数与首条原因（上游超时/403/超限都如实带出来）。
 */
export type AudioPrefetchStatus = {
  sourceId: string
  bookUrl: string
  running: boolean
  /** 已完成**章节**数 */
  done: number
  /** 规划**章节**数 */
  planned: number
  currentChapterIndex: number
  /** 已落盘**分段**数（细节口径） */
  doneTracks?: number
  /** 已解析出的**分段**数（细节口径） */
  plannedTracks?: number
  /** 本任务失败分段数 */
  failed?: number
  /** 首条失败原因 */
  lastError?: string | null
}

export type BookshelfSourceSwitch = { oldSourceId: string; oldBookUrl: string; book: BookshelfWrite; alternateSources?: SearchResult[] }
export type BookGroup = { id: number; name: string; sortOrder: number; bookCount: number; isPrivate: boolean }
export type BookshelfBatchRequest = {
  action: 'move_group' | 'mark_completed' | 'delete'
  items: { sourceId: string; bookUrl: string }[]
  targetGroup?: string
  completed?: boolean
}
export type CoverUploadResponse = { coverKey: string; contentType: string; url: string }
export type ImportResponse = { imported: number; updated: number; skipped: number; errors: string[]; sourceGroups?: number }

/** 网络导入预览列表里的一条书源；`invalid` 表示该条注定无法导入（`reason` 说明原因）。 */
export type NetworkImportPreviewItem = {
  index: number
  name: string
  url: string
  status: 'new' | 'update' | 'invalid'
  reason?: string | null
}

/**
 * 网络导入预览结果。
 *
 * **只含元数据**：完整书源原文留在服务端内存缓存里，由 `token` 引用（见 ADR-023）。
 * 因此 383 条 / 1.63 MB 的集合不会在浏览器与服务端之间来回搬运两趟。
 */
export type NetworkImportPreview = {
  token: string
  url: string
  total: number
  newCount: number
  updateCount: number
  invalidCount: number
  sources: NetworkImportPreviewItem[]
}
export type LocalBookImportItem = { filename: string; success: boolean; bookUrl?: string; name?: string; author?: string; totalChapters: number; error?: string }
export type LocalBookImportResponse = { total: number; imported: number; failed: number; results: LocalBookImportItem[] }
/** 单本本地书的重新解析结果。`status` 取 `reparsed` / `skipped` / `failed`。 */
export type LocalReparseItem = { bookUrl: string; name: string; chapters: number; status: 'reparsed' | 'queued' | 'skipped' | 'failed'; error?: string | null; taskId?: string | null }
export type LocalReparseResponse = { total: number; reparsed: number; skipped: number; failed: number; chapters: number; items: LocalReparseItem[]; queued?: number }
/** 订阅条目（对齐开源阅读 RuleSub）。type：0 书源 / 1 订阅源 / 2 替换规则；updateInterval 单位小时。 */
export type SourceSubscription = { id: number; url: string; enabled: boolean; createdAt: number; updatedAt: number; lastSuccessAt?: number; lastAttemptAt?: number; lastError?: string; lastImported: number; contentHash?: string; name?: string; type?: number; autoUpdate?: boolean; updateInterval?: number }
export type SubscriptionWrite = { url: string; enabled?: boolean; name?: string; type?: number; autoUpdate?: boolean; updateInterval?: number }
/** 订阅源（开源阅读 RssSource）。openUrl 为内置浏览器入口，缺失表示没有可打开的 http(s) 地址。 */
export type RssSourceSummary = { id: string; name: string; icon?: string | null; group?: string | null; enabled?: boolean; singleUrl?: boolean; openUrl?: string | null; customOrder?: number; updatedAt?: number }
export type OnlineImportKind = 'bookSource' | 'rssSource' | 'replaceRule' | 'httpTts'
export type OnlineImportResult = { kind: OnlineImportKind; total: number; names?: string[]; imported?: number; updated?: number; skipped?: number; errors?: string[] }
/** 订阅源在内置浏览器里的会话 id（与书源 id 分开命名空间，须与服务端 RSS_BROWSER_PREFIX 一致）。 */
export const rssBrowserId = (id: string) => `rss::${id}`
export type SearchStreamEvent = { type: 'start' | 'results' | 'progress' | 'done' | 'error'; totalSources: number; completedSources: number; matchedSources: number; emptySources: number; failedSources: number; resultCount: number; results: SearchResult[]; message?: string }

export type BatchSourceAction = 'enable' | 'disable' | 'delete' | 'set_group'
export type BatchSourceRequest = {
  action: BatchSourceAction
  ids: string[]
  group?: string
}

export type BatchSourceResponse = {
  ok: boolean
  affected: number
  action: string
  message?: string
}

/** 一个书源分组：`sourceCount` 是组内总数，`enabledCount` 是其中已启用的（搜索实际会用到的）。 */
export type SourceGroupSummary = {
  name: string
  sourceCount: number
  enabledCount: number
}

export type SourcePickerResponse = {
  items: SourceSummary[]
  total: number
}

export type SourceGroupMutationResponse = {
  ok: boolean
  affected: number
  message: string
}

/**
 * 「未分组」在搜索范围里的取值。
 *
 * 必须与服务端 `SourceGroupFilter.UNGROUPED` 一致：服务端据此翻译成
 * `source_group is null or trim(source_group) = ''`，而不是当成一个真的分组名。
 */
export const UNGROUPED_SOURCE_GROUP = '__ungrouped__'

export type SourceHealthCheckItem = {
  id: string
  name: string
  ok: boolean
  latencyMs: number
  statusCode: number
  statusCategory: 'valid' | 'slow' | 'failed' | 'blocked'
  error?: string
}

export type SourceHealthCheckResponse = {
  total: number
  successCount: number
  slowCount: number
  failedCount: number
  durationMs: number
  results: SourceHealthCheckItem[]
}


export type WebDavEntry = { name: string; path: string; directory: boolean; size: number; modifiedAt: number }
export type WebDavInfo = { url: string; directory: string; path: string; parent?: string | null; fileCount: number; directoryCount: number; totalBytes: number; entries: WebDavEntry[] }
export type BackupImportSummary = {
  sources: number
  sourcesUpdated: number
  rules: number
  rulesUpdated: number
  books: number
  booksUpdated: number
  progress: number
  /** 因是手机本地图书（服务端读不到本机文件）而跳过的条数——**唯一会跳过的类别** */
  skippedLocal?: number
  /** 本次成功补抓成本地副本的封面张数 */
  coversFetched?: number
  /** 其中有多少张是**回源**成功的（备份地址失效 ⇒ 回书源详情页取新地址后下载成功） */
  coversResourced?: number
  /** 封面补抓失败的张数（图床失效/防盗链；失败不影响导入，前端显示文字占位） */
  coversFailed?: number
  /**
   * 已**受理**、转入**后台**补抓的本数（导入接口不再等封面抓完就返回）。
   *
   * 后台模式下 `coversFetched / coversFailed / coversResourced` 都还来不及有结果
   * （如实为 0），"到底有没有在补"只能由这个字段说明。
   */
  coversQueued?: number
  /** 本次导入的书签数（书签**全量落库**，不再因书不在书架而跳过） */
  bookmarks?: number
  /** 随书源一起导入的书源分组数（书源分组是书源自带的 `bookSourceGroup`，无独立条目） */
  sourceGroups?: number
}

export type ReplaceRule = {
  id: string
  name: string
  group?: string
  pattern: string
  replacement: string
  isRegex: boolean
  scope?: string
  excludeScope?: string
  scopeTitle?: boolean
  scopeContent?: boolean
  isEnabled: boolean
  order: number
  timeoutMillisecond?: number
  createdAt?: number
  updatedAt?: number
}

export type ReplaceRuleGroupSummary = {
  name: string
  ruleCount: number
  enabledCount: number
}

export type BatchReplaceRuleRequest = {
  action: 'enable' | 'disable' | 'delete' | 'set_group'
  ids: string[]
  group?: string | null
}

export type BatchReplaceRuleResponse = {
  ok: boolean
  affected: number
  action: string
  message?: string | null
}

export type ReplaceRuleImportResponse = {
  imported: number
  updated: number
  skipped: number
  total: number
}

export type ReplaceRulePreviewRequest = {
  text: string
  rule?: Partial<ReplaceRule>
  bookName?: string
  sourceUrl?: string
}

export type ReplaceRulePreviewResponse = {
  originalText: string
  cleanedText: string
  changed: boolean
  appliedRules: string[]
}

export type BookRecleanResponse = {
  sourceId: string
  bookUrl: string
  recleanedChapters: number
  totalChapters: number
}

export type BatchBookRecleanResponse = {
  totalRecleaned: number
  results: BookRecleanResponse[]
}

export type FlexChildStyle = {
  layout_flexGrow?: number
  layout_flexShrink?: number
  layout_alignSelf?: string
  layout_flexBasisPercent?: number
  layout_wrapBefore?: boolean
  layout_justifySelf?: string
}

export type SourceLoginUiItem = {
  name: string
  type: string
  action?: string
  chars?: (string | null)[]
  default?: string
  viewName?: string
  style?: FlexChildStyle
  key?: string
  hint?: string
  value?: string
  options?: string[]
  countdown?: number
}

export type SourceLoginUiResponse = {
  sourceId: string
  sourceName: string
  hasLogin: boolean
  loginUi: SourceLoginUiItem[]
  loginUrl?: string
  loginInfo: Record<string, string>
  loginHeader?: string
  sourceVariable?: string
}

export type SourceLoginActionResult = {
  success: boolean
  toastMessages: string[]
  openUrl?: string
  copyText?: string
  updatedLoginInfo?: Record<string, string>
  updatedLoginHeader?: string
  updatedVariable?: string
  reRenderUi: boolean
  error?: string
}

export type SourceLoginCheckResult = {
  loggedIn: boolean
  message?: string
}

export type SourceBrowserSession = {
  token: string
  startUrl: string
  expiresInSeconds: number
  inlineOnly?: boolean
}

export type SourceBrowserCookies = {
  count: number
  domains: string[]
  cookies: Record<string, string>
}
export type SourceBrowserResult = {
  saved: boolean
  keys: number
}


/** WebDAV 相对路径 → 逐段编码的 URL 路径（空段会被丢弃，避免出现 `//`）。 */
export const encodeWebDavPath = (path: string) =>
  path.split('/').filter(segment => segment.length > 0).map(encodeURIComponent).join('/')

/** 拼出可直接下载/预览的 WebDAV 地址（浏览器带会话 Cookie 访问，无需 Basic 凭据）。 */
export const webDavFileUrl = (path: string) => `/webdav/${encodeWebDavPath(path)}`

/** 在 WebDAV 相对路径下拼接子项名称。 */
export const joinWebDavPath = (base: string, name: string) =>
  [...base.split('/').filter(Boolean), name].join('/')

/** WebDAV 写操作：浏览器侧走会话鉴权，必须显式携带 CSRF 头。 */
async function webDavWrite(path: string, init: RequestInit): Promise<void> {
  const headers = new Headers(init.headers)
  headers.set('X-CSRF-Token', csrfToken ?? '')
  headers.set('Accept-Language', getCurrentLocale())
  const response = await fetch(webDavFileUrl(path), { ...init, headers, credentials: 'same-origin' })
  if (!response.ok) {
    const body = await response.json().catch(() => ({ message: i18n.t('toast.operationFailedWithStatus', `操作失败（HTTP ${response.status}）`, { status: response.status }) })) as { message?: string }
    throw new Error(body.message ?? i18n.t('toast.operationFailedWithStatus', `操作失败（HTTP ${response.status}）`, { status: response.status }))
  }
}

let csrfToken: string | null = null
export const setCsrfToken = (token: string | null) => { csrfToken = token }
export const getCsrfToken = (): string | null => csrfToken

let currentAccountScope: string | null | undefined = undefined
export const setCurrentAccountScope = (scope: string | null) => { currentAccountScope = scope }
export const getCurrentAccountScope = (): string | null | undefined => currentAccountScope

export type ProgressFlushListener = {
  onSynced?: (item: OfflineProgressItem, saved: ReadingProgress) => void
  onConflict?: (item: OfflineProgressItem, conflict: VideoProgressConflictInfo | null, error: unknown) => void
  onResetRejected?: (item: OfflineProgressItem, serverProgress: ReadingProgress | null) => void
}
const progressFlushListeners = new Map<string, Set<ProgressFlushListener>>()

export function registerProgressFlushListener(
  sourceId: string,
  bookUrl: string,
  listener: ProgressFlushListener,
): () => void {
  const key = `${sourceId}\u0000${bookUrl}`
  let set = progressFlushListeners.get(key)
  if (!set) {
    set = new Set()
    progressFlushListeners.set(key, set)
  }
  set.add(listener)
  return () => {
    const cur = progressFlushListeners.get(key)
    if (!cur) return
    cur.delete(listener)
    if (cur.size === 0) progressFlushListeners.delete(key)
  }
}

function notifyProgressFlushListeners(
  sourceId: string,
  bookUrl: string,
  cb: (listener: ProgressFlushListener) => void,
): void {
  const set = progressFlushListeners.get(`${sourceId}\u0000${bookUrl}`)
  if (!set) return
  for (const listener of Array.from(set)) {
    try {
      cb(listener)
    } catch {
      // ignore listener errors
    }
  }
}

function serializeReadingProgressPayload(
  item: Omit<OfflineProgressItem, 'opId' | 'accountScope' | 'retryCount' | 'conflictPaused'>,
): Record<string, unknown> {
  const body: Record<string, unknown> = {
    sourceId: item.sourceId,
    bookUrl: item.bookUrl,
    chapterUrl: item.chapterUrl,
    chapterIndex: item.chapterIndex,
    scrollPosition: item.scrollPosition,
    updatedAt: item.updatedAt,
  }
  if (item.chapterTitle !== undefined) body.chapterTitle = item.chapterTitle
  if (item.positionMs !== undefined) body.positionMs = item.positionMs
  if (item.durationMs !== undefined) body.durationMs = item.durationMs
  if (item.bookKind !== undefined) body.bookKind = item.bookKind
  if (item.episodeId !== undefined) body.episodeId = item.episodeId
  if (item.completed !== undefined) body.completed = item.completed
  if (item.baseRevision !== undefined) body.baseRevision = item.baseRevision
  if (item.resetRevision !== undefined) body.resetRevision = item.resetRevision
  if (item.forceOverwrite === true) body.forceOverwrite = true
  return body
}

/**
 * 统一离线进度补传调度器：
 * - 全局 online、登录后恢复、播放器重试与普通保存后的补传均收口至此；
 * - 复用原始完整不可变条目，走单次原始 PUT（失败必抛错，不覆盖队列、不递归触发刷新、绝不自动强制覆盖）；
 * - 按（账号 + 来源 + 作品）单飞串行，核对 opId 仅删除已确认条目；
 * - 遇到 409 冲突或服务端清空重置拒绝时，停止自动重试并通知活跃播放器刷新真实状态。
 */
export async function flushUnifiedOfflineProgress(options?: {
  onlyBook?: { sourceId: string; bookUrl: string }
  maxRetries?: number
}): Promise<number> {
  if (currentAccountScope === null) return 0
  return flushOfflineProgress(
    async (item) => api.putReadingProgressRaw(item),
    {
      accountScope: currentAccountScope,
      onlyBook: options?.onlyBook,
      maxRetries: options?.maxRetries,
      inspectServerVideoState: (sourceId, bookUrl) => api.videoHistory(sourceId, bookUrl),
      onSynced: (item, res) => {
        if (res && typeof res === 'object') {
          notifyProgressFlushListeners(item.sourceId, item.bookUrl, (l) => l.onSynced?.(item, res as ReadingProgress))
        }
      },
      onConflict: (item, err) => {
        const conflict =
          err instanceof ApiHttpError
            ? (err.conflict ?? null)
            : err && typeof err === 'object' && 'conflict' in err
              ? ((err as { conflict?: VideoProgressConflictInfo | null }).conflict ?? null)
              : null
        notifyProgressFlushListeners(item.sourceId, item.bookUrl, (l) => l.onConflict?.(item, conflict, err))
      },
      onResetRejected: (item, serverRes) => {
        const serverProgress =
          serverRes && typeof serverRes === 'object' ? (serverRes as ReadingProgress) : null
        notifyProgressFlushListeners(item.sourceId, item.bookUrl, (l) => l.onResetRejected?.(item, serverProgress))
      },
    },
  )
}

export class ApiHttpError extends Error {
  status: number
  code?: string
  retryable?: boolean
  requestId?: string
  conflict?: VideoProgressConflictInfo
  constructor(
    message: string,
    status: number,
    code?: string,
    retryable?: boolean,
    requestId?: string,
    conflict?: VideoProgressConflictInfo,
  ) {
    super(message)
    this.name = 'ApiHttpError'
    this.status = status
    this.code = code
    this.retryable = retryable
    this.requestId = requestId
    this.conflict = conflict
  }
}

function isAbortError(err: unknown): boolean {
  return Boolean(err && typeof err === 'object' && (err as { name?: string }).name === 'AbortError')
}

function isOfflineNetworkError(err: unknown): boolean {
  if (err instanceof ApiHttpError || isAbortError(err)) return false
  if (err instanceof TypeError) return true
  if (typeof navigator !== 'undefined' && navigator.onLine === false) return true
  return false
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers)
  if (init.body) headers.set('Content-Type', 'application/json')
  if (init.method && !['GET', 'HEAD'].includes(init.method)) headers.set('X-CSRF-Token', csrfToken ?? '')
  headers.set('Accept-Language', getCurrentLocale())
  const response = await fetch(path, { ...init, headers, credentials: 'same-origin' })
  if (!response.ok) {
    const body = await response.json().catch(() => ({ message: response.statusText })) as {
      code?: string
      message?: string
      retryable?: boolean
      requestId?: string
      serverRevision?: number
      resetRevision?: number
      serverProgress?: ReadingProgress | null
    }
    const conflict: VideoProgressConflictInfo | undefined =
      response.status === 409 && body.code === 'progress_conflict' && typeof body.serverRevision === 'number'
        ? {
            serverRevision: body.serverRevision,
            resetRevision: typeof body.resetRevision === 'number' ? body.resetRevision : 0,
            serverProgress: body.serverProgress ?? null,
          }
        : undefined
    throw new ApiHttpError(
      body.message ?? i18n.t('toast.requestFailed', '请求失败'),
      response.status,
      body.code,
      body.retryable,
      body.requestId,
      conflict,
    )
  }
  return response.status === 204 ? undefined as T : response.json() as Promise<T>
}

export type TtsVoice = {
  id: string
  name: string
  lang: string
  gender: string
  localeName: string
  engine: string
  description?: string
}

export type TtsSpeakRequest = {
  text: string
  voice?: string
  rate?: number
  pitch?: number
  engine?: string
  customUrl?: string
  customHeader?: string
  customMethod?: string
  customBody?: string
  httpTtsId?: number
}

export type TtsSessionInfo = {
  sessionId: string
  audioUrl: string
  eventsUrl: string
}

export type TtsSessionChunkRequest = {
  chunkId: string
  text: string
  chapterIndex: number
  paragraphIndex: number
  engine: string
  voice: string
  rate: number
  pitch: number
  customUrl?: string
  customHeader?: string
  customMethod?: string
  customBody?: string
  httpTtsId?: number
}

export type HttpTts = {
  id?: number
  name: string
  url: string
  header?: string | null
  contentType?: string | null
  concurrentRate?: string | null
  loginUrl?: string | null
  loginCheckJs?: string | null
  loginUi?: string | null
  jsLib?: string | null
  enabledCookieJar?: boolean
  lastUpdateTime?: number
}

export const api = {
  session: () => request<{ authenticated: boolean; csrfToken?: string; videoEnabled?: boolean; accountScope?: string | null }>('/api/auth/session'),
  login: (password: string) => request<{ csrfToken: string }>('/api/auth/login', { method: 'POST', body: JSON.stringify({ password }) }),
  logout: () => request<void>('/api/auth/logout', { method: 'POST' }),
  sources: (query = '') => request<SourceSummary[]>(`/api/sources?q=${encodeURIComponent(query)}`),
  source: (id: string) => request<SourceRecord>(`/api/sources/${encodeURIComponent(id)}`),
  save: (id: string, json: string, version?: number) => request<SourceRecord>(`/api/sources/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify({ json, version }) }),
  remove: (id: string) => request<void>(`/api/sources/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  batchSources: (action: BatchSourceAction, ids: string[], group?: string) =>
    request<BatchSourceResponse>('/api/sources/batch', { method: 'POST', body: JSON.stringify({ action, ids, group }) }),
  healthCheckSources: (ids?: string[], timeoutMs = 5000) =>
    request<SourceHealthCheckResponse>('/api/sources/health-check', { method: 'POST', body: JSON.stringify({ ids, timeoutMs }) }),
  exportSources: (ids?: string[]) =>
    request<string[]>(`/api/sources/export${ids && ids.length > 0 ? `?${ids.map(id => `id=${encodeURIComponent(id)}`).join('&')}` : ''}`),
  validate: (id: string) => request<{ valid: boolean; errors: string[]; warnings: string[] }>(`/api/sources/${encodeURIComponent(id)}/validate`, { method: 'POST' }),
  import: (sources: string[]) => request<ImportResponse>('/api/sources/import', { method: 'POST', body: JSON.stringify({ sources }) }),
  /** 网络导入第一步：服务端代抓 + 逐条试解析，只回元数据与一次性票据（避开跨域与体积搬运）。 */
  previewNetworkImport: (url: string) => request<NetworkImportPreview>('/api/sources/import-url/preview', { method: 'POST', body: JSON.stringify({ url }) }),
  /**
   * 本地书源文件预览：把文件原文交给服务端解析，拿回与网络导入**同一结构**的预览。
   *
   * 复用同一个票据（[commitNetworkImport]），因此本地与网络两条导入路径的
   * 判定口径与落库流程完全一致。
   */
  previewLocalSourceJson: (content: string, label: string) =>
    request<NetworkImportPreview>('/api/sources/import-json/preview', { method: 'POST', body: JSON.stringify({ content, label }) }),
  /** 网络导入第二步：按票据与勾选下标落库；`group` 为空表示不改动分组。 */
  commitNetworkImport: (token: string, selected: number[], group?: string | null) => request<ImportResponse>('/api/sources/import-url/commit', { method: 'POST', body: JSON.stringify({ token, selected, group: group ?? null }) }),
  /** 书源分组列表（不含「未分组」，它由前端用 UNGROUPED_SOURCE_GROUP 单独提供） */
  sourceGroups: () => request<SourceGroupSummary[]>('/api/source-groups'),
  /** 书库搜索范围选择器候选：按名称、地址或分组查询，服务端不截断匹配结果。 */
  sourcePicker: (query = '', groups: string[] = [], signal?: AbortSignal) => {
    const params = new URLSearchParams()
    if (query.trim()) params.set('q', query.trim())
    groups.filter(Boolean).forEach(group => params.append('group', group))
    const suffix = params.toString() ? `?${params.toString()}` : ''
    return request<SourcePickerResponse>(`/api/sources/picker${suffix}`, { signal })
  },
  /** 书源分组改名；目标分组已存在时等价于合并 */
  renameSourceGroup: (from: string, to: string) =>
    request<SourceGroupMutationResponse>('/api/source-groups/rename', { method: 'PUT', body: JSON.stringify({ from, to }) }),
  /** 删除书源分组：只把这些书源变为未分组，**不删除书源** */
  clearSourceGroup: (name: string) =>
    request<SourceGroupMutationResponse>(`/api/source-groups?name=${encodeURIComponent(name)}`, { method: 'DELETE' }),
  subscriptions: () => request<SourceSubscription[]>('/api/subscriptions'),
  saveSubscription: (subscription: SubscriptionWrite) => request<SourceSubscription>('/api/subscriptions', { method: 'POST', body: JSON.stringify(subscription) }),
  markSubscriptionSynced: (id: number, imported: number) => request<void>(`/api/subscriptions/${id}/synced`, { method: 'POST', body: JSON.stringify({ imported }) }),
  onlineImport: (url: string, kind: string | undefined, dryRun: boolean) =>
    request<OnlineImportResult>('/api/online-import', { method: 'POST', body: JSON.stringify({ url, kind, dryRun }) }),
  rssSources: () => request<RssSourceSummary[]>('/api/rss-sources'),
  importRssSources: (content: string) => request<ImportResponse>('/api/rss-sources/import', { method: 'POST', body: JSON.stringify({ content }) }),
  setRssSourceEnabled: (id: string, enabled: boolean) => request<void>('/api/rss-sources', { method: 'PUT', body: JSON.stringify({ id, enabled }) }),
  removeRssSource: (id: string) => request<void>(`/api/rss-sources?id=${encodeURIComponent(id)}`, { method: 'DELETE' }),
  removeSubscription: (id: number) => request<void>(`/api/subscriptions/${id}`, { method: 'DELETE' }),
  updateSubscription: (id: number) => request<ImportResponse>(`/api/subscriptions/${id}/update`, { method: 'POST' }),
  updateSubscriptions: () => request<{ updated: number; failed: number }>('/api/subscriptions/update', { method: 'POST' }),
  getSourceLoginUi: (sourceId: string) => request<SourceLoginUiResponse>(`/api/sources/${encodeURIComponent(sourceId)}/login-ui`),
  saveSourceLoginInfo: (sourceId: string, loginInfo: Record<string, string>) => request<{ ok: boolean }>(`/api/sources/${encodeURIComponent(sourceId)}/login-info`, { method: 'POST', body: JSON.stringify({ loginInfo }) }),
  saveSourceLoginHeader: (sourceId: string, loginHeader: string) => request<{ ok: boolean }>(`/api/sources/${encodeURIComponent(sourceId)}/login-header`, { method: 'POST', body: JSON.stringify({ loginHeader }) }),
  saveSourceCookie: (sourceId: string, cookie: string, url?: string) => request<{ ok: boolean; message?: string }>(`/api/sources/${encodeURIComponent(sourceId)}/login-cookie`, { method: 'POST', body: JSON.stringify({ cookie, url }) }),
  clearSourceLoginInfo: (sourceId: string) => request<{ ok: boolean }>(`/api/sources/${encodeURIComponent(sourceId)}/login-info`, { method: 'DELETE' }),
  clearSourceLoginHeader: (sourceId: string) => request<{ ok: boolean }>(`/api/sources/${encodeURIComponent(sourceId)}/login-header`, { method: 'DELETE' }),
  executeSourceLoginAction: (sourceId: string, action: string, loginData: Record<string, string>, isLongClick = false) => request<SourceLoginActionResult>(`/api/sources/${encodeURIComponent(sourceId)}/login-action`, { method: 'POST', body: JSON.stringify({ action, loginData, isLongClick }) }),
  checkSourceLogin: (sourceId: string) => request<SourceLoginCheckResult>(`/api/sources/${encodeURIComponent(sourceId)}/login-check`),
  createSourceBrowserSession: (sourceId: string, url?: string) => request<SourceBrowserSession>(`/api/sources/${encodeURIComponent(sourceId)}/browser/session`, { method: 'POST', body: JSON.stringify({ url }) }),
  closeSourceBrowserSession: (sourceId: string, token: string) => request<void>(`/api/sources/${encodeURIComponent(sourceId)}/browser/session?t=${encodeURIComponent(token)}`, { method: 'DELETE' }),
  sourceBrowserCookies: (sourceId: string) => request<SourceBrowserCookies>(`/api/sources/${encodeURIComponent(sourceId)}/browser/cookies`),
  sourceBrowserPageUrl: (sourceId: string, token: string, target: string) =>
    `/api/sources/${encodeURIComponent(sourceId)}/browser/page?t=${encodeURIComponent(token)}&u=${encodeURIComponent(target)}`,
  /** 书源 JS 生成的数据地址页面：交给服务端解码托管，避免超长 URL 触发请求行 8192 上限 */
  registerSourceBrowserInline: (sourceId: string, token: string, url: string) =>
    request<{ key: string }>(`/api/sources/${encodeURIComponent(sourceId)}/browser/inline`, { method: 'POST', body: JSON.stringify({ token, url }) }),
  /** 书源自生成页面的设置结果回传：服务端校验票据后写入源变量。 */
  saveSourceBrowserResult: (sourceId: string, token: string, settings: Record<string, unknown>, resultId = '') =>
    request<SourceBrowserResult>(`/api/sources/${encodeURIComponent(sourceId)}/browser/result`, { method: 'POST', body: JSON.stringify({ token, settings, resultId }) }),
  sourceBrowserInlineUrl: (sourceId: string, token: string, key: string) =>
    `/api/sources/${encodeURIComponent(sourceId)}/browser/page?t=${encodeURIComponent(token)}&i=${encodeURIComponent(key)}`,
  search: (keyword: string, sourceIds?: string[], signal?: AbortSignal, groups?: string[]) =>
    request<SearchResult[]>('/api/search', { method: 'POST', body: JSON.stringify({ keyword, sourceIds, groups }), signal }),
  /**
   * 本地库搜索（书架 / 目录 / 正文）。
   *
   * ⚠️ 路径**不是** `/api/search`：那条路径是上面的「多书源全网搜索」，
   * 服务端两个 handler 挂同一个节点会互相打架（见 `Routes.kt` 的注释）。
   * `sourceId + bookUrl` 用于阅读器里的「只搜当前这本书」。
   */
  searchLocal: (
    payload: { mode: LocalSearchMode; query: string; limit?: number; sourceId?: string; bookUrl?: string },
    signal?: AbortSignal,
  ) =>
    request<LocalSearchResponse>('/api/search/local', { method: 'POST', body: JSON.stringify(payload), signal }),
  details: (sourceId: string, bookUrl: string, signal?: AbortSignal) => request<BookDetails>('/api/books/details', { method: 'POST', body: JSON.stringify({ sourceId, bookUrl }), signal }),
  chapters: async (
    sourceId: string,
    bookUrl: string,
    signal?: AbortSignal,
    options?: { forceRefresh?: boolean },
  ): Promise<Chapter[]> => {
    const body = options?.forceRefresh
      ? { sourceId, bookUrl, forceRefresh: true }
      : { sourceId, bookUrl }
    const chapters = await request<Chapter[]>('/api/books/chapters', {
      method: 'POST',
      body: JSON.stringify(body),
      signal,
    })
    if (signal?.aborted) {
      const abortErr = new Error('The operation was aborted.')
      abortErr.name = 'AbortError'
      throw abortErr
    }
    const first = chapters[0]
    if (first && (first.contentVersion !== undefined || first.tocRevision)) {
      const normUrl = normalizeBookVersionUrl(bookUrl)
      const tocVer: ChapterVersionMeta = { contentVersion: first.contentVersion, tocRevision: first.tocRevision }
      const reg = setActiveBookVersion(sourceId, normUrl, tocVer, { allowSameContentRevisionSwitch: true })
      if (!reg.rejectedRegression && reg.switched && reg.state) {
        await invalidateOfflineBookIfVersionChanged(sourceId, normUrl, tocVer, reg.state.seq).catch(() => 0)
      }
    }
    return chapters
  },
  /**
   * 漫画章节图片清单（方案 E · P1）。
   * 返回**服务端 key + 状态 + 宽高**；图片本身走 `imageUrl(key)`。
   * `chapterIndex` 供服务端滑窗 GC 计算阅读锚点。
   */
  mangaManifest: (sourceId: string, chapterUrl: string, bookUrl?: string, chapterIndex = 0, signal?: AbortSignal) =>
    request<MangaChapterManifest>('/api/books/images/manifest', { method: 'POST', body: JSON.stringify({ sourceId, chapterUrl, bookUrl, chapterIndex }), signal }),
  /** 服务端图片直出地址（同源、ETag + immutable，可被 Service Worker 长期缓存）。 */
  imageUrl: (key: string) => `/api/images/${key}`,
  /** 服务端图片缓存统计（与前端 CacheStorage 的统计**分开显示**）。 */
  imageCacheStats: () => request<MangaCacheStats>('/api/books/images/cache/stats'),

  // -------------------------------------------------------------------------
  // 有声书（方案 G2）
  // -------------------------------------------------------------------------

  /**
   * 有声书章节音频清单。
   *
   * 与漫画清单同一契约形状：返回**服务端 key + 状态 + 分段序号**，音频本身走 `audioUrl(key)`。
   * 一章多分段 ⇒ 前端按 `segmentIndex` 顺序串播（服务端不拼流、不转码）。
   */
  audioManifest: (sourceId: string, chapterUrl: string, bookUrl?: string, chapterIndex = 0, signal?: AbortSignal) =>
    request<AudioChapterManifest>('/api/books/audio', { method: 'POST', body: JSON.stringify({ sourceId, chapterUrl, bookUrl, chapterIndex }), signal }),
  /** 服务端音频直出地址（同源、Range + ETag + immutable ⇒ 可 seek、可离线）。 */
  audioUrl: (key: string) => `/api/audio/${key}`,
  /**
   * 把前端 `loadedmetadata` 得到的时长回传给服务端。
   *
   * 服务端**不引音频解析库**（Non-Goal）：时长只用于统计与 GC 的"听完"判据，
   * 拿不到就保持 0，绝不能因此影响播放 ⇒ 调用方一律 fire-and-forget。
   */
  audioDuration: (key: string, durationMs: number, positionMs = 0) =>
    request<void>('/api/audio/duration', { method: 'POST', body: JSON.stringify({ key, durationMs, positionMs }) }),
  audioCacheStats: () => request<AudioCacheStats>('/api/audio/cache/stats'),
  /**
   * 批量缓存（G5）。`ahead` = 从 `fromChapterIndex` 起再往后多少章（0 = 只这一章）。
   * 202 表示"已受理"，`queued=false` **不是错误**（开关关了/目录没缓存/区间为空）。
   */
  audioPrefetch: (sourceId: string, bookUrl: string, fromChapterIndex: number, ahead = 0, pin = false) =>
    request<AudioPrefetchResponse>('/api/books/audio/cache', {
      method: 'POST',
      body: JSON.stringify({ sourceId, bookUrl, fromChapterIndex, ahead, pin }),
    }),
  audioPrefetchStatus: () => request<AudioPrefetchStatus[]>('/api/books/audio/prefetch'),
  /**
   * **只取消、不删缓存**（目录底栏的「取消缓存」按钮）。
   *
   * 刻意不复用 `clearAudioCache`：那条 DELETE 会把已下好的音频分段与清单一起清掉，
   * 用户点「取消」只是想停手，不是想把攒下的缓存扔了。
   */
  cancelAudioPrefetch: (sourceId: string, bookUrl: string) =>
    request<void>('/api/books/audio/prefetch/cancel', {
      method: 'POST',
      body: JSON.stringify({ sourceId, bookUrl }),
    }),
  /** 「整本离线」免死金牌开关（GC 永不自动淘汰）。 */
  pinAudioBook: (sourceId: string, bookUrl: string, pinned: boolean) =>
    request<{ pinned: boolean }>(
      `/api/audio/cache/pin?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}&pinned=${pinned}`,
      { method: 'PUT' },
    ),
  clearAudioCache: (sourceId?: string, bookUrl?: string, key?: string) =>
    request<void>(
      key
        ? `/api/audio/cache?key=${encodeURIComponent(key)}`
        : sourceId && bookUrl
          ? `/api/audio/cache?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`
          : '/api/audio/cache?all=true',
      { method: 'DELETE' },
    ),
  /**
   * 后台预取（方案 E · P2 环节 E8）。
   *
   * `ahead` 是从 `fromChapterIndex` 起**再往后多少章**（0 = 只这一章）。
   * 服务端返回 202 表示"已受理"，`queued=false` **不是错误**（开关关了/目录没缓存/区间为空），
   * 因此调用方一律 fire-and-forget + 静默：预取失败绝不能影响阅读。
   */
  mangaPrefetch: (sourceId: string, bookUrl: string, fromChapterIndex: number, ahead = 0, pin = false) =>
    request<MangaPrefetchResponse>('/api/books/images/prefetch', {
      method: 'POST',
      body: JSON.stringify({ sourceId, bookUrl, fromChapterIndex, ahead, pin }),
    }),
  /** 当前正在跑的预取（同一本书同时只有一条）。 */
  mangaPrefetchStatus: () => request<MangaPrefetchStatus[]>('/api/books/images/prefetch'),
  /**
   * **只取消、不删缓存**（目录底栏的「取消缓存」按钮）。
   *
   * 刻意不复用 `clearImageCache`：那条 DELETE 会把已下好的图片与清单一起清掉，
   * 用户点「取消」只是想停手，不是想把攒下的缓存扔了。
   */
  cancelMangaPrefetch: (sourceId: string, bookUrl: string) =>
    request<void>('/api/books/images/prefetch/cancel', {
      method: 'POST',
      body: JSON.stringify({ sourceId, bookUrl }),
    }),
  /** 「整本离线」免死金牌开关（GC 永不自动淘汰）。 */
  pinMangaBook: (sourceId: string, bookUrl: string, pinned: boolean) =>
    request<{ pinned: boolean }>(
      `/api/books/images/cache/pin?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}&pinned=${pinned}`,
      { method: 'PUT' },
    ),
  clearImageCache: (sourceId?: string, bookUrl?: string) =>
    request<void>(
      sourceId && bookUrl
        ? `/api/books/images/cache?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`
        : '/api/books/images/cache?all=true',
      { method: 'DELETE' },
    ),
  content: async (
    sourceId: string,
    chapterUrl: string,
    bookUrl?: string,
    signal?: AbortSignal,
    version?: ChapterVersionMeta,
    expectedSeq?: number,
  ): Promise<ChapterContentResponse> => {
    if (signal?.aborted) {
      const abortErr = new Error('The operation was aborted.')
      abortErr.name = 'AbortError'
      throw abortErr
    }
    const normBookUrl = bookUrl ? normalizeBookVersionUrl(bookUrl) : undefined
    const hasCallerVer = Boolean(version && (version.contentVersion !== undefined || Boolean(version.tocRevision)))
    let requestSeq = expectedSeq

    if (normBookUrl && hasCallerVer) {
      const existing = getActiveBookVersion(sourceId, normBookUrl)
      if (!existing) {
        const reg = setActiveBookVersion(sourceId, normBookUrl, version, { allowSameContentRevisionSwitch: false })
        if (requestSeq === undefined) requestSeq = reg.state?.seq
      } else if (
        existing.contentVersion !== undefined &&
        version!.contentVersion !== undefined &&
        version!.contentVersion > existing.contentVersion
      ) {
        const reg = setActiveBookVersion(sourceId, normBookUrl, version, { allowSameContentRevisionSwitch: false })
        if (requestSeq === undefined) requestSeq = reg.state?.seq
      } else if (requestSeq === undefined) {
        requestSeq = chapterVersionsEqual(existing, version) ? existing.seq : -1
      }
    } else if (normBookUrl && requestSeq === undefined) {
      requestSeq = getActiveBookVersion(sourceId, normBookUrl)?.seq
    }

    try {
      const res = await request<ChapterContentResponse>('/api/books/content', {
        method: 'POST',
        body: JSON.stringify({ sourceId, chapterUrl, bookUrl }),
        signal,
      })
      if (signal?.aborted) {
        const abortErr = new Error('The operation was aborted.')
        abortErr.name = 'AbortError'
        throw abortErr
      }
      const responseHasVer = res?.contentVersion !== undefined || Boolean(res?.tocRevision)
      const effectiveVersion: ChapterVersionMeta | undefined = responseHasVer
        ? {
            contentVersion: res?.contentVersion,
            tocRevision: res?.tocRevision,
          }
        : hasCallerVer
          ? { contentVersion: version?.contentVersion, tocRevision: version?.tocRevision }
          : undefined

      if (normBookUrl && effectiveVersion) {
        let activeNow = getActiveBookVersion(sourceId, normBookUrl)
        if (!activeNow && !hasCallerVer) {
          const reg = setActiveBookVersion(sourceId, normBookUrl, effectiveVersion, { allowSameContentRevisionSwitch: false })
          activeNow = reg.state
          if (requestSeq === undefined) requestSeq = activeNow?.seq
        }

        const seqChanged = Boolean(activeNow && requestSeq !== undefined && activeNow.seq !== requestSeq)
        const activeMismatch = Boolean(activeNow && !chapterVersionsEqual(activeNow, effectiveVersion))
        const callerMismatch = Boolean(hasCallerVer && !chapterVersionsEqual(version, effectiveVersion))

        if (seqChanged || activeMismatch || callerMismatch) {
          // 晚到旧响应或服务端已换版：绝不改写当前有效版本，绝不清库，绝不写错版本离线缓存
          const isOlder = Boolean(
            seqChanged ||
              (activeNow?.contentVersion !== undefined &&
                effectiveVersion.contentVersion !== undefined &&
                effectiveVersion.contentVersion < activeNow.contentVersion),
          )
          return {
            ...res,
            contentVersion: effectiveVersion.contentVersion,
            tocRevision: effectiveVersion.tocRevision,
            fromOfflineCache: false,
            versionMismatch: true,
            staleVersion: isOlder,
            versionSeq: activeNow?.seq,
          }
        }

        if (res?.content && activeNow) {
          // 同版本已清理过时直接跳过游标扫描（O(1)），版本刚切换时按序号校验做一次性清理
          await invalidateOfflineBookIfVersionChanged(sourceId, normBookUrl, effectiveVersion, activeNow.seq).catch(() => 0)
          if (!signal?.aborted && isBookVersionCurrent(sourceId, normBookUrl, effectiveVersion, activeNow.seq)) {
            await putOfflineChapter(sourceId, normBookUrl, chapterUrl, res.title || null, res.content, effectiveVersion, activeNow.seq).catch(() => false)
          }
        }
        return {
          ...res,
          contentVersion: effectiveVersion.contentVersion,
          tocRevision: effectiveVersion.tocRevision,
          fromOfflineCache: false,
          versionMismatch: false,
          staleVersion: false,
          versionSeq: activeNow?.seq,
        }
      }

      if (res?.content && normBookUrl && !signal?.aborted) {
        await putOfflineChapter(sourceId, normBookUrl, chapterUrl, res.title || null, res.content, effectiveVersion).catch(() => false)
      }
      return {
        ...res,
        contentVersion: effectiveVersion?.contentVersion,
        tocRevision: effectiveVersion?.tocRevision,
        fromOfflineCache: false,
        versionMismatch: false,
        staleVersion: false,
      }
    } catch (err) {
      // 主动取消或明确服务端 HTTP 错误绝不静默回退到旧缓存
      if (signal?.aborted || !isOfflineNetworkError(err)) {
        throw err
      }
      if (normBookUrl) {
        const offline = await getOfflineChapter(sourceId, normBookUrl, chapterUrl, version).catch(() => null)
        if (offline && offline.content) {
          return {
            title: offline.title ?? undefined,
            content: offline.content,
            contentVersion: offline.contentVersion,
            tocRevision: offline.tocRevision,
            fromOfflineCache: true,
          }
        }
      }
      throw err
    }
  },
  resolveVideo: (payload: VideoResolveRequest, signal?: AbortSignal) =>
    request<VideoResolveResponse>('/api/books/video', { method: 'POST', body: JSON.stringify(payload), signal }),
  videoHistory: (sourceId: string, bookUrl: string, signal?: AbortSignal) =>
    request<VideoWatchHistoryResponse>(
      `/api/video/history?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`,
      { signal },
    ),
  videoProxySettings: () => request<VideoProxySettings>('/api/video/proxy-settings'),
  saveVideoProxySettings: (settings: VideoProxySettings) =>
    request<VideoProxySettings>('/api/video/proxy-settings', { method: 'PUT', body: JSON.stringify(settings) }),
  videoDiagnostics: () => request<VideoDiagnosticsResponse>('/api/video/diagnostics'),
  deleteProgress: (sourceId: string, bookUrl: string) =>
    request<void>(`/api/reading-progress?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`, { method: 'DELETE' }),
  /**
   * 仅发送一次的底层进度 PUT：
   * 接收完整不可变条目，不入队、不改写 updatedAt、不递归触发刷新、失败必抛出异常。
   */
  putReadingProgressRaw: async (
    item: Omit<OfflineProgressItem, 'opId' | 'accountScope' | 'retryCount' | 'conflictPaused'>,
    options?: { keepalive?: boolean },
  ): Promise<ReadingProgress> => {
    return request<ReadingProgress>('/api/reading-progress', {
      method: 'PUT',
      body: JSON.stringify(serializeReadingProgressPayload(item)),
      keepalive: Boolean(options?.keepalive),
    })
  },
  saveVideoProgress: async (
    payload: {
      sourceId: string
      bookUrl: string
      chapterUrl: string
      chapterIndex: number
      scrollPosition: number
      positionMs: number
      durationMs?: number | null
      chapterTitle?: string
      bookKind?: string
      episodeId?: string
      completed?: boolean
      baseRevision?: number | null
      resetRevision?: number | null
      forceOverwrite?: boolean
      updatedAt: number
    },
    options?: { keepalive?: boolean },
  ) => {
    const accountScope = currentAccountScope ?? undefined
    const key = progressSerializationKey(payload.sourceId, payload.bookUrl, accountScope)
    return runSerializedProgressOp(key, async () => {
      const stored = enqueueOfflineProgress({
        accountScope,
        sourceId: payload.sourceId,
        bookUrl: payload.bookUrl,
        chapterUrl: payload.chapterUrl,
        chapterIndex: payload.chapterIndex,
        scrollPosition: payload.scrollPosition,
        positionMs: payload.positionMs,
        durationMs: payload.durationMs,
        chapterTitle: payload.chapterTitle,
        bookKind: payload.bookKind ?? 'video',
        episodeId: payload.episodeId,
        completed: payload.completed,
        baseRevision: payload.baseRevision,
        resetRevision: payload.resetRevision,
        forceOverwrite: payload.forceOverwrite,
        updatedAt: payload.updatedAt,
      })
      try {
        const res = await api.putReadingProgressRaw(stored, options)
        removeOfflineProgress(payload.sourceId, payload.bookUrl, {
          expectedOpId: stored.opId,
          accountScope: stored.accountScope,
        })
        return res
      } catch (err) {
        const status = err instanceof ApiHttpError ? err.status : undefined
        if (status === 409) {
          // 冲突交由上层处理，不再由离线队列循环重放
          updateOfflineProgressItem(payload.sourceId, payload.bookUrl, stored.opId!, { conflictPaused: true })
        } else if (status === 400 || status === 404 || status === 422) {
          removeOfflineProgress(payload.sourceId, payload.bookUrl, {
            expectedOpId: stored.opId,
            accountScope: stored.accountScope,
          })
        }
        throw err
      }
    })
  },
  progress: (sourceId: string, bookUrl: string, signal?: AbortSignal) => request<ReadingProgress | undefined>(`/api/reading-progress?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`, { signal }),
  saveProgress: async (
    sourceId: string,
    bookUrl: string,
    chapterUrl: string,
    chapterIndex: number,
    scrollPosition: number,
    chapterTitle?: string,
    positionMs?: number,
    bookKind?: string,
    episodeId?: string | null,
    completed?: boolean | null,
  ) => {
    const accountScope = currentAccountScope ?? undefined
    const progressItem: OfflineProgressItem = {
      accountScope,
      sourceId,
      bookUrl,
      chapterUrl,
      chapterIndex,
      scrollPosition,
      chapterTitle,
      positionMs,
      bookKind,
      episodeId,
      completed,
      updatedAt: Date.now(),
    }
    const queueKey = progressSerializationKey(sourceId, bookUrl, accountScope)
    return runSerializedProgressOp(queueKey, async () => {
      const stored = enqueueOfflineProgress(progressItem)
      try {
        // chapterTitle 一并提交，服务端写 bookProgress 进度文件时直接用，免去回查目录缓存；
        // positionMs 只在有声书/视频里带（服务端 `position_ms`）；
        // bookKind 用于区分小说/听书/漫画/视频，避免同名作品互相覆盖；
        // updatedAt 一并提交，服务端可据此拦截清空阅读记录前的离线旧进度补传
        const res = await api.putReadingProgressRaw(stored)
        removeOfflineProgress(sourceId, bookUrl, {
          expectedOpId: stored.opId,
          accountScope: stored.accountScope,
        })
        void flushUnifiedOfflineProgress()
        return res
      } catch {
        return {
          sourceId,
          bookUrl,
          chapterUrl,
          chapterIndex,
          scrollPosition,
          chapterTitle,
          positionMs,
          bookKind,
          episodeId,
          completed,
          updatedAt: progressItem.updatedAt,
        }
      }
    })
  },
  /** 某本书的书签（书签按「书名 + 作者」关联，换源后仍能看到）。 */
  bookmarks: (bookName: string, bookAuthor?: string | null) =>
    request<{ items: BookmarkRecord[] }>(
      `/api/bookmarks?bookName=${encodeURIComponent(bookName)}${bookAuthor ? `&bookAuthor=${encodeURIComponent(bookAuthor)}` : ''}`,
    ),
  /** 新增书签：同一位置重复添加只原地更新（服务端唯一键去重）。 */
  saveBookmark: (payload: BookmarkSaveRequest) =>
    request<BookmarkRecord>('/api/bookmarks', { method: 'POST', body: JSON.stringify(payload) }),
  /** 编辑书签（只改原文摘要与备注，位置不动）。 */
  updateBookmark: (id: number, payload: { bookText?: string | null; content?: string | null }) =>
    request<BookmarkRecord>(`/api/bookmarks/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
  deleteBookmark: (id: number) => request<void>(`/api/bookmarks/${id}`, { method: 'DELETE' }),
  /** 「书签」页左栏：所有有书签的书（不要求书在书架上）。 */
  bookmarkOverview: () => request<{ items: BookmarkBook[] }>('/api/bookmarks/overview'),
  /** 批量删除书签：按 id 删单条、按书删整本，返回真实删除行数。 */
  deleteBookmarksBatch: (payload: { ids?: number[]; books?: Array<{ bookName: string; bookAuthor?: string | null }> }) =>
    request<{ deleted: number }>('/api/bookmarks/delete-batch', { method: 'POST', body: JSON.stringify(payload) }),
  /** 批量请求封面（书签页「请求封面」）：`force` 时连"已标记放弃"的也再试一次。 */
  refreshBookCovers: (payload: { books?: Array<{ bookName: string; bookAuthor?: string | null }>; force?: boolean }) =>
    request<BookCoverRefreshResult>('/api/covers/refresh', { method: 'POST', body: JSON.stringify(payload) }),
  /** 把上传的图片 / 书源候选封面挂到某本书上（`remove` 表示移除）。 */
  attachBookCover: (payload: {
    bookName: string
    bookAuthor?: string | null
    coverKey?: string | null
    coverUrl?: string | null
    sourceId?: string | null
    remove?: boolean
  }) => request<BookCoverState>('/api/covers/book', { method: 'PUT', body: JSON.stringify(payload) }),
  /** 手动设置封面用：书源搜出来的候选封面（只列不写）。 */
  bookCoverCandidates: (bookName: string, bookAuthor?: string | null, byAuthor = false) =>
    request<{ items: BookCoverCandidate[] }>(
      `/api/covers/candidates?bookName=${encodeURIComponent(bookName)}${bookAuthor ? `&bookAuthor=${encodeURIComponent(bookAuthor)}` : ''}${byAuthor ? '&byAuthor=true' : ''}`,
    ),
  bookshelf: async () => {
    try {
      const list = await request<BookshelfItem[]>('/api/bookshelf')
      saveShelfSnapshot(list)
      return list
    } catch (err) {
      const snapshot = getShelfSnapshot()
      if (snapshot && snapshot.length > 0) {
        return snapshot as BookshelfItem[]
      }
      throw err
    }
  },
  addToBookshelf: (book: BookshelfWrite) => request<BookshelfItem>('/api/bookshelf', { method: 'POST', body: JSON.stringify(book) }),
  removeFromBookshelf: (sourceId: string, bookUrl: string) => request<void>(`/api/bookshelf?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`, { method: 'DELETE' }),
  cacheBookshelfBook: (sourceId: string, bookUrl: string) => request<{ status: string }>('/api/bookshelf/cache', { method: 'POST', body: JSON.stringify({ sourceId, bookUrl }) }),
  cacheBookshelfRange: (data: { sourceId: string; bookUrl: string; startIndex?: number; endIndex?: number; count?: number }) =>
    request<{ status: string }>('/api/bookshelf/cache', { method: 'POST', body: JSON.stringify(data) }),
  getCachedChapters: (sourceId: string, bookUrl: string) =>
    request<{ sourceId: string; bookUrl: string; cachedChapterUrls: string[]; cachedCount: number; totalChapters: number }>(
      `/api/bookshelf/cached-chapters?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`
    ),
  clearBookCacheData: (sourceId: string, bookUrl: string) =>
    request<void>(`/api/bookshelf/cache?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}&clearData=true`, { method: 'DELETE' }),
  cancelBookCache: (sourceId: string, bookUrl: string) => request<void>(`/api/bookshelf/cache?sourceId=${encodeURIComponent(sourceId)}&bookUrl=${encodeURIComponent(bookUrl)}`, { method: 'DELETE' }),
  setBookshelfCompleted: (sourceId: string, bookUrl: string, completed: boolean) => request<BookshelfItem>('/api/bookshelf/status', { method: 'PUT', body: JSON.stringify({ sourceId, bookUrl, completed }) }),
  recleanBookCache: (sourceId: string, bookUrl: string) =>
    request<BookRecleanResponse>('/api/bookshelf/reclean', { method: 'POST', body: JSON.stringify({ sourceId, bookUrl }) }),
  batchRecleanBookCache: (books: { sourceId: string; bookUrl: string }[]) =>
    request<BatchBookRecleanResponse>('/api/bookshelf/batch-reclean', { method: 'POST', body: JSON.stringify({ books }) }),
  /**
   * 用「存量原始文件」重新解析本地书，覆盖目录与正文缓存。
   *
   * 专治「解析器缺陷修复之前导入的本地书」：正文早就在导入时落库，解析器修好也不会自动变好。
   * 原始文件仍在 `local_books` 目录，因此无需重新上传；`local://<bookId>` 不变，进度与书签延续。
   * 不传参数则处理全部本地书。
   */
  reparseLocalBooks: (filter?: { sourceId?: string; bookUrl?: string }) =>
    request<LocalReparseResponse>('/api/bookshelf/reparse-local', { method: 'POST', body: JSON.stringify(filter ?? {}) }),
  // customVariable：书籍变量里的 `custom` 键（Legado 的 `putCustomVariable`）。
  // 省略 = 不动已有变量；传字符串 = 写入。有声书用它切换朗读者/音色。
  updateBookshelfInfo: (data: { sourceId: string; bookUrl: string; name: string; author?: string; coverUrl?: string; coverKey?: string; groupName?: string; alternateSources?: SearchResult[]; customVariable?: string; bookKind?: string }) => request<BookshelfItem>('/api/bookshelf/info', { method: 'PUT', body: JSON.stringify(data) }),
  switchBookshelfSource: (value: BookshelfSourceSwitch) => request<BookshelfItem>('/api/bookshelf/switch-source', { method: 'POST', body: JSON.stringify(value) }),
  importLocalBooks: async (files: File[]): Promise<LocalBookImportResponse> => {
    const formData = new FormData()
    for (const file of files) {
      formData.append('file', file, file.name)
    }
    const headers = new Headers()
    if (csrfToken) headers.set('X-CSRF-Token', csrfToken)
    const response = await fetch('/api/bookshelf/import-local', {
      method: 'POST',
      headers,
      credentials: 'same-origin',
      body: formData,
    })
    if (!response.ok) {
      const err = await response.json().catch(() => ({ message: response.statusText })) as { message?: string }
      throw new Error(err.message ?? i18n.t('shelf.importLocalBooksFailed', '本地书籍上传失败'))
    }
    return response.json() as Promise<LocalBookImportResponse>
  },
  bookGroups: () => request<BookGroup[]>('/api/bookshelf/groups'),
  createBookGroup: (name: string) => request<BookGroup>('/api/bookshelf/groups', { method: 'POST', body: JSON.stringify({ name }) }),
  renameBookGroup: (oldName: string, newName: string) => request<BookGroup>('/api/bookshelf/groups/rename', { method: 'PUT', body: JSON.stringify({ oldName, newName }) }),
  reorderBookGroups: (groupNames: string[]) => request<BookGroup[]>('/api/bookshelf/groups/order', { method: 'PUT', body: JSON.stringify({ groupNames }) }),
  updateBookGroupPrivacy: (name: string, isPrivate: boolean) => request<BookGroup>('/api/bookshelf/groups/privacy', { method: 'PUT', body: JSON.stringify({ name, isPrivate }) }),
  deleteBookGroup: (name: string) => request<void>(`/api/bookshelf/groups?name=${encodeURIComponent(name)}`, { method: 'DELETE' }),
  updateBookGroup: (sourceId: string, bookUrl: string, groupName?: string | null) => request<BookshelfItem>('/api/bookshelf/group', { method: 'PUT', body: JSON.stringify({ sourceId, bookUrl, groupName }) }),
  batchBookshelf: (data: BookshelfBatchRequest) => request<{ affected: number }>('/api/bookshelf/batch', { method: 'POST', body: JSON.stringify(data) }),
  cover: (key: string) => `/api/covers/${encodeURIComponent(key)}`,
  uploadCover: async (file: File): Promise<CoverUploadResponse> => {
    const formData = new FormData()
    formData.append('file', file, file.name)
    const headers = new Headers()
    if (csrfToken) headers.set('X-CSRF-Token', csrfToken)
    const response = await fetch('/api/covers/upload', {
      method: 'POST',
      headers,
      credentials: 'same-origin',
      body: formData,
    })
    if (!response.ok) {
      const err = await response.json().catch(() => ({ message: response.statusText })) as { message?: string }
      throw new Error(err.message ?? i18n.t('shelf.uploadCoverFailed', '上传封面失败'))
    }
    return response.json() as Promise<CoverUploadResponse>
  },
  progressSyncSettings: () => request<ProgressSyncSettings>('/api/progress-sync/settings'),
  saveProgressSyncSettings: (directoryName: string) =>
    request<ProgressSyncSettings>('/api/progress-sync/settings', { method: 'PUT', body: JSON.stringify({ directoryName }) }),
  mergeProgress: (data: { sourceId: string; bookUrl: string; chapters: Chapter[]; bookKind?: string }) =>
    request<ProgressMergeResponse>('/api/progress-sync/merge', { method: 'POST', body: JSON.stringify(data) }),
  webDavInfo: (path = '') => request<WebDavInfo>(`/api/webdav/info${path ? `?path=${encodeURIComponent(path)}` : ''}`),
  webDavUpload: (path: string, file: File) => webDavWrite(path, { method: 'PUT', body: file }),
  webDavCreateFolder: (path: string) => webDavWrite(path, { method: 'MKCOL' }),
  webDavDelete: (path: string) => webDavWrite(path, { method: 'DELETE' }),
  webDavImport: (path: string) => request<BackupImportSummary>('/api/webdav/import', { method: 'POST', body: JSON.stringify({ path }) }),
  /** 备份导出设置（导出路径 + 设备名后缀 + 两个自动导出开关）。 */
  backupExportSettings: () => request<BackupExportSettings>('/api/webdav/export/settings'),
  /**
   * 保存备份导出设置 —— **局部更新**：只提交传进来的字段。
   *
   * 页面上「导出路径」「设备名后缀」各有独立保存按钮，勾选类开关是勾了就存，
   * 因此必须支持「改哪个存哪个」，否则点一下开关会把用户还没保存的输入一起写进去。
   */
  saveBackupExportSettings: (patch: Partial<BackupExportSettings>) =>
    request<BackupExportSettings>('/api/webdav/export/settings', { method: 'PUT', body: JSON.stringify(patch) }),
  /** 按 Legado 格式导出备份（书源及分组 + 书架及分组 + 阅读进度），写入 WebDAV 存储区。 */
  backupExport: () => request<BackupExportResult>('/api/webdav/export', { method: 'POST' }),
  /** 自动缓存设置（小说 / 漫画 / 有声三组，各自独立）。 */
  autoCacheSettings: () => request<AutoCacheSettings>('/api/auto-cache/settings'),
  /**
   * 保存自动缓存设置 —— **局部更新**：只提交传进来的字段。
   *
   * 勾选类开关（启用 / 忽略内存大小限制）是勾了就存，间隔与每轮本数是组内保存按钮，
   * 因此必须「改哪个存哪个」，否则点一下开关会把用户还没保存的输入一起写进去。
   */
  saveAutoCacheSettings: (patch: Partial<AutoCacheSettings>) =>
    request<AutoCacheSettings>('/api/auto-cache/settings', { method: 'PUT', body: JSON.stringify(patch) }),
  /** 手动跑一轮自动缓存（间隔忽略，但仍尊重各组的启用开关）。 */
  runAutoCacheNow: () => request<AutoCacheRunResult>('/api/auto-cache/run-now', { method: 'POST' }),
  /**
   * 自动导出：关闭网页 / 关闭书籍时由前端上报，服务端按开关决定是否真的写盘。
   *
   * `keepalive: true` 是关键 —— 页面正在卸载时普通 fetch 会被浏览器直接掐断，
   * 只有 keepalive 请求才会在卸载后继续送达。
   */
  autoExportBackup: (trigger: BackupAutoExportTrigger) =>
    request<BackupAutoExportResult>(`/api/webdav/export/auto?trigger=${trigger}`, { method: 'POST', keepalive: true }),
  /**
   * 从 WebDAV 存储区导入一本本地书籍（TXT / EPUB）。
   *
   * 与 [importLocalBooks]（HTTP 上传）走**同一套服务端逻辑**，
   * 区别只是字节来自数据目录的 `webdav` 文件夹而不是浏览器上传。
   */
  importWebDavBook: (path: string) => request<LocalBookImportResponse>('/api/bookshelf/import-webdav', { method: 'POST', body: JSON.stringify({ path }) }),
  getReplaceRules: (params?: { q?: string; group?: string; scope?: string }) => {
    const sp = new URLSearchParams()
    if (params?.q) sp.set('q', params.q)
    if (params?.group) sp.set('group', params.group)
    if (params?.scope) sp.set('scope', params.scope)
    const qs = sp.toString()
    return request<ReplaceRule[]>(`/api/replace-rules${qs ? `?${qs}` : ''}`)
  },
  getReplaceRule: (id: string) => request<ReplaceRule>(`/api/replace-rules/${encodeURIComponent(id)}`),
  createReplaceRule: (rule: Partial<ReplaceRule>) => request<ReplaceRule>('/api/replace-rules', { method: 'POST', body: JSON.stringify(rule) }),
  updateReplaceRule: (id: string, rule: Partial<ReplaceRule>) => request<ReplaceRule>(`/api/replace-rules/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(rule) }),
  deleteReplaceRule: (id: string) => request<void>(`/api/replace-rules/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  deleteReplaceRulesBatch: (ids: string[]) => request<{ deleted: number }>('/api/replace-rules/delete-batch', { method: 'POST', body: JSON.stringify(ids) }),
  toggleReplaceRules: (ids: string[], enabled: boolean) => request<{ updated: number }>('/api/replace-rules/toggle', { method: 'POST', body: JSON.stringify({ ids, enabled }) }),
  batchReplaceRules: (data: BatchReplaceRuleRequest) => request<BatchReplaceRuleResponse>('/api/replace-rules/batch', { method: 'POST', body: JSON.stringify(data) }),
  replaceRuleGroups: () => request<ReplaceRuleGroupSummary[]>('/api/replace-rule-groups'),
  renameReplaceRuleGroup: (from: string, to: string) => request<{ ok: boolean; affected: number; message: string }>('/api/replace-rule-groups/rename', { method: 'PUT', body: JSON.stringify({ from, to }) }),
  clearReplaceRuleGroup: (name: string) => request<{ ok: boolean; affected: number; message: string }>(`/api/replace-rule-groups?name=${encodeURIComponent(name)}`, { method: 'DELETE' }),
  importReplaceRulesText: (text: string) => request<ReplaceRuleImportResponse>('/api/replace-rules/import', { method: 'POST', body: text }),
  importReplaceRulesUrl: (url: string) => request<ReplaceRuleImportResponse>('/api/replace-rules/import', { method: 'POST', body: JSON.stringify({ url }) }),
  previewReplaceRule: (req: ReplaceRulePreviewRequest) => request<ReplaceRulePreviewResponse>('/api/replace-rules/preview', { method: 'POST', body: JSON.stringify(req) }),
  getTtsVoices: () => request<TtsVoice[]>('/api/tts/voices'),
  createTtsSession: (signal?: AbortSignal) => request<TtsSessionInfo>('/api/tts/session', { method: 'POST', body: '{}', signal }),
  appendTtsSessionChunk: (sessionId: string, chunk: TtsSessionChunkRequest) => request<{ accepted: boolean }>(`/api/tts/session/${encodeURIComponent(sessionId)}/chunks`, { method: 'POST', body: JSON.stringify(chunk) }),
  controlTtsSession: (sessionId: string, action: 'pause' | 'resume' | 'stop') => request<{ accepted: boolean }>(`/api/tts/session/${encodeURIComponent(sessionId)}/control`, { method: 'POST', body: JSON.stringify({ action }) }),
  deleteTtsSession: (sessionId: string) => request<void>(`/api/tts/session/${encodeURIComponent(sessionId)}`, { method: 'DELETE' }),
  fetchTtsAudioBlob: async (req: TtsSpeakRequest): Promise<Blob> => {
    const headers = new Headers({ 'Content-Type': 'application/json' })
    if (csrfToken) headers.set('X-CSRF-Token', csrfToken)
    headers.set('Accept-Language', getCurrentLocale())
    const response = await fetch('/api/tts/speak', {
      method: 'POST',
      headers,
      credentials: 'same-origin',
      body: JSON.stringify(req),
    })
    if (!response.ok) {
      const err = await response.json().catch(() => ({ message: response.statusText })) as { message?: string }
      throw new Error(err.message ?? i18n.t('tts.synthFailed', '语音合成失败'))
    }
    return response.blob()
  },
  getHttpTtsList: (query?: string) => request<HttpTts[]>(query ? `/api/http-tts?query=${encodeURIComponent(query)}` : '/api/http-tts'),
  getHttpTts: (id: number) => request<HttpTts>(`/api/http-tts/${encodeURIComponent(id)}`),
  saveHttpTts: (tts: HttpTts) => request<HttpTts>('/api/http-tts', { method: 'POST', body: JSON.stringify(tts) }),
  deleteHttpTts: (id: number) => request<void>(`/api/http-tts/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  importHttpTts: (list: HttpTts[]) => request<{ total: number; imported: number; failed: number }>('/api/http-tts/import', { method: 'POST', body: JSON.stringify(list) }),
  testHttpTts: async (req: { tts: HttpTts; text?: string; speed?: number; voice?: string }): Promise<Blob> => {
    const headers = new Headers({ 'Content-Type': 'application/json' })
    if (csrfToken) headers.set('X-CSRF-Token', csrfToken)
    headers.set('Accept-Language', getCurrentLocale())
    const response = await fetch('/api/http-tts/test', {
      method: 'POST',
      headers,
      credentials: 'same-origin',
      body: JSON.stringify(req),
    })
    if (!response.ok) {
      const err = await response.json().catch(() => ({ message: response.statusText })) as { message?: string }
      throw new Error(err.message ?? i18n.t('tts.synthFailed', '语音合成失败'))
    }
    return response.blob()
  },
  getLocale: () => request<{ locale: string | null }>('/api/settings/locale'),
  setLocale: (locale: string) => request<{ locale: string | null }>('/api/settings/locale', {
    method: 'PUT',
    body: JSON.stringify({ locale }),
  }),
  exploreSources: () => request<ExploreSourceItem[]>('/api/explore/sources'),
  exploreCategories: (sourceId: string) => request<ExploreCategory[]>(`/api/explore/categories?sourceId=${encodeURIComponent(sourceId)}`),
  exploreBooks: (sourceId: string, url: string, page: number = 1) =>
    request<SearchResult[]>(`/api/explore/books?sourceId=${encodeURIComponent(sourceId)}&url=${encodeURIComponent(url)}&page=${page}`),
}

/**
 * 流式搜索（WebSocket）。
 *
 * @param groups 书源分组列表（`UNGROUPED_SOURCE_GROUP` 表示未分组）；
 *   分组与 sourceIds 按并集搜索，重复书源由服务端去重。
 *   最后一个参数也接受旧版单个 group 字符串，便于已有换源流程平滑过渡。
 */
export function streamSearch(keyword: string, sourceIds: string[] | undefined, onEvent: (event: SearchStreamEvent) => void, onError: (message: string) => void, onClose: () => void, groups?: string[] | string): WebSocket {
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
  const socket = new WebSocket(`${protocol}//${location.host}/api/search/stream?csrf=${encodeURIComponent(csrfToken ?? '')}`)
  let reported = false
  socket.addEventListener('open', () => queueMicrotask(() => {
    if (socket.readyState === WebSocket.OPEN) {
       const payload = typeof groups === 'string'
         ? (groups ? { keyword, sourceIds, group: groups } : { keyword, sourceIds })
         : (groups?.length ? { keyword, sourceIds, groups } : { keyword, sourceIds })
       socket.send(JSON.stringify(payload))
    }
  }))
  socket.addEventListener('message', event => {
    try { onEvent(JSON.parse(event.data) as SearchStreamEvent) }
    catch { reported = true; onError(i18n.t('search.invalidFormat', '搜索响应格式无效')) }
  })
  socket.addEventListener('error', () => { if (!reported) { reported = true; onError(i18n.t('search.connectionInterrupted', '搜索连接中断，请重试')) } })
  socket.addEventListener('close', () => { if (!reported) onClose() })
  return socket
}
