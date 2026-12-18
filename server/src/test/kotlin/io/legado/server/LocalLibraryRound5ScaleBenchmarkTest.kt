package io.legado.server

import com.sun.management.OperatingSystemMXBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.lang.management.ManagementFactory
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max

/**
 * 第四轮复审（600fd55）真实入口试点（150 本）与 ~12 GB 规模（混合模式并发 2 vs 3）基准测试。
 *
 * 运行命令：
 *   ./gradlew :server:localLibraryRound5ScaleBenchmark
 *   ./gradlew :server:localLibraryRound5ScaleBenchmark -Pr5BenchMode=pilot150
 *   ./gradlew :server:localLibraryRound5ScaleBenchmark -Pr5BenchMode=scale12gb
 *
 * 严格约束（无模拟时钟、无模拟磁盘空间、源文件真实只读权限）：
 * - fileStableWaitSeconds = 60（真实 60 秒墙钟稳定等待）
 * - minFreeDiskGb = 10.0（真实操作系统可用空间检查）
 * - parseMode = "hybrid"、cacheQuotaGb = 5.0、maxFileSizeMb = 100
 * - 源书库目录全量设 POSIX 只读权限（目录 r-xr-xr-x，文件 r--r--r--），并在测试结束核对只读完整性后彻底清理临时目录。
 */
class LocalLibraryRound5ScaleBenchmarkTest {

    private val gb18030: Charset = Charset.forName("GB18030")

    private data class CorpusStats(
        val totalFiles: Int,
        val uniqueValidCount: Int,
        val duplicateCount: Int,
        val expectedFailureCount: Int,
        val txtUtf8Count: Int,
        val txtGb18030Count: Int,
        val epubCount: Int,
        val totalBytes: Long,
        val diskPaths: Set<String>,
        val immutableSnapshot: Map<String, Pair<Long, Long>>,
    )

    private data class RunMetrics(
        val label: String,
        val configuredConcurrency: Int,
        val maxObservedConcurrency: Int,
        val walkMs: Long,
        val waitAndIngestMs: Long,
        val parseOnlyMs: Long,
        val totalEndToEndMs: Long,
        val totalFiles: Int,
        val succeededCount: Int,
        val duplicateCount: Int,
        val failedCount: Int,
        val missingInDbPaths: Int,
        val extraInDbPaths: Int,
        val peakHeapMb: Double,
        val peakRssMb: Double,
        val vmHwmMb: Double,
        val minFreeDiskGb: Double,
        val readerSamples: Int,
        val readerP50Ms: Double,
        val readerP95Ms: Double,
        val readerMaxMs: Double,
        val repeatScanMs: Long,
        val repeatReparseCount: Long,
        val dbAndWalMb: Double,
        val epubCacheMb: Double,
        val avgCpuPct: Double,
        val peakCpuPct: Double,
    )

    private fun readLinuxStatusKb(field: String): Long {
        val statusPath = Path.of("/proc/self/status")
        if (!Files.isReadable(statusPath)) return -1L
        return runCatching {
            Files.readAllLines(statusPath).firstOrNull { it.startsWith("$field:") }
                ?.substringAfter(':')
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.firstOrNull()
                ?.toLongOrNull()
                ?: -1L
        }.getOrDefault(-1L)
    }

