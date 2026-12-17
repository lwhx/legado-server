package io.legado.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
import java.util.concurrent.atomic.AtomicReference

/**
 * 独立本地书库核心调度与业务服务：
 * - 安全的只读目录扫描与增量索引（绝不修改、移动、删除原始文件）
 * - 持久化优先级后台解析队列（可调并发 1~4、支持暂停/继续/取消/重启恢复）
 * - 统一阅读器接口（支持按需即时解析 + TXT 字节偏移 O(1) 读取 + EPUB 可重建缓存）
 * - 缓存管理与 `/books`、`/data` 双卷磁盘空间统计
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
    private val parseBookLocks = ConcurrentHashMap<String, Mutex>()
    private val unstableFileTracker = ConcurrentHashMap<String, Pair<Long, Long>>() // relPath -> (size, mtime)

    private val progressState = AtomicReference(LocalLibraryScanProgress())
    private val _progressFlow = MutableSharedFlow<LocalLibraryScanProgress>(
        replay = 1,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val progressFlow: SharedFlow<LocalLibraryScanProgress> = _progressFlow.asSharedFlow()

    @Volatile
    private var workerJob: Job? = null
    @Volatile
    private var autoScanJob: Job? = null
    @Volatile
    private var currentScanJob: Job? = null
    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        runCatching { Files.createDirectories(epubCacheRoot) }
        store.initializeFts()
        val recovered = runCatching { store.recoverRunningTasksOnStartup() }.getOrDefault(0)
        if (recovered > 0) {
            store.appendLog(null, "info", "服务启动恢复了 $recovered 个未完成的后台任务")
            log("[local-library] recovered $recovered unfinished tasks")
        }

        // 启动后台解析任务消费者循环
        workerJob = scope.launch { parseWorkerLoop() }

        // 启动定时自动扫描 + 过期日志清理循环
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
        workerJob?.cancel()
        autoScanJob?.cancel()
        currentScanJob?.cancel()
        scope.cancel()
    }

    // ==================== 配置与目录安全校验 ====================

    fun getSettings(): LocalLibrarySettings {
        return store.getSettings(booksRootDirectory.toAbsolutePath().normalize().toString())
    }

    fun updateSettings(req: LocalLibrarySettings): LocalLibrarySettings {
        // 安全校验：scanRootDir 只能是授权挂载根目录或其子目录
        val authorizedRoot = booksRootDirectory.toAbsolutePath().normalize()
        val requested = runCatching { Path.of(req.scanRootDir.trim()).toAbsolutePath().normalize() }
            .getOrDefault(authorizedRoot)
        val safeRoot = if (requested.startsWith(authorizedRoot)) requested else authorizedRoot
        val saved = store.saveSettings(req.copy(scanRootDir = safeRoot.toString(), keepOriginalFiles = true))
        store.appendLog(null, "info", "已更新本地书库配置（并发=${saved.parseConcurrency}，模式=${saved.parseMode}，单文件上限=${saved.maxFileSizeMb}MB）")
        return saved
    }

    /** 将配置目录解析为受授权根目录约束的真实路径。 */
    fun resolveAuthorizedScanRoot(configured: String? = null): Path {
        val authorizedRoot = booksRootDirectory.toAbsolutePath().normalize()
        if (configured.isNullOrBlank()) return authorizedRoot
        val candidate = runCatching { Path.of(configured.trim()).toAbsolutePath().normalize() }
            .getOrDefault(authorizedRoot)
        return if (candidate.startsWith(authorizedRoot)) candidate else authorizedRoot
    }

    /** 解析相对于 scanRoot 的文件绝对路径，严格防止路径穿越与符号链接越界。 */
    fun resolveSafeBookFile(relativePath: String): Path? {
        val root = resolveAuthorizedScanRoot(getSettings().scanRootDir)
        if (!isRootAccessible(root)) return null
        val realRoot = runCatching { root.toRealPath() }.getOrElse { root }
        val cleanRel = relativePath.replace('\\', '/').trimStart('/')
        if (cleanRel.isBlank() || cleanRel.contains("..") || cleanRel.contains('\u0000')) return null
        val target = root.resolve(cleanRel).normalize()
        if (!target.startsWith(root)) return null
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return null
        val realTarget = runCatching { target.toRealPath() }.getOrNull() ?: return null
        if (!realTarget.startsWith(realRoot)) return null
        return realTarget
    }

    fun isRootAccessible(root: Path): Boolean {
        return runCatching {
            Files.exists(root) && Files.isDirectory(root) && Files.isReadable(root)
        }.getOrDefault(false)
    }

    /** 列出授权根目录下的所有子目录（供前端「指定子目录扫描」和设置页下拉选择）。 */
    fun listAuthorizedSubdirs(): LocalLibrarySubdirsResponse {
        val root = booksRootDirectory.toAbsolutePath().normalize()
        val accessible = isRootAccessible(root)
        if (!accessible) {
            return LocalLibrarySubdirsResponse(rootPath = root.toString(), accessible = false, subdirs = emptyList())
        }
        val realRoot = runCatching { root.toRealPath() }.getOrElse { root }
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
        return progressState.get().copy(
            pendingParseTasks = pending,
            runningParseTasks = running,
            updatedAt = System.currentTimeMillis(),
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
        currentScanJob = scope.launch {
            runScanTask(task.id, mode, targetId)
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
        return store.listTasks(20).firstOrNull { it.id == task.id } ?: task
    }

    fun pauseTasks(): LocalLibrarySimpleResponse {
        paused.set(true)
        val count = store.pauseAllPendingTasks()
        emitProgress(getCurrentProgress().copy(state = "paused"))
        store.appendLog(null, "info", "已暂停后台任务（暂停 $count 个等待任务）")
        return LocalLibrarySimpleResponse(ok = true, message = "已暂停任务")
    }

    fun resumeTasks(): LocalLibrarySimpleResponse {
        paused.set(false)
        val count = store.resumeAllPausedTasks()
        emitProgress(getCurrentProgress().copy(state = if (count > 0) "running" else "idle"))
        store.appendLog(null, "info", "已继续后台任务（恢复 $count 个任务）")
        return LocalLibrarySimpleResponse(ok = true, message = "已恢复 $count 个任务")
    }

    fun cancelTasks(): LocalLibrarySimpleResponse {
        scanCanceled.set(true)
        paused.set(false)
        currentScanJob?.cancel()
        val count = store.cancelAllActiveTasks()
        emitProgress(LocalLibraryScanProgress(state = "idle", updatedAt = System.currentTimeMillis()))
        store.appendLog(null, "warn", "已取消后台任务（共取消 $count 个任务）")
        return LocalLibrarySimpleResponse(ok = true, message = "已取消 $count 个任务")
    }

    fun retryFailedTasks(): LocalLibrarySimpleResponse {
        val settings = getSettings()
        val count = store.retryFailedParseBooks(settings.maxRetries)
        paused.set(false)
        store.appendLog(null, "info", "已将 $count 本解析失败书籍重新加入解析队列")
        return LocalLibrarySimpleResponse(ok = true, message = "已重新入队 $count 本失败书籍")
    }

    // ==================== 核心扫描引擎 ====================

    private suspend fun runScanTask(
        taskId: String,
        mode: String,
        subDir: String,
        checkStability: Boolean = true,
    ) = scanLock.withLock {
        val startTime = System.currentTimeMillis()
        val settings = getSettings()
        val root = resolveAuthorizedScanRoot(settings.scanRootDir)
        if (!isRootAccessible(root)) {
            val err = "挂载目录不可访问：$root，已保护性中止扫描"
            store.updateTaskProgress(taskId, status = "failed", errorMessage = err, finished = true)
            store.appendLog(taskId, "error", err)
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return@withLock
        }

        val realRoot = runCatching { root.toRealPath() }.getOrElse { root }
        val scanDir = if (mode == "subdir" && subDir.isNotBlank()) {
            val candidate = realRoot.resolve(subDir).normalize()
            if (!candidate.startsWith(realRoot) || !isRootAccessible(candidate)) {
                val err = "指定子目录无效或不可访问：$subDir"
                store.updateTaskProgress(taskId, status = "failed", errorMessage = err, finished = true)
                store.appendLog(taskId, "error", err)
                return@withLock
            }
            candidate
        } else {
            realRoot
        }

        store.updateTaskProgress(taskId, status = "running", currentItem = "正在遍历目录...")
        store.appendLog(taskId, "info", "开始执行扫描（模式=$mode，目录=$scanDir）")
        emitProgress(
            LocalLibraryScanProgress(
                state = "scanning",
                activeTaskId = taskId,
                taskType = mode,
                currentFile = "正在收集文件列表...",
                updatedAt = System.currentTimeMillis(),
            )
        )

        // 1. 收集候选文件（严格跳过符号链接越界、隐藏文件、临时文件）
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
                    // 防符号链接跳出授权根目录
                    val realDir = runCatching { dir.toRealPath() }.getOrNull()
                    if (realDir == null || !realDir.startsWith(realRoot)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (scanCanceled.get()) return FileVisitResult.TERMINATE
                    if (attrs.isSymbolicLink) {
                        val realFile = runCatching { file.toRealPath() }.getOrNull()
                        if (realFile == null || !realFile.startsWith(realRoot) || !Files.isRegularFile(realFile)) {
                            return FileVisitResult.CONTINUE
                        }
                    } else if (!attrs.isRegularFile) {
                        return FileVisitResult.CONTINUE
                    }
                    val fileName = file.fileName?.toString().orEmpty()
                    if (isIgnoredName(fileName) || !LocalBookParser.isSupported(fileName)) {
                        return FileVisitResult.CONTINUE
                    }
                    val relPath = realRoot.relativize(file).toString().replace('\\', '/')
                    val folderPath = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""
                    val ext = fileName.substringAfterLast('.', "").lowercase().let { if (it == "text") "txt" else it }
                    val size = attrs.size()
                    val mtime = attrs.lastModifiedTime().toMillis()
                    discovered.add(DiscoveredFile(file, relPath, fileName, folderPath, ext, size, mtime))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                    store.appendLog(taskId, "warn", "无法访问文件：$file (${exc.message})")
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (t: Throwable) {
            if (t is CancellationException || scanCanceled.get()) {
                store.updateTaskProgress(taskId, status = "canceled", finished = true)
                emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
                return@withLock
            }
            store.updateTaskProgress(taskId, status = "failed", errorMessage = t.message, finished = true)
            store.appendLog(taskId, "error", "遍历目录失败：${t.message}")
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return@withLock
        }

        if (scanCanceled.get()) {
            store.updateTaskProgress(taskId, status = "canceled", finished = true)
            emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
            return@withLock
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
        store.updateTaskProgress(taskId, totalItems = total, processedItems = 0)

        for (item in discovered) {
            while (paused.get() && !scanCanceled.get()) {
                emitProgress(getCurrentProgress().copy(state = "paused", activeTaskId = taskId))
                delay(500)
            }
            if (scanCanceled.get()) {
                store.updateTaskProgress(taskId, status = "canceled", processedItems = processed, succeededItems = succeeded, failedItems = failed, finished = true)
                emitProgress(getCurrentProgress().copy(state = "idle", activeTaskId = null))
                return@withLock
            }

            processed++
            val now = System.currentTimeMillis()
            try {
                // 上传稳定性检测：新近修改的文件检查 size/mtime 是否仍在变化
                if (stableWaitMs > 0 && (now - item.mtime) < stableWaitMs) {
                    val prev = unstableFileTracker[item.relativePath]
                    if (prev == null || prev.first != item.size || prev.second != item.mtime) {
                        unstableFileTracker[item.relativePath] = item.size to item.mtime
                        // 记录已见到，防止被误判为缺失，留待下轮稳定后索引
                        byRelPath[item.relativePath]?.let { seenFileIds.add(it.id) }
                        continue
                    }
                }
                unstableFileTracker.remove(item.relativePath)

                val existing = byRelPath[item.relativePath]
                if (existing != null) {
                    seenFileIds.add(existing.id)
                    val unchanged = existing.fileSize == item.size && existing.fileMtime == item.mtime
                    if (unchanged && mode != "rebuild") {
                        // 未修改文件：跳过，绝不重新计算完整哈希
                        if (existing.status == "missing") {
                            store.touchFileActive(existing.id, existing.bookId, now)
                        }
                        if (mode == "full") {
                            val b = store.getBook(existing.bookId)
                            if (b != null && b.parseStatus != "parsed") {
                                enqueueParseIfAllowed(b.id, b.title, settings, priority = 50)
                            }
                        }
                        succeeded++
                    } else if (mode == "rebuild") {
                        val sha = LocalLibraryParser.computeSha256(item.path)
                        store.markFileModifiedForReparse(existing.id, existing.bookId, item.size, item.mtime, sha)
                        store.enqueueTask("reparse_book", existing.bookId, item.fileName, priority = 60, maxRetries = settings.maxRetries)
                        succeeded++
                    } else {
                        // size 或 mtime 变化 -> 计算 SHA256 判断内容是否真实修改
                        val sha = LocalLibraryParser.computeSha256(item.path)
                        if (existing.sha256 != null && existing.sha256 == sha) {
                            store.touchFileActive(existing.id, existing.bookId, now)
                        } else {
                            store.markFileModifiedForReparse(existing.id, existing.bookId, item.size, item.mtime, sha)
                            enqueueParseIfAllowed(existing.bookId, item.fileName, settings, priority = 55)
                        }
                        succeeded++
                    }
                } else {
                    // 新路径：先校验文件大小上限
                    val sha = if (item.size <= maxBytes) LocalLibraryParser.computeSha256(item.path) else null
                    val meta = LocalLibraryMetadata.parseFilename(
                        item.fileName,
                        if (settings.autoCategorize) item.folderPath else "",
                    )

                    // 检查是否为「重命名 / 移动」（存在同 SHA256 且原路径已不在磁盘或状态为 missing 的记录）
                    val sameHashFiles = if (sha != null) store.findFilesBySha256(sha) else emptyList()
                    val movedCandidate = sameHashFiles.firstOrNull { candidate ->
                        candidate.status == "missing" || !Files.exists(realRoot.resolve(candidate.relativePath))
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
                    } else if (sha != null && settings.autoDeduplicate && sameHashFiles.any { it.status == "active" }) {
                        // 精确重复：直接挂到原书籍下，不重复解析
                        val primary = sameHashFiles.first { it.status == "active" }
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
                        val coverKey = if (settings.autoExtractCover) {
                            val svg = LocalBookParser.generateSvgCover(meta.title, meta.author.ifBlank { null })
                            coverCache.saveCoverBytes(
                                bytes = svg.toByteArray(StandardCharsets.UTF_8),
                                contentType = "image/svg+xml",
                                book = CoverBookRef(meta.title, LocalBookParser.LOC_BOOK_SOURCE_ID, "local://lib/$bookId"),
                            )
                        } else null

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
                val elapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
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
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
        }

        // 3. 标记消失的文件为 missing（仅全目录扫描且挂载根目录依然可访问时执行）
        if (mode != "subdir" && isRootAccessible(realRoot)) {
            val missingIds = existingFiles
                .filter { it.status != "missing" && it.id !in seenFileIds && !Files.exists(realRoot.resolve(it.relativePath)) }
                .map { it.id }
            if (missingIds.isNotEmpty()) {
                store.markFilesMissing(missingIds)
                store.appendLog(taskId, "warn", "标记了 ${missingIds.size} 个消失文件为缺失（已保留阅读数据）")
            }
        }

        // 4. 重建分类统计 + 疑似重复检测
        runCatching { store.rebuildCategories() }
        if (settings.autoDeduplicate) {
            runCatching { store.detectSuspectedDuplicates() }
        }

        val elapsed = System.currentTimeMillis() - startTime
        store.updateTaskProgress(
            taskId = taskId,
            status = "completed",
            totalItems = total,
            processedItems = processed,
            succeededItems = succeeded,
            failedItems = failed,
            currentItem = "",
            finished = true,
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
                updatedAt = System.currentTimeMillis(),
            )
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
    }

    // ==================== 后台并发解析 Worker ====================

    private suspend fun parseWorkerLoop() {
        val maxPossibleConcurrency = 4
        val activeJobs = ConcurrentHashMap<String, Job>()
        val semaphore = Semaphore(maxPossibleConcurrency)

        while (scope.isActive) {
            if (paused.get()) {
                delay(500)
                continue
            }
            val settings = getSettings()
            val allowedConcurrency = settings.parseConcurrency.coerceIn(1, maxPossibleConcurrency)
            if (activeJobs.size >= allowedConcurrency) {
                delay(150)
                continue
            }
            val nextTask = runCatching { store.claimNextParseTask() }.getOrNull()
            if (nextTask == null) {
                delay(400)
                continue
            }
            val job = scope.launch {
                semaphore.withPermit {
                    try {
                        executeParseTask(nextTask)
                    } finally {
                        activeJobs.remove(nextTask.id)
                    }
                }
            }
            activeJobs[nextTask.id] = job
        }
    }

    private suspend fun executeParseTask(task: LocalLibraryTaskItem) {
        val bookId = task.targetId
        if (bookId.isBlank()) {
            store.updateTaskProgress(task.id, status = "failed", errorMessage = "缺少书籍 ID", finished = true)
            return
        }
        try {
            parseBookInternal(bookId, forcedEncoding = null, customTocRegex = null)
            store.updateTaskProgress(task.id, status = "completed", totalItems = 1, processedItems = 1, succeededItems = 1, finished = true)
        } catch (t: Throwable) {
            if (t is CancellationException) {
                store.updateTaskProgress(task.id, status = "pending")
                throw t
            }
            val nextRetry = task.retryCount + 1
            val msg = t.message ?: t.javaClass.simpleName
            if (nextRetry <= task.maxRetries) {
                store.updateTaskProgress(task.id, status = "pending", retryCount = nextRetry, errorMessage = msg)
                store.updateBookParseStatus(bookId, "pending", msg, incrementRetry = true)
                store.appendLog(task.id, "warn", "解析失败准备第 $nextRetry 次重试：${task.targetName} - $msg")
            } else {
                store.updateTaskProgress(task.id, status = "failed", retryCount = nextRetry, failedItems = 1, errorMessage = msg, finished = true)
                store.updateBookParseStatus(bookId, "failed", msg, incrementRetry = true)
                store.appendLog(task.id, "error", "解析失败（已达重试上限）：${task.targetName} - $msg")
            }
        }
    }

    /** 解析单本书（单书互斥，支持后台队列调用与阅读器按需插队高优调用）。 */
    suspend fun parseBookInternal(
        bookId: String,
        forcedEncoding: String? = null,
        customTocRegex: String? = null,
    ): LocalLibraryBookItem = withContext(Dispatchers.IO) {
        val lock = parseBookLocks.computeIfAbsent(bookId) { Mutex() }
        lock.withLock {
            val book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在：$bookId")
            val fileRec = store.findPrimaryFileForBook(bookId)
                ?: throw IllegalStateException("找不到书籍对应的原始文件索引")
            val filePath = resolveSafeBookFile(fileRec.relativePath)
                ?: run {
                    store.updateBookParseStatus(bookId, "missing", "原始文件不存在或不可访问")
                    throw IllegalStateException("原始文件不存在或不可访问：${fileRec.relativePath}")
                }
            val settings = getSettings()
            val maxBytes = settings.maxFileSizeMb.toLong() * 1024L * 1024L
            val actualSize = Files.size(filePath)
            if (actualSize > maxBytes) {
                val err = "文件大小 (${actualSize / 1024 / 1024}MB) 超过配置上限 (${settings.maxFileSizeMb}MB)"
                store.updateBookParseStatus(bookId, "failed", err)
                throw IllegalArgumentException(err)
            }

            store.updateBookParseStatus(bookId, "parsing", null)
            val useEncoding = forcedEncoding?.takeIf { it.isNotBlank() } ?: book.encoding.takeIf { it.isNotBlank() }
            val useRegex = customTocRegex?.takeIf { it.isNotBlank() }
                ?: book.customTocRegex?.takeIf { it.isNotBlank() }
                ?: settings.customTocRegex.takeIf { it.isNotBlank() }

            val result = if (book.format.equals("epub", ignoreCase = true)) {
                val cacheDir = epubCacheRoot.resolve(bookId)
                LocalLibraryParser.indexEpubFile(
                    bookId = bookId,
                    file = filePath,
                    epubCacheDir = cacheDir,
                    extractCover = settings.autoExtractCover,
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
        store.updateBookParseStatus(bookId, "pending", null)
        val task = store.enqueueTask(
            taskType = "reparse_book",
            targetId = bookId,
            targetName = book.title,
            priority = req.priority.coerceIn(50, 100),
            maxRetries = getSettings().maxRetries,
        )
        return LocalLibrarySimpleResponse(ok = true, message = "已加入重新解析队列", taskId = task.id)
    }

    // ==================== 统一阅读器接口（支持直连打开 + 按需优先解析） ====================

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

    /** 获取章节目录：若尚未解析（混合/按需模式），立即优先解析该书后返回。 */
    suspend fun getBookChaptersForReader(bookId: String): List<Chapter> {
        val book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在")
        var chapters = store.listChapters(bookId)
        if (chapters.isEmpty() && book.parseStatus != "missing") {
            parseBookInternal(bookId)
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

    /** 统一正文读取接口：TXT 按字节偏移量直读原文件；EPUB 读可重建缓存；并应用替换净化规则。 */
    suspend fun readChapterContentForReader(
        bookId: String,
        chapterUrl: String,
        runner: RuleRunner,
    ): ChapterContent {
        val book = store.getBook(bookId) ?: throw IllegalArgumentException("本地书籍不存在")
        val chapterIndex = chapterUrl.substringAfterLast('/').toIntOrNull() ?: 0
        var chapter = store.getChapter(bookId, chapterIndex)
        if (chapter == null && book.parseStatus != "missing") {
            parseBookInternal(bookId)
            chapter = store.getChapter(bookId, chapterIndex)
        }
        val ch = chapter ?: throw IllegalStateException("本地章节不存在：$chapterIndex")
        val fileRec = store.findPrimaryFileForBook(bookId) ?: throw IllegalStateException("原始文件索引缺失")
        val filePath = resolveSafeBookFile(fileRec.relativePath)
            ?: throw IllegalStateException("原始小说文件缺失或不可访问：${fileRec.relativePath}")

        val rawText = if (book.format.equals("epub", ignoreCase = true)) {
            val cacheDir = epubCacheRoot.resolve(bookId)
            val cacheFile = cacheDir.resolve("chapters").resolve("${ch.chapterIndex}.txt")
            if (Files.isRegularFile(cacheFile)) {
                Files.readString(cacheFile, StandardCharsets.UTF_8)
            } else if (!ch.epubHref.isNullOrBlank()) {
                LocalLibraryParser.readEpubChapterOnDemand(bookId, filePath, ch.chapterIndex, ch.epubHref, cacheDir)
            } else {
                parseBookInternal(bookId)
                if (Files.isRegularFile(cacheFile)) Files.readString(cacheFile, StandardCharsets.UTF_8) else ""
            }
        } else {
            LocalLibraryParser.readTxtChapter(
                file = filePath,
                startOffset = ch.startOffset,
                endOffset = ch.endOffset,
                encoding = ch.encoding ?: book.encoding.ifBlank { "UTF-8" },
            )
        }

        // 记录阅读进度与状态
        runCatching { store.updateReadingProgress(bookId, ch.chapterIndex, ch.title) }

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

    /** 读取 EPUB 提取的正文图片资产（防路径穿越）。 */
    fun resolveEpubAsset(bookId: String, assetName: String): Path? {
        if (bookId.contains('/') || bookId.contains("..") || assetName.contains('/') || assetName.contains("..")) return null
        val target = epubCacheRoot.resolve(bookId).resolve("assets").resolve(assetName).normalize()
        if (!target.startsWith(epubCacheRoot)) return null
        return if (Files.isRegularFile(target)) target else null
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
                        store.updateBookParseStatus(bookId, "pending", null)
                        store.enqueueTask("reparse_book", bookId, b.title, priority = 70, maxRetries = settings.maxRetries)
                        affected++
                    }
                }
                "clear_cache" -> {
                    val freed = deleteDirectoryQuietly(epubCacheRoot.resolve(bookId))
                    if (freed >= 0) affected++
                }
            }
        }
        return LocalLibraryBatchResult(affected = affected, message = "已处理 $affected 本书籍")
    }

    // ==================== 统计看板与缓存管理 ====================

    fun getStats(): LocalLibraryStatsResponse {
        val dbStats = store.queryDbStats()
        val settings = getSettings()
        val booksRoot = resolveAuthorizedScanRoot(settings.scanRootDir)
        val booksAccessible = isRootAccessible(booksRoot)

        val dbBytes = computeDatabaseSize()
        val epubCacheBytes = computeDirSize(epubCacheRoot)
        val coverCacheBytes = computeDirSize(dataDirectory.resolve(ServerConfig.COVER_DIR_NAME))

        val (booksTotal, booksUsable) = diskSpace(booksRoot)
        val (dataTotal, dataUsable) = diskSpace(dataDirectory)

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
            databaseBytes = dbBytes,
            epubCacheBytes = epubCacheBytes,
            coverCacheBytes = coverCacheBytes,
            totalCacheBytes = epubCacheBytes + coverCacheBytes,
            booksRootPath = booksRoot.toString(),
            booksRootAccessible = booksAccessible,
            booksDiskTotalBytes = booksTotal,
            booksDiskUsableBytes = booksUsable,
            dataDiskTotalBytes = dataTotal,
            dataDiskUsableBytes = dataUsable,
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
            store.updateBookParseStatus(id, "pending", null)
            store.enqueueTask("reparse_book", id, title, priority = 55, maxRetries = settings.maxRetries)
        }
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

    private fun computeDirSize(dir: Path): Long {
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
