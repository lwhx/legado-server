package io.legado.server

import kotlinx.serialization.Serializable

/**
 * 独立本地书库（Local Library）全部强类型 DTO。
 */

@Serializable
data class LocalLibrarySettings(
    val enabled: Boolean = true,
    val scanRootDir: String = "/books",
    val scanOnStartup: Boolean = true,
    val autoScanEnabled: Boolean = true,
    val autoScanIntervalMinutes: Int = 30,
    val recursiveScan: Boolean = true,
    val incrementalScan: Boolean = true,
    /** full | on_demand | hybrid */
    val parseMode: String = "hybrid",
    val parseConcurrency: Int = 3,
    val maxFileSizeMb: Int = 100,
    val fileStableWaitSeconds: Int = 60,
    val autoDeduplicate: Boolean = true,
    val autoCategorize: Boolean = true,
    val autoExtractCover: Boolean = true,
    val autoAddToShelf: Boolean = false,
    /** 强制开启，不允许修改或删除原始文件 */
    val keepOriginalFiles: Boolean = true,
    val maxRetries: Int = 3,
    val cacheQuotaGb: Double = 5.0,
    val minFreeDiskGb: Double = 10.0,
    val defaultPageSize: Int = 48,
    val customTocRegex: String = "",
)

@Serializable
data class LocalLibraryBookItem(
    val id: String,
    val bookUrl: String,
    val sourceId: String = LocalBookParser.LOC_BOOK_SOURCE_ID,
    val sourceType: String = "scan",
    val title: String,
    val author: String = "",
    val intro: String? = null,
    val category: String = "",
    val versionTag: String = "",
    val format: String = "txt",
    val coverUrl: String? = null,
    val fileSize: Long = 0L,
    val chapterCount: Int = 0,
    val wordCount: Long = 0L,
    val encoding: String = "",
    val manualEncoding: Boolean = false,
    val parseStatus: String = "pending",
    val parseError: String? = null,
    val retryCount: Int = 0,
    val isFavorite: Boolean = false,
    val inBookshelf: Boolean = false,
    val readStatus: String = "unread",
    val lastReadAt: Long = 0L,
    val lastChapterIndex: Int = 0,
    val lastChapterName: String = "",
    val readProgress: Double = 0.0,
    val manualEdited: Boolean = false,
    val hiddenDuplicate: Boolean = false,
    val primaryBookId: String? = null,
    val customTocRegex: String? = null,
    val fileMtime: Long = 0L,
    val contentHash: String? = null,
    val contentVersion: Int = 1,
    val relativePath: String = "",
    val addedAt: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
data class LocalLibraryFileInfo(
    val id: Long = 0L,
    val bookId: String,
    val relativePath: String,
    val fileName: String,
    val folderPath: String,
    val format: String,
    val fileSize: Long,
    val fileMtime: Long,
    val sha256: String? = null,
    val status: String = "active",
    val isPrimary: Boolean = true,
    val lastSeenAt: Long = 0L,
)

@Serializable
data class LocalLibraryBookDetail(
    val book: LocalLibraryBookItem,
    val files: List<LocalLibraryFileInfo> = emptyList(),
)

@Serializable
data class LocalLibraryBookListResponse(
    val items: List<LocalLibraryBookItem>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val totalPages: Int,
    val randomSeed: Long? = null,
)

@Serializable
data class LocalLibraryCategoryNode(
    val path: String,
    val name: String,
    val parentPath: String? = null,
    val bookCount: Long = 0L,
)

@Serializable
data class LocalLibraryTaskItem(
    val id: String,
    val taskType: String,
    val targetId: String = "",
    val targetName: String = "",
    val priority: Int = 50,
    /** 任务来源：auto | manual | reader */
    val triggerSource: String = "auto",
    /** pending | running | waiting_stable | paused | completed | failed | canceled */
    val status: String = "pending",
    /** 扫描批次阶段：scanning | walk_completed | waiting_stable | ingested | parse_completed */
    val stage: String = "",
    val retryCount: Int = 0,
    val maxRetries: Int = 3,
    val totalItems: Int = 0,
    val processedItems: Int = 0,
    val succeededItems: Int = 0,
    val failedItems: Int = 0,
    val waitingItems: Int = 0,
    val duplicateItems: Int = 0,
    val currentItem: String? = null,
    val errorMessage: String? = null,
    val createdAt: Long = 0L,
    val startedAt: Long? = null,
    val walkFinishedAt: Long? = null,
    val ingestFinishedAt: Long? = null,
    val parseFinishedAt: Long? = null,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
)

@Serializable
data class LocalLibraryScanProgress(
    val state: String = "idle",
    /** 细粒度阶段：idle | scanning | waiting_stable | ingested | parsing | parse_completed | paused | disk_low */
    val stage: String = "idle",
    val activeTaskId: String? = null,
    val taskType: String? = null,
    val totalFiles: Int = 0,
    val processedFiles: Int = 0,
    val succeededFiles: Int = 0,
    val duplicateFiles: Int = 0,
    val failedFiles: Int = 0,
    val pendingParseTasks: Int = 0,
    val runningParseTasks: Int = 0,
    val pendingUploadFiles: Int = 0,
    val lowDiskSpacePaused: Boolean = false,
    val effectiveConcurrency: Int = 0,
    val currentFile: String? = null,
    val filesPerSecond: Double = 0.0,
    val elapsedMs: Long = 0L,
    val etaMs: Long? = null,
    val libraryRevision: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
data class LocalLibraryLogItem(
    val id: Long,
    val taskId: String? = null,
    val level: String = "info",
    val message: String,
    val createdAt: Long,
)

@Serializable
data class LocalLibraryEmptyFileItem(
    val bookId: String,
    val relativePath: String,
    val fileName: String,
    val errorMessage: String = "",
    val updatedAt: Long = 0L,
)

@Serializable
data class LocalLibraryStatsResponse(
    val totalBooks: Long = 0L,
    val totalOriginalBytes: Long = 0L,
    val txtCount: Long = 0L,
    val epubCount: Long = 0L,
    val parsedCount: Long = 0L,
    val pendingCount: Long = 0L,
    val parsingCount: Long = 0L,
    val failedCount: Long = 0L,
    val duplicateCount: Long = 0L,
    val missingCount: Long = 0L,
    val readCount: Long = 0L,
    val unreadCount: Long = 0L,
    val favoriteCount: Long = 0L,
    val inShelfCount: Long = 0L,
    val databaseBytes: Long = 0L,
    val epubCacheBytes: Long = 0L,
    val coverCacheBytes: Long = 0L,
    val totalCacheBytes: Long = 0L,
    val booksRootPath: String = "/books",
    val booksRootAccessible: Boolean = false,
    val booksDiskTotalBytes: Long = 0L,
    val booksDiskUsableBytes: Long = 0L,
    val dataDiskTotalBytes: Long = 0L,
    val dataDiskUsableBytes: Long = 0L,
    val minFreeDiskGb: Double = 10.0,
    val lowDiskSpacePaused: Boolean = false,
    val pendingUploadFiles: Int = 0,
    val emptyFileCount: Long = 0L,
    val emptyFiles: List<LocalLibraryEmptyFileItem> = emptyList(),
    val progress: LocalLibraryScanProgress = LocalLibraryScanProgress(),
)

@Serializable
data class LocalLibraryDuplicateMember(
    val book: LocalLibraryBookItem,
    val isPrimary: Boolean,
    val isHidden: Boolean,
    val similarity: Double,
    val reason: String? = null,
)

@Serializable
data class LocalLibraryDuplicateGroup(
    val groupKey: String,
    val dupType: String,
    val members: List<LocalLibraryDuplicateMember>,
)

@Serializable
data class LocalLibraryScanRequest(
    /** incremental | full | subdir | rebuild */
    val mode: String = "incremental",
    val subDir: String? = null,
)

@Serializable
data class LocalLibraryBookEditRequest(
    val title: String? = null,
    val author: String? = null,
    val category: String? = null,
    val intro: String? = null,
    val versionTag: String? = null,
    val encoding: String? = null,
    val customTocRegex: String? = null,
)

@Serializable
data class LocalLibraryReparseRequest(
    val encoding: String? = null,
    val redetectEncoding: Boolean = false,
    val customTocRegex: String? = null,
    val priority: Int = 90,
)

@Serializable
data class LocalLibraryBatchRequest(
    val bookIds: List<String>,
    /** add_shelf | remove_shelf | favorite | unfavorite | mark_read | mark_unread | clear_progress | reparse | redetect_encoding | clear_cache */
    val action: String,
    /** 可选：用于 redetect_encoding/reparse 批量指定编码，留空表示自动重新识别 */
    val encoding: String? = null,
)

@Serializable
data class LocalLibraryBatchResult(
    val affected: Int,
    val message: String,
)

@Serializable
data class LocalLibraryDuplicateActionRequest(
    val groupKey: String,
    val bookId: String,
    /** set_primary | hide | unhide | unlink */
    val action: String,
)

@Serializable
data class LocalLibraryCacheCleanupRequest(
    /** all | book | unused */
    val mode: String = "unused",
    val bookId: String? = null,
    val unusedDays: Int = 30,
)

@Serializable
data class LocalLibraryCacheCleanupResult(
    val ok: Boolean = true,
    val freedBytes: Long,
    val affectedBooks: Int,
    val message: String,
)

@Serializable
data class LocalLibraryIntegrityIssue(
    /** missing_chapter | duplicate_chapter | empty_chapter | garbled_text | unparsed | unreadable_sample */
    val type: String,
    val severity: String = "warning",
    val chapterIndex: Int? = null,
    val chapterTitle: String? = null,
    val detail: String,
)

@Serializable
data class LocalLibraryIntegrityReport(
    val bookId: String,
    val title: String,
    val encoding: String = "",
    val totalChapters: Int = 0,
    val checkedSampleChapters: Int = 0,
    val attemptedSampleChapters: Int = 0,
    val unreadableSampleChapters: Int = 0,
    /** healthy | issues | unparsed | uncheckable | partial */
    val status: String = "healthy",
    val statusMessage: String = "",
    val healthy: Boolean = true,
    val missingChapterCount: Int = 0,
    val duplicateChapterCount: Int = 0,
    val emptyChapterCount: Int = 0,
    val garbledChapterCount: Int = 0,
    val issues: List<LocalLibraryIntegrityIssue> = emptyList(),
    val checkedAt: Long = 0L,
)

@Serializable
data class LocalLibrarySubdirsResponse(
    val rootPath: String,
    val accessible: Boolean,
    val subdirs: List<String>,
)

@Serializable
data class LocalLibrarySimpleResponse(
    val ok: Boolean = true,
    val message: String = "",
    val taskId: String? = null,
)

@Serializable
data class LocalLibraryTocPreviewRequest(
    val encoding: String? = null,
    val customTocRegex: String? = null,
    val maxChapters: Int = 30,
)

@Serializable
data class LocalLibraryTocPreviewChapter(
    val index: Int,
    val title: String,
    val wordCount: Long = 0L,
)

@Serializable
data class LocalLibraryTocPreviewResponse(
    val ok: Boolean = true,
    val bookId: String,
    val format: String = "txt",
    val detectedEncoding: String = "",
    val regexUsed: String = "",
    val regexValid: Boolean = true,
    val errorMessage: String? = null,
    val totalChapters: Int = 0,
    val totalWordCount: Long = 0L,
    val previewChapters: List<LocalLibraryTocPreviewChapter> = emptyList(),
)

@Serializable
data class LocalLibraryAnomalySummary(
    val missingCount: Long = 0L,
    val emptyCount: Long = 0L,
    val oversizedCount: Long = 0L,
    val parseFailedCount: Long = 0L,
    val totalCount: Long = 0L,
)

@Serializable
data class LocalLibraryAnomalyItem(
    val bookId: String,
    val title: String,
    val format: String = "txt",
    val relativePath: String = "",
    val fileSize: Long = 0L,
    val parseStatus: String = "failed",
    /** missing | empty | oversized | parse_failed */
    val anomalyType: String,
    val errorMessage: String = "",
    val inBookshelf: Boolean = false,
    val updatedAt: Long = 0L,
)

@Serializable
data class LocalLibraryAnomalyListResponse(
    val summary: LocalLibraryAnomalySummary,
    val items: List<LocalLibraryAnomalyItem> = emptyList(),
)

@Serializable
data class LocalLibraryCleanupMissingRequest(
    /** 留空表示清理全部确认已缺失的数据库失效记录；指定列表时仅清理其中确实为 missing 的项 */
    val bookIds: List<String>? = null,
    /** 是否同时移除书架上指向该失效本地书的孤立条目（默认 true，绝不删除磁盘文件） */
    val removeFromShelf: Boolean = true,
)

@Serializable
data class LocalLibraryCleanupMissingResponse(
    val ok: Boolean = true,
    val cleanedBooks: Int = 0,
    val skippedPresent: Int = 0,
    val removedShelfRows: Int = 0,
    val message: String = "",
)
