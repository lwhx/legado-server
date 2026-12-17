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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val paused = AtomicBoolean(false)
    private val scanCanceled = AtomicBoolean(false)
    private val scanLock = Mutex()
    private val activeScanTaskId = AtomicReference<String?>(null)

    // 解析任务并发调度（无竞态）
    private val parseDispatchMutex = Mutex()
    private val activeParseJobs = LinkedHashMap<String, Job>() // taskId -> Job
    private val activeParseSlots = AtomicInteger(0)
    private val parseSlotMutex = Mutex()
    private val inFlightParses = ConcurrentHashMap<String, CompletableDeferred<LocalLibraryBookItem>>() // bookId -> Deferred
    private val parseBookLocks = ConcurrentHashMap<String, Mutex>()

    private val scanSignal = Channel<Unit>(Channel.CONFLATED)
    private val parseSignal = Channel<Unit>(Channel.CONFLATED)

    // 上传稳定性跟踪（必须在一个完整稳定等待周期内 size 和 mtime 均未变化）
    private data class StabilitySnapshot(val size: Long, val mtime: Long, val firstObservedAt: Long)
    private val unstableFileTracker = ConcurrentHashMap<String, StabilitySnapshot>()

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
    @Volatile private var maintenanceJob: Job? = null
    @Volatile private var currentScanJob: Job? = null
    @Volatile private var started = false

    // 测试与诊断观测钩子（不影响业务语义）
    internal var clock: () -> Long = { System.currentTimeMillis() }
    internal var cacheQuotaBytesOverride: Long? = null
    internal var storageMetricsTtlMs: Long = 60_000L
    internal val storageWalkCount = AtomicLong(0)
    internal val sha256ComputeCount = AtomicLong(0)
    internal val parseExecutionCount = AtomicLong(0)
    internal val maxObservedParseConcurrency = AtomicInteger(0)

    fun start() {
        if (started) return
        started = true
        runCatching { Files.createDirectories(epubCacheRoot) }
        store.initializeFts()
        val recovered = runCatching { store.recoverRunningTasksOnStartup() }.getOrDefault(0)
        if (recovered > 0) {
            store.appendLog(null, "info", "服务启动恢复了 $recovered 个未完成的扫描/解析任务")
            log("[local-library] recovered $recovered unfinished tasks")
        }

        // 1. 启动持久化扫描队列消费协程（负责手动扫描 + 重启恢复的扫描任务）
        scanWorkerJob = scope.launch { scanWorkerLoop() }
        // 2. 启动后台解析队列消费协程
        parseWorkerJob = scope.launch { parseWorkerLoop() }
        // 3. 启动后台定时统计缓存 + LRU 缓存配额巡检协程
        maintenanceJob = scope.launch { maintenanceLoop() }

        // 唤醒可能已恢复的扫描/解析任务
        scanSignal.trySend(Unit)
        parseSignal.trySend(Unit)

        // 4. 启动时扫描 + 定时自动扫描循环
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
        store.appendLog(null, "info", "已更新本地书库配置（并发=${saved.parseConcurrency}，模式=${saved.parseMode}，单文件上限=${saved.maxFileSizeMb}MB，缓存上限=${saved.cacheQuotaGb}GB）")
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
     * 解析相对于授权挂载根目录 [booksRootDirectory] 的文件绝对路径，严格防止路径穿越与符号链接越界。
     * 同时向后兼容旧库中可能相对子目录存储的历史路径。
     */
    fun resolveSafeBookFile(relativePath: String): Path? {
        val cleanRel = relativePath.replace('\\', '/').trimStart('/')
        if (cleanRel.isBlank() || cleanRel.contains("..") || cleanRel.contains('\u0000')) return null

        val authRoot = booksRootDirectory.toAbsolutePath().normalize()
        if (!isRootAccessible(authRoot)) return null
        val realAuthRoot = authorizedRealRoot()

        // 优先从固定授权根目录解析
        val direct = authRoot.resolve(cleanRel).normalize()
        if (direct.startsWith(authRoot) && Files.exists(direct, LinkOption.NOFOLLOW_LINKS)) {
            val realTarget = runCatching { direct.toRealPath() }.getOrNull()
            if (realTarget != null && realTarget.startsWith(realAuthRoot) && Files.isRegularFile(realTarget)) {
                return realTarget
            }
        }

        // 兼容旧数据：若历史记录按旧 scanRootDir 子目录存储且尚未重扫迁移，兜底在当前 scanRootDir 内解析
        val scanRoot = resolveAuthorizedScanRoot(getSettings().scanRootDir)
        if (scanRoot != authRoot && isRootAccessible(scanRoot)) {
            val fallback = scanRoot.resolve(cleanRel).normalize()
            if (fallback.startsWith(scanRoot) && Files.exists(fallback, LinkOption.NOFOLLOW_LINKS)) {
                val realTarget = runCatching { fallback.toRealPath() }.getOrNull()
                if (realTarget != null && realTarget.startsWith(realAuthRoot) && Files.isRegularFile(realTarget)) {
                    return realTarget
                }
            }
        }
        return null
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
        val state = when {
            paused.get() -> "paused"
            cur.state == "scanning" -> "scanning"
            pending > 0 || running > 0 -> "parsing"
            else -> "idle"
        }
        return cur.copy(
            state = state,
            pendingParseTasks = pending,
            runningParseTasks = running,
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
            // 未调用 start() 时的直接触发兜底（如单独调用 triggerScan 的测试场景）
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

    fun resumeTasks(): LocalLibrarySimpleResponse {
        paused.set(false)
        val activeScan = activeScanTaskId.get()
        val count = store.resumeAllPausedTasks(excludeActiveScanTaskId = activeScan)
        scanSignal.trySend(Unit)
        parseSignal.trySend(Unit)
        emitProgress(getCurrentProgress().copy(state = if (count > 0 || activeScan != null) "running" else "idle"))
        store.appendLog(null, "info", "已继续后台任务（恢复 $count 个任务）")
        return LocalLibrarySimpleResponse(ok = true, message = "已恢复 $count 个任务")
    }

    fun cancelTasks(): LocalLibrarySimpleResponse {
        scanCanceled.set(true)
        paused.set(false)
        currentScanJob?.cancel()
        // 真正取消所有正在运行的解析协程
        val jobsToCancel = synchronized(activeParseJobs) { activeParseJobs.values.toList() }
        for (job in jobsToCancel) {
            job.cancel()
        }
        val count = store.cancelAllActiveTasks()
        // 通知所有等待中的阅读器挂起调用
        for ((bookId, deferred) in inFlightParses.entries.toList()) {
            if (inFlightParses.remove(bookId, deferred) && !deferred.isCompleted) {
                deferred.completeExceptionally(CancellationException("后台任务已取消"))
            }
        }
        emitProgress(LocalLibraryScanProgress(state = "idle", updatedAt = clock()))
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
                // 等待新扫描信号或轮询保底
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
            // 扫描完成后异步刷新磁盘统计缓存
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
                // P1-13 完整稳定等待周期检查：必须在整个 fileStableWaitSeconds 周期内 size 与 mtime 均无变化
                if (stableWaitMs > 0 && !isFileStableForIndexing(item.relativePath, item.size, item.mtime, now, stableWaitMs)) {
                    byRelPath[item.relativePath]?.let { seenFileIds.add(it.id) }
                    continue
                }

                val existing = byRelPath[item.relativePath]
                if (existing != null) {
                    seenFileIds.add(existing.id)
                    val unchanged = existing.fileSize == item.size && existing.fileMtime == item.mtime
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
                        succeeded++
                    } else if (mode == "rebuild") {
                        val sha = computeSha256Tracked(item.path)
                        if (existing.sha256 != null && existing.sha256 != sha) {
                            handleExistingFileContentChanged(existing, item.path, item.relativePath, item.fileName, item.folderPath, item.format, item.size, item.mtime, sha, settings, taskId, maxBytes)
                        } else if (!existing.isPrimary && store.listNonMissingFilesForBook(existing.bookId).any { it.id != existing.id }) {
                            store.touchFileActive(existing.id, existing.bookId, now, item.size, item.mtime, keepDuplicateStatus = true)
                        } else {
                            deleteDirectoryQuietly(epubCacheRoot.resolve(existing.bookId))
                            store.markFileModifiedForReparse(existing.id, existing.bookId, item.size, item.mtime, sha)
                            store.enqueueTask("reparse_book", existing.bookId, item.fileName, priority = 60, maxRetries = settings.maxRetries)
                            parseSignal.trySend(Unit)
                        }
                        succeeded++
                    } else {
                        // size 或 mtime 变化 -> 计算 SHA256 判断内容是否真实修改
                        val sha = computeSha256Tracked(item.path)
                        if (existing.sha256 != null && existing.sha256 == sha) {
                            // P1-9 修复：内容哈希未变但 mtime 变化 -> 同步更新 file_mtime & file_size，杜绝后续扫描重复算哈希
                            store.touchFileActive(
                                fileId = existing.id,
                                bookId = existing.bookId,
                                now = now,
                                fileSize = item.size,
                                fileMtime = item.mtime,
                                keepDuplicateStatus = !existing.isPrimary,
                            )
                        } else {
                            // 内容已真实发生变化！
                            handleExistingFileContentChanged(existing, item.path, item.relativePath, item.fileName, item.folderPath, item.format, item.size, item.mtime, sha, settings, taskId, maxBytes)
                        }
                        succeeded++
                    }
                } else {
                    // 新路径
                    val sha = if (item.size <= maxBytes) computeSha256Tracked(item.path) else null
                    val meta = LocalLibraryMetadata.parseFilename(
                        item.fileName,
                        if (settings.autoCategorize) item.folderPath else "",
                    )

                    // 检查是否为「重命名 / 移动」（同 SHA256 且原路径已不存在或状态为 missing）
                    val sameHashFiles = if (sha != null) store.findFilesBySha256(sha) else emptyList()
                    val movedCandidate = sameHashFiles.firstOrNull { candidate ->
                        candidate.status == "missing" || !Files.exists(realAuthRoot.resolve(candidate.relativePath))
                    }

                    if (movedCandidate != null) {
                        store.updateFileMovedOrRenamed(
                            fileId = movedCandidate.id,
                            bookId = movedCandidate.bookId,
                            newRelativePath = item.relativePath,
                            newFileName = item.fileName,
                            newFolderPath = item.folderPath,
                            fileSize = item.size,
                            fileMtime = item.mtime,
                            sha256 = sha,
                            newMeta = meta,
                            autoCategorize = settings.autoCategorize,
                        )
                        seenFileIds.add(movedCandidate.id)
                        store.appendLog(taskId, "info", "检测到文件移动/重命名并已保留阅读记录：${movedCandidate.relativePath} -> ${item.relativePath}")
                        succeeded++
                    } else if (sha != null && settings.autoDeduplicate && sameHashFiles.any { it.status != "missing" }) {
                        // 精确重复：挂到原书籍下，不重复解析
                        val primary = sameHashFiles.first { it.status != "missing" }
                        store.attachExactDuplicateFile(
                            primaryBookId = primary.bookId,
                            relativePath = item.relativePath,
                            fileName = item.fileName,
                            folderPath = item.folderPath,
                            format = item.format,
                            fileSize = item.size,
                            fileMtime = item.mtime,
                            sha256 = sha,
                        )
                        store.appendLog(taskId, "info", "检测到精确重复文件（跳过重复解析）：${item.relativePath}")
                        succeeded++
                    } else {
                        // 全新书籍：建立索引
                        val bookId = UUID.randomUUID().toString()
                        val overLimit = item.size > maxBytes
                        val coverKey = generatePlaceholderCover(bookId, meta, settings)

                        store.insertScannedBook(
                            bookId = bookId,
                            title = meta.title,
                            author = meta.author,
                            category = meta.category,
                            versionTag = meta.versionTag,
                            format = item.format,
                            fileSize = item.size,
                            fileMtime = item.mtime,
                            sha256 = sha,
                            relativePath = item.relativePath,
                            fileName = item.fileName,
                            folderPath = item.folderPath,
                            coverKey = coverKey,
                            coverContentType = if (coverKey != null) "image/svg+xml" else null,
                            parseStatus = if (overLimit) "failed" else "pending",
                        )
                        if (overLimit) {
                            store.updateBookParseStatus(bookId, "failed", "文件大小超过配置上限（${settings.maxFileSizeMb}MB）")
                            failed++
                        } else {
                            if (settings.autoAddToShelf) {
                                store.addToBookshelf(bookId)
                            }
                            enqueueParseIfAllowed(bookId, meta.title, settings, priority = 50)
                            succeeded++
                        }
                    }
                }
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
        store.appendLog(taskId, "info", "扫描完成：共 $total 个文件，成功 $succeeded，失败 $failed，耗时 ${elapsed}ms")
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
     * - 若该文件是此书唯一有效文件：原地失效旧 EPUB 缓存、递增 `content_version`、清空旧章节索引并重析。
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
        taskId: String,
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

        // 单文件书籍内容变化：失效旧 EPUB 缓存 + 递增 content_version + 清空旧章节索引 + 入队重析
        deleteDirectoryQuietly(epubCacheRoot.resolve(existing.bookId))
        store.markFileModifiedForReparse(existing.id, existing.bookId, size, mtime, newSha)
        enqueueParseIfAllowed(existing.bookId, fileName, settings, priority = 55)
    }

    /**
     * P1-13 完整稳定等待周期判断：
     * - 若 `(now - mtime) >= stableWaitMs` 且非 0 字节，直接视为已稳定；
     * - 否则记录首次观察到的 `(size, mtime, firstObservedAt)`；只要 size 或 mtime 发生变化就重置计时，
     *   必须持续至少 `stableWaitMs` 均无变化才允许进入索引与解析！
     */
    internal fun isFileStableForIndexing(
        relativePath: String,
        size: Long,
        mtime: Long,
        now: Long,
        stableWaitMs: Long,
    ): Boolean {
        if (stableWaitMs <= 0L) {
            unstableFileTracker.remove(relativePath)
            return true
        }
        val mtimeAge = now - mtime
        if (mtimeAge >= stableWaitMs && size > 0L) {
            unstableFileTracker.remove(relativePath)
            return true
        }
        val prev = unstableFileTracker[relativePath]
        if (prev == null || prev.size != size || prev.mtime != mtime) {
            unstableFileTracker[relativePath] = StabilitySnapshot(size, mtime, now)
            return false
        }
        val stableDuration = now - prev.firstObservedAt
        if (stableDuration >= stableWaitMs && size > 0L) {
            unstableFileTracker.remove(relativePath)
            return true
        }
        return false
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

    // ==================== 后台并发解析 Worker（P1-10 无竞态 & P1-11 共享解析任务） ====================

    private suspend fun <T> withParseSlot(block: suspend () -> T): T {
        while (true) {
            val allowed = getSettings().parseConcurrency.coerceIn(1, 4)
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
            val allowedConcurrency = getSettings().parseConcurrency.coerceIn(1, 4)
            val launched: Boolean = parseDispatchMutex.withLock {
                val currentActive = synchronized(activeParseJobs) { activeParseJobs.size }
                if (currentActive >= allowedConcurrency || activeParseSlots.get() >= allowedConcurrency) {
                    return@withLock false
                }
                val nextTask = runCatching { store.claimNextParseTask() }.getOrNull() ?: return@withLock false
                // 使用 CoroutineStart.LAZY 确保先注册进 activeParseJobs 再启动，彻底消除快速结束时的 Map 泄漏竞态
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        withParseSlot {
                            executeParseTask(nextTask)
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

    private suspend fun executeParseTask(task: LocalLibraryTaskItem): LocalLibraryBookItem? {
        val bookId = task.targetId
        if (bookId.isBlank()) {
            store.updateTaskProgress(task.id, status = "failed", errorMessage = "缺少书籍 ID", finished = true, skipIfCanceled = true)
            return null
        }
        val deferred = inFlightParses.computeIfAbsent(bookId) { CompletableDeferred() }
        try {
            if (store.isTaskCanceled(task.id)) {
                throw CancellationException("任务已取消")
            }
            val parsed = parseBookInternal(bookId, forcedEncoding = null, customTocRegex = null)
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
            if (t is CancellationException) {
                // 仅当任务未被显式取消时（如进程关闭）才重置回 pending
                if (!store.isTaskCanceled(task.id)) {
                    store.updateTaskProgress(task.id, status = "pending", skipIfCanceled = true)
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
            inFlightParses.remove(bookId, deferred)
        }
    }

    /**
     * P1-11 修复：用户主动阅读与后台解析共用同一解析任务与并发配额。
     * - 若该书已有解析正在执行，直接复用并 await 同一个 `CompletableDeferred`（零重复解析）；
     * - 否则以最高优先级 100 写入/提权 `library_tasks`，若后台 Worker 在跑则由其按并发配额优先调度执行，
     *   并通过短间隔状态轮询兜底消除「刚完成/被暂停/被取消」竞态死锁；
     * - 若后台 Worker 未启动或处于暂停态，则在共享 `withParseSlot` 并发限制下原子认领该任务执行并标记完成。
     */
    suspend fun ensureBookParsedForReader(bookId: String): LocalLibraryBookItem {
        // 1. 若已有在飞解析任务，直接复用同一个 Deferred
        inFlightParses[bookId]?.let { existing ->
            return existing.await()
        }

        val book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在：$bookId")
        val settings = getSettings()
        val deferred = inFlightParses.computeIfAbsent(bookId) { CompletableDeferred() }

        // 入队或提权至最高优先级 100（去重保证单书最多一条待执行任务）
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
                val done = kotlinx.coroutines.withTimeoutOrNull(250L) { deferred.await() }
                if (done != null) return done
                if (deferred.isCompleted) return deferred.await()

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
                    "paused" -> {
                        // 后台队列被暂停时，允许当前阅读器显式打开的书籍经由共享并发槽直接执行，避免阅读无限挂起
                        break
                    }
                    else -> {
                        if (paused.get()) break
                        parseSignal.trySend(Unit)
                    }
                }
            }
        }

        // 后台 Worker 未启动（如单测）或队列处于暂停态：通过同一并发闸门认领并执行持久化任务
        val claimed = store.claimSpecificParseTask(bookId)
        if (claimed != null) {
            return withParseSlot {
                executeParseTask(claimed) ?: store.getBook(bookId) ?: book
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
            withParseSlot {
                executeParseTask(task) ?: store.getBook(bookId) ?: book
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
        // 所有候选文件都已从磁盘消失
        if (missingIds.isNotEmpty()) {
            store.markFilesMissing(missingIds)
        }
        return null
    }

    /** 解析单本书（单书互斥；记录并发/次数，并在 EPUB 解析完成后执行 LRU 配额检查）。 */
    suspend fun parseBookInternal(
        bookId: String,
        forcedEncoding: String? = null,
        customTocRegex: String? = null,
    ): LocalLibraryBookItem = withContext(Dispatchers.IO) {
        val lock = parseBookLocks.computeIfAbsent(bookId) { Mutex() }
        lock.withLock {
            val book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在：$bookId")
            val (fileRec, filePath) = resolvePrimaryFileOrPromote(bookId)
                ?: run {
                    store.updateBookParseStatus(bookId, "missing", "原始文件不存在或不可访问")
                    throw IllegalStateException("原始文件不存在或不可访问")
                }
            val settings = getSettings()
            val maxBytes = settings.maxFileSizeMb.toLong() * 1024L * 1024L
            val actualSize = Files.size(filePath)
            if (actualSize > maxBytes) {
                val err = "文件大小 (${actualSize / 1024 / 1024}MB) 超过配置上限 (${settings.maxFileSizeMb}MB)"
                store.updateBookParseStatus(bookId, "failed", err)
                throw IllegalArgumentException(err)
            }

            parseExecutionCount.incrementAndGet()
            store.updateBookParseStatus(bookId, "parsing", null)
            val contentVersion = store.getBookContentVersion(bookId)
            val useEncoding = forcedEncoding?.takeIf { it.isNotBlank() } ?: book.encoding.takeIf { it.isNotBlank() }
            val useRegex = customTocRegex?.takeIf { it.isNotBlank() }
                ?: book.customTocRegex?.takeIf { it.isNotBlank() }
                ?: settings.customTocRegex.takeIf { it.isNotBlank() }

            val isEpub = book.format.equals("epub", ignoreCase = true)
            val result = if (isEpub) {
                val cacheDir = epubCacheRoot.resolve(bookId)
                LocalLibraryParser.indexEpubFile(
                    bookId = bookId,
                    file = filePath,
                    epubCacheDir = cacheDir,
                    extractCover = settings.autoExtractCover,
                    contentVersion = contentVersion,
                )
            } else {
                LocalLibraryParser.indexTxtFile(
                    file = filePath,
                    forcedEncoding = useEncoding,
                    customTocRegex = useRegex,
                )
            }

            var coverKey: String? = null
            var coverType: String? = null
            if (result.coverBytes != null && result.coverBytes.isNotEmpty()) {
                val ct = result.coverContentType ?: "image/jpeg"
                coverKey = coverCache.saveCoverBytes(
                    bytes = result.coverBytes,
                    contentType = ct,
                    book = CoverBookRef(result.title ?: book.title, LocalBookParser.LOC_BOOK_SOURCE_ID, book.bookUrl),
                )
                coverType = ct
            }

            store.saveParseResult(bookId, result, coverKey, coverType)
            if (isEpub) {
                runCatching { enforceCacheQuota(protectBookId = bookId) }
            }
            store.getBook(bookId) ?: book
        }
    }

    /** 重新解析单本书（支持手动指定编码或自定义章节正则）。 */
    fun requestReparseBook(bookId: String, req: LocalLibraryReparseRequest): LocalLibrarySimpleResponse {
        val book = store.getBook(bookId) ?: return LocalLibrarySimpleResponse(ok = false, message = "书籍不存在")
        if (!req.encoding.isNullOrBlank() || req.customTocRegex != null) {
            store.editBook(
                bookId,
                LocalLibraryBookEditRequest(encoding = req.encoding, customTocRegex = req.customTocRegex),
            )
        }
        deleteDirectoryQuietly(epubCacheRoot.resolve(bookId))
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

    // ==================== 统一阅读器接口（P0-2 版本校验 + P0-3 副本提升 + P1-11 共享解析 + P1-12 零误写进度） ====================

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
        deleteDirectoryQuietly(epubCacheRoot.resolve(bookId))
        store.markFileModifiedForReparse(fileRec.id, bookId, diskSize, diskMtime, sha)
        return false to filePath
    }

    /** 获取章节目录：校验 `content_version == file_version` 与磁盘文件新鲜度，不一致或未解析时通过共享解析任务刷新。 */
    suspend fun getBookChaptersForReader(bookId: String): List<Chapter> {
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
    }

    /**
     * 统一正文读取接口：
     * - 严格校验 `content_version == chapter.file_version` 与磁盘文件新鲜度，绝不读过期偏移或过期 EPUB 缓存；
     * - 主文件缺失时自动提升有效副本为主文件；
     * - **绝不直接更新阅读进度**（P1-12：禁止预加载/缓存/离线下载篡改实际阅读位置，进度仅由 `PUT /api/reading-progress` 提交）。
     */
    suspend fun readChapterContentForReader(
        bookId: String,
        chapterUrl: String,
        runner: RuleRunner,
    ): ChapterContent {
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
            val cacheDir = epubCacheRoot.resolve(bookId)
            val cacheValid = LocalLibraryParser.isEpubCacheValid(cacheDir, currentVersion)
            val cacheFile = cacheDir.resolve("chapters").resolve("${ch.chapterIndex}.txt")
            if (cacheValid && Files.isRegularFile(cacheFile)) {
                LocalLibraryParser.touchEpubCacheAccess(cacheDir, clock())
                Files.readString(cacheFile, StandardCharsets.UTF_8)
            } else if (!ch.epubHref.isNullOrBlank()) {
                val text = LocalLibraryParser.readEpubChapterOnDemand(
                    bookId = bookId,
                    file = activeFilePath,
                    chapterIndex = ch.chapterIndex,
                    epubHref = ch.epubHref,
                    epubCacheDir = cacheDir,
                    expectedVersion = currentVersion,
                )
                runCatching { enforceCacheQuota(protectBookId = bookId) }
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

        // 应用全站替换净化规则（复用现有 ContentProcessor + JsSandbox）
        val rules = database.getEnabledReplaceRulesForScope(book.title, "local://")
        return if (rules.isNotEmpty()) {
            val jsSandbox = JsSandbox(runner)
            val cleaned = ContentProcessor.processContent(rawText, rules, jsSandbox = jsSandbox, bookName = book.title, chapterTitle = ch.title)
            val cleanedTitle = ContentProcessor.processTitle(ch.title, rules, jsSandbox = jsSandbox, bookName = book.title)
            ChapterContent(title = cleanedTitle, content = cleaned)
        } else {
            ChapterContent(title = ch.title, content = rawText)
        }
    }

    /** 读取 EPUB 提取的正文图片资产（防路径穿越 + 更新 LRU 访问时间）。 */
    fun resolveEpubAsset(bookId: String, assetName: String): Path? {
        if (bookId.contains('/') || bookId.contains("..") || assetName.contains('/') || assetName.contains("..")) return null
        val bookCacheDir = epubCacheRoot.resolve(bookId)
        val target = bookCacheDir.resolve("assets").resolve(assetName).normalize()
        if (!target.startsWith(epubCacheRoot)) return null
        if (!Files.isRegularFile(target)) return null
        LocalLibraryParser.touchEpubCacheAccess(bookCacheDir, clock())
        return target
    }

    // ==================== 批量操作 ====================

    fun executeBatch(req: LocalLibraryBatchRequest): LocalLibraryBatchResult {
        var affected = 0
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
                        deleteDirectoryQuietly(epubCacheRoot.resolve(bookId))
                        store.updateBookParseStatus(bookId, "pending", null)
                        store.enqueueTask("reparse_book", bookId, b.title, priority = 70, maxRetries = settings.maxRetries)
                        parseSignal.trySend(Unit)
                        affected++
                    }
                }
                "clear_cache" -> {
                    val freed = deleteDirectoryQuietly(epubCacheRoot.resolve(bookId))
                    if (freed >= 0) affected++
                }
            }
        }
        if (req.action == "clear_cache" && started) {
            scope.launch { runCatching { refreshStorageMetrics(force = true) } }
        }
        return LocalLibraryBatchResult(affected = affected, message = "已处理 $affected 本书籍")
    }

    // ==================== P1-7 自动 LRU 缓存配额控制 & P1-8 后台定时统计缓存 ====================

    private suspend fun maintenanceLoop() {
        runCatching { refreshStorageMetrics(force = true) }
        var tick = 0
        while (scope.isActive) {
            delay(60_000L)
            tick++
            runCatching { refreshStorageMetrics(force = true) }
            if (tick % 5 == 0) {
                runCatching { enforceCacheQuota() }
            }
        }
    }

    /**
     * P1-7 修复：真正执行 `cacheQuotaGb` 容量限制与 LRU 淘汰。
     * 按每本 EPUB 缓存目录的最近访问时间升序淘汰最久未读缓存，绝不删除原始文件/进度/书签/收藏/元数据。
     */
    fun enforceCacheQuota(protectBookId: String? = null): LocalLibraryCacheCleanupResult {
        if (!Files.isDirectory(epubCacheRoot)) {
            return LocalLibraryCacheCleanupResult(0L, 0, "缓存目录为空")
        }
        val settings = getSettings()
        val quotaBytes = cacheQuotaBytesOverride ?: (settings.cacheQuotaGb * 1024.0 * 1024.0 * 1024.0).toLong()
        if (quotaBytes <= 0L) {
            return LocalLibraryCacheCleanupResult(0L, 0, "缓存配额未开启")
        }

        data class CacheDirEntry(val bookId: String, val path: Path, val bytes: Long, val lastAccessAt: Long)

        val entries = mutableListOf<CacheDirEntry>()
        var totalBytes = 0L
        runCatching {
            Files.list(epubCacheRoot).use { stream ->
                stream.forEach { child ->
                    if (Files.isDirectory(child)) {
                        val size = computeDirSizeRaw(child)
                        totalBytes += size
                        val bookId = child.fileName.toString()
                        val lruTs = readCacheLastAccess(child)
                        entries.add(CacheDirEntry(bookId, child, size, lruTs))
                    }
                }
            }
        }

        if (totalBytes <= quotaBytes) {
            return LocalLibraryCacheCleanupResult(0L, 0, "缓存占用未超出配额")
        }

        val targetBytes = (quotaBytes * 0.85).toLong()
        entries.sortBy { it.lastAccessAt }

        var freed = 0L
        var evicted = 0
        for (entry in entries) {
            if (totalBytes <= targetBytes) break
            if (entry.bookId == protectBookId) continue
            freed += deleteDirectoryQuietly(entry.path)
            totalBytes = (totalBytes - entry.bytes).coerceAtLeast(0L)
            evicted++
        }

        if (evicted > 0) {
            store.appendLog(null, "info", "触发缓存容量上限自动 LRU 清理：淘汰 $evicted 本最久未访问 EPUB 缓存，释放 ${freed / 1024}KB")
            cachedStorage.set(null)
        }
        return LocalLibraryCacheCleanupResult(
            freedBytes = freed,
            affectedBooks = evicted,
            message = "已自动 LRU 清理 $evicted 本书的可重建缓存",
        )
    }

    private fun readCacheLastAccess(bookCacheDir: Path): Long {
        val marker = bookCacheDir.resolve(LocalLibraryParser.EPUB_LAST_ACCESS_FILE)
        if (Files.isRegularFile(marker)) {
            val parsed = runCatching { Files.readString(marker, StandardCharsets.UTF_8).trim().toLongOrNull() }.getOrNull()
            if (parsed != null && parsed > 0L) return parsed
            return runCatching { Files.getLastModifiedTime(marker).toMillis() }.getOrDefault(0L)
        }
        return runCatching { Files.getLastModifiedTime(bookCacheDir).toMillis() }.getOrDefault(0L)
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
        val epubCacheBytes = computeDirSizeRaw(epubCacheRoot)
        val coverCacheBytes = computeDirSizeRaw(dataDirectory.resolve(ServerConfig.COVER_DIR_NAME))
        val (booksTotal, booksUsable) = diskSpace(booksRoot)
        val (dataTotal, dataUsable) = diskSpace(dataDirectory)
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
            progress = getCurrentProgress(),
        )
    }

    /** 清理可重建缓存（绝不影响原始文件、阅读进度、书签、收藏与手动编辑的书籍信息）。 */
    fun cleanupCache(req: LocalLibraryCacheCleanupRequest): LocalLibraryCacheCleanupResult {
        var freed = 0L
        var affected = 0
        when (req.mode) {
            "book" -> {
                val id = req.bookId?.takeIf { it.isNotBlank() && !it.contains("..") && !it.contains('/') }
                    ?: return LocalLibraryCacheCleanupResult(0L, 0, "缺少书籍 ID")
                freed = deleteDirectoryQuietly(epubCacheRoot.resolve(id))
                affected = 1
            }
            "unused" -> {
                val ids = store.listUnusedEpubBookIds(req.unusedDays)
                for (id in ids) {
                    val dir = epubCacheRoot.resolve(id)
                    if (Files.exists(dir)) {
                        freed += deleteDirectoryQuietly(dir)
                        affected++
                    }
                }
            }
            "all" -> {
                if (Files.exists(epubCacheRoot)) {
                    Files.list(epubCacheRoot).use { stream ->
                        stream.forEach { child ->
                            freed += deleteDirectoryQuietly(child)
                            affected++
                        }
                    }
                }
            }
        }
        cachedStorage.set(null)
        store.appendLog(null, "info", "清理缓存完成（模式=${req.mode}，释放 ${freed / 1024}KB，涉及 $affected 本）")
        return LocalLibraryCacheCleanupResult(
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
            deleteDirectoryQuietly(epubCacheRoot.resolve(id))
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

    private fun deleteDirectoryQuietly(dir: Path): Long {
        if (!Files.exists(dir)) return 0L
        var freed = 0L
        runCatching {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    freed += attrs.size()
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(d: Path, exc: java.io.IOException?): FileVisitResult {
                    Files.deleteIfExists(d)
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return freed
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
