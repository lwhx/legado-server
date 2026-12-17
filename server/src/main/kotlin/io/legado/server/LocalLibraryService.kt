package io.legado.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 独立本地书库核心调度与业务服务：
 * - 安全的只读目录扫描与增量索引（`relative_path` 恒定锚定在授权挂载根目录 `booksRootDirectory`，绝不修改原始文件）
 * - 持久化优先级后台扫描与解析队列（无竞态并发池 1~4、真正暂停/继续/取消/重启恢复扫描与解析任务）
 * - 用户阅读与后台解析共享同一任务与并发闸门（杜绝重复解析与并发超限）
 * - 严格版本一致性校验（`content_version` 与 `file_version` + EPUB `.version` 标记）
 * - 自动 LRU 缓存配额控制（`cacheQuotaGb`）与后台定时统计缓存（零 4 秒高频全盘遍历）
 */
class LocalLibraryService(
    private val database: Database,
    private val coverCache: CoverCache,
    private val booksRootDirectory: Path,
    private val dataDirectory: Path,
    private val log: (String) -> Unit = {},
) {
    val store = LocalLibraryStore(database)
    val epubCacheRoot: Path = dataDirectory.resolve("library_cache").resolve("epub")

    // 测试与诊断观测钩子（声明在 cacheManager 之前以便传参）
    internal var clock: () -> Long = { System.currentTimeMillis() }
    val cacheManager = LocalLibraryCacheManager(
        epubCacheRootDir = epubCacheRoot,
        dataDirectory = dataDirectory,
        booksRootDirectory = booksRootDirectory,
        clock = { clock() },
    )

    internal var cacheQuotaBytesOverride: Long?
        get() = cacheManager.cacheQuotaBytesOverride
        set(value) { cacheManager.cacheQuotaBytesOverride = value }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val paused = AtomicBoolean(false)
    private val scanCanceled = AtomicBoolean(false)
    private val lowDiskSpacePaused = AtomicBoolean(false)
    private val scanLock = Mutex()
    private val activeScanTaskId = AtomicReference<String?>(null)
    private val activeReaderCount = AtomicInteger(0)

    // 解析任务并发调度（无竞态 + P0-3 协作取消纪元）
    private val parseDispatchMutex = Mutex()
    private val activeParseJobs = LinkedHashMap<String, Job>() // taskId -> Job
    private val activeParseSlots = AtomicInteger(0)
    private val parseSlotMutex = Mutex()
    private val parseCancelEpoch = AtomicLong(0L)
    private val canceledTaskIds = ConcurrentHashMap<String, Boolean>()
    private val inFlightParses = ConcurrentHashMap<String, CompletableDeferred<LocalLibraryBookItem>>() // bookId -> Deferred
    private val parseBookLocks = ConcurrentHashMap<String, Mutex>()

    private val scanSignal = Channel<Unit>(Channel.CONFLATED)
    private val parseSignal = Channel<Unit>(Channel.CONFLATED)

    // P1-7：独立上传稳定性等待队列（每 15 秒检查一次，满稳定等待期自动入库，绝不仅凭旧 mtime 放行）
    internal data class StabilityWatchEntry(
        val relativePath: String,
        val diskPath: Path,
        val fileName: String,
        val folderPath: String,
        val format: String,
        @Volatile var lastSize: Long,
        @Volatile var lastMtime: Long,
        @Volatile var firstObservedAt: Long,
        @Volatile var lastCheckedAt: Long,
    )
    internal val pendingStableFiles = ConcurrentHashMap<String, StabilityWatchEntry>()
    internal var stabilityCheckIntervalMs: Long = 15_000L

    // 后台定时统计缓存（避免每次前端轮询都递归遍历磁盘）
    private data class CachedStorageMetrics(
        val databaseBytes: Long = 0L,
        val epubCacheBytes: Long = 0L,
        val coverCacheBytes: Long = 0L,
        val booksRootPath: String = "",
        val booksRootAccessible: Boolean = false,
        val booksDiskTotalBytes: Long = 0L,
        val booksDiskUsableBytes: Long = 0L,
        val dataDiskTotalBytes: Long = 0L,
        val dataDiskUsableBytes: Long = 0L,
        val measuredAt: Long = 0L,
    )
    private val cachedStorage = AtomicReference<CachedStorageMetrics?>(null)
    private val storageRefreshMutex = Mutex()

    private val progressState = AtomicReference(LocalLibraryScanProgress())
    private val _progressFlow = MutableSharedFlow<LocalLibraryScanProgress>(
        replay = 1,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val progressFlow: SharedFlow<LocalLibraryScanProgress> = _progressFlow.asSharedFlow()

    @Volatile private var scanWorkerJob: Job? = null
    @Volatile private var parseWorkerJob: Job? = null
    @Volatile private var autoScanJob: Job? = null
    @Volatile private var stabilityWatcherJob: Job? = null
    @Volatile private var maintenanceJob: Job? = null
    @Volatile private var currentScanJob: Job? = null
    @Volatile private var started = false

    // 诊断与测试钩子（不影响正常业务语义）
    internal var storageMetricsTtlMs: Long = 60_000L
    internal var systemLoadProvider: () -> SystemLoadSnapshot = { sampleSystemLoad() }
    internal var parseMidpointHook: (suspend (String) -> Unit)? = null
    internal val storageWalkCount = AtomicLong(0)
    internal val sha256ComputeCount = AtomicLong(0)
    internal val parseExecutionCount = AtomicLong(0)
    internal val maxObservedParseConcurrency = AtomicInteger(0)

    fun start() {
        if (started) return
        started = true
        cacheManager.ensureDirectories()
        store.initializeFts()
        runCatching { migrateLegacyRelativePaths() }
        val recovered = runCatching { store.recoverRunningTasksOnStartup() }.getOrDefault(0)
        if (recovered > 0) {
            store.appendLog(null, "info", "服务启动恢复了 $recovered 个未完成的扫描/解析任务")
            log("[local-library] recovered $recovered unfinished tasks")
        }

        // 1. 启动持久化扫描队列消费协程（负责手动扫描 + 重启恢复的扫描任务）
        scanWorkerJob = scope.launch { scanWorkerLoop() }
        // 2. 启动后台解析队列消费协程
        parseWorkerJob = scope.launch { parseWorkerLoop() }
        // 3. 启动独立上传稳定性等待队列巡检协程（每 15 秒检查，稳定 60 秒自动入库）
        stabilityWatcherJob = scope.launch { stabilityWatcherLoop() }
        // 4. 启动后台定时统计缓存 + 增量缓存校准 + LRU 淘汰 + 磁盘空间保护巡检协程
        maintenanceJob = scope.launch { maintenanceLoop() }

        // 唤醒可能已恢复的扫描/解析任务
        scanSignal.trySend(Unit)
        parseSignal.trySend(Unit)

        // 5. 启动时扫描 + 定时自动扫描循环
        autoScanJob = scope.launch {
            val settings = getSettings()
            if (settings.enabled && settings.scanOnStartup && isRootAccessible(resolveAuthorizedScanRoot(settings.scanRootDir))) {
                delay(3000)
                if (isActive && !paused.get()) {
                    triggerScan(LocalLibraryScanRequest(mode = if (settings.incrementalScan) "incremental" else "full"))
                }
            }
            while (isActive) {
                val cur = getSettings()
                val intervalMs = cur.autoScanIntervalMinutes.coerceIn(1, 1440) * 60_000L
                delay(intervalMs)
                runCatching { store.pruneOldLogsAndTasks(14) }
                val latest = getSettings()
                if (latest.enabled && latest.autoScanEnabled && !paused.get()) {
                    val root = resolveAuthorizedScanRoot(latest.scanRootDir)
                    if (isRootAccessible(root)) {
                        triggerScan(LocalLibraryScanRequest(mode = if (latest.incrementalScan) "incremental" else "full"))
                    }
                }
            }
        }
    }

    fun stop() {
        started = false
        scanCanceled.set(true)
        scanWorkerJob?.cancel()
        parseWorkerJob?.cancel()
        autoScanJob?.cancel()
        stabilityWatcherJob?.cancel()
        maintenanceJob?.cancel()
        currentScanJob?.cancel()
        scope.cancel()
    }

    // ==================== 配置与目录安全校验 ====================

    fun getSettings(): LocalLibrarySettings {
        return store.getSettings(booksRootDirectory.toAbsolutePath().normalize().toString())
    }

    fun updateSettings(req: LocalLibrarySettings): LocalLibrarySettings {
        val authorizedRoot = booksRootDirectory.toAbsolutePath().normalize()
        val requested = runCatching { Path.of(req.scanRootDir.trim()).toAbsolutePath().normalize() }
            .getOrDefault(authorizedRoot)
        val safeRoot = if (requested.startsWith(authorizedRoot)) requested else authorizedRoot
        val saved = store.saveSettings(req.copy(scanRootDir = safeRoot.toString(), keepOriginalFiles = true))
        store.appendLog(null, "info", "已更新本地书库配置（模式=${saved.parseMode}，并发=${saved.parseConcurrency}，单文件上限=${saved.maxFileSizeMb}MB，缓存上限=${saved.cacheQuotaGb}GB，最低剩余空间=${saved.minFreeDiskGb}GB）")
        checkDiskSpaceTransition()
        if (started) {
            scope.launch {
                runCatching { enforceCacheQuota() }
                runCatching { refreshStorageMetrics(force = true) }
            }
            parseSignal.trySend(Unit)
        }
        return saved
    }

    /** 固定授权挂载根目录（所有 `library_files.relative_path` 均恒定锚定在此目录下，绝不随 `scanRootDir` 漂移）。 */
    private fun authorizedRealRoot(): Path {
        val root = booksRootDirectory.toAbsolutePath().normalize()
        return runCatching { root.toRealPath() }.getOrElse { root }
    }

    /** 将配置目录解析为受授权根目录约束的真实路径。 */
    fun resolveAuthorizedScanRoot(configured: String? = null): Path {
        val authorizedRoot = booksRootDirectory.toAbsolutePath().normalize()
        if (configured.isNullOrBlank()) return authorizedRoot
        val candidate = runCatching { Path.of(configured.trim()).toAbsolutePath().normalize() }
            .getOrDefault(authorizedRoot)
        return if (candidate.startsWith(authorizedRoot)) candidate else authorizedRoot
    }

    /**
     * P1-9：严格仅从固定授权根目录 [booksRootDirectory] 解析相对路径，
     * 彻底移除不安全的 `scanRootDir` 兜底，防止旧文件缺失时错误关联到其它子目录下的同名小说！
     */
    fun resolveSafeBookFile(relativePath: String): Path? {
        val cleanRel = relativePath.replace('\\', '/').trimStart('/')
        if (cleanRel.isBlank() || cleanRel.contains("..") || cleanRel.contains('\u0000')) return null

        val authRoot = booksRootDirectory.toAbsolutePath().normalize()
        if (!isRootAccessible(authRoot)) return null
        val realAuthRoot = authorizedRealRoot()

        val direct = authRoot.resolve(cleanRel).normalize()
        if (direct.startsWith(authRoot) && Files.exists(direct, LinkOption.NOFOLLOW_LINKS)) {
            val realTarget = runCatching { direct.toRealPath() }.getOrNull()
            if (realTarget != null && realTarget.startsWith(realAuthRoot) && Files.isRegularFile(realTarget)) {
                return realTarget
            }
        }
        return null
    }

    /**
     * P1-9：显式历史相对路径迁移。
     * 仅针对相对授权根目录不存在且具有有效 SHA256 哈希的历史记录，在授权根目录内查找同名同大小候选文件，
     * 仅当实际 SHA256 与数据库记录完全一致时才转换路径；绝不仅凭文件名错误关联其他子目录的同名小说。
     */
    fun migrateLegacyRelativePaths(): Int {
        val authRoot = booksRootDirectory.toAbsolutePath().normalize()
        if (!isRootAccessible(authRoot)) return 0
        val realAuthRoot = authorizedRealRoot()

        val allFiles = store.listAllFileRecords()
        val legacyCandidates = allFiles.filter { rec ->
            rec.status != "missing" &&
                !rec.sha256.isNullOrBlank() &&
                resolveSafeBookFile(rec.relativePath) == null
        }
        if (legacyCandidates.isEmpty()) return 0

        // 按文件名建立磁盘真实文件索引（单次只读遍历，忽略越界符号链接）
        val diskByFileName = HashMap<String, MutableList<Pair<Path, String>>>()
        runCatching {
            Files.walkFileTree(realAuthRoot, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != realAuthRoot && isIgnoredName(dir.fileName?.toString().orEmpty())) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    val realDir = runCatching { dir.toRealPath() }.getOrNull()
                    return if (realDir != null && realDir.startsWith(realAuthRoot)) FileVisitResult.CONTINUE else FileVisitResult.SKIP_SUBTREE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    val realFile = runCatching { file.toRealPath() }.getOrNull() ?: return FileVisitResult.CONTINUE
                    if (!realFile.startsWith(realAuthRoot)) return FileVisitResult.CONTINUE
                    val name = file.fileName?.toString().orEmpty()
                    if (isIgnoredName(name) || !LocalBookParser.isSupported(name)) return FileVisitResult.CONTINUE
                    val rel = realAuthRoot.relativize(file).toString().replace('\\', '/')
                    diskByFileName.computeIfAbsent(name) { mutableListOf() }.add(realFile to rel)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        var migrated = 0
        for (rec in legacyCandidates) {
            val expectedSha = rec.sha256 ?: continue
            val suffix = "/" + rec.relativePath.replace('\\', '/').trimStart('/')
            val candidates = diskByFileName[rec.fileName].orEmpty()
                .filter { (_, rel) -> rel == rec.relativePath || ("/$rel").endsWith(suffix) }
            for ((diskPath, canonicalRel) in candidates) {
                val diskSize = runCatching { Files.size(diskPath) }.getOrDefault(-1L)
                if (rec.fileSize > 0L && diskSize != rec.fileSize) continue
                val actualSha = runCatching { computeSha256Tracked(diskPath) }.getOrNull() ?: continue
                if (actualSha == expectedSha) {
                    val newFolder = if (canonicalRel.contains('/')) canonicalRel.substringBeforeLast('/') else ""
                    if (store.updateLegacyFileCanonicalPath(rec.id, canonicalRel, newFolder)) {
                        migrated++
                        store.appendLog(null, "info", "已通过 SHA256 校验迁移历史路径：${rec.relativePath} -> $canonicalRel")
                        break
                    }
                }
            }
        }
        if (migrated > 0) {
            runCatching { store.rebuildCategories() }
        }
        return migrated
    }

    fun isRootAccessible(root: Path): Boolean {
        return runCatching {
            Files.exists(root) && Files.isDirectory(root) && Files.isReadable(root)
        }.getOrDefault(false)
    }

    private fun hasAnyDirectoryEntry(dir: Path): Boolean {
        return runCatching {
            Files.list(dir).use { stream -> stream.findFirst().isPresent }
        }.getOrDefault(false)
    }

    /** 列出授权根目录下的所有子目录（供前端「指定子目录扫描」和设置页下拉选择）。 */
    fun listAuthorizedSubdirs(): LocalLibrarySubdirsResponse {
        val root = booksRootDirectory.toAbsolutePath().normalize()
        val accessible = isRootAccessible(root)
        if (!accessible) {
            return LocalLibrarySubdirsResponse(rootPath = root.toString(), accessible = false, subdirs = emptyList())
        }
        val realRoot = authorizedRealRoot()
        val subdirs = mutableListOf<String>()
        runCatching {
            Files.walkFileTree(realRoot, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == realRoot) return FileVisitResult.CONTINUE
                    val name = dir.fileName?.toString().orEmpty()
                    if (isIgnoredName(name)) return FileVisitResult.SKIP_SUBTREE
                    val rel = realRoot.relativize(dir).toString().replace('\\', '/')
                    if (subdirs.size < 500) subdirs.add(rel)
                    return FileVisitResult.CONTINUE
                }
            })
        }
        subdirs.sort()
        return LocalLibrarySubdirsResponse(rootPath = root.toString(), accessible = true, subdirs = subdirs)
    }

    // ==================== 扫描调度与控制 ====================

    fun getCurrentProgress(): LocalLibraryScanProgress {
        val (pending, running) = store.countParseTasksByStatus()
        val cur = progressState.get()
        val settings = getSettings()
        val lowDisk = lowDiskSpacePaused.get()
        val state = when {
            paused.get() -> "paused"
            cur.state == "scanning" -> "scanning"
            lowDisk && (pending > 0 || running > 0) -> "disk_low"
            pending > 0 || running > 0 -> "parsing"
            else -> "idle"
        }
        return cur.copy(
            state = state,
            pendingParseTasks = pending,
            runningParseTasks = running,
            pendingUploadFiles = pendingStableFiles.size,
            lowDiskSpacePaused = lowDisk,
            effectiveConcurrency = if (lowDisk) 0 else effectiveBackgroundConcurrency(settings),
            updatedAt = clock(),
        )
    }

    private fun emitProgress(progress: LocalLibraryScanProgress) {
        progressState.set(progress)
        _progressFlow.tryEmit(progress)
    }

    fun triggerScan(req: LocalLibraryScanRequest): LocalLibrarySimpleResponse {
        val settings = getSettings()
        if (!settings.enabled) {
            return LocalLibrarySimpleResponse(ok = false, message = "本地书库未开启")
        }
        val root = resolveAuthorizedScanRoot(settings.scanRootDir)
        if (!isRootAccessible(root)) {
            val msg = "扫描根目录不可访问：$root（已中止扫描，未修改现有书籍状态）"
            store.appendLog(null, "error", msg)
            return LocalLibrarySimpleResponse(ok = false, message = msg)
        }
        val mode = req.mode.lowercase().takeIf { it in setOf("incremental", "full", "subdir", "rebuild") } ?: "incremental"
        val taskType = when (mode) {
            "full" -> "scan_full"
            "subdir" -> "scan_subdir"
            "rebuild" -> "rebuild_index"
            else -> "scan_incremental"
        }
        val targetId = if (mode == "subdir") req.subDir.orEmpty().trim().trim('/') else ""
        if (mode == "subdir" && (targetId.contains("..") || targetId.contains('\u0000'))) {
            return LocalLibrarySimpleResponse(ok = false, message = "子目录路径不合法")
        }

        val task = store.enqueueTask(
            taskType = taskType,
            targetId = targetId,
            targetName = if (targetId.isNotBlank()) "扫描子目录：$targetId" else when (mode) {
                "full" -> "全量扫描"
                "rebuild" -> "全量重建索引"
                else -> "增量扫描"
            },
            priority = 80,
            maxRetries = 1,
        )
        paused.set(false)
        scanCanceled.set(false)
        if (started) {
            scanSignal.trySend(Unit)
        } else {
            currentScanJob = scope.launch {
                val claimed = store.claimNextScanTask()
                if (claimed != null) {
                    executeScanTask(claimed)
                }
            }
        }
        return LocalLibrarySimpleResponse(ok = true, message = "已启动扫描任务", taskId = task.id)
    }

    /** 同步执行一次扫描（主要供单元测试直接验证扫描与增量逻辑）。 */
    suspend fun runScanNow(mode: String = "incremental", subDir: String = "", checkStability: Boolean = false): LocalLibraryTaskItem {
        val taskType = when (mode) {
            "full" -> "scan_full"
            "subdir" -> "scan_subdir"
            "rebuild" -> "rebuild_index"
            else -> "scan_incremental"
        }
        val task = store.enqueueTask(taskType = taskType, targetId = subDir, targetName = mode, priority = 80, maxRetries = 1)
        paused.set(false)
        scanCanceled.set(false)
        runScanTask(task.id, mode, subDir, checkStability = checkStability)
        return store.getTask(task.id) ?: task
    }

    fun pauseTasks(): LocalLibrarySimpleResponse {
        paused.set(true)
        val count = store.pauseAllPendingTasks()
        emitProgress(getCurrentProgress().copy(state = "paused"))
        store.appendLog(null, "info", "已暂停后台任务（暂停 $count 个任务）")
        return LocalLibrarySimpleResponse(ok = true, message = "已暂停任务")
    }

    /** P1-10：继续已暂停任务，并在非按需模式下自动补全缺失解析任务的 pending 书籍。 */
    fun resumeTasks(): LocalLibrarySimpleResponse {
        paused.set(false)
        val settings = getSettings()
        val activeScan = activeScanTaskId.get()
        val resumed = store.resumeAllPausedTasks(excludeActiveScanTaskId = activeScan)
        val backfilled = if (settings.parseMode != "on_demand") {
            store.enqueuePendingBooksMissingTasks(settings.maxRetries, priority = 50)
        } else 0
        scanSignal.trySend(Unit)
        parseSignal.trySend(Unit)
        val total = resumed + backfilled
        emitProgress(getCurrentProgress().copy(state = if (total > 0 || activeScan != null) "parsing" else "idle"))
        store.appendLog(null, "info", "已继续后台任务（恢复暂停 $resumed 个，补全待解析 $backfilled 本）")
        return LocalLibrarySimpleResponse(ok = true, message = "已恢复 $resumed 个暂停任务并补全 $backfilled 本待解析书籍")
    }

    /** P1-10：显式补全所有滞留 `pending` 且无有效解析任务的未解析书籍。 */
    fun resumePendingParseTasks(): LocalLibrarySimpleResponse {
        paused.set(false)
        val settings = getSettings()
        val resumed = store.resumeAllPausedTasks(excludeActiveScanTaskId = activeScanTaskId.get())
        val backfilled = store.enqueuePendingBooksMissingTasks(settings.maxRetries, priority = 55)
        scanSignal.trySend(Unit)
        parseSignal.trySend(Unit)
        store.appendLog(null, "info", "补全未完成解析任务：恢复暂停 $resumed 个，新增补全 $backfilled 本待解析书籍")
        return LocalLibrarySimpleResponse(ok = true, message = "已补全 $backfilled 本待解析书籍并恢复 $resumed 个暂停任务")
    }

    fun cancelTasks(): LocalLibrarySimpleResponse {
        scanCanceled.set(true)
        paused.set(false)
        parseCancelEpoch.incrementAndGet()
        currentScanJob?.cancel()
        val entriesToCancel = synchronized(activeParseJobs) { activeParseJobs.entries.map { it.key to it.value } }
        for ((tid, job) in entriesToCancel) {
            canceledTaskIds[tid] = true
            job.cancel()
        }
        val count = store.cancelAllActiveTasks()
        for ((bookId, deferred) in inFlightParses.entries.toList()) {
            if (inFlightParses.remove(bookId, deferred) && !deferred.isCompleted) {
                deferred.completeExceptionally(CancellationException("后台任务已取消"))
            }
        }
        emitProgress(LocalLibraryScanProgress(state = "idle", pendingUploadFiles = pendingStableFiles.size, updatedAt = clock()))
        store.appendLog(null, "warn", "已取消后台任务（共取消 $count 个任务）")
        return LocalLibrarySimpleResponse(ok = true, message = "已取消 $count 个任务")
    }

    fun retryFailedTasks(): LocalLibrarySimpleResponse {
        val settings = getSettings()
        val count = store.retryFailedParseBooks(settings.maxRetries)
        paused.set(false)
        parseSignal.trySend(Unit)
        store.appendLog(null, "info", "已将 $count 本解析失败书籍重新加入解析队列")
        return LocalLibrarySimpleResponse(ok = true, message = "已重新入队 $count 本失败书籍")
    }

    // ==================== 持久化扫描调度循环（支持重启恢复） ====================

    private suspend fun scanWorkerLoop() {
        while (scope.isActive) {
            if (paused.get()) {
                delay(300)
                continue
            }
            val nextScan = runCatching { store.claimNextScanTask() }.getOrNull()
            if (nextScan == null) {
                kotlinx.coroutines.withTimeoutOrNull(1000L) { scanSignal.receive() }
                continue
            }
            scanCanceled.set(false)
            val job = scope.launch { executeScanTask(nextScan) }
            currentScanJob = job
            job.join()
            currentScanJob = null
        }
    }

    private suspend fun executeScanTask(task: LocalLibraryTaskItem) {
        val mode = when (task.taskType) {
            "scan_full" -> "full"
            "scan_subdir" -> "subdir"
            "rebuild_index" -> "rebuild"
            else -> "incremental"
        }
        runScanTask(task.id, mode, task.targetId, checkStability = true)
    }

    // ==================== 核心扫描引擎 ====================

    private suspend fun runScanTask(
        taskId: String,
        mode: String,
        subDir: String,
        checkStability: Boolean = true,
    ) = scanLock.withLock {
        activeScanTaskId.set(taskId)
        try {
            runScanTaskLocked(taskId, mode, subDir, checkStability)
        } finally {
            activeScanTaskId.compareAndSet(taskId, null)
            // P1-6：混合模式在扫描索引完成后立即唤醒后台解析队列
            parseSignal.trySend(Unit)
            if (started) {
                scope.launch { runCatching { refreshStorageMetrics(force = true) } }
            }
        }
    }

    private suspend fun runScanTaskLocked(
        taskId: String,
        mode: String,
        subDir: String,
        checkStability: Boolean,
    ) {
        val startTime = clock()
        val settings = getSettings()
        val configuredRoot = resolveAuthorizedScanRoot(settings.scanRootDir)
        if (!isRootAccessible(configuredRoot)) {
            val err = "挂载目录不可访问：$configuredRoot，已保护性中止扫描"
            store.updateTaskProgress(taskId, status = "failed", errorMessage = err, finished = true, skipIfCanceled = true)
            store.appendLog(taskId, "error", err)
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return
        }

        val realAuthRoot = authorizedRealRoot()
        val realConfiguredRoot = runCatching { configuredRoot.toRealPath() }.getOrElse { configuredRoot }
        if (!realConfiguredRoot.startsWith(realAuthRoot)) {
            val err = "扫描目录超出授权根目录范围：$realConfiguredRoot"
            store.updateTaskProgress(taskId, status = "failed", errorMessage = err, finished = true, skipIfCanceled = true)
            store.appendLog(taskId, "error", err)
            return
        }

        val scanDir = if (mode == "subdir" && subDir.isNotBlank()) {
            val candidate = realConfiguredRoot.resolve(subDir).normalize()
            if (!candidate.startsWith(realAuthRoot) || !isRootAccessible(candidate)) {
                val err = "指定子目录无效或不可访问：$subDir"
                store.updateTaskProgress(taskId, status = "failed", errorMessage = err, finished = true, skipIfCanceled = true)
                store.appendLog(taskId, "error", err)
                return
            }
            runCatching { candidate.toRealPath() }.getOrElse { candidate }
        } else {
            realConfiguredRoot
        }

        // 本次扫描覆盖的授权相对路径前缀（空串表示整个 booksRootDirectory）
        val scanScopePrefix = if (scanDir == realAuthRoot) ""
        else realAuthRoot.relativize(scanDir).toString().replace('\\', '/').trim('/')

        // P1-14 挂载目录异常检测（空挂载点保护）：若目标目录完全为空但数据库该范围内已有活跃书籍，立即保护中止
        val existingActiveInScope = store.countNonMissingFilesUnderPrefix(scanScopePrefix)
        if (existingActiveInScope > 0 && !hasAnyDirectoryEntry(scanDir)) {
            val err = "检测到挂载目录 $scanDir 意外为空目录，但数据库该范围内已有 $existingActiveInScope 个活跃文件，疑似存储卷未正确挂载，已保护性中止扫描（未标记任何书籍为缺失）"
            store.updateTaskProgress(taskId, status = "failed", errorMessage = err, finished = true, skipIfCanceled = true)
            store.appendLog(taskId, "error", err)
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return
        }

        store.updateTaskProgress(taskId, status = "running", currentItem = "正在遍历目录...", skipIfCanceled = true)
        store.appendLog(taskId, "info", "开始执行扫描（模式=$mode，目录=$scanDir，锚点根=$realAuthRoot）")
        emitProgress(
            LocalLibraryScanProgress(
                state = "scanning",
                activeTaskId = taskId,
                taskType = mode,
                currentFile = "正在收集文件列表...",
                updatedAt = clock(),
            )
        )

        // 1. 收集候选文件（relativePath 恒定相对于 realAuthRoot，彻底杜绝切换子目录导致同名文件冲突）
        data class DiscoveredFile(
            val path: Path,
            val relativePath: String,
            val fileName: String,
            val folderPath: String,
            val format: String,
            val size: Long,
            val mtime: Long,
        )

        val discovered = mutableListOf<DiscoveredFile>()
        try {
            val maxDepth = if (settings.recursiveScan) Int.MAX_VALUE else 1
            Files.walkFileTree(scanDir, emptySet(), maxDepth, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (scanCanceled.get()) return FileVisitResult.TERMINATE
                    if (dir != scanDir) {
                        val name = dir.fileName?.toString().orEmpty()
                        if (isIgnoredName(name)) return FileVisitResult.SKIP_SUBTREE
                    }
                    val realDir = runCatching { dir.toRealPath() }.getOrNull()
                    if (realDir == null || !realDir.startsWith(realAuthRoot)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (scanCanceled.get()) return FileVisitResult.TERMINATE
                    val targetReal: Path
                    if (attrs.isSymbolicLink) {
                        val realFile = runCatching { file.toRealPath() }.getOrNull()
                        if (realFile == null || !realFile.startsWith(realAuthRoot) || !Files.isRegularFile(realFile)) {
                            return FileVisitResult.CONTINUE
                        }
                        targetReal = realFile
                    } else if (!attrs.isRegularFile) {
                        return FileVisitResult.CONTINUE
                    } else {
                        targetReal = file
                    }
                    val fileName = file.fileName?.toString().orEmpty()
                    if (isIgnoredName(fileName) || !LocalBookParser.isSupported(fileName)) {
                        return FileVisitResult.CONTINUE
                    }
                    // 关键修复 P1-15：始终相对固定授权根目录 realAuthRoot 计算路径
                    val relPath = realAuthRoot.relativize(file).toString().replace('\\', '/')
                    val folderPath = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""
                    val ext = fileName.substringAfterLast('.', "").lowercase().let { if (it == "text") "txt" else it }
                    val size = attrs.size()
                    val mtime = attrs.lastModifiedTime().toMillis()
                    discovered.add(DiscoveredFile(targetReal, relPath, fileName, folderPath, ext, size, mtime))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                    store.appendLog(taskId, "warn", "无法访问文件：$file (${exc.message})")
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (t: Throwable) {
            if (t is CancellationException || scanCanceled.get() || store.isTaskCanceled(taskId)) {
                store.updateTaskProgress(taskId, status = "canceled", finished = true)
                emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
                return
            }
            store.updateTaskProgress(taskId, status = "failed", errorMessage = t.message, finished = true, skipIfCanceled = true)
            store.appendLog(taskId, "error", "遍历目录失败：${t.message}")
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return
        }

        if (scanCanceled.get() || store.isTaskCanceled(taskId)) {
            store.updateTaskProgress(taskId, status = "canceled", finished = true)
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return
        }

        // P1-14 二重挂载异常保护：单次扫描中 >= 10 本书瞬间全部消失（discovered 为空），中止缺失标记
        if (discovered.isEmpty() && existingActiveInScope >= 10) {
            val err = "扫描目录 $scanDir 未发现任何受支持文件，但数据库已有 $existingActiveInScope 个活跃文件，疑似挂载卷异常，已中止缺失标记"
            store.updateTaskProgress(taskId, status = "failed", errorMessage = err, finished = true, skipIfCanceled = true)
            store.appendLog(taskId, "error", err)
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return
        }

        // 2. 加载现有索引进行增量比对
        val existingFiles = store.listAllFileRecords()
        val byRelPath = existingFiles.associateBy { it.relativePath }.toMutableMap()
        val seenFileIds = mutableSetOf<Long>()
        val maxBytes = settings.maxFileSizeMb.toLong() * 1024L * 1024L
        val stableWaitMs = if (checkStability) settings.fileStableWaitSeconds * 1000L else 0L

        var processed = 0
        var succeeded = 0
        var failed = 0
        val total = discovered.size
        store.updateTaskProgress(taskId, totalItems = total, processedItems = 0, skipIfCanceled = true)

        for (item in discovered) {
            while (paused.get() && !scanCanceled.get()) {
                emitProgress(getCurrentProgress().copy(state = "paused", activeTaskId = taskId))
                delay(200)
            }
            if (scanCanceled.get() || store.isTaskCanceled(taskId)) {
                store.updateTaskProgress(taskId, status = "canceled", processedItems = processed, succeededItems = succeeded, failedItems = failed, finished = true)
                emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
                return
            }

            processed++
            val now = clock()
            try {
                val existing = byRelPath[item.relativePath]
                val alreadyIndexedUnchanged = existing != null &&
                    existing.status != "missing" &&
                    existing.fileSize == item.size &&
                    existing.fileMtime == item.mtime

                // P1-7：仅对新发现或 size/mtime 变动的文件执行完整稳定等待检测（绝不仅凭旧 mtime 直接入库）
                if (!alreadyIndexedUnchanged && stableWaitMs > 0 &&
                    !isFileStableForIndexing(item.relativePath, item.size, item.mtime, now, stableWaitMs, item.path, item.fileName, item.folderPath, item.format)
                ) {
                    existing?.let { seenFileIds.add(it.id) }
                    continue
                }

                val (matchedFileId, ok) = indexSingleFileNow(
                    existing = existing,
                    path = item.path,
                    relativePath = item.relativePath,
                    fileName = item.fileName,
                    folderPath = item.folderPath,
                    format = item.format,
                    size = item.size,
                    mtime = item.mtime,
                    settings = settings,
                    realAuthRoot = realAuthRoot,
                    maxBytes = maxBytes,
                    mode = mode,
                    taskId = taskId,
                    now = now,
                )
                matchedFileId?.let { seenFileIds.add(it) }
                if (ok) succeeded++ else failed++
            } catch (t: Throwable) {
                failed++
                store.appendLog(taskId, "error", "索引文件失败：${item.relativePath} - ${t.message}")
            }

            if (processed % 10 == 0 || processed == total) {
                val elapsed = (clock() - startTime).coerceAtLeast(1L)
                val speed = processed * 1000.0 / elapsed
                val eta = if (speed > 0.01 && total > processed) ((total - processed) / speed * 1000.0).toLong() else 0L
                val (pendingParse, runningParse) = store.countParseTasksByStatus()
                store.updateTaskProgress(
                    taskId = taskId,
                    totalItems = total,
                    processedItems = processed,
                    succeededItems = succeeded,
                    failedItems = failed,
                    currentItem = item.fileName,
                    skipIfCanceled = true,
                )
                emitProgress(
                    LocalLibraryScanProgress(
                        state = "scanning",
                        activeTaskId = taskId,
                        taskType = mode,
                        totalFiles = total,
                        processedFiles = processed,
                        succeededFiles = succeeded,
                        failedFiles = failed,
                        pendingParseTasks = pendingParse,
                        runningParseTasks = runningParse,
                        currentFile = item.fileName,
                        filesPerSecond = speed,
                        elapsedMs = elapsed,
                        etaMs = eta,
                        updatedAt = clock(),
                    )
                )
            }
        }

        // 3. 标记消失的文件为 missing（仅针对本次扫描范围内的路径前缀，避免切换 scanRootDir 时误标其他目录文件缺失）
        if (mode != "subdir" && isRootAccessible(scanDir)) {
            val missingIds = existingFiles
                .filter { rec ->
                    rec.status != "missing" &&
                        rec.id !in seenFileIds &&
                        isPathWithinScope(rec.relativePath, scanScopePrefix) &&
                        !Files.exists(realAuthRoot.resolve(rec.relativePath))
                }
                .map { it.id }
            if (missingIds.isNotEmpty()) {
                store.markFilesMissing(missingIds)
                store.appendLog(taskId, "warn", "标记了 ${missingIds.size} 个消失文件为缺失（有效副本已自动提升为主文件，阅读数据已保留）")
            }
        }

        // 4. 重建分类统计 + 疑似重复检测
        runCatching { store.rebuildCategories() }
        if (settings.autoDeduplicate) {
            runCatching { store.detectSuspectedDuplicates() }
        }

        // 5. P1-10：增量/全量扫描结束后，非按需模式下自动补全历史遗留的 pending 书籍（防止取消任务后长期滞留 pending）
        if (settings.parseMode != "on_demand" && !scanCanceled.get()) {
            val backfilled = runCatching { store.enqueuePendingBooksMissingTasks(settings.maxRetries, priority = 50) }.getOrDefault(0)
            if (backfilled > 0) {
                store.appendLog(taskId, "info", "已自动补全 $backfilled 本未解析（pending）书籍进入后台解析队列")
                parseSignal.trySend(Unit)
            }
        }

        val elapsed = clock() - startTime
        store.updateTaskProgress(
            taskId = taskId,
            status = "completed",
            totalItems = total,
            processedItems = processed,
            succeededItems = succeeded,
            failedItems = failed,
            currentItem = "",
            finished = true,
            skipIfCanceled = true,
        )
        store.appendLog(taskId, "info", "扫描完成：共 $total 个文件，成功 $succeeded，失败 $failed，待稳定上传 ${pendingStableFiles.size}，耗时 ${elapsed}ms")
        val (pendingParse, runningParse) = store.countParseTasksByStatus()
        emitProgress(
            LocalLibraryScanProgress(
                state = if (pendingParse > 0 || runningParse > 0) "parsing" else "idle",
                activeTaskId = null,
                taskType = mode,
                totalFiles = total,
                processedFiles = processed,
                succeededFiles = succeeded,
                failedFiles = failed,
                pendingParseTasks = pendingParse,
                runningParseTasks = runningParse,
                pendingUploadFiles = pendingStableFiles.size,
                lowDiskSpacePaused = lowDiskSpacePaused.get(),
                effectiveConcurrency = effectiveBackgroundConcurrency(settings),
                elapsedMs = elapsed,
                updatedAt = clock(),
            )
        )
    }

    /**
     * P0-4 修复：处理已索引文件内容变化。
     * - 若该书籍还有其它未变动的有效副本（无论发生变化的是原主文件还是非主副本）：
     *   先保证原书由完好副本担任主文件，再把“内容已变化”的文件拆分到独立新书（或匹配新哈希的已有书），
     *   **彻底禁止使用发生变化的副本覆盖原书籍信息、章节与阅读进度**！
     * - 若该文件是此书唯一有效文件：原地失效旧 EPUB 缓存、递增 `content_version`、清空旧章节索引、重置编码并重析。
     */
    private fun handleExistingFileContentChanged(
        existing: LocalLibraryStore.FileRecord,
        path: Path,
        relativePath: String,
        fileName: String,
        folderPath: String,
        format: String,
        size: Long,
        mtime: Long,
        newSha: String,
        settings: LocalLibrarySettings,
        taskId: String?,
        maxBytes: Long,
    ) {
        val otherCopies = store.listNonMissingFilesForBook(existing.bookId).filter { it.id != existing.id }
        if (otherCopies.isNotEmpty()) {
            if (existing.isPrimary) {
                store.promoteFileAsPrimary(existing.bookId, otherCopies.first().id)
            }
            val matchingOther = if (settings.autoDeduplicate) {
                store.findFilesBySha256(newSha).firstOrNull { it.status != "missing" && it.bookId != existing.bookId }
            } else null

            if (matchingOther != null) {
                store.reassignFileToExistingBook(existing.id, matchingOther.bookId, size, mtime, newSha)
                store.appendLog(taskId, "info", "重复文件内容变更后已改关联到匹配书籍（原书籍不受影响）：$relativePath")
            } else {
                val newBookId = UUID.randomUUID().toString()
                val meta = LocalLibraryMetadata.parseFilename(fileName, if (settings.autoCategorize) folderPath else "")
                val overLimit = size > maxBytes
                val coverKey = generatePlaceholderCover(newBookId, meta, settings)
                store.detachFileToNewBook(
                    fileId = existing.id,
                    newBookId = newBookId,
                    title = meta.title,
                    author = meta.author,
                    category = meta.category,
                    versionTag = meta.versionTag,
                    format = format,
                    fileSize = size,
                    fileMtime = mtime,
                    sha256 = newSha,
                    coverKey = coverKey,
                    coverContentType = if (coverKey != null) "image/svg+xml" else null,
                    parseStatus = if (overLimit) "failed" else "pending",
                )
                if (overLimit) {
                    store.updateBookParseStatus(newBookId, "failed", "文件大小超过配置上限（${settings.maxFileSizeMb}MB）")
                } else {
                    enqueueParseIfAllowed(newBookId, meta.title, settings, priority = 55)
                }
                store.appendLog(taskId, "info", "重复文件内容已变化，已自动拆分为独立书籍（原书籍完整保留）：$relativePath")
            }
            return
        }

        // 单文件书籍内容变化：安全失效旧 EPUB 缓存 + 递增 content_version + 清空旧章节与旧编码 + 入队重析
        runCatching { cacheManager.deleteBookCache(existing.bookId, skipIfActive = true) }
        store.markFileModifiedForReparse(existing.id, existing.bookId, size, mtime, newSha)
        enqueueParseIfAllowed(existing.bookId, fileName, settings, priority = 55)
    }

    /**
     * P1-7：严格上传稳定性检测（独立等待队列，绝不仅凭旧 mtime 直接认定上传完成！）：
     * - 任何新发现或大小/mtime 变动的文件，必须经过至少一个完整 `stableWaitMs` 周期的连续观察，
     *   期间 `size > 0` 且 `size` 与 `mtime` 均未发生任何变化，才允许入库解析。
     * - 未稳定期间文件进入 [pendingStableFiles] 独立等待队列，由每 15 秒运行一次的 [stabilityWatcherLoop]
     *   自动复检并在满 60 秒后直接入库，无需等待下一次 30 分钟全目录扫描。
     */
    internal fun isFileStableForIndexing(
        relativePath: String,
        size: Long,
        mtime: Long,
        now: Long,
        stableWaitMs: Long,
        diskPath: Path? = null,
        fileName: String = relativePath.substringAfterLast('/'),
        folderPath: String = if (relativePath.contains('/')) relativePath.substringBeforeLast('/') else "",
        format: String = fileName.substringAfterLast('.', "txt").lowercase().let { if (it == "text") "txt" else it },
    ): Boolean {
        if (stableWaitMs <= 0L) {
            pendingStableFiles.remove(relativePath)
            return size > 0L
        }
        val prev = pendingStableFiles[relativePath]
        if (prev == null || size <= 0L || prev.lastSize != size || prev.lastMtime != mtime) {
            val resolvedPath = diskPath ?: runCatching { authorizedRealRoot().resolve(relativePath).normalize() }.getOrNull()
            if (resolvedPath != null) {
                pendingStableFiles[relativePath] = StabilityWatchEntry(
                    relativePath = relativePath,
                    diskPath = resolvedPath,
                    fileName = fileName,
                    folderPath = folderPath,
                    format = format,
                    lastSize = size,
                    lastMtime = mtime,
                    firstObservedAt = now,
                    lastCheckedAt = now,
                )
            }
            return false
        }
        prev.lastCheckedAt = now
        val stableDuration = now - prev.firstObservedAt
        if (stableDuration >= stableWaitMs && size > 0L) {
            pendingStableFiles.remove(relativePath)
            return true
        }
        return false
    }

    /** P1-7：独立上传稳定性巡检循环（默认每 15 秒检查一次等待队列，稳定满 60 秒自动入库，无需等待 30 分钟全扫描）。 */
    private suspend fun stabilityWatcherLoop() {
        while (scope.isActive) {
            delay(stabilityCheckIntervalMs.coerceAtLeast(50L))
            if (!paused.get() && pendingStableFiles.isNotEmpty()) {
                runCatching { processStabilityWatchQueueOnce() }
            }
        }
    }

    /** 检查等待队列中的所有上传中文件，将完整稳定满 `fileStableWaitSeconds` 的文件自动入库并触发解析。 */
    suspend fun processStabilityWatchQueueOnce(): Int {
        if (pendingStableFiles.isEmpty()) return 0
        val settings = getSettings()
        val stableWaitMs = settings.fileStableWaitSeconds * 1000L
        val maxBytes = settings.maxFileSizeMb.toLong() * 1024L * 1024L
        val realAuthRoot = authorizedRealRoot()
        val now = clock()
        var ingested = 0

        for (entry in pendingStableFiles.values.toList()) {
            val targetPath = resolveSafeBookFile(entry.relativePath)
            if (targetPath == null || !Files.isRegularFile(targetPath)) {
                pendingStableFiles.remove(entry.relativePath)
                continue
            }
            val liveSize = runCatching { Files.size(targetPath) }.getOrDefault(0L)
            val liveMtime = runCatching { Files.getLastModifiedTime(targetPath).toMillis() }.getOrDefault(0L)
            if (!isFileStableForIndexing(entry.relativePath, liveSize, liveMtime, now, stableWaitMs, targetPath, entry.fileName, entry.folderPath, entry.format)) {
                continue
            }
            // 文件已完整稳定，独立入库（无需等待下一次 30 分钟全目录扫描）
            runCatching {
                val existing = store.findFileByRelativePath(entry.relativePath)
                indexSingleFileNow(
                    existing = existing,
                    path = targetPath,
                    relativePath = entry.relativePath,
                    fileName = entry.fileName,
                    folderPath = entry.folderPath,
                    format = entry.format,
                    size = liveSize,
                    mtime = liveMtime,
                    settings = settings,
                    realAuthRoot = realAuthRoot,
                    maxBytes = maxBytes,
                    mode = "incremental",
                    taskId = null,
                    now = now,
                )
                ingested++
                store.appendLog(null, "info", "上传文件已稳定满 ${settings.fileStableWaitSeconds} 秒并自动入库：${entry.relativePath}")
            }.onFailure { err ->
                store.appendLog(null, "error", "稳定上传文件自动入库失败：${entry.relativePath} - ${err.message}")
            }
        }

        if (ingested > 0) {
            runCatching { store.rebuildCategories() }
            if (settings.autoDeduplicate) {
                runCatching { store.detectSuspectedDuplicates() }
            }
            parseSignal.trySend(Unit)
            emitProgress(getCurrentProgress())
        }
        return ingested
    }

    /** 索引单个已稳定文件（供主扫描循环与独立上传稳定队列共用），返回关联的 fileId（若有）。 */
    private fun indexSingleFileNow(
        existing: LocalLibraryStore.FileRecord?,
        path: Path,
        relativePath: String,
        fileName: String,
        folderPath: String,
        format: String,
        size: Long,
        mtime: Long,
        settings: LocalLibrarySettings,
        realAuthRoot: Path,
        maxBytes: Long,
        mode: String,
        taskId: String?,
        now: Long,
    ): Pair<Long?, Boolean> {
        if (existing != null) {
            val unchanged = existing.fileSize == size && existing.fileMtime == mtime
            if (unchanged && mode != "rebuild") {
                if (existing.status == "missing") {
                    store.touchFileActive(existing.id, existing.bookId, now, keepDuplicateStatus = !existing.isPrimary)
                }
                if (mode == "full") {
                    val b = store.getBook(existing.bookId)
                    if (b != null && b.parseStatus != "parsed") {
                        enqueueParseIfAllowed(b.id, b.title, settings, priority = 50)
                    }
                }
                return existing.id to true
            } else if (mode == "rebuild") {
                val sha = computeSha256Tracked(path)
                if (existing.sha256 != null && existing.sha256 != sha) {
                    handleExistingFileContentChanged(existing, path, relativePath, fileName, folderPath, format, size, mtime, sha, settings, taskId, maxBytes)
                } else if (!existing.isPrimary && store.listNonMissingFilesForBook(existing.bookId).any { it.id != existing.id }) {
                    store.touchFileActive(existing.id, existing.bookId, now, size, mtime, keepDuplicateStatus = true)
                } else {
                    runCatching { cacheManager.deleteBookCache(existing.bookId, skipIfActive = true) }
                    store.markFileModifiedForReparse(existing.id, existing.bookId, size, mtime, sha)
                    store.enqueueTask("reparse_book", existing.bookId, fileName, priority = 60, maxRetries = settings.maxRetries)
                    parseSignal.trySend(Unit)
                }
                return existing.id to true
            } else {
                val sha = computeSha256Tracked(path)
                if (existing.sha256 != null && existing.sha256 == sha) {
                    store.touchFileActive(
                        fileId = existing.id,
                        bookId = existing.bookId,
                        now = now,
                        fileSize = size,
                        fileMtime = mtime,
                        keepDuplicateStatus = !existing.isPrimary,
                    )
                } else {
                    handleExistingFileContentChanged(existing, path, relativePath, fileName, folderPath, format, size, mtime, sha, settings, taskId, maxBytes)
                }
                return existing.id to true
            }
        }

        // 新路径
        val sha = if (size <= maxBytes) computeSha256Tracked(path) else null
        val meta = LocalLibraryMetadata.parseFilename(
            fileName,
            if (settings.autoCategorize) folderPath else "",
        )
        val sameHashFiles = if (sha != null) store.findFilesBySha256(sha) else emptyList()
        val movedCandidate = sameHashFiles.firstOrNull { candidate ->
            candidate.status == "missing" || !Files.exists(realAuthRoot.resolve(candidate.relativePath))
        }

        if (movedCandidate != null) {
            store.updateFileMovedOrRenamed(
                fileId = movedCandidate.id,
                bookId = movedCandidate.bookId,
                newRelativePath = relativePath,
                newFileName = fileName,
                newFolderPath = folderPath,
                fileSize = size,
                fileMtime = mtime,
                sha256 = sha,
                newMeta = meta,
                autoCategorize = settings.autoCategorize,
            )
            store.appendLog(taskId, "info", "检测到文件移动/重命名并已保留阅读记录：${movedCandidate.relativePath} -> $relativePath")
            return movedCandidate.id to true
        } else if (sha != null && settings.autoDeduplicate && sameHashFiles.any { it.status != "missing" }) {
            val primary = sameHashFiles.first { it.status != "missing" }
            store.attachExactDuplicateFile(
                primaryBookId = primary.bookId,
                relativePath = relativePath,
                fileName = fileName,
                folderPath = folderPath,
                format = format,
                fileSize = size,
                fileMtime = mtime,
                sha256 = sha,
            )
            store.appendLog(taskId, "info", "检测到精确重复文件（跳过重复解析）：$relativePath")
            return null to true
        } else {
            val bookId = UUID.randomUUID().toString()
            val overLimit = size > maxBytes
            val coverKey = generatePlaceholderCover(bookId, meta, settings)
            store.insertScannedBook(
                bookId = bookId,
                title = meta.title,
                author = meta.author,
                category = meta.category,
                versionTag = meta.versionTag,
                format = format,
                fileSize = size,
                fileMtime = mtime,
                sha256 = sha,
                relativePath = relativePath,
                fileName = fileName,
                folderPath = folderPath,
                coverKey = coverKey,
                coverContentType = if (coverKey != null) "image/svg+xml" else null,
                parseStatus = if (overLimit) "failed" else "pending",
            )
            return if (overLimit) {
                store.updateBookParseStatus(bookId, "failed", "文件大小超过配置上限（${settings.maxFileSizeMb}MB）")
                null to false
            } else {
                if (settings.autoAddToShelf) {
                    store.addToBookshelf(bookId)
                }
                enqueueParseIfAllowed(bookId, meta.title, settings, priority = 50)
                null to true
            }
        }
    }

    private fun isPathWithinScope(relativePath: String, scopePrefix: String): Boolean {
        if (scopePrefix.isBlank()) return true
        val norm = relativePath.replace('\\', '/').trimStart('/')
        return norm == scopePrefix || norm.startsWith("$scopePrefix/")
    }

    private fun computeSha256Tracked(file: Path): String {
        sha256ComputeCount.incrementAndGet()
        return LocalLibraryParser.computeSha256(file)
    }

    private fun generatePlaceholderCover(
        bookId: String,
        meta: LocalLibraryMetadata.ExtractedMeta,
        settings: LocalLibrarySettings,
    ): String? {
        if (!settings.autoExtractCover) return null
        val svg = LocalBookParser.generateSvgCover(meta.title, meta.author.ifBlank { null })
        return coverCache.saveCoverBytes(
            bytes = svg.toByteArray(StandardCharsets.UTF_8),
            contentType = "image/svg+xml",
            book = CoverBookRef(meta.title, LocalBookParser.LOC_BOOK_SOURCE_ID, "local://lib/$bookId"),
        )
    }

    private fun enqueueParseIfAllowed(bookId: String, title: String, settings: LocalLibrarySettings, priority: Int) {
        if (settings.parseMode == "on_demand") return
        store.enqueueTask(
            taskType = "parse_book",
            targetId = bookId,
            targetName = title,
            priority = priority,
            maxRetries = settings.maxRetries,
        )
        parseSignal.trySend(Unit)
    }

    // ==================== 后台并发解析 Worker（P0-1/P0-3/P1-5/P1-6/P1-8/P1-11） ====================

    data class SystemLoadSnapshot(val normalizedCpuLoad: Double, val heapUsageRatio: Double)

    internal fun sampleSystemLoad(): SystemLoadSnapshot {
        val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        val cpus = osBean.availableProcessors.coerceAtLeast(1)
        val sysLoad = osBean.systemLoadAverage
        val normalizedCpu = if (sysLoad >= 0.0) (sysLoad / cpus.toDouble()).coerceIn(0.0, 2.0) else 0.0
        val rt = Runtime.getRuntime()
        val maxMem = rt.maxMemory().coerceAtLeast(1L)
        val usedMem = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        val heapRatio = (usedMem.toDouble() / maxMem.toDouble()).coerceIn(0.0, 1.0)
        return SystemLoadSnapshot(normalizedCpu, heapRatio)
    }

    /**
     * P1-6：真正区分 `full` / `hybrid` / `on_demand` 三种解析模式：
     * - `on_demand`：后台并发为 0（仅响应优先级 >= 90 的用户主动阅读/手动重析）；
     * - `full`：始终按用户配置并发数（1~4）全力执行；
     * - `hybrid`：扫描索引进行期间让路（后台并发 0，优先完成全库索引让用户立刻看到全部书籍）；
     *   有用户正在阅读或系统 CPU/堆内存压力高时自动降并发，保障阅读流畅。
     */
    internal fun effectiveBackgroundConcurrency(settings: LocalLibrarySettings = getSettings()): Int {
        val configured = settings.parseConcurrency.coerceIn(1, 4)
        return when (settings.parseMode) {
            "on_demand" -> 0
            "full" -> configured
            else -> { // hybrid
                if (activeScanTaskId.get() != null) return 0
                if (activeReaderCount.get() > 0) return 1
                val load = runCatching { systemLoadProvider() }.getOrDefault(SystemLoadSnapshot(0.0, 0.0))
                when {
                    load.normalizedCpuLoad >= 0.85 || load.heapUsageRatio >= 0.80 -> 1
                    load.normalizedCpuLoad >= 0.60 || load.heapUsageRatio >= 0.65 -> maxOf(1, configured - 1)
                    else -> configured
                }
            }
        }
    }

    private suspend fun <T> withParseSlot(isHighPriority: Boolean = false, block: suspend () -> T): T {
        while (true) {
            val settings = getSettings()
            val hardMax = settings.parseConcurrency.coerceIn(1, 4)
            val allowed = if (isHighPriority) hardMax else effectiveBackgroundConcurrency(settings).coerceIn(1, hardMax)
            val acquired = parseSlotMutex.withLock {
                val cur = activeParseSlots.get()
                if (cur < allowed) {
                    val next = activeParseSlots.incrementAndGet()
                    maxObservedParseConcurrency.accumulateAndGet(next, ::maxOf)
                    true
                } else {
                    false
                }
            }
            if (acquired) break
            delay(50)
        }
        return try {
            block()
        } finally {
            activeParseSlots.decrementAndGet()
            parseSignal.trySend(Unit)
        }
    }

    private suspend fun parseWorkerLoop() {
        while (scope.isActive) {
            if (paused.get()) {
                delay(250)
                continue
            }
            val settings = getSettings()
            val hardMax = settings.parseConcurrency.coerceIn(1, 4)
            val lowDisk = checkDiskSpaceTransition()
            val bgLimit = if (lowDisk) 0 else effectiveBackgroundConcurrency(settings)
            val minPriority = if (bgLimit > 0) Int.MIN_VALUE else 90
            val effectiveLimit = if (bgLimit > 0) bgLimit else hardMax

            val launched: Boolean = parseDispatchMutex.withLock {
                val currentActive = synchronized(activeParseJobs) { activeParseJobs.size }
                if (currentActive >= effectiveLimit || activeParseSlots.get() >= effectiveLimit) {
                    return@withLock false
                }
                // 磁盘空间不足时，禁止拉取后台新增解析任务（只允许用户显式打开的最高优先级阅读解析 >= 100 且仅限不写盘的 TXT）
                val claimFloor = if (lowDisk) 100 else minPriority
                val nextTask = runCatching { store.claimNextParseTask(minPriority = claimFloor) }.getOrNull() ?: return@withLock false
                val isHighPriority = nextTask.priority >= 90
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        withParseSlot(isHighPriority = isHighPriority) {
                            executeParseTask(nextTask, isReaderTriggered = nextTask.priority >= 100)
                        }
                    } finally {
                        synchronized(activeParseJobs) { activeParseJobs.remove(nextTask.id) }
                        parseSignal.trySend(Unit)
                    }
                }
                synchronized(activeParseJobs) { activeParseJobs[nextTask.id] = job }
                job.start()
                true
            }
            if (!launched) {
                kotlinx.coroutines.withTimeoutOrNull(250L) { parseSignal.receive() }
            }
        }
    }

    internal class StaleParseVersionException(message: String) : IllegalStateException(message)

    private suspend fun executeParseTask(
        task: LocalLibraryTaskItem,
        isReaderTriggered: Boolean = false,
    ): LocalLibraryBookItem? {
        val bookId = task.targetId
        if (bookId.isBlank()) {
            store.updateTaskProgress(task.id, status = "failed", errorMessage = "缺少书籍 ID", finished = true, skipIfCanceled = true)
            return null
        }
        val deferred = inFlightParses.computeIfAbsent(bookId) { CompletableDeferred() }
        try {
            if (store.isTaskCanceled(task.id) || canceledTaskIds.containsKey(task.id)) {
                throw CancellationException("任务已取消")
            }
            val parsed = parseBookInternal(
                bookId = bookId,
                forcedEncoding = null,
                customTocRegex = null,
                taskId = task.id,
                isReaderTriggered = isReaderTriggered,
            )
            store.updateTaskProgress(
                taskId = task.id,
                status = "completed",
                totalItems = 1,
                processedItems = 1,
                succeededItems = 1,
                finished = true,
                skipIfCanceled = true,
            )
            deferred.complete(parsed)
            return parsed
        } catch (t: Throwable) {
            if (t is StaleParseVersionException) {
                // P0-1：旧版本解析结果已安全丢弃；标记当前旧任务完成，并保证新版本重新进入解析队列
                store.updateTaskProgress(
                    taskId = task.id,
                    status = "completed",
                    errorMessage = t.message,
                    finished = true,
                    skipIfCanceled = true,
                )
                val settings = getSettings()
                store.enqueueTask("parse_book", bookId, task.targetName, priority = maxOf(task.priority, 60), maxRetries = settings.maxRetries)
                parseSignal.trySend(Unit)
                if (!deferred.isCompleted) deferred.completeExceptionally(t)
                return null
            }
            if (t is CancellationException) {
                // P0-3：任务被取消时绝不写库或标 parsed，保留书籍为 pending 以便后续继续
                if (!store.isTaskCanceled(task.id) && !canceledTaskIds.containsKey(task.id)) {
                    store.updateTaskProgress(task.id, status = "pending", skipIfCanceled = true)
                }
                val curBook = store.getBook(bookId)
                if (curBook != null && curBook.parseStatus == "parsing") {
                    store.updateBookParseStatus(bookId, "pending", null)
                }
                if (!deferred.isCompleted) deferred.completeExceptionally(t)
                throw t
            }
            val nextRetry = task.retryCount + 1
            val msg = t.message ?: t.javaClass.simpleName
            if (nextRetry <= task.maxRetries) {
                store.updateTaskProgress(task.id, status = "pending", retryCount = nextRetry, errorMessage = msg, skipIfCanceled = true)
                store.updateBookParseStatus(bookId, "pending", msg, incrementRetry = true)
                store.appendLog(task.id, "warn", "解析失败准备第 $nextRetry 次重试：${task.targetName} - $msg")
                parseSignal.trySend(Unit)
            } else {
                store.updateTaskProgress(task.id, status = "failed", retryCount = nextRetry, failedItems = 1, errorMessage = msg, finished = true, skipIfCanceled = true)
                store.updateBookParseStatus(bookId, "failed", msg, incrementRetry = true)
                store.appendLog(task.id, "error", "解析失败（已达重试上限）：${task.targetName} - $msg")
            }
            if (!deferred.isCompleted) deferred.completeExceptionally(t)
            return null
        } finally {
            canceledTaskIds.remove(task.id)
            inFlightParses.remove(bookId, deferred)
        }
    }

    /**
     * P1-11 & P1-6：用户主动阅读与后台解析共用同一解析任务与并发配额，用户阅读始终享有最高优先级 100。
     */
    suspend fun ensureBookParsedForReader(bookId: String): LocalLibraryBookItem {
        inFlightParses[bookId]?.let { existing ->
            return try {
                existing.await()
            } catch (_: StaleParseVersionException) {
                ensureBookParsedForReader(bookId)
            }
        }

        val book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在：$bookId")
        val settings = getSettings()
        val deferred = inFlightParses.computeIfAbsent(bookId) { CompletableDeferred() }

        val task = store.enqueueTask(
            taskType = "parse_book",
            targetId = bookId,
            targetName = book.title,
            priority = 100,
            maxRetries = settings.maxRetries,
        )

        if (started && !paused.get()) {
            parseSignal.trySend(Unit)
            while (true) {
                val done = try {
                    kotlinx.coroutines.withTimeoutOrNull(250L) { deferred.await() }
                } catch (_: StaleParseVersionException) {
                    return ensureBookParsedForReader(bookId)
                }
                if (done != null) return done
                if (deferred.isCompleted) {
                    return try {
                        deferred.await()
                    } catch (_: StaleParseVersionException) {
                        ensureBookParsedForReader(bookId)
                    }
                }

                val curTask = store.getTask(task.id)
                when (curTask?.status) {
                    null, "completed" -> {
                        val latest = store.getBook(bookId) ?: book
                        deferred.complete(latest)
                        inFlightParses.remove(bookId, deferred)
                        return latest
                    }
                    "failed" -> {
                        val err = IllegalStateException(curTask.errorMessage ?: "解析失败")
                        deferred.completeExceptionally(err)
                        inFlightParses.remove(bookId, deferred)
                        throw err
                    }
                    "canceled" -> {
                        val err = CancellationException("解析任务已取消")
                        deferred.completeExceptionally(err)
                        inFlightParses.remove(bookId, deferred)
                        throw err
                    }
                    "paused" -> break
                    else -> {
                        if (paused.get()) break
                        parseSignal.trySend(Unit)
                    }
                }
            }
        }

        val claimed = store.claimSpecificParseTask(bookId)
        if (claimed != null) {
            return withParseSlot(isHighPriority = true) {
                executeParseTask(claimed, isReaderTriggered = true) ?: store.getBook(bookId) ?: book
            }
        }
        val latest = store.getBook(bookId) ?: book
        val latestVersion = store.getBookContentVersion(bookId)
        val latestChapters = store.listChapters(bookId)
        if (latest.parseStatus == "parsed" && latestChapters.isNotEmpty() && latestChapters.all { it.fileVersion == latestVersion }) {
            deferred.complete(latest)
            inFlightParses.remove(bookId, deferred)
            return latest
        }
        return if (inFlightParses[bookId] != null && inFlightParses[bookId] !== deferred) {
            inFlightParses[bookId]!!.await()
        } else {
            withParseSlot(isHighPriority = true) {
                executeParseTask(task, isReaderTriggered = true) ?: store.getBook(bookId) ?: book
            }
        }
    }

    /**
     * P0-3 修复：解析/读取前定位有效主文件；若主文件在磁盘上消失但存在有效副本，自动提升有效副本为主文件。
     */
    private fun resolvePrimaryFileOrPromote(bookId: String): Pair<LocalLibraryStore.FileRecord, Path>? {
        val candidates = store.listNonMissingFilesForBook(bookId)
        if (candidates.isEmpty()) return null
        val missingIds = mutableListOf<Long>()
        for (cand in candidates) {
            val resolved = resolveSafeBookFile(cand.relativePath)
            if (resolved != null) {
                if (missingIds.isNotEmpty() || !cand.isPrimary || cand.status != "active") {
                    val promoted = store.promoteFileAsPrimary(bookId, cand.id, missingIds) ?: cand
                    return promoted to resolved
                }
                return cand to resolved
            } else {
                missingIds.add(cand.id)
            }
        }
        if (missingIds.isNotEmpty()) {
            store.markFilesMissing(missingIds)
        }
        return null
    }

    /**
     * 解析单本书（P0-1 版本与文件快照校验 + EPUB 临时目录原子切换；P0-3 协作取消；P1-4 区分自动/手动编码；P1-5 活跃解析锁）。
     */
    suspend fun parseBookInternal(
        bookId: String,
        forcedEncoding: String? = null,
        customTocRegex: String? = null,
        taskId: String? = null,
        isReaderTriggered: Boolean = false,
    ): LocalLibraryBookItem = withContext(Dispatchers.IO) {
        val lock = parseBookLocks.computeIfAbsent(bookId) { Mutex() }
        lock.withLock {
            val cancelEpochAtStart = parseCancelEpoch.get()
            fun isTaskOrRunCanceled(): Boolean {
                if (!coroutineContext.isActive) return true
                if (!isReaderTriggered && parseCancelEpoch.get() != cancelEpochAtStart) return true
                if (taskId != null && (canceledTaskIds.containsKey(taskId) || store.isTaskCanceled(taskId))) return true
                return false
            }
            fun checkCancel() {
                if (isTaskOrRunCanceled()) throw CancellationException("解析任务已取消")
            }

            checkCancel()
            cacheManager.acquireParsing(bookId)
            var stagingDir: Path? = null
            var stagingSwapped = false
            try {
                val book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在：$bookId")
                val (fileRec, filePath) = resolvePrimaryFileOrPromote(bookId)
                    ?: run {
                        store.updateBookParseStatus(bookId, "missing", "原始文件不存在或不可访问")
                        throw IllegalStateException("原始文件不存在或不可访问")
                    }
                val settings = getSettings()
                val maxBytes = settings.maxFileSizeMb.toLong() * 1024L * 1024L

                // P0-1：解析开始前快照预期版本、文件大小与修改时间
                val expectedContentVersion = store.getBookContentVersion(bookId)
                val expectedFileSize = Files.size(filePath)
                val expectedFileMtime = Files.getLastModifiedTime(filePath).toMillis()
                val expectedSha = fileRec.sha256

                if (expectedFileSize > maxBytes) {
                    val err = "文件大小 (${expectedFileSize / 1024 / 1024}MB) 超过配置上限 (${settings.maxFileSizeMb}MB)"
                    store.updateBookParseStatus(bookId, "failed", err)
                    throw IllegalArgumentException(err)
                }

                val isEpub = book.format.equals("epub", ignoreCase = true)
                if (isEpub && !isReaderTriggered && checkDiskSpaceTransition()) {
                    throw IllegalStateException("磁盘剩余空间不足（阈值 ${settings.minFreeDiskGb}GB），已暂停新建 EPUB 解析缓存")
                }

                checkCancel()
                parseExecutionCount.incrementAndGet()
                store.updateBookParseStatus(bookId, "parsing", null)

                // P1-4：仅使用用户手动指定编码；自动检测的编码不作为强制编码沿用
                val useEncoding = forcedEncoding?.takeIf { it.isNotBlank() }
                    ?: if (book.manualEncoding && book.encoding.isNotBlank()) book.encoding else null
                val useRegex = customTocRegex?.takeIf { it.isNotBlank() }
                    ?: book.customTocRegex?.takeIf { it.isNotBlank() }
                    ?: settings.customTocRegex.takeIf { it.isNotBlank() }

                val result = if (isEpub) {
                    val createdStage = cacheManager.createStagingDir(bookId)
                    stagingDir = createdStage
                    LocalLibraryParser.indexEpubFile(
                        bookId = bookId,
                        file = filePath,
                        epubCacheDir = createdStage,
                        extractCover = settings.autoExtractCover,
                        contentVersion = expectedContentVersion,
                        cancelCheck = ::checkCancel,
                    )
                } else {
                    LocalLibraryParser.indexTxtFile(
                        file = filePath,
                        forcedEncoding = useEncoding,
                        customTocRegex = useRegex,
                        cancelCheck = ::checkCancel,
                    )
                }

                // 供回归测试在「解析完成、提交写库前」注入并发文件修改或任务取消
                parseMidpointHook?.invoke(bookId)
                checkCancel()

                // P0-1：写入前再次校验磁盘原始文件大小与 mtime 是否在解析期间发生变化
                if (!Files.isRegularFile(filePath)) {
                    throw StaleParseVersionException("解析期间原始文件已消失，丢弃旧解析结果")
                }
                val liveSize = Files.size(filePath)
                val liveMtime = Files.getLastModifiedTime(filePath).toMillis()
                if (liveSize != expectedFileSize || liveMtime != expectedFileMtime) {
                    val liveSha = computeSha256Tracked(filePath)
                    if (expectedSha == null || liveSha != expectedSha) {
                        val dbNowVersion = store.getBookContentVersion(bookId)
                        if (dbNowVersion == expectedContentVersion) {
                            store.markFileModifiedForReparse(fileRec.id, bookId, liveSize, liveMtime, liveSha)
                        }
                        store.appendLog(taskId, "warn", "解析期间原始文件发生变化，已丢弃旧结果并重新入队：${fileRec.relativePath}")
                        throw StaleParseVersionException("解析期间文件内容变化（size/mtime/hash 变动），丢弃旧解析结果")
                    }
                }

                var coverKey: String? = null
                var coverType: String? = null
                if (result.coverBytes != null && result.coverBytes.isNotEmpty()) {
                    val ct = result.coverContentType ?: "image/jpeg"
                    val savedCover = runCatching {
                        coverCache.saveCoverBytes(
                            bytes = result.coverBytes,
                            contentType = ct,
                            book = CoverBookRef(result.title ?: book.title, LocalBookParser.LOC_BOOK_SOURCE_ID, book.bookUrl),
                        )
                    }.onFailure { err ->
                        store.appendLog(taskId, "warn", "保存封面失败（已跳过封面，不影响正文解析）：${fileRec.relativePath} - ${err.message}")
                    }.getOrNull()
                    if (savedCover != null) {
                        coverKey = savedCover
                        coverType = ct
                    }
                }

                // P0-1 & P0-3：在 SQLite 写事务内校验 expectedContentVersion 与取消状态，并在提交前原子切换 EPUB 缓存
                var swapHandle: LocalLibraryCacheManager.StagedCacheSwapHandle? = null
                val stageForSwap = stagingDir
                val outcome = store.saveParseResult(
                    bookId = bookId,
                    indexResult = result,
                    coverKey = coverKey,
                    coverContentType = coverType,
                    expectedContentVersion = expectedContentVersion,
                    taskId = taskId,
                    isExternalCanceled = ::isTaskOrRunCanceled,
                    onBeforeCommit = if (isEpub && stageForSwap != null) {
                        {
                            swapHandle = cacheManager.swapStagingToLive(bookId, stageForSwap, expectedContentVersion)
                            stagingSwapped = true
                        }
                    } else null,
                    onAfterRollback = {
                        swapHandle?.rollbackSwap()
                        stagingSwapped = false
                    },
                )

                when (outcome) {
                    LocalLibraryStore.SaveParseOutcome.COMMITTED -> {
                        swapHandle?.commitSwap()
                        if (isEpub) {
                            runCatching { enforceCacheQuota(protectBookId = bookId) }
                        }
                        store.getBook(bookId) ?: book
                    }
                    LocalLibraryStore.SaveParseOutcome.STALE_VERSION -> {
                        store.appendLog(taskId, "warn", "提交解析结果时检测到版本冲突（期望 v$expectedContentVersion），已丢弃旧结果并安排新版本解析")
                        throw StaleParseVersionException("数据库 content_version 已变更（期望 v$expectedContentVersion）")
                    }
                    LocalLibraryStore.SaveParseOutcome.CANCELED -> {
                        throw CancellationException("提交前检测到解析任务已取消，已回滚并丢弃结果")
                    }
                    LocalLibraryStore.SaveParseOutcome.NOT_FOUND -> {
                        throw IllegalArgumentException("本地书籍已被移除：$bookId")
                    }
                }
            } finally {
                if (!stagingSwapped && stagingDir != null) {
                    cacheManager.cleanupStagingDir(stagingDir)
                }
                cacheManager.releaseParsing(bookId)
            }
        }
    }

    /** 重新解析单本书（支持手动指定编码、自动重新识别编码或自定义章节正则）。 */
    fun requestReparseBook(bookId: String, req: LocalLibraryReparseRequest): LocalLibrarySimpleResponse {
        val book = store.getBook(bookId) ?: return LocalLibrarySimpleResponse(ok = false, message = "书籍不存在")
        if (req.redetectEncoding || req.encoding?.trim()?.equals("auto", ignoreCase = true) == true) {
            store.setBookEncodingOverride(bookId, null)
        } else if (!req.encoding.isNullOrBlank()) {
            store.setBookEncodingOverride(bookId, req.encoding)
        }
        if (req.customTocRegex != null) {
            store.editBook(bookId, LocalLibraryBookEditRequest(customTocRegex = req.customTocRegex))
        }
        runCatching { cacheManager.deleteBookCache(bookId, skipIfActive = true) }
        store.updateBookParseStatus(bookId, "pending", null)
        val task = store.enqueueTask(
            taskType = "reparse_book",
            targetId = bookId,
            targetName = book.title,
            priority = req.priority.coerceIn(50, 100),
            maxRetries = getSettings().maxRetries,
        )
        parseSignal.trySend(Unit)
        return LocalLibrarySimpleResponse(ok = true, message = "已加入重新解析队列", taskId = task.id)
    }

    // ==================== 统一阅读器接口（P0-2/P0-3/P1-5/P1-8/P1-11/P1-12） ====================

    fun extractLibraryBookId(bookUrl: String): String? {
        if (!bookUrl.startsWith("local://lib/")) return null
        val rest = bookUrl.removePrefix("local://lib/")
        return rest.substringBefore('/').takeIf { it.isNotBlank() }
    }

    fun getBookDetailsForReader(bookId: String): BookDetails? {
        val book = store.getBook(bookId) ?: return null
        return BookDetails(
            sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
            name = book.title,
            author = book.author.ifBlank { null },
            intro = book.intro,
            coverUrl = book.coverUrl,
            tocUrl = "${book.bookUrl}/toc",
            bookKind = "local",
        )
    }

    /**
     * P0-2 & P0-4 修复：检查磁盘文件是否已在扫描间隔内被更新；
     * - 若变化的文件属于多副本重复书且磁盘上仍有原哈希完好副本，自动提升完好副本保护原书；
     * - 否则失效旧章节索引与 EPUB 缓存并递增 `content_version`。
     */
    private fun checkLiveFileFreshness(bookId: String, fileRec: LocalLibraryStore.FileRecord, filePath: Path): Pair<Boolean, Path> {
        val diskSize = Files.size(filePath)
        val diskMtime = Files.getLastModifiedTime(filePath).toMillis()
        if (diskSize == fileRec.fileSize && diskMtime == fileRec.fileMtime) return true to filePath
        val sha = computeSha256Tracked(filePath)
        if (fileRec.sha256 != null && fileRec.sha256 == sha) {
            store.touchFileActive(fileRec.id, bookId, clock(), fileSize = diskSize, fileMtime = diskMtime, keepDuplicateStatus = !fileRec.isPrimary)
            return true to filePath
        }
        val otherCopies = store.listNonMissingFilesForBook(bookId).filter { it.id != fileRec.id }
        if (otherCopies.isNotEmpty() && fileRec.sha256 != null) {
            val intact = otherCopies.firstNotNullOfOrNull { cand ->
                val candPath = resolveSafeBookFile(cand.relativePath) ?: return@firstNotNullOfOrNull null
                val candSize = runCatching { Files.size(candPath) }.getOrNull() ?: return@firstNotNullOfOrNull null
                if (candSize == cand.fileSize && computeSha256Tracked(candPath) == fileRec.sha256) cand to candPath else null
            }
            if (intact != null) {
                store.promoteFileAsPrimary(bookId, intact.first.id)
                return true to intact.second
            }
        }
        runCatching { cacheManager.deleteBookCache(bookId, skipIfActive = false) }
        store.markFileModifiedForReparse(fileRec.id, bookId, diskSize, diskMtime, sha)
        return false to filePath
    }

    /** 获取章节目录：校验 `content_version == file_version` 与磁盘文件新鲜度，不一致或未解析时通过共享解析任务刷新。 */
    suspend fun getBookChaptersForReader(bookId: String): List<Chapter> {
        activeReaderCount.incrementAndGet()
        cacheManager.acquireReading(bookId)
        try {
            var book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在")
            val resolved = resolvePrimaryFileOrPromote(bookId)
            val fileFresh = if (resolved != null) checkLiveFileFreshness(bookId, resolved.first, resolved.second).first else true
            if (!fileFresh) {
                book = store.getBook(bookId) ?: book
            }

            val currentVersion = store.getBookContentVersion(bookId)
            var chapters = store.listChapters(bookId)
            val versionMismatch = chapters.isNotEmpty() && chapters.any { it.fileVersion != currentVersion }
            val needsParse = chapters.isEmpty() || versionMismatch || !fileFresh || book.parseStatus == "pending"

            if (needsParse && book.parseStatus != "missing") {
                ensureBookParsedForReader(bookId)
                chapters = store.listChapters(bookId)
            }
            return chapters.map { ch ->
                Chapter(
                    index = ch.chapterIndex,
                    title = ch.title,
                    url = "local://lib/$bookId/chapter/${ch.chapterIndex}",
                )
            }
        } finally {
            cacheManager.releaseReading(bookId)
            activeReaderCount.decrementAndGet()
        }
    }

    /**
     * 统一正文读取接口：
     * - P0-2：严格校验 `content_version == chapter.file_version` 与磁盘文件新鲜度；
     * - P0-3：主文件缺失时自动提升有效副本；
     * - P1-5：持有活跃阅读锁，防止阅读过程中被并发 LRU 清理；
     * - P1-8：磁盘剩余空间不足时仍允许 TXT 直接读与 EPUB 内存按需解压阅读（不写新缓存）；
     * - P1-12：绝不直接更新阅读进度。
     */
    suspend fun readChapterContentForReader(
        bookId: String,
        chapterUrl: String,
        runner: RuleRunner,
    ): ChapterContent {
        activeReaderCount.incrementAndGet()
        cacheManager.acquireReading(bookId)
        try {
            var book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在")
            val chapterIndex = chapterUrl.substringAfterLast('/').toIntOrNull() ?: 0
            val (fileRec, initialFilePath) = resolvePrimaryFileOrPromote(bookId)
                ?: throw IllegalStateException("原始小说文件缺失或不可访问")

            val (fileFresh, activeFilePath) = checkLiveFileFreshness(bookId, fileRec, initialFilePath)
            if (!fileFresh) {
                book = store.getBook(bookId) ?: book
            }

            var currentVersion = store.getBookContentVersion(bookId)
            var chapter = store.getChapter(bookId, chapterIndex)
            val staleChapter = chapter == null || chapter.fileVersion != currentVersion || !fileFresh || book.parseStatus == "pending"

            if (staleChapter && book.parseStatus != "missing") {
                ensureBookParsedForReader(bookId)
                book = store.getBook(bookId) ?: book
                currentVersion = store.getBookContentVersion(bookId)
                chapter = store.getChapter(bookId, chapterIndex)
            }

            val ch = chapter ?: throw IllegalStateException("本地章节不存在：$chapterIndex")
            val rawText = if (book.format.equals("epub", ignoreCase = true)) {
                val cacheDir = cacheManager.resolveValidatedBookCacheDir(bookId)
                val cacheValid = LocalLibraryParser.isEpubCacheValid(cacheDir, currentVersion)
                val cacheFile = cacheDir.resolve("chapters").resolve("${ch.chapterIndex}.txt")
                if (cacheValid && Files.isRegularFile(cacheFile)) {
                    cacheManager.touchBookAccess(bookId, clock())
                    Files.readString(cacheFile, StandardCharsets.UTF_8)
                } else if (!ch.epubHref.isNullOrBlank()) {
                    val allowCacheWrite = !checkDiskSpaceTransition()
                    if (allowCacheWrite && !cacheValid && Files.exists(cacheDir)) {
                        runCatching { cacheManager.deleteBookCache(bookId, skipIfActive = false) }
                    }
                    val text = LocalLibraryParser.readEpubChapterOnDemand(
                        bookId = bookId,
                        file = activeFilePath,
                        chapterIndex = ch.chapterIndex,
                        epubHref = ch.epubHref,
                        epubCacheDir = cacheDir,
                        expectedVersion = currentVersion,
                        allowCacheWrite = allowCacheWrite,
                        onBytesWritten = { added -> cacheManager.recordBookCacheDelta(bookId, added, clock()) },
                    )
                    if (allowCacheWrite) {
                        runCatching { enforceCacheQuota(protectBookId = bookId) }
                    }
                    text
                } else {
                    ensureBookParsedForReader(bookId)
                    if (Files.isRegularFile(cacheFile)) Files.readString(cacheFile, StandardCharsets.UTF_8) else ""
                }
            } else {
                LocalLibraryParser.readTxtChapter(
                    file = activeFilePath,
                    startOffset = ch.startOffset,
                    endOffset = ch.endOffset,
                    encoding = ch.encoding ?: book.encoding.ifBlank { "UTF-8" },
                )
            }

            val rules = database.getEnabledReplaceRulesForScope(book.title, "local://")
            return if (rules.isNotEmpty()) {
                val jsSandbox = JsSandbox(runner)
                val cleaned = ContentProcessor.processContent(rawText, rules, jsSandbox = jsSandbox, bookName = book.title, chapterTitle = ch.title)
                val cleanedTitle = ContentProcessor.processTitle(ch.title, rules, jsSandbox = jsSandbox, bookName = book.title)
                ChapterContent(title = cleanedTitle, content = cleaned)
            } else {
                ChapterContent(title = ch.title, content = rawText)
            }
        } finally {
            cacheManager.releaseReading(bookId)
            activeReaderCount.decrementAndGet()
        }
    }

    /** 读取 EPUB 提取的正文图片资产（防路径穿越 + 活跃阅读保护 + 更新 LRU 访问时间）。 */
    fun resolveEpubAsset(bookId: String, assetName: String): Path? {
        if (!cacheManager.isValidBookId(bookId) || assetName.contains('/') || assetName.contains('\\') || assetName.contains("..")) return null
        val bookCacheDir = runCatching { cacheManager.resolveValidatedBookCacheDir(bookId) }.getOrNull() ?: return null
        val target = bookCacheDir.resolve("assets").resolve(assetName).normalize()
        if (!target.startsWith(bookCacheDir) || Files.isSymbolicLink(target) || !Files.isRegularFile(target)) return null
        cacheManager.touchBookAccess(bookId, clock())
        return target
    }

    /** P2-15：小说只读完整性检测（识别缺失章节、重复章节、空章节与疑似乱码，绝不修改原文件）。 */
    fun checkBookIntegrity(bookId: String): LocalLibraryIntegrityReport? {
        val book = store.getBook(bookId) ?: return null
        val chapters = store.listChapters(bookId)
        val primaryFile = resolvePrimaryFileOrPromote(bookId)?.second
        val epubDir = if (book.format.equals("epub", ignoreCase = true)) {
            runCatching { cacheManager.resolveValidatedBookCacheDir(bookId) }.getOrNull()
        } else null
        return LocalLibraryIntegrityChecker.inspectBook(
            book = book,
            chapters = chapters,
            sourceFile = primaryFile,
            epubCacheDir = epubDir,
            now = clock(),
        )
    }

    // ==================== 批量操作（含 P2-14 批量重新识别编码与重析） ====================

    fun executeBatch(req: LocalLibraryBatchRequest): LocalLibraryBatchResult {
        var affected = 0
        var skipped = 0
        val settings = getSettings()
        for (bookId in req.bookIds.distinct()) {
            when (req.action) {
                "add_shelf" -> if (store.addToBookshelf(bookId)) affected++
                "remove_shelf" -> { store.removeFromBookshelf(bookId); affected++ }
                "favorite" -> { store.setFavorite(bookId, true); affected++ }
                "unfavorite" -> { store.setFavorite(bookId, false); affected++ }
                "mark_read" -> { store.setReadStatus(bookId, "finished"); affected++ }
                "mark_unread" -> { store.setReadStatus(bookId, "unread"); affected++ }
                "reparse" -> {
                    val b = store.getBook(bookId)
                    if (b != null) {
                        if (!req.encoding.isNullOrBlank()) {
                            store.setBookEncodingOverride(bookId, req.encoding)
                        }
                        runCatching { cacheManager.deleteBookCache(bookId, skipIfActive = true) }
                        store.updateBookParseStatus(bookId, "pending", null)
                        store.enqueueTask("reparse_book", bookId, b.title, priority = 70, maxRetries = settings.maxRetries)
                        parseSignal.trySend(Unit)
                        affected++
                    }
                }
                "redetect_encoding" -> {
                    // P2-14：批量清空手动/旧编码（或应用指定编码）并重新解析
                    val b = store.getBook(bookId)
                    if (b != null) {
                        store.setBookEncodingOverride(bookId, req.encoding?.takeIf { it.isNotBlank() })
                        runCatching { cacheManager.deleteBookCache(bookId, skipIfActive = true) }
                        store.updateBookParseStatus(bookId, "pending", null)
                        store.enqueueTask("reparse_book", bookId, b.title, priority = 75, maxRetries = settings.maxRetries)
                        parseSignal.trySend(Unit)
                        affected++
                    }
                }
                "clear_cache" -> {
                    if (!cacheManager.isValidBookId(bookId) || store.getBook(bookId) == null) {
                        skipped++
                    } else {
                        val freed = runCatching { cacheManager.deleteBookCache(bookId, skipIfActive = true) }.getOrNull()
                        if (freed != null) affected++ else skipped++
                    }
                }
            }
        }
        if (req.action == "clear_cache" && started) {
            scope.launch { runCatching { refreshStorageMetrics(force = true) } }
        }
        val extra = if (skipped > 0) "（跳过 $skipped 本无效或活跃书籍）" else ""
        return LocalLibraryBatchResult(affected = affected, message = "已处理 $affected 本书籍$extra")
    }

    // ==================== P1-5 定时缓存校准/LRU & P1-8 磁盘空间保护 & 定时统计 ====================

    private suspend fun maintenanceLoop() {
        runCatching { cacheManager.pruneStaleStagingDirs() }
        runCatching { cacheManager.calibrateCacheIndex() }
        runCatching { refreshStorageMetrics(force = true) }
        var tick = 0
        while (scope.isActive) {
            delay(60_000L)
            tick++
            runCatching { checkDiskSpaceTransition() }
            runCatching { refreshStorageMetrics(force = true) }
            if (tick % 5 == 0) {
                runCatching { cacheManager.pruneStaleStagingDirs() }
                runCatching { cacheManager.calibrateCacheIndex() }
                runCatching { enforceCacheQuota() }
            }
        }
    }

    private fun checkDiskSpaceTransition(): Boolean {
        val settings = getSettings()
        val low = cacheManager.isLowDiskSpace(settings.minFreeDiskGb)
        val prev = lowDiskSpacePaused.getAndSet(low)
        if (low && !prev) {
            val (_, usable) = cacheManager.getDataDiskSpace()
            store.appendLog(
                null,
                "warn",
                "数据卷剩余空间不足（当前 ${usable / 1024 / 1024}MB < 阈值 ${settings.minFreeDiskGb}GB），已自动暂停新增后台解析与缓存写入（正常阅读不受影响）",
            )
            emitProgress(getCurrentProgress())
        } else if (!low && prev) {
            store.appendLog(null, "info", "数据卷剩余空间已恢复至安全阈值以上，自动恢复后台解析任务")
            parseSignal.trySend(Unit)
            emitProgress(getCurrentProgress())
        }
        return low
    }

    fun isLowDiskSpace(): Boolean = checkDiskSpaceTransition()

    /**
     * P1-5：基于增量容量统计的单实例 LRU 缓存配额控制（绝不每解析一本就遍历全部目录，绝不清理正在解析/阅读中的书籍）。
     */
    fun enforceCacheQuota(protectBookId: String? = null): LocalLibraryCacheCleanupResult {
        val settings = getSettings()
        val res = cacheManager.enforceCacheQuotaIfNeeded(settings.cacheQuotaGb, protectBookId)
        if (res.affectedBooks > 0) {
            store.appendLog(null, "info", "触发缓存容量上限自动 LRU 清理：淘汰 ${res.affectedBooks} 本最久未访问 EPUB 缓存，释放 ${res.freedBytes / 1024}KB")
            cachedStorage.set(null)
        }
        return res
    }

    /** 刷新磁盘占用与空间统计并写入内存缓存（防并发重入）。 */
    suspend fun refreshStorageMetrics(force: Boolean = false): LocalLibraryStatsResponse {
        storageRefreshMutex.withLock {
            val now = clock()
            val prev = cachedStorage.get()
            if (force || prev == null || (now - prev.measuredAt) >= storageMetricsTtlMs) {
                cachedStorage.set(measureStorageMetricsNow())
            }
        }
        return getStats()
    }

    private fun measureStorageMetricsNow(): CachedStorageMetrics {
        storageWalkCount.incrementAndGet()
        val settings = getSettings()
        val booksRoot = resolveAuthorizedScanRoot(settings.scanRootDir)
        val booksAccessible = isRootAccessible(booksRoot)
        val dbBytes = computeDatabaseSize()
        val epubCacheBytes = cacheManager.getTotalEpubCacheBytes()
        val coverCacheBytes = computeDirSizeRaw(dataDirectory.resolve(ServerConfig.COVER_DIR_NAME))
        val (booksTotal, booksUsable) = diskSpace(booksRoot)
        val (dataTotal, dataUsable) = cacheManager.getDataDiskSpace()
        return CachedStorageMetrics(
            databaseBytes = dbBytes,
            epubCacheBytes = epubCacheBytes,
            coverCacheBytes = coverCacheBytes,
            booksRootPath = booksRoot.toString(),
            booksRootAccessible = booksAccessible,
            booksDiskTotalBytes = booksTotal,
            booksDiskUsableBytes = booksUsable,
            dataDiskTotalBytes = dataTotal,
            dataDiskUsableBytes = dataUsable,
            measuredAt = clock(),
        )
    }

    /**
     * P1-8 修复：统计接口直接读取后台缓存的磁盘统计结果，不再随每 4 秒轮询递归遍历全部缓存与封面目录。
     */
    fun getStats(): LocalLibraryStatsResponse {
        val dbStats = store.queryDbStats()
        val settings = getSettings()
        val lowDisk = checkDiskSpaceTransition()
        val now = clock()
        var storage = cachedStorage.get()
        if (storage == null) {
            storage = measureStorageMetricsNow()
            cachedStorage.set(storage)
        } else if (now - storage.measuredAt >= storageMetricsTtlMs) {
            if (started) {
                scope.launch { runCatching { refreshStorageMetrics(force = false) } }
            } else {
                storage = measureStorageMetricsNow()
                cachedStorage.set(storage)
            }
        }

        return LocalLibraryStatsResponse(
            totalBooks = dbStats.totalBooks,
            totalOriginalBytes = dbStats.totalOriginalBytes,
            txtCount = dbStats.txtCount,
            epubCount = dbStats.epubCount,
            parsedCount = dbStats.parsedCount,
            pendingCount = dbStats.pendingCount,
            parsingCount = dbStats.parsingCount,
            failedCount = dbStats.failedCount,
            duplicateCount = dbStats.duplicateCount,
            missingCount = dbStats.missingCount,
            readCount = dbStats.readCount,
            unreadCount = dbStats.unreadCount,
            favoriteCount = dbStats.favoriteCount,
            inShelfCount = dbStats.inShelfCount,
            databaseBytes = storage.databaseBytes,
            epubCacheBytes = storage.epubCacheBytes,
            coverCacheBytes = storage.coverCacheBytes,
            totalCacheBytes = storage.epubCacheBytes + storage.coverCacheBytes,
            booksRootPath = storage.booksRootPath,
            booksRootAccessible = storage.booksRootAccessible,
            booksDiskTotalBytes = storage.booksDiskTotalBytes,
            booksDiskUsableBytes = storage.booksDiskUsableBytes,
            dataDiskTotalBytes = storage.dataDiskTotalBytes,
            dataDiskUsableBytes = storage.dataDiskUsableBytes,
            minFreeDiskGb = settings.minFreeDiskGb,
            lowDiskSpacePaused = lowDisk,
            pendingUploadFiles = pendingStableFiles.size,
            progress = getCurrentProgress(),
        )
    }

    /**
     * P0-2：统一安全缓存清理入口。
     * 严格校验 bookId、数据库关联、活跃阅读/解析锁与缓存目录边界，返回真实错误反馈，绝不误删缓存根目录、数据库或原文件。
     */
    fun cleanupCache(req: LocalLibraryCacheCleanupRequest): LocalLibraryCacheCleanupResult {
        var freed = 0L
        var affected = 0
        when (req.mode) {
            "book" -> {
                val id = req.bookId?.trim()
                if (!cacheManager.isValidBookId(id)) {
                    return LocalLibraryCacheCleanupResult(
                        ok = false,
                        freedBytes = 0L,
                        affectedBooks = 0,
                        message = "非法的书籍 ID，拒绝清理缓存",
                    )
                }
                if (store.getBook(id!!) == null) {
                    return LocalLibraryCacheCleanupResult(
                        ok = false,
                        freedBytes = 0L,
                        affectedBooks = 0,
                        message = "书籍不存在或无有效数据库关联，拒绝清理缓存：$id",
                    )
                }
                val deleted = try {
                    cacheManager.deleteBookCache(id, skipIfActive = true)
                } catch (e: Throwable) {
                    return LocalLibraryCacheCleanupResult(
                        ok = false,
                        freedBytes = 0L,
                        affectedBooks = 0,
                        message = "缓存边界校验失败：${e.message}",
                    )
                }
                if (deleted == null) {
                    return LocalLibraryCacheCleanupResult(
                        ok = false,
                        freedBytes = 0L,
                        affectedBooks = 0,
                        message = "书籍正在解析或阅读中，为防止并发损坏已跳过清理",
                    )
                }
                freed = deleted
                affected = 1
            }
            "unused" -> {
                val ids = store.listUnusedEpubBookIds(req.unusedDays)
                for (id in ids) {
                    if (!cacheManager.isValidBookId(id)) continue
                    val deleted = runCatching { cacheManager.deleteBookCache(id, skipIfActive = true) }.getOrNull()
                    if (deleted != null && deleted > 0L) {
                        freed += deleted
                        affected++
                    }
                }
            }
            "all" -> {
                val (clearedBytes, clearedCount) = cacheManager.clearAllInactiveBookCaches()
                freed = clearedBytes
                affected = clearedCount
            }
            else -> {
                return LocalLibraryCacheCleanupResult(
                    ok = false,
                    freedBytes = 0L,
                    affectedBooks = 0,
                    message = "不支持的缓存清理模式：${req.mode}",
                )
            }
        }
        cachedStorage.set(null)
        checkDiskSpaceTransition()
        store.appendLog(null, "info", "清理缓存完成（模式=${req.mode}，释放 ${freed / 1024}KB，涉及 $affected 本）")
        return LocalLibraryCacheCleanupResult(
            ok = true,
            freedBytes = freed,
            affectedBooks = affected,
            message = "已清理 $affected 本书的可重建缓存",
        )
    }

    /** 一键重建所有活跃书籍的章节索引。 */
    fun rebuildAllChapterIndexes(): LocalLibrarySimpleResponse {
        val settings = getSettings()
        val books = store.listAllActiveBookIds()
        for ((id, title) in books) {
            runCatching { cacheManager.deleteBookCache(id, skipIfActive = true) }
            store.updateBookParseStatus(id, "pending", null)
            store.enqueueTask("reparse_book", id, title, priority = 55, maxRetries = settings.maxRetries)
        }
        parseSignal.trySend(Unit)
        store.appendLog(null, "info", "已提交 ${books.size} 本书籍的章节索引重建任务")
        return LocalLibrarySimpleResponse(ok = true, message = "已提交 ${books.size} 本书重建索引")
    }

    private fun computeDatabaseSize(): Long {
        if (database.databaseEngine != DatabaseEngine.SQLITE) return 0L
        val pathStr = database.databaseSpecPath
        if (pathStr.isBlank() || pathStr == ":memory:") return 0L
        return runCatching {
            val base = Path.of(pathStr)
            var sum = if (Files.isRegularFile(base)) Files.size(base) else 0L
            val wal = Path.of("$pathStr-wal")
            val shm = Path.of("$pathStr-shm")
            if (Files.isRegularFile(wal)) sum += Files.size(wal)
            if (Files.isRegularFile(shm)) sum += Files.size(shm)
            sum
        }.getOrDefault(0L)
    }

    private fun computeDirSizeRaw(dir: Path): Long {
        if (!Files.exists(dir)) return 0L
        var sum = 0L
        runCatching {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    sum += attrs.size()
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return sum
    }

    private fun diskSpace(path: Path): Pair<Long, Long> {
        return runCatching {
            var target: Path? = path
            while (target != null && !Files.exists(target)) {
                target = target.parent
            }
            if (target == null) return 0L to 0L
            val fs = Files.getFileStore(target)
            fs.totalSpace to fs.usableSpace
        }.getOrDefault(0L to 0L)
    }

    companion object {
        private val IGNORED_SUFFIXES = listOf(".tmp", ".part", ".crdownload", ".uploading", ".swp", ".bak", ".download")
        private val IGNORED_NAMES = setOf("@eaDir", "#recycle", "Thumbs.db", ".DS_Store", "desktop.ini")

        fun isIgnoredName(name: String): Boolean {
            if (name.isBlank()) return true
            if (name.startsWith(".") || name.startsWith("~$") || name.startsWith("._")) return true
            if (name in IGNORED_NAMES) return true
            val lower = name.lowercase()
            return IGNORED_SUFFIXES.any { lower.endsWith(it) }
        }
    }
}
