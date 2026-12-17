package io.legado.server

import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 统一的本地书库 EPUB 缓存与磁盘空间安全管理器：
 * - P0-1：EPUB 临时目录（`.staging/<bookId>-<uuid>`）构建 + 验证后原子切换至正式目录，异常自动回滚/清理。
 * - P0-2：统一所有缓存删除入口，严格校验 bookId、数据库关联与目录边界（严禁删根目录、数据库、原文件、封面或符号链接越界）。
 * - P1-5：增量容量统计（O(1) 变更累计 + 定时校准）、单实例非重入 LRU 淘汰、正在解析与阅读书籍并发保护。
 * - P1-8：最低磁盘剩余空间保护（默认 10GB，空间不足暂停新增解析与缓存写入，保留正常阅读，恢复后自动继续）。
 */
class LocalLibraryCacheManager(
    epubCacheRootDir: Path,
    private val dataDirectory: Path,
    private val booksRootDirectory: Path,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    val epubCacheRoot: Path = epubCacheRootDir.toAbsolutePath().normalize()
    val stagingRoot: Path = epubCacheRoot.resolve(STAGING_DIR_NAME).normalize()

    private data class CacheEntry(
        val bookId: String,
        @Volatile var sizeBytes: Long,
        @Volatile var lastAccessAt: Long,
    )

    private val cacheIndex = ConcurrentHashMap<String, CacheEntry>()
    private val totalCacheBytes = AtomicLong(0L)
    private val indexInitialized = AtomicBoolean(false)
    private val lruEvictionRunning = AtomicBoolean(false)
    private val bookCacheLocks = ConcurrentHashMap<String, ReentrantLock>()

    // 活跃保护计数器：正在解析或正在阅读的书籍绝不允许被 LRU 或清理操作并发删除
    private val activeParsingCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val activeReadingCounts = ConcurrentHashMap<String, AtomicInteger>()

    // 诊断与测试钩子
    internal var cacheQuotaBytesOverride: Long? = null
    internal var dataDiskUsableBytesOverride: (() -> Long)? = null
    internal val fullCacheWalkCount = AtomicLong(0L)
    internal val lruEvictionRunCount = AtomicLong(0L)

    fun ensureDirectories() {
        runCatching { Files.createDirectories(epubCacheRoot) }
        runCatching { Files.createDirectories(stagingRoot) }
    }

    // ==================== P0-2: 严格 ID 与边界安全校验 ====================

    /** 校验 bookId 仅允许安全标识符，杜绝路径穿越、空串、斜杠或 `.staging` 等保留名。 */
    fun isValidBookId(bookId: String?): Boolean {
        if (bookId.isNullOrBlank()) return false
        if (bookId == "." || bookId == ".." || bookId == STAGING_DIR_NAME) return false
        return SAFE_BOOK_ID_REGEX.matches(bookId)
    }

    /**
     * 将 [bookId] 解析为受 `epubCacheRoot` 严格约束的直接子目录，拒绝任何边界外路径、根目录本身、
     * 符号链接以及数据库/原始书库/数据根目录碰撞。
     */
    fun resolveValidatedBookCacheDir(bookId: String): Path {
        if (!isValidBookId(bookId)) {
            throw IllegalArgumentException("非法的书籍 ID，拒绝访问缓存目录：$bookId")
        }
        val normalizedRoot = epubCacheRoot.toAbsolutePath().normalize()
        val candidate = normalizedRoot.resolve(bookId).normalize()
        if (candidate == normalizedRoot || candidate.parent != normalizedRoot) {
            throw SecurityException("缓存目录越界或指向缓存根目录：$candidate")
        }
        if (Files.isSymbolicLink(candidate)) {
            throw SecurityException("拒绝操作符号链接缓存目录：$candidate")
        }
        val normData = dataDirectory.toAbsolutePath().normalize()
        val normBooks = booksRootDirectory.toAbsolutePath().normalize()
        if (candidate == normData || candidate == normBooks || normBooks.startsWith(candidate) || normData.startsWith(candidate)) {
            throw SecurityException("目标目录与受保护目录冲突：$candidate")
        }
        if (Files.exists(normalizedRoot) && Files.exists(candidate)) {
            val realRoot = normalizedRoot.toRealPath()
            val realCand = candidate.toRealPath()
            if (realCand == realRoot || realCand.parent != realRoot) {
                throw SecurityException("真实路径超出缓存根目录边界：$realCand")
            }
        }
        return candidate
    }

    private fun lockFor(bookId: String): ReentrantLock =
        bookCacheLocks.computeIfAbsent(bookId) { ReentrantLock() }

    fun <T> withBookCacheLock(bookId: String, block: () -> T): T =
        lockFor(bookId).withLock(block)

    // ==================== P1-5: 活跃解析/阅读保护 ====================

    fun acquireParsing(bookId: String) {
        activeParsingCounts.computeIfAbsent(bookId) { AtomicInteger(0) }.incrementAndGet()
    }

    fun releaseParsing(bookId: String) {
        val counter = activeParsingCounts[bookId] ?: return
        if (counter.decrementAndGet() <= 0) {
            activeParsingCounts.remove(bookId, counter)
        }
    }

    fun acquireReading(bookId: String) {
        activeReadingCounts.computeIfAbsent(bookId) { AtomicInteger(0) }.incrementAndGet()
    }

    fun releaseReading(bookId: String) {
        val counter = activeReadingCounts[bookId] ?: return
        if (counter.decrementAndGet() <= 0) {
            activeReadingCounts.remove(bookId, counter)
        }
    }

    fun isBookProtected(bookId: String, extraProtectedBookId: String? = null): Boolean {
        if (extraProtectedBookId != null && bookId == extraProtectedBookId) return true
        val p = activeParsingCounts[bookId]?.get() ?: 0
        if (p > 0) return true
        val r = activeReadingCounts[bookId]?.get() ?: 0
        return r > 0
    }

    // ==================== P0-1: EPUB 临时目录构建与原子切换 ====================

    fun createStagingDir(bookId: String): Path {
        if (!isValidBookId(bookId)) {
            throw IllegalArgumentException("非法的书籍 ID：$bookId")
        }
        ensureDirectories()
        val dir = stagingRoot.resolve("$bookId-${UUID.randomUUID()}").normalize()
        if (dir.parent != stagingRoot) {
            throw SecurityException("临时缓存目录越界：$dir")
        }
        Files.createDirectories(dir)
        return dir
    }

    fun cleanupStagingDir(stagingDir: Path?) {
        if (stagingDir == null) return
        val normalized = stagingDir.toAbsolutePath().normalize()
        if (normalized == stagingRoot || normalized.parent != stagingRoot) return
        safeDeleteDirectoryStrictlyInside(normalized, stagingRoot)
    }

    /** 清理异常退出残留的 `.staging` 临时目录。 */
    fun pruneStaleStagingDirs(maxAgeMs: Long = 3_600_000L) {
        if (!Files.isDirectory(stagingRoot)) return
        val now = clock()
        runCatching {
            Files.list(stagingRoot).use { stream ->
                stream.forEach { child ->
                    if (child.parent == stagingRoot && !Files.isSymbolicLink(child)) {
                        val mtime = runCatching { Files.getLastModifiedTime(child).toMillis() }.getOrDefault(0L)
                        if (now - mtime >= maxAgeMs) {
                            safeDeleteDirectoryStrictlyInside(child, stagingRoot)
                        }
                    }
                }
            }
        }
    }

    /**
     * 原子切换 EPUB 缓存目录：将校验通过的 [stagingDir] 原子替换为正式 `epubCacheRoot/<bookId>`。
     * 返回一个事务回滚回调：若外层 SQLite `commit()` 失败，可恢复旧缓存目录。
     */
    class StagedCacheSwapHandle(
        private val cacheManager: LocalLibraryCacheManager,
        val bookId: String,
        val liveDir: Path,
        val backupDir: Path?,
        val newSizeBytes: Long,
        val oldSizeBytes: Long,
    ) {
        fun commitSwap() {
            backupDir?.let { cacheManager.cleanupStagingDir(it) }
            cacheManager.recordBookCacheSize(bookId, newSizeBytes, cacheManager.clock())
        }

        fun rollbackSwap() {
            cacheManager.withBookCacheLock(bookId) {
                if (Files.exists(liveDir, LinkOption.NOFOLLOW_LINKS)) {
                    cacheManager.safeDeleteDirectoryStrictlyInside(liveDir, cacheManager.epubCacheRoot)
                }
                if (backupDir != null && Files.exists(backupDir, LinkOption.NOFOLLOW_LINKS)) {
                    runCatching {
                        Files.move(backupDir, liveDir, StandardCopyOption.ATOMIC_MOVE)
                    }.recoverCatching {
                        Files.move(backupDir, liveDir, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
                cacheManager.recordBookCacheSize(bookId, oldSizeBytes, cacheManager.clock())
            }
        }
    }

    fun swapStagingToLive(bookId: String, stagingDir: Path, expectedVersion: Int): StagedCacheSwapHandle {
        val liveDir = resolveValidatedBookCacheDir(bookId)
        val normStage = stagingDir.toAbsolutePath().normalize()
        if (normStage.parent != stagingRoot || !Files.isDirectory(normStage)) {
            throw IllegalStateException("无效的 EPUB 临时缓存目录：$normStage")
        }
        if (!LocalLibraryParser.isEpubCacheValid(normStage, expectedVersion)) {
            throw IllegalStateException("EPUB 临时缓存版本校验失败（期望 v$expectedVersion）")
        }
        val newSize = computeSingleDirSize(normStage)
        return withBookCacheLock(bookId) {
            ensureDirectories()
            val oldSize = cacheIndex[bookId]?.sizeBytes
                ?: if (Files.isDirectory(liveDir)) computeSingleDirSize(liveDir) else 0L
            var backupDir: Path? = null
            if (Files.exists(liveDir, LinkOption.NOFOLLOW_LINKS)) {
                backupDir = stagingRoot.resolve("backup-$bookId-${UUID.randomUUID()}").normalize()
                try {
                    Files.move(liveDir, backupDir, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Throwable) {
                    Files.move(liveDir, backupDir, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            try {
                try {
                    Files.move(normStage, liveDir, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Throwable) {
                    Files.move(normStage, liveDir, StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (moveErr: Throwable) {
                // 恢复旧目录
                if (backupDir != null && Files.exists(backupDir, LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { Files.move(backupDir, liveDir, StandardCopyOption.REPLACE_EXISTING) }
                }
                throw moveErr
            }
            StagedCacheSwapHandle(
                cacheManager = this,
                bookId = bookId,
                liveDir = liveDir,
                backupDir = backupDir,
                newSizeBytes = newSize,
                oldSizeBytes = oldSize,
            )
        }
    }

    // ==================== P0-2: 统一安全删除入口 ====================

    /**
     * 安全删除单本书的 EPUB 缓存目录。
     * @param skipIfActive 若为 true，当该书正在解析或阅读时跳过删除并返回 null。
     */
    fun deleteBookCache(bookId: String, skipIfActive: Boolean = false): Long? {
        val target = resolveValidatedBookCacheDir(bookId)
        if (skipIfActive && isBookProtected(bookId)) {
            return null
        }
        return withBookCacheLock(bookId) {
            if (skipIfActive && isBookProtected(bookId)) {
                return@withBookCacheLock null
            }
            val freed = if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                safeDeleteDirectoryStrictlyInside(target, epubCacheRoot)
            } else {
                0L
            }
            removeBookFromIndex(bookId)
            freed
        }
    }

    /** 清空全部非活跃书籍的 EPUB 缓存子目录（严禁删除 epubCacheRoot 本身或 .staging 外的受保护路径）。 */
    fun clearAllInactiveBookCaches(): Pair<Long, Int> {
        if (!Files.isDirectory(epubCacheRoot)) return 0L to 0
        var totalFreed = 0L
        var affected = 0
        val children = mutableListOf<String>()
        runCatching {
            Files.list(epubCacheRoot).use { stream ->
                stream.forEach { child ->
                    val name = child.fileName?.toString().orEmpty()
                    if (isValidBookId(name) && !Files.isSymbolicLink(child) && Files.isDirectory(child)) {
                        children.add(name)
                    }
                }
            }
        }
        for (bookId in children) {
            val freed = deleteBookCache(bookId, skipIfActive = true)
            if (freed != null) {
                totalFreed += freed
                affected++
            }
        }
        return totalFreed to affected
    }

    /** 底层受控目录删除：严格限制仅删除 [strictParent] 下的直接子目录，绝不跟随符号链接，绝不删除根目录。 */
    private fun safeDeleteDirectoryStrictlyInside(target: Path, strictParent: Path): Long {
        val normParent = strictParent.toAbsolutePath().normalize()
        val normTarget = target.toAbsolutePath().normalize()
        if (normTarget == normParent || normTarget.parent != normParent) {
            throw SecurityException("拒绝删除非受控边界目录：$normTarget（期望父目录：$normParent）")
        }
        if (Files.isSymbolicLink(normTarget)) {
            throw SecurityException("拒绝删除符号链接目录：$normTarget")
        }
        if (!Files.exists(normTarget, LinkOption.NOFOLLOW_LINKS)) return 0L

        val realParent = runCatching { normParent.toRealPath() }.getOrElse { normParent }
        val realTarget = runCatching { normTarget.toRealPath() }.getOrElse { normTarget }
        if (realTarget == realParent || realTarget.parent != realParent) {
            throw SecurityException("真实目标路径逃逸受控边界：$realTarget")
        }

        var freed = 0L
        Files.walkFileTree(normTarget, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }
                if (!dir.toAbsolutePath().normalize().startsWith(normTarget)) {
                    throw SecurityException("目录遍历越界：$dir")
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!file.toAbsolutePath().normalize().startsWith(normTarget)) {
                    throw SecurityException("文件删除越界：$file")
                }
                if (!attrs.isSymbolicLink) {
                    freed += attrs.size()
                }
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (dir.toAbsolutePath().normalize().startsWith(normTarget)) {
                    Files.deleteIfExists(dir)
                }
                return FileVisitResult.CONTINUE
            }
        })
        return freed
    }

    // ==================== P1-5: 增量容量统计 + 定时校准 + 单实例 LRU ====================

    /** 定时全量校准 EPUB 缓存索引（仅启动及定时巡检时调用，绝不在每解析一本书时递归遍历）。 */
    fun calibrateCacheIndex(): Long {
        fullCacheWalkCount.incrementAndGet()
        if (!Files.isDirectory(epubCacheRoot)) {
            cacheIndex.clear()
            totalCacheBytes.set(0L)
            indexInitialized.set(true)
            return 0L
        }
        val fresh = HashMap<String, CacheEntry>()
        var sum = 0L
        runCatching {
            Files.list(epubCacheRoot).use { stream ->
                stream.forEach { child ->
                    val name = child.fileName?.toString().orEmpty()
                    if (isValidBookId(name) && !Files.isSymbolicLink(child) && Files.isDirectory(child)) {
                        val sz = computeSingleDirSize(child)
                        val lru = readCacheLastAccess(child)
                        fresh[name] = CacheEntry(name, sz, lru)
                        sum += sz
                    }
                }
            }
        }
        cacheIndex.clear()
        cacheIndex.putAll(fresh)
        totalCacheBytes.set(sum)
        indexInitialized.set(true)
        return sum
    }

    fun getTotalEpubCacheBytes(): Long {
        if (!indexInitialized.get()) {
            return calibrateCacheIndex()
        }
        return totalCacheBytes.get().coerceAtLeast(0L)
    }

    fun recordBookCacheSize(bookId: String, newSizeBytes: Long, now: Long = clock()) {
        if (!isValidBookId(bookId)) return
        val safeNew = newSizeBytes.coerceAtLeast(0L)
        val prev = cacheIndex[bookId]
        if (prev != null) {
            val delta = safeNew - prev.sizeBytes
            prev.sizeBytes = safeNew
            prev.lastAccessAt = maxOf(prev.lastAccessAt, now)
            totalCacheBytes.addAndGet(delta)
        } else {
            cacheIndex[bookId] = CacheEntry(bookId, safeNew, now)
            totalCacheBytes.addAndGet(safeNew)
        }
        indexInitialized.set(true)
    }

    fun recordBookCacheDelta(bookId: String, addedBytes: Long, now: Long = clock()) {
        if (!isValidBookId(bookId)) return
        if (!indexInitialized.get()) {
            calibrateCacheIndex()
        }
        val prev = cacheIndex[bookId]
        if (prev != null) {
            val next = (prev.sizeBytes + addedBytes).coerceAtLeast(0L)
            val delta = next - prev.sizeBytes
            prev.sizeBytes = next
            prev.lastAccessAt = maxOf(prev.lastAccessAt, now)
            totalCacheBytes.addAndGet(delta)
        } else {
            val safe = addedBytes.coerceAtLeast(0L)
            cacheIndex[bookId] = CacheEntry(bookId, safe, now)
            totalCacheBytes.addAndGet(safe)
        }
    }

    fun touchBookAccess(bookId: String, now: Long = clock()) {
        if (!isValidBookId(bookId)) return
        cacheIndex[bookId]?.let { it.lastAccessAt = maxOf(it.lastAccessAt, now) }
        val dir = runCatching { resolveValidatedBookCacheDir(bookId) }.getOrNull() ?: return
        LocalLibraryParser.touchEpubCacheAccess(dir, now)
    }

    private fun removeBookFromIndex(bookId: String) {
        val removed = cacheIndex.remove(bookId)
        if (removed != null) {
            totalCacheBytes.addAndGet(-removed.sizeBytes)
            if (totalCacheBytes.get() < 0L) totalCacheBytes.set(0L)
        }
    }

    /**
     * P1-5 单实例增量 LRU 缓存清理：
     * - O(1) 检查增量总容量，未超配额直接返回（零磁盘遍历）；
     * - 仅允许单实例执行淘汰，并发触发自动去重；
     * - 正在解析或正在阅读中的书籍受活跃锁保护，绝不会被并发清理。
     */
    fun enforceCacheQuotaIfNeeded(
        cacheQuotaGb: Double,
        protectBookId: String? = null,
    ): LocalLibraryCacheCleanupResult {
        val quotaBytes = cacheQuotaBytesOverride ?: (cacheQuotaGb * 1024.0 * 1024.0 * 1024.0).toLong()
        if (quotaBytes <= 0L) {
            return LocalLibraryCacheCleanupResult(ok = true, freedBytes = 0L, affectedBooks = 0, message = "缓存配额未开启")
        }
        if (!indexInitialized.get()) {
            calibrateCacheIndex()
        }
        if (totalCacheBytes.get() <= quotaBytes) {
            return LocalLibraryCacheCleanupResult(ok = true, freedBytes = 0L, affectedBooks = 0, message = "缓存占用未超出配额")
        }
        // 单实例非重入保护：已有 LRU 清理进行中时直接返回，避免并发风暴
        if (!lruEvictionRunning.compareAndSet(false, true)) {
            return LocalLibraryCacheCleanupResult(ok = true, freedBytes = 0L, affectedBooks = 0, message = "已有 LRU 清理任务正在执行")
        }
        try {
            lruEvictionRunCount.incrementAndGet()
            var currentTotal = totalCacheBytes.get()
            if (currentTotal <= quotaBytes) {
                return LocalLibraryCacheCleanupResult(ok = true, freedBytes = 0L, affectedBooks = 0, message = "缓存占用未超出配额")
            }
            val targetBytes = (quotaBytes * 0.85).toLong()
            // 从内存索引快照排序，同步刷新最近 .last_access 避免测试或跨进程写入偏移
            val candidates = cacheIndex.values
                .map { entry ->
                    val dir = runCatching { resolveValidatedBookCacheDir(entry.bookId) }.getOrNull()
                    val diskTs = if (dir != null && Files.isDirectory(dir)) readCacheLastAccess(dir) else entry.lastAccessAt
                    val effectiveTs = if (diskTs > 0L) diskTs else entry.lastAccessAt
                    entry.lastAccessAt = effectiveTs
                    entry
                }
                .sortedBy { it.lastAccessAt }

            var freed = 0L
            var evicted = 0
            for (entry in candidates) {
                if (currentTotal <= targetBytes) break
                if (isBookProtected(entry.bookId, protectBookId)) continue
                val deleted = runCatching { deleteBookCache(entry.bookId, skipIfActive = true) }.getOrNull() ?: continue
                freed += deleted
                currentTotal = totalCacheBytes.get()
                evicted++
            }
            return LocalLibraryCacheCleanupResult(
                ok = true,
                freedBytes = freed,
                affectedBooks = evicted,
                message = if (evicted > 0) "已自动 LRU 清理 $evicted 本书的可重建缓存" else "无可淘汰的非活跃缓存",
            )
        } finally {
            lruEvictionRunning.set(false)
        }
    }

    // ==================== P1-8: 磁盘剩余空间保护 ====================

    fun getDataDiskSpace(): Pair<Long, Long> {
        val overrideUsable = dataDiskUsableBytesOverride?.invoke()
        val fsPair = runCatching {
            var target: Path? = dataDirectory
            while (target != null && !Files.exists(target)) {
                target = target.parent
            }
            if (target == null) 0L to 0L
            else {
                val fs = Files.getFileStore(target)
                fs.totalSpace to fs.usableSpace
            }
        }.getOrDefault(0L to 0L)
        return if (overrideUsable != null) {
            maxOf(fsPair.first, overrideUsable) to overrideUsable.coerceAtLeast(0L)
        } else {
            fsPair
        }
    }

    fun isLowDiskSpace(minFreeDiskGb: Double): Boolean {
        if (minFreeDiskGb <= 0.0) return false
        val thresholdBytes = (minFreeDiskGb * 1024.0 * 1024.0 * 1024.0).toLong()
        val (_, usable) = getDataDiskSpace()
        return usable < thresholdBytes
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

    internal fun computeSingleDirSize(dir: Path): Long {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(dir)) return 0L
        var sum = 0L
        runCatching {
            Files.walkFileTree(dir, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                    return if (attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink) sum += attrs.size()
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return sum
    }

    companion object {
        const val STAGING_DIR_NAME = ".staging"
        private val SAFE_BOOK_ID_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}$")
    }
}