    private fun makeReadOnlyRecursive(root: Path) {
        val filePerms = PosixFilePermissions.fromString("r--r--r--")
        val dirPerms = PosixFilePermissions.fromString("r-xr-xr-x")
        val dirs = mutableListOf<Path>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                runCatching { Files.setPosixFilePermissions(file, filePerms) }
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                dirs.add(dir)
                return FileVisitResult.CONTINUE
            }
        })
        for (d in dirs) {
            runCatching { Files.setPosixFilePermissions(d, dirPerms) }
        }
    }

    private fun makeWritableAndDeleteRecursive(root: Path) {
        if (!Files.exists(root)) return
        val dirPerms = PosixFilePermissions.fromString("rwxr-xr-x")
        val filePerms = PosixFilePermissions.fromString("rw-r--r--")
        runCatching {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    runCatching { Files.setPosixFilePermissions(dir, dirPerms) }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    runCatching { Files.setPosixFilePermissions(file, filePerms) }
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    private fun buildChapterBlock(charset: Charset, targetBytes: Int): ByteArray {
        val para = "山河万里风起云涌，青衫少年立于苍崖之巅，听松涛拍岸、观星河垂落，心中暗自推演着古老典籍中记载的秘术心法。远处群峰隐于薄雾之中，石阶蜿蜒通向云海深处，山风卷起衣袂猎猎作响，剑鞘上的古纹在暮色下泛起微弱幽光。他回想起三年前离开宗门时的誓言，深吸一口微凉的山间清气，缓缓抬步踏上石桥，沿着蜿蜒古道朝前方的关隘行去，目光沉静而坚定。\n"
        val paraBytes = para.toByteArray(charset)
        val sb = java.io.ByteArrayOutputStream(targetBytes + paraBytes.size)
        while (sb.size() < targetBytes) {
            sb.write(paraBytes)
        }
        return sb.toByteArray()
    }

    private fun writeFastTxtBook(
        target: Path,
        targetBytes: Long,
        charset: Charset,
        chapterCount: Int,
        bodyChunk: ByteArray,
        bookTag: String,
        withBom: Boolean = false,
    ): Long {
        Files.createDirectories(target.parent)
        val perChapterTarget = max(4096L, targetBytes / max(1, chapterCount))
        BufferedOutputStream(Files.newOutputStream(target), 512 * 1024).use { out ->
            if (withBom && charset == StandardCharsets.UTF_8) {
                out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
            }
            for (c in 1..chapterCount) {
                val header = (if (c == 1) "第${c}章 卷首开篇_${bookTag}\n" else "第${c}章 篇章_${c}_${bookTag}\n").toByteArray(charset)
                out.write(header)
                var rem = perChapterTarget - header.size
                while (rem > 0L) {
                    val toWrite = minOf(rem, bodyChunk.size.toLong()).toInt()
                    out.write(bodyChunk, 0, toWrite)
                    rem -= toWrite
                }
            }
        }
        return Files.size(target)
    }

    private fun writeFastRealEpubBook(
        target: Path,
        title: String,
        targetCompressedBytes: Long,
        chapterCount: Int,
        seed: Long,
        chapterXhtmlTemplate: ByteArray,
    ): Long {
        Files.createDirectories(target.parent)
        val rng = Random(seed)
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        fun fakePng(sizeBytes: Int): ByteArray {
            val arr = ByteArray(sizeBytes)
            rng.nextBytes(arr)
            System.arraycopy(pngHeader, 0, arr, 0, pngHeader.size)
            return arr
        }

        val coverPayload = fakePng(256 * 1024)
        val payloadRem = (targetCompressedBytes - coverPayload.size - 128 * 1024).coerceAtLeast(512 * 1024)
        val illus1Size = (payloadRem / 2).toInt().coerceIn(256 * 1024, 5 * 1024 * 1024)
        val illus2Size = (payloadRem - illus1Size).toInt().coerceIn(256 * 1024, 5 * 1024 * 1024)
        val illus1 = fakePng(illus1Size)
        val illus2 = fakePng(illus2Size)

        ZipOutputStream(BufferedOutputStream(Files.newOutputStream(target), 256 * 1024)).use { zos ->
            zos.setLevel(Deflater.BEST_SPEED)
            fun put(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
            put("mimetype", "application/epub+zip".toByteArray(StandardCharsets.US_ASCII))
            put(
                "META-INF/container.xml",
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            val manifest = buildString {
                for (i in 1..chapterCount) append("""<item id="ch$i" href="ch$i.xhtml" media-type="application/xhtml+xml"/>""")
                append("""<item id="img_cover" href="cover.png" media-type="image/png"/>""")
                append("""<item id="img_1" href="illus1.png" media-type="image/png"/>""")
                append("""<item id="img_2" href="illus2.png" media-type="image/png"/>""")
            }
            val spine = (1..chapterCount).joinToString("") { """<itemref idref="ch$it"/>""" }
            put(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>$title</dc:title><dc:creator>压测作者</dc:creator><meta name="cover" content="img_cover"/></metadata><manifest><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>$manifest</manifest><spine toc="ncx">$spine</spine></package>"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            val navPoints = (1..chapterCount).joinToString("") {
                """<navPoint id="n$it" playOrder="$it"><navLabel><text>第${it}章 星海篇章$it</text></navLabel><content src="ch$it.xhtml"/></navPoint>"""
            }
            put(
                "OEBPS/toc.ncx",
                """<?xml version="1.0" encoding="UTF-8"?><ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap>$navPoints</navMap></ncx>"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            put("OEBPS/cover.png", coverPayload)
            put("OEBPS/illus1.png", illus1)
            put("OEBPS/illus2.png", illus2)
            for (i in 1..chapterCount) {
                put("OEBPS/ch$i.xhtml", chapterXhtmlTemplate)
            }
        }
        return Files.size(target)
    }

    private fun snapshotReadOnlyCorpus(booksDir: Path): Pair<Set<String>, Map<String, Pair<Long, Long>>> {
        val realRoot = booksDir.toRealPath()
        val paths = LinkedHashSet<String>()
        val snap = LinkedHashMap<String, Pair<Long, Long>>()
        Files.walk(realRoot).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { f ->
                val rel = realRoot.relativize(f).toString().replace('\\', '/')
                paths.add(rel)
                snap[rel] = Files.size(f) to Files.getLastModifiedTime(f).toMillis()
            }
        }
        return paths to snap
    }

    private fun verifyReadOnlyCorpusUntouched(booksDir: Path, expected: Map<String, Pair<Long, Long>>) {
        val (_, actual) = snapshotReadOnlyCorpus(booksDir)
        assertEquals("Read-only source corpus file set must never change", expected.keys, actual.keys)
        for ((rel, pair) in expected) {
            assertEquals("Source file size/mtime must remain untouched: $rel", pair, actual[rel])
        }
    }

    private suspend fun executeRealEntryRun(
        label: String,
        booksDir: Path,
        dataDir: Path,
        corpus: CorpusStats,
        concurrency: Int,
        maxParseWaitMinutes: Long = 20L,
    ): RunMetrics {
        Files.createDirectories(dataDir)
        val dbPath = dataDir.resolve("legado.sqlite")
        val db = Database(dbPath.toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)

        val osBean = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
        val peakHeapBytes = AtomicLong(0L)
        val peakRssKb = AtomicLong(0L)
        val minFreeDiskBytes = AtomicLong(Long.MAX_VALUE)
        val cpuSamples = CopyOnWriteArrayList<Double>()
        val readLatenciesMs = CopyOnWriteArrayList<Double>()
        val sampling = AtomicBoolean(true)
        val readerActive = AtomicBoolean(false)

        val fileStore = Files.getFileStore(dataDir)
        minFreeDiskBytes.set(fileStore.usableSpace)

        val samplerJob = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            while (sampling.get()) {
                val rt = Runtime.getRuntime()
                peakHeapBytes.accumulateAndGet((rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L), ::max)
                val rss = readLinuxStatusKb("VmRSS")
                if (rss > 0L) peakRssKb.accumulateAndGet(rss, ::max)
                val free = runCatching { fileStore.usableSpace }.getOrDefault(Long.MAX_VALUE)
                if (free > 0L) minFreeDiskBytes.accumulateAndGet(free, ::minOf)
                val cpu = osBean?.processCpuLoad ?: -1.0
                if (cpu >= 0.0) cpuSamples.add(cpu * 100.0)
                delay(500)
            }
        }

        val readerJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            var rr = 0
            while (sampling.get()) {
                if (!readerActive.get()) {
                    delay(200)
                    continue
                }
                val parsedBooks = runCatching {
                    service.store.queryBooks(parseStatus = "parsed", page = 1, pageSize = 48).items
                }.getOrDefault(emptyList())
                if (parsedBooks.isNotEmpty()) {
                    val pick = parsedBooks[rr % parsedBooks.size]
                    rr++
                    val t0 = System.nanoTime()
                    val chs = service.getBookChaptersForReader(pick.id)
                    if (chs.isNotEmpty()) {
                        val idx = rr % chs.size
                        val content = service.readChapterContentForReader(pick.id, chs[idx].url, runner)
                        assertTrue("Reader content must be non-empty for ${pick.title}", content.content.isNotEmpty())
                    }
                    readLatenciesMs.add((System.nanoTime() - t0) / 1_000_000.0)
                }
                delay(250)
            }
        }

        try {
            // 真实生产配置：无模拟时钟、无模拟磁盘空间、60 秒稳定等待、10 GB 磁盘剩余保护、hybrid 并发 2 或 3
            service.updateSettings(
                service.getSettings().copy(
                    parseMode = "hybrid",
                    parseConcurrency = concurrency,
                    fileStableWaitSeconds = 60,
                    maxFileSizeMb = 100,
                    cacheQuotaGb = 5.0,
                    minFreeDiskGb = 10.0,
                    autoAddToShelf = false,
                    scanOnStartup = false,
                    autoScanEnabled = false,
                    autoDeduplicate = true,
                    autoCategorize = true,
                ),
            )
            // 保留真实 60s 稳定等待，仅保持默认/5s 巡检轮询间隔以精确捕获稳定完成时刻
            service.stabilityCheckIntervalMs = 5_000L
            service.maxObservedParseConcurrency.set(0)
            service.start()

            val runStartMs = System.currentTimeMillis()
            val scanResp = service.triggerScan(LocalLibraryScanRequest(mode = "incremental"))
            assertTrue("[$label] triggerScan must succeed: ${scanResp.message}", scanResp.ok && !scanResp.taskId.isNullOrBlank())
            val scanTaskId = scanResp.taskId!!

            // 1. 等待目录遍历进入 waiting_stable（真实 60s 等待期）
            val walkDeadline = System.currentTimeMillis() + 5 * 60_000L
            var walkedTask: LocalLibraryTaskItem? = null
            while (System.currentTimeMillis() < walkDeadline) {
                val t = service.store.getTask(scanTaskId)
                if (t != null && t.walkFinishedAt != null) {
                    walkedTask = t
                    break
                }
                delay(200)
            }
            assertNotNull("[$label] Scan walk must finish and record walkFinishedAt", walkedTask)
            assertEquals("[$label] Scan task must enter waiting_stable under 60s real wait", "waiting_stable", walkedTask!!.status)

            // 2. 等待真实 60s 稳定等待 + SHA256 入库完成
            val ingestDeadline = System.currentTimeMillis() + 10 * 60_000L
            var ingestedTask: LocalLibraryTaskItem? = null
            while (System.currentTimeMillis() < ingestDeadline) {
                val t = service.store.getTask(scanTaskId)
                if (t != null && t.status == "completed" && t.ingestFinishedAt != null) {
                    ingestedTask = t
                    break
                }
                delay(500)
            }
            assertNotNull("[$label] Stability wait and ingest must finish cleanly", ingestedTask)
            val waitAndIngestMs = ingestedTask!!.ingestFinishedAt!! - (ingestedTask.startedAt ?: runStartMs)
            assertTrue(
                "[$label] Real 60s stability wait must make wait+ingest >= 60s (actual=${waitAndIngestMs}ms)",
                waitAndIngestMs >= 59_000L,
            )

            // 3. 入库完成后开启并发阅读负载，等待全部书籍解析至 parse_completed
            readerActive.set(true)
            val parseDeadline = System.currentTimeMillis() + maxParseWaitMinutes * 60_000L
            var lastLogAt = System.currentTimeMillis()
            var finalTask: LocalLibraryTaskItem? = null
            while (System.currentTimeMillis() < parseDeadline) {
                val t = service.store.getTask(scanTaskId)
                val st = service.store.queryDbStats()
                if (System.currentTimeMillis() - lastLogAt >= 20_000L) {
                    lastLogAt = System.currentTimeMillis()
                    println(
                        "  [$label] progress: parsed=${st.parsedCount}/${corpus.uniqueValidCount}, " +
                            "pending=${st.pendingCount}, parsing=${st.parsingCount}, failed=${st.failedCount}, " +
                            "stage=${t?.stage}, readers=${readLatenciesMs.size}",
                    )
                }
                if (t != null && t.stage == "parse_completed" && t.parseFinishedAt != null && st.pendingCount == 0L && st.parsingCount == 0L) {
                    finalTask = t
                    break
                }
                delay(500)
            }
            readerActive.set(false)
            sampling.set(false)
            readerJob.join()
            samplerJob.join()

            assertNotNull("[$label] All books must reach parse_completed within ${maxParseWaitMinutes}m", finalTask)
            val taskSummary = finalTask!!

            // 校验扫描汇总与预期精确一致
            assertEquals("[$label] totalItems mismatch", corpus.totalFiles, taskSummary.totalItems)
            assertEquals("[$label] succeededItems mismatch", corpus.uniqueValidCount, taskSummary.succeededItems)
            assertEquals("[$label] duplicateItems mismatch", corpus.duplicateCount, taskSummary.duplicateItems)
            assertEquals("[$label] failedItems mismatch", corpus.expectedFailureCount, taskSummary.failedItems)
            assertEquals("[$label] waitingItems must be 0", 0, taskSummary.waitingItems)

            val dbStats = service.store.queryDbStats()
            assertEquals("[$label] parsedCount mismatch", corpus.uniqueValidCount.toLong(), dbStats.parsedCount)
            assertEquals("[$label] failedCount mismatch", corpus.expectedFailureCount.toLong(), dbStats.failedCount)

            // 4. 路径逐条对账（磁盘路径集合 vs library_files 路径集合）
            val dbPaths = db.withRead { conn ->
                conn.prepareStatement("select relative_path from library_files where status != 'missing'").use { st ->
                    st.executeQuery().use { rs ->
                        buildSet { while (rs.next()) add(rs.getString(1)) }
                    }
                }
            }
            val missingInDb = corpus.diskPaths - dbPaths
            val extraInDb = dbPaths - corpus.diskPaths
            assertEquals("[$label] Unexpected missing paths in DB: $missingInDb", 0, missingInDb.size)
            assertEquals("[$label] Unexpected extra paths in DB: $extraInDb", 0, extraInDb.size)

            // 5. 重复增量扫描重析数验证（必须为 0！）
            val parseBeforeRepeat = service.parseExecutionCount.get()
            val repeatStartNs = System.nanoTime()
            val repeatResp = service.triggerScan(LocalLibraryScanRequest(mode = "incremental"))
            assertTrue("[$label] Repeat triggerScan must succeed", repeatResp.ok && !repeatResp.taskId.isNullOrBlank())
            val repeatTaskId = repeatResp.taskId!!
            val repeatDeadline = System.currentTimeMillis() + 3 * 60_000L
            var repeatDone: LocalLibraryTaskItem? = null
            while (System.currentTimeMillis() < repeatDeadline) {
                val t = service.store.getTask(repeatTaskId)
                if (t != null && t.status == "completed") {
                    repeatDone = t
                    break
                }
                delay(100)
            }
            assertNotNull("[$label] Repeat scan must complete", repeatDone)
            val repeatScanMs = (System.nanoTime() - repeatStartNs) / 1_000_000L
            delay(500)
            val repeatReparseCount = service.parseExecutionCount.get() - parseBeforeRepeat
            assertEquals("[$label] Repeat incremental scan must trigger 0 reparses", 0L, repeatReparseCount)

            // 6. 验证只读原书未发生任何修改、未复制到 local_books
            verifyReadOnlyCorpusUntouched(booksDir, corpus.immutableSnapshot)
            val localBooksDir = dataDir.resolve("local_books")
            val copiedCount = if (Files.isDirectory(localBooksDir)) Files.list(localBooksDir).use { it.count() } else 0L
            assertEquals("[$label] Source books must never be copied into local_books", 0L, copiedCount)

            val startedAt = taskSummary.startedAt ?: runStartMs
            val walkMs = (taskSummary.walkFinishedAt!! - startedAt).coerceAtLeast(0L)
            val parseOnlyMs = (taskSummary.parseFinishedAt!! - taskSummary.ingestFinishedAt!!).coerceAtLeast(0L)
            val totalEndToEndMs = (taskSummary.parseFinishedAt - startedAt).coerceAtLeast(0L)

            val sortedReads = readLatenciesMs.sorted()
            fun pct(p: Double): Double = if (sortedReads.isEmpty()) 0.0 else sortedReads[((sortedReads.size - 1) * p).toInt()]

            val dbBytes = Files.size(dbPath) +
                (Path.of("${dbPath}-wal").let { if (Files.isRegularFile(it)) Files.size(it) else 0L })
            val epubCacheBytes = service.cacheManager.getTotalEpubCacheBytes()
            val vmHwmKb = readLinuxStatusKb("VmHWM")

            return RunMetrics(
                label = label,
                configuredConcurrency = concurrency,
                maxObservedConcurrency = service.maxObservedParseConcurrency.get(),
                walkMs = walkMs,
                waitAndIngestMs = waitAndIngestMs,
                parseOnlyMs = parseOnlyMs,
                totalEndToEndMs = totalEndToEndMs,
                totalFiles = corpus.totalFiles,
                succeededCount = taskSummary.succeededItems,
                duplicateCount = taskSummary.duplicateItems,
                failedCount = taskSummary.failedItems,
                missingInDbPaths = missingInDb.size,
                extraInDbPaths = extraInDb.size,
                peakHeapMb = peakHeapBytes.get() / (1024.0 * 1024.0),
                peakRssMb = if (peakRssKb.get() > 0) peakRssKb.get() / 1024.0 else -1.0,
                vmHwmMb = if (vmHwmKb > 0) vmHwmKb / 1024.0 else -1.0,
                minFreeDiskGb = minFreeDiskBytes.get() / (1024.0 * 1024.0 * 1024.0),
                readerSamples = sortedReads.size,
                readerP50Ms = pct(0.50),
                readerP95Ms = pct(0.95),
                readerMaxMs = sortedReads.lastOrNull() ?: 0.0,
                repeatScanMs = repeatScanMs,
                repeatReparseCount = repeatReparseCount,
                dbAndWalMb = dbBytes / (1024.0 * 1024.0),
                epubCacheMb = epubCacheBytes / (1024.0 * 1024.0),
                avgCpuPct = if (cpuSamples.isNotEmpty()) cpuSamples.average() else -1.0,
                peakCpuPct = cpuSamples.maxOrNull() ?: -1.0,
            )
        } finally {
            readerActive.set(false)
            sampling.set(false)
            runCatching { readerJob.cancel() }
            runCatching { samplerJob.cancel() }
            service.stop()
            db.close()
        }
    }

    private fun formatMetricsReport(m: RunMetrics, corpusGb: Double): String = """
        ------------------------------------------------------------------------
        [${m.label}]  Corpus=${"%.2f".format(corpusGb)} GiB | hybrid concurrency=${m.configuredConcurrency} (maxObserved=${m.maxObservedConcurrency})
        ------------------------------------------------------------------------
          Walk Time              : ${m.walkMs} ms
          Wait + Ingest Time     : ${"%.2f".format(m.waitAndIngestMs / 1000.0)} s (${m.waitAndIngestMs} ms, includes real 60s stability wait)
          Parse Total Time       : ${"%.2f".format(m.parseOnlyMs / 1000.0)} s (${m.parseOnlyMs} ms)
          End-to-End Total       : ${"%.2f".format(m.totalEndToEndMs / 1000.0)} s (${m.totalEndToEndMs} ms)
          Batch Reconciliation   : total=${m.totalFiles}, succeeded=${m.succeededCount}, duplicates=${m.duplicateCount}, failed=${m.failedCount}
          Path Recon Diff        : missingInDb=${m.missingInDbPaths}, extraInDb=${m.extraInDbPaths}
          Memory Peak            : JVM Heap=${"%.1f".format(m.peakHeapMb)} MiB | Linux VmRSS Peak=${"%.1f".format(m.peakRssMb)} MiB | VmHWM=${"%.1f".format(m.vmHwmMb)} MiB
          Min Free Disk          : ${"%.2f".format(m.minFreeDiskGb)} GiB (guard=10.0 GiB)
          CPU Usage              : avg=${"%.1f".format(m.avgCpuPct)}% | peak=${"%.1f".format(m.peakCpuPct)}%
          Reader Latency (n=${m.readerSamples}) : P50=${"%.2f".format(m.readerP50Ms)} ms | P95=${"%.2f".format(m.readerP95Ms)} ms | Max=${"%.2f".format(m.readerMaxMs)} ms
          Repeat Scan            : ${m.repeatScanMs} ms | reparsed=${m.repeatReparseCount}
          Storage Overhead       : SQLite+WAL=${"%.2f".format(m.dbAndWalMb)} MiB | EPUB Cache=${"%.2f".format(m.epubCacheMb)} MiB
    """.trimIndent()

    @Test
    fun `1 realistic-entry 150-book pilot batch with real 60s stability wait and 10GB disk guard`() = runBlocking {
        assumeTrue(
            "Manual Round 5 benchmark skipped in routine CI. Run via: ./gradlew :server:localLibraryRound5ScaleBenchmark",
            System.getProperty("legado.r5bench.enabled") == "true",
        )
        val mode = System.getProperty("legado.r5BenchMode") ?: "all"
        assumeTrue("Skipped because r5BenchMode=$mode", mode == "all" || mode == "pilot150")

        val root = Files.createTempDirectory("legado-r5-pilot150-")
        val booksDir = root.resolve("books").also { Files.createDirectories(it) }
        val dataDir = root.resolve("data").also { Files.createDirectories(it) }

        try {
            val utf8Chunk = buildChapterBlock(StandardCharsets.UTF_8, 64 * 1024)
            val gbChunk = buildChapterBlock(gb18030, 64 * 1024)
            val epubXhtml = buildString {
                append("""<html xmlns="http://www.w3.org/1999/xhtml"><body><p><img src="illus1.png"/></p><p><img src="illus2.png"/></p>""")
                repeat(120) { append("<p>星海苍茫，舰队驶过未知星域，船员在日志中记录下真实的观测数据与航行轨迹。</p>\n") }
                append("</body></html>")
            }.toByteArray(StandardCharsets.UTF_8)

            val folders = listOf("A_B/完结", "A1B/完结", "100%/言情", "1000/言情", "玄幻/长篇", "科幻/经典")
            var totalBytes = 0L
            val dupSourcePaths = mutableListOf<Path>()

            // 85 UTF-8 TXT (1.5 ~ 2.5 MiB, 50~90 chapters)
            for (i in 1..85) {
                val p = booksDir.resolve("${folders[i % folders.size]}/《试点UTF8_${"%03d".format(i)}》作者：甲$i.txt")
                totalBytes += writeFastTxtBook(p, (1536L + (i % 5) * 256L) * 1024L, StandardCharsets.UTF_8, 50 + (i % 40), utf8Chunk, "u$i", withBom = (i % 4 == 0))
                if (i <= 8) dupSourcePaths.add(p)
            }
            // 30 GB18030 TXT (1.5 ~ 2.5 MiB, 50~80 chapters)
            for (i in 1..30) {
                val p = booksDir.resolve("历史/《试点GB_${"%03d".format(i)}》作者：乙$i.txt")
                totalBytes += writeFastTxtBook(p, (1536L + (i % 4) * 256L) * 1024L, gb18030, 50 + (i % 30), gbChunk, "g$i")
            }
            // 20 real EPUB (~2 MiB each, 15 chapters)
            for (i in 1..20) {
                val p = booksDir.resolve("精品EPUB/《试点EPUB_${"%03d".format(i)}》作者：丙$i.epub")
                totalBytes += writeFastRealEpubBook(p, "试点EPUB_$i", 2L * 1024L * 1024L, 15, i.toLong() * 31L, epubXhtml)
            }
            // 5 same-name different-content TXT
            for (i in 1..5) {
                val p = booksDir.resolve("同名异容/卷$i/重名长篇.txt")
                totalBytes += writeFastTxtBook(p, 512L * 1024L, StandardCharsets.UTF_8, 25, utf8Chunk, "same_$i")
            }
            // 8 exact duplicates
            for ((idx, src) in dupSourcePaths.withIndex()) {
                val dst = booksDir.resolve("备份副本/副本_${idx + 1}.txt").also { Files.createDirectories(it.parent) }
                Files.copy(src, dst)
                totalBytes += Files.size(dst)
            }
            // 1 empty 0-byte TXT + 1 real non-sparse 102 MiB over-limit TXT
            val emptyFile = booksDir.resolve("异常/零字节空书.txt").also { Files.createDirectories(it.parent) }
            Files.write(emptyFile, ByteArray(0))
            val overFile = booksDir.resolve("异常/超限实写102MB.txt")
            totalBytes += writeFastTxtBook(overFile, 102L * 1024L * 1024L, StandardCharsets.UTF_8, 200, utf8Chunk, "over102")

            makeReadOnlyRecursive(booksDir)
            val (diskPaths, snap) = snapshotReadOnlyCorpus(booksDir)
            assertEquals(150, diskPaths.size)

            val corpus = CorpusStats(
                totalFiles = 150,
                uniqueValidCount = 140,
                duplicateCount = 8,
                expectedFailureCount = 2,
                txtUtf8Count = 92,
                txtGb18030Count = 30,
                epubCount = 20,
                totalBytes = totalBytes,
                diskPaths = diskPaths,
                immutableSnapshot = snap,
            )

            val metrics = executeRealEntryRun(
                label = "PILOT-150 (real 60s wait, read-only)",
                booksDir = booksDir,
                dataDir = dataDir,
                corpus = corpus,
                concurrency = 2,
                maxParseWaitMinutes = 10L,
            )
            println("\n========================================================================")
            println(formatMetricsReport(metrics, totalBytes / (1024.0 * 1024.0 * 1024.0)))
            println("========================================================================\n")
        } finally {
            makeWritableAndDeleteRecursive(root)
        }
    }

    @Test
    fun `2 scale 12GB realistic corpus hybrid concurrency 2 vs 3 comparison`() = runBlocking {
        assumeTrue(
            "Manual Round 5 benchmark skipped in routine CI. Run via: ./gradlew :server:localLibraryRound5ScaleBenchmark",
            System.getProperty("legado.r5bench.enabled") == "true",
        )
        val mode = System.getProperty("legado.r5BenchMode") ?: "all"
        assumeTrue("Skipped because r5BenchMode=$mode", mode == "all" || mode == "scale12gb")

        val targetGb = (System.getProperty("legado.r5TargetGb")?.toDoubleOrNull() ?: 12.0).coerceIn(1.0, 20.0)
        val totalUniqueBooks = (System.getProperty("legado.r5BookCount")?.toIntOrNull() ?: 1000).coerceAtLeast(100)
        val dupCount = (totalUniqueBooks * 0.05).toInt().coerceAtLeast(10)
        val epubCount = (totalUniqueBooks * 0.12).toInt().coerceAtLeast(10)
        val gbCount = (totalUniqueBooks * 0.25).toInt().coerceAtLeast(10)
        val utf8Count = totalUniqueBooks - epubCount - gbCount

        val externalCorpusDirProp = System.getProperty("legado.r5CorpusDir")?.takeIf { it.isNotBlank() }
        val keepCorpus = System.getProperty("legado.r5KeepCorpus") == "true"
        val singleConcurrency = System.getProperty("legado.r5Concurrency")?.toIntOrNull()?.coerceIn(1, 4)
        val concurrenciesToRun = if (singleConcurrency != null) listOf(singleConcurrency) else listOf(2, 3)

        val root = if (externalCorpusDirProp != null) {
            Path.of(externalCorpusDirProp).also { Files.createDirectories(it) }
        } else {
            Files.createTempDirectory("legado-r5-scale12gb-")
        }
        val booksDir = root.resolve("books").also { Files.createDirectories(it) }
        val dataRoot = Files.createTempDirectory("legado-r5-scale12gb-data-")

        try {
            val existingCount = if (Files.isDirectory(booksDir)) {
                Files.walk(booksDir).use { s -> s.filter { Files.isRegularFile(it) }.count() }
            } else 0L

            if (existingCount == 0L) {
                val targetTotalBytes = (targetGb * 1024.0 * 1024.0 * 1024.0).toLong()
                val avgBytesPerFile = targetTotalBytes / (totalUniqueBooks + dupCount)
                val utf8Chunk = buildChapterBlock(StandardCharsets.UTF_8, 128 * 1024)
                val gbChunk = buildChapterBlock(gb18030, 128 * 1024)
                val epubXhtml = buildString {
                    append("""<html xmlns="http://www.w3.org/1999/xhtml"><body><p><img src="illus1.png"/></p><p><img src="illus2.png"/></p>""")
                    repeat(160) { append("<p>星海苍茫，舰队驶过未知星域，船员在日志中记录下真实的观测数据与航行轨迹。</p>\n") }
                    append("</body></html>")
                }.toByteArray(StandardCharsets.UTF_8)

                val folders = listOf(
                    "玄幻/东方玄幻/完本",
                    "都市/现代职场/连载",
                    "历史/架空历史/典藏",
                    "科幻/星际文明/全集",
                    "仙侠/古典仙侠/精校",
                    "武侠/传统武侠/合集",
                    "A_B/特殊目录",
                    "100%/热度排行",
                )

                println("[SCALE-12GB] Generating ~${"%.2f".format(targetGb)} GiB corpus ($totalUniqueBooks unique + $dupCount duplicates: UTF-8=$utf8Count, GB18030=$gbCount, EPUB=$epubCount)...")
                val genStartNs = System.nanoTime()

                val genScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
                val totalWritten = AtomicLong(0L)
                val utf8CreatedPaths = CopyOnWriteArrayList<Path>()

                val jobs = (0 until 4).map { worker ->
                    genScope.async {
                        for (i in 1..utf8Count) {
                            if (i % 4 != worker) continue
                            val folder = folders[i % folders.size]
                            val factor = 0.6 + ((i * 7) % 10) * 0.1
                            val size = (avgBytesPerFile * factor).toLong().coerceIn(2L * 1024L * 1024L, 48L * 1024L * 1024L)
                            val chapters = 80 + (i % 300)
                            val p = booksDir.resolve("$folder/《长篇UTF8_${"%04d".format(i)}》作者：作者$i.txt")
                            val w = writeFastTxtBook(p, size, StandardCharsets.UTF_8, chapters, utf8Chunk, "U$i", withBom = (i % 6 == 0))
                            totalWritten.addAndGet(w)
                            if (i <= dupCount) utf8CreatedPaths.add(p)
                        }
                        for (i in 1..gbCount) {
                            if (i % 4 != worker) continue
                            val folder = folders[(i + 2) % folders.size]
                            val factor = 0.7 + ((i * 3) % 7) * 0.1
                            val size = (avgBytesPerFile * factor).toLong().coerceIn(2L * 1024L * 1024L, 36L * 1024L * 1024L)
                            val chapters = 80 + (i % 240)
                            val p = booksDir.resolve("$folder/《古籍GB_${"%04d".format(i)}》作者：史官$i.txt")
                            totalWritten.addAndGet(writeFastTxtBook(p, size, gb18030, chapters, gbChunk, "G$i"))
                        }
                        for (i in 1..epubCount) {
                            if (i % 4 != worker) continue
                            val folder = folders[(i + 4) % folders.size]
                            val size = avgBytesPerFile.coerceIn(4L * 1024L * 1024L, 16L * 1024L * 1024L)
                            val p = booksDir.resolve("$folder/《精排EPUB_${"%04d".format(i)}》作者：编者$i.epub")
                            totalWritten.addAndGet(writeFastRealEpubBook(p, "精排EPUB_$i", size, 18, i.toLong() * 97L, epubXhtml))
                        }
                    }
                }
                jobs.awaitAll()

                val dupSourcesSorted = utf8CreatedPaths.sortedBy { it.toString() }.take(dupCount)
                for ((idx, src) in dupSourcesSorted.withIndex()) {
                    val dst = booksDir.resolve("备份副本/精确副本_${"%03d".format(idx + 1)}.txt").also { Files.createDirectories(it.parent) }
                    Files.copy(src, dst)
                    totalWritten.addAndGet(Files.size(dst))
                }
                val genSec = (System.nanoTime() - genStartNs) / 1_000_000_000.0
                makeReadOnlyRecursive(booksDir)
                println("[SCALE-12GB] Corpus generated & locked read-only in ${"%.1f".format(genSec)}s at $booksDir")
            } else {
                println("[SCALE-12GB] Reusing existing read-only corpus ($existingCount files) at $booksDir")
            }

            val (diskPaths, snap) = snapshotReadOnlyCorpus(booksDir)
            val actualBytes = snap.values.sumOf { it.first }
            val corpusGb = actualBytes / (1024.0 * 1024.0 * 1024.0)
            println("[SCALE-12GB] Active read-only corpus: ${diskPaths.size} files, ${"%.2f".format(corpusGb)} GiB")

            val corpus = CorpusStats(
                totalFiles = diskPaths.size,
                uniqueValidCount = totalUniqueBooks,
                duplicateCount = diskPaths.size - totalUniqueBooks,
                expectedFailureCount = 0,
                txtUtf8Count = utf8Count,
                txtGb18030Count = gbCount,
                epubCount = epubCount,
                totalBytes = actualBytes,
                diskPaths = diskPaths,
                immutableSnapshot = snap,
            )

            val reports = mutableListOf<String>()
            for (c in concurrenciesToRun) {
                val runDataDir = dataRoot.resolve("data-c$c")
                val metrics = executeRealEntryRun(
                    label = "SCALE-12GB hybrid concurrency=$c",
                    booksDir = booksDir,
                    dataDir = runDataDir,
                    corpus = corpus,
                    concurrency = c,
                    maxParseWaitMinutes = 25L,
                )
                reports.add(formatMetricsReport(metrics, corpusGb))
                makeWritableAndDeleteRecursive(runDataDir)
                System.gc()
                delay(500)
            }

            println(
                """
                ========================================================================
                [ROUND 5 ~12 GB REAL-ENTRY SCALE BENCHMARK REPORT (READ-ONLY CORPUS)]
                Corpus: ${corpus.totalFiles} files (${corpus.uniqueValidCount} unique + ${corpus.duplicateCount} duplicates), ${"%.2f".format(corpusGb)} GiB
                Settings: parseMode=hybrid, fileStableWaitSeconds=60 (real), minFreeDiskGb=10.0 (real), cacheQuotaGb=5.0
                ${reports.joinToString("\n")}
                ========================================================================
                """.trimIndent(),
            )
        } finally {
            makeWritableAndDeleteRecursive(dataRoot)
            if (!keepCorpus) {
                makeWritableAndDeleteRecursive(root)
            }
        }
    }
}
