package io.legado.server

import com.sun.management.OperatingSystemMXBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 独立的大容量真实文件混合压力测试（手动触发，不阻塞常规 CI）：
 *
 * 运行命令示例：
 *   ./gradlew :server:localLibraryStressTest
 *   ./gradlew :server:localLibraryStressTest -PstressTargetMb=2100 -PstressFileCount=80 -PstressConcurrency=3
 *
 * 覆盖：
 * - >= 2GB 真实磁盘文件（混合 TXT UTF-8 / UTF-8 BOM / GB18030 + 真实 EPUB + 大文件 + >16MB 超长单章节 + 三级嵌套目录）
 * - 真实测量扫描耗时、后台并发解析耗时、CPU 占用、JVM 堆内存峰值、SQLite 数据库增长、Linux /proc/self/io 磁盘读写
 * - 解析进行期间同步并发打开书籍与读取 TXT / EPUB 章节的真实延迟（min / p50 / p95 / max）
 */
class LocalLibraryStressBenchmarkTest {
    private val tempDirs = mutableListOf<Path>()

    @After
    fun cleanup() {
        for (dir in tempDirs) {
            runCatching {
                Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        tempDirs.clear()
    }

    private data class ProcIoSnapshot(val readBytes: Long, val writeBytes: Long, val rchar: Long, val wchar: Long)

    private fun readProcIo(): ProcIoSnapshot? {
        val path = Path.of("/proc/self/io")
        if (!Files.isReadable(path)) return null
        return runCatching {
            val map = Files.readAllLines(path).mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx > 0) line.substring(0, idx).trim() to (line.substring(idx + 1).trim().toLongOrNull() ?: 0L) else null
            }.toMap()
            ProcIoSnapshot(
                readBytes = map["read_bytes"] ?: 0L,
                writeBytes = map["write_bytes"] ?: 0L,
                rchar = map["rchar"] ?: 0L,
                wchar = map["wchar"] ?: 0L,
            )
        }.getOrNull()
    }

    private fun writeTxtBook(
        target: Path,
        targetBytes: Long,
        charset: Charset,
        chapterCount: Int,
        withBom: Boolean = false,
        bookTag: String = target.fileName.toString(),
    ): Long {
        Files.createDirectories(target.parent)
        val perChapterTarget = max(4096L, targetBytes / max(1, chapterCount))
        val sampleParagraph = "云海翻涌，长风掠过孤峰，少年握紧手中的古剑，回望身后绵延千里的山河与灯火，心中默念着古老的口诀。\n"
        val paraBytes = sampleParagraph.toByteArray(charset)
        var written = 0L
        BufferedOutputStream(Files.newOutputStream(target), 256 * 1024).use { out ->
            if (withBom && charset == StandardCharsets.UTF_8) {
                val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
                out.write(bom)
                written += bom.size
            }
            for (c in 1..chapterCount) {
                val header = (if (c == 1) "第${c}章 压力测试章节_${c}（${bookTag}）\n" else "第${c}章 压力测试章节_${c}\n").toByteArray(charset)
                out.write(header)
                written += header.size
                var chBytes = header.size.toLong()
                while (chBytes < perChapterTarget) {
                    out.write(paraBytes)
                    chBytes += paraBytes.size
                    written += paraBytes.size
                }
            }
        }
        return Files.size(target)
    }

    private fun writeGiantChapterTxtBook(target: Path, giantChapterBytes: Long): Long {
        Files.createDirectories(target.parent)
        val para = "这是一段用于测试超过16MB超长单章节流式安全分段与完整读取能力的真实中文小说文本内容。\n".toByteArray(StandardCharsets.UTF_8)
        BufferedOutputStream(Files.newOutputStream(target), 256 * 1024).use { out ->
            out.write("第一章 序幕\n普通章节内容，用于对比。\n".toByteArray(StandardCharsets.UTF_8))
            out.write("第二章 超长单章压测\n".toByteArray(StandardCharsets.UTF_8))
            var written = 0L
            while (written < giantChapterBytes) {
                out.write(para)
                written += para.size
            }
            out.write("第三章 尾声\n超长单章之后的正常尾声章节。\n".toByteArray(StandardCharsets.UTF_8))
        }
        return Files.size(target)
    }

    private fun writeRealEpubBook(
        target: Path,
        title: String,
        targetCompressedBytes: Long,
        chapterCount: Int = 8,
    ): Long {
        Files.createDirectories(target.parent)
        val rng = java.util.Random(title.hashCode().toLong())
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        fun fakePng(sizeBytes: Int): ByteArray {
            val arr = ByteArray(sizeBytes)
            rng.nextBytes(arr)
            System.arraycopy(pngHeader, 0, arr, 0, pngHeader.size)
            return arr
        }

        // 封面 512KB（在 CoverCache 5MiB 上限内，同时真实压测 CoverCache），正文内嵌 2 张高分辨率插画
        val coverPayload = fakePng(512 * 1024)
        val illusSize = max(256 * 1024, ((targetCompressedBytes - coverPayload.size) / 3).toInt().coerceAtMost(4 * 1024 * 1024))
        val illus1 = fakePng(illusSize)
        val illus2 = fakePng(illusSize)

        val chapterBodyBytesPerCh = max(32 * 1024L, (targetCompressedBytes - coverPayload.size - illusSize * 2L).coerceAtLeast(256 * 1024L) / chapterCount)
        val para = "<p>星海苍茫，舰队驶过未知星域，船员在日志中记录下真实的观测数据与航行轨迹。</p>\n"
        val repeatCount = max(5, (chapterBodyBytesPerCh / para.toByteArray(StandardCharsets.UTF_8).size).toInt().coerceAtMost(20_000))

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
                """
                <?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            val manifest = buildString {
                for (i in 1..chapterCount) {
                    append("""<item id="ch$i" href="ch$i.xhtml" media-type="application/xhtml+xml"/>""")
                }
                append("""<item id="img_cover" href="cover.png" media-type="image/png"/>""")
                append("""<item id="img_1" href="illus1.png" media-type="image/png"/>""")
                append("""<item id="img_2" href="illus2.png" media-type="image/png"/>""")
            }
            val spine = buildString {
                for (i in 1..chapterCount) {
                    append("""<itemref idref="ch$i"/>""")
                }
            }
            put(
                "OEBPS/content.opf",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title>
                    <dc:creator>压测作者</dc:creator>
                    <meta name="cover" content="img_cover"/>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    $manifest
                  </manifest>
                  <spine toc="ncx">$spine</spine>
                </package>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            val navPoints = buildString {
                for (i in 1..chapterCount) {
                    append(
                        """
                        <navPoint id="n$i" playOrder="$i">
                          <navLabel><text>第${i}章 星海篇章$i</text></navLabel>
                          <content src="ch$i.xhtml"/>
                        </navPoint>
                        """.trimIndent(),
                    )
                }
            }
            put(
                "OEBPS/toc.ncx",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>$navPoints</navMap>
                </ncx>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            put("OEBPS/cover.png", coverPayload)
            put("OEBPS/illus1.png", illus1)
            put("OEBPS/illus2.png", illus2)

            val chapterBody = buildString {
                append("""<html xmlns="http://www.w3.org/1999/xhtml"><body>""")
                append("""<p><img src="illus1.png" alt="illus1"/></p>""")
                append("""<p><img src="illus2.png" alt="illus2"/></p>""")
                repeat(repeatCount) { append(para) }
                append("</body></html>")
            }.toByteArray(StandardCharsets.UTF_8)

            for (i in 1..chapterCount) {
                put("OEBPS/ch$i.xhtml", chapterBody)
            }
        }
        return Files.size(target)
    }

    @Test
    fun `large-scale parameterized real-file mixed stress benchmark`() = runBlocking {
        assumeTrue(
            "Manual stress benchmark skipped in default CI. Run via: ./gradlew :server:localLibraryStressTest",
            System.getProperty("legado.stress.enabled") == "true",
        )

        val targetMb = System.getProperty("legado.stress.targetMb")?.toLongOrNull() ?: 2100L
        val fileCount = (System.getProperty("legado.stress.fileCount")?.toIntOrNull() ?: 80).coerceAtLeast(10)
        val concurrency = (System.getProperty("legado.stress.concurrency")?.toIntOrNull() ?: 3).coerceIn(1, 4)
        val epubRatio = (System.getProperty("legado.stress.epubRatio")?.toDoubleOrNull() ?: 0.15).coerceIn(0.05, 0.5)
        val largeFileMb = System.getProperty("legado.stress.largeFileMb")?.toLongOrNull() ?: 64L
        val giantChapterMb = System.getProperty("legado.stress.giantChapterMb")?.toLongOrNull() ?: 20L

        val root = Files.createTempDirectory("legado-stress-bench-")
        tempDirs.add(root)
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)

        val folders = listOf(
            "玄幻小说/东方玄幻/长篇典藏",
            "都市小说/现代都市/热门连载",
            "历史小说/架空历史/完本合集",
            "科幻小说/星际文明/经典系列",
            "武侠小说/传统武侠/名家全集",
        )

        val targetTotalBytes = targetMb * 1024L * 1024L
        val epubCount = max(2, (fileCount * epubRatio).roundToInt())
        val txtCount = fileCount - epubCount

        val genStart = System.nanoTime()
        var generatedBytes = 0L
        var generatedTxtCount = 0
        var generatedEpubCount = 0
        var generatedGb18030Count = 0

        // 1. 1 本超长单章 TXT (>16MB 单章，验证流式安全分段)
        generatedBytes += writeGiantChapterTxtBook(
            booksDir.resolve("${folders[0]}/《超长单章压测》作者：系统基准.txt"),
            giantChapterMb * 1024L * 1024L,
        )
        generatedTxtCount++

        // 2. 2 本超大 TXT（1 本 UTF-8 + 1 本 GB18030）
        generatedBytes += writeTxtBook(
            booksDir.resolve("${folders[1]}/《超大UTF8长篇》作者：压测甲.txt"),
            largeFileMb * 1024L * 1024L,
            StandardCharsets.UTF_8,
            chapterCount = 120,
            withBom = true,
        )
        generatedTxtCount++

        generatedBytes += writeTxtBook(
            booksDir.resolve("${folders[2]}/《超大GB18030长篇》作者：压测乙.txt"),
            largeFileMb * 1024L * 1024L,
            Charset.forName("GB18030"),
            chapterCount = 120,
        )
        generatedTxtCount++
        generatedGb18030Count++

        // 3. 真实 EPUB 文件（包含内嵌图片与多章 XHTML）
        val epubTargetEach = max(8L * 1024L * 1024L, (targetTotalBytes / 8) / epubCount).coerceAtMost(18L * 1024L * 1024L)
        for (i in 1..epubCount) {
            val folder = folders[i % folders.size]
            generatedBytes += writeRealEpubBook(
                booksDir.resolve("$folder/《压测EPUB_${"%03d".format(i)}》作者：作者$i.epub"),
                title = "压测EPUB_$i",
                targetCompressedBytes = epubTargetEach,
                chapterCount = 8,
            )
            generatedEpubCount++
        }

        // 4. 其余常规 TXT 文件（UTF-8 / UTF-8 BOM / GB18030 混合，精确补齐到 >= targetTotalBytes）
        val remainingTxt = max(1, txtCount - 3)
        val remainingBytes = max(remainingTxt * 1024L * 1024L, targetTotalBytes - generatedBytes)
        val perRegularTxtBytes = (remainingBytes + remainingTxt - 1) / remainingTxt
        for (i in 1..remainingTxt) {
            val folder = folders[i % folders.size]
            val useGb = (i % 3 == 0)
            val useBom = (!useGb && i % 5 == 0)
            val cs = if (useGb) Charset.forName("GB18030") else StandardCharsets.UTF_8
            generatedBytes += writeTxtBook(
                booksDir.resolve("$folder/《压测小说_${"%03d".format(i)}》作者：作者$i.txt"),
                targetBytes = perRegularTxtBytes,
                charset = cs,
                chapterCount = 40,
                withBom = useBom,
            )
            generatedTxtCount++
            if (useGb) generatedGb18030Count++
        }
        val genMs = (System.nanoTime() - genStart) / 1_000_000L

        val dbPath = dataDir.resolve("legado.sqlite")
        val db = Database(dbPath.toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)

        val osBean = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
        val peakHeapBytes = AtomicLong(0L)
        val cpuSamples = CopyOnWriteArrayList<Double>()
        val sampling = AtomicBoolean(true)

        val samplerJob = launch(Dispatchers.Default) {
            while (sampling.get()) {
                val rt = Runtime.getRuntime()
                val used = rt.totalMemory() - rt.freeMemory()
                peakHeapBytes.accumulateAndGet(used, ::max)
                val cpu = osBean?.processCpuLoad ?: -1.0
                if (cpu >= 0.0) cpuSamples.add(cpu * 100.0)
                delay(200)
            }
        }

        try {
            val dbSizeBefore = Files.size(dbPath)
            val ioBefore = readProcIo()
            val cpuTimeBeforeNs = osBean?.processCpuTime ?: -1L

            service.updateSettings(
                service.getSettings().copy(
                    scanOnStartup = false,
                    parseMode = "hybrid",
                    parseConcurrency = concurrency,
                    maxFileSizeMb = 512,
                    fileStableWaitSeconds = 0,
                    cacheQuotaGb = 2.0,
                    minFreeDiskGb = 1.0,
                ),
            )

            // Phase 1: 真实文件全目录扫描（含多级目录、SHA256、元数据识别与入库）
            val scanStart = System.nanoTime()
            val scanTask = service.runScanNow("incremental", checkStability = false)
            val scanMs = (System.nanoTime() - scanStart) / 1_000_000L
            assertEquals("Scan task must complete cleanly", "completed", scanTask.status)
            assertEquals("All generated files must be indexed", fileCount.toLong(), service.store.queryBooks().total)

            // Phase 2: 启动后台并发解析，并在解析进行中并发读取已解析书籍的目录与正文，记录真实阅读延迟
            val readLatenciesMs = CopyOnWriteArrayList<Double>()
            val readerActive = AtomicBoolean(true)
            val parseStart = System.nanoTime()
            service.start()

            val readerJob = launch(Dispatchers.IO) {
                var rr = 0
                while (readerActive.get()) {
                    val parsedBooks = service.store.queryBooks(parseStatus = "parsed", page = 1, pageSize = 48).items
                    if (parsedBooks.isNotEmpty()) {
                        val pick = parsedBooks[rr % parsedBooks.size]
                        rr++
                        val t0 = System.nanoTime()
                        val chs = service.getBookChaptersForReader(pick.id)
                        if (chs.isNotEmpty()) {
                            val idx = (rr % chs.size)
                            val content = service.readChapterContentForReader(pick.id, chs[idx].url, runner)
                            assertTrue(content.content.isNotEmpty())
                        }
                        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                        readLatenciesMs.add(elapsedMs)
                    }
                    delay(120)
                }
            }

            // 等待全部书籍解析完成
            val maxWaitMs = 15 * 60_000L
            val deadline = System.currentTimeMillis() + maxWaitMs
            while (System.currentTimeMillis() < deadline) {
                val st = service.store.queryDbStats()
                if (st.parsedCount + st.failedCount >= fileCount.toLong() && st.parsingCount == 0L && st.pendingCount == 0L) {
                    break
                }
                delay(250)
            }
            val parseMs = (System.nanoTime() - parseStart) / 1_000_000L
            readerActive.set(false)
            readerJob.join()
            sampling.set(false)
            samplerJob.join()

            val finalStats = service.store.queryDbStats()
            assertEquals("Expected 0 failed parses in stress benchmark", 0L, finalStats.failedCount)
            assertEquals("All books must finish parsing", fileCount.toLong(), finalStats.parsedCount)

            // 验证超长单章已安全分段且可完整读出
            val giantBook = service.store.queryBooks(keyword = "超长单章压测").items.single()
            val giantChapters = service.store.listChapters(giantBook.id)
            assertTrue("Giant >16MB chapter must be split into multiple segments", giantChapters.size > 3)
            val seg0 = service.readChapterContentForReader(giantBook.id, "local://lib/${giantBook.id}/chapter/1", runner)
            assertTrue(seg0.content.contains("超长单章节流式安全分段"))

            // 验证无原始文件重复复制
            val localBooksDir = dataDir.resolve("local_books")
            val copiedFiles = if (Files.isDirectory(localBooksDir)) Files.list(localBooksDir).use { it.count() } else 0L
            assertEquals("Original files must never be copied to local_books", 0L, copiedFiles)

            // 验证分页查询与关键词搜索延迟
            val pageT0 = System.nanoTime()
            val pageRes = service.store.queryBooks(sort = "random", randomSeed = 42L, page = 1, pageSize = 48)
            val pageMs = (System.nanoTime() - pageT0) / 1_000_000.0
            assertTrue(pageRes.items.isNotEmpty())

            val searchT0 = System.nanoTime()
            val searchRes = service.store.queryBooks(keyword = "压测EPUB", page = 1, pageSize = 48)
            val searchMs = (System.nanoTime() - searchT0) / 1_000_000.0
            assertEquals(epubCount.toLong(), searchRes.total)

            // 计算磁盘/CPU/内存/数据库增长等真实指标
            val dbSizeAfter = Files.size(dbPath)
            val walPath = Path.of("${dbPath}-wal")
            val walSize = if (Files.isRegularFile(walPath)) Files.size(walPath) else 0L
            val ioAfter = readProcIo()
            val cpuTimeAfterNs = osBean?.processCpuTime ?: -1L
            val totalWallMs = scanMs + parseMs
            val cpuTimeSec = if (cpuTimeBeforeNs >= 0 && cpuTimeAfterNs >= cpuTimeBeforeNs) {
                (cpuTimeAfterNs - cpuTimeBeforeNs) / 1_000_000_000.0
            } else -1.0
            val avgCpuPct = if (cpuSamples.isNotEmpty()) cpuSamples.average() else -1.0
            val maxCpuPct = cpuSamples.maxOrNull() ?: -1.0
            val sortedReads = readLatenciesMs.sorted()
            fun pct(p: Double): Double = if (sortedReads.isEmpty()) 0.0 else sortedReads[((sortedReads.size - 1) * p).toInt()]

            val totalGib = generatedBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            val totalMib = generatedBytes.toDouble() / (1024.0 * 1024.0)
            val parseThroughputMbps = if (parseMs > 0) totalMib / (parseMs / 1000.0) else 0.0
            val epubCacheBytes = service.cacheManager.getTotalEpubCacheBytes()

            println(
                """
                ========================================================================
                [LOCAL LIBRARY LARGE-SCALE STRESS BENCHMARK REPORT (REAL DISK FILES)]
                ------------------------------------------------------------------------
                Dataset        : $fileCount files (TXT=$generatedTxtCount [GB18030=$generatedGb18030Count], EPUB=$generatedEpubCount)
                Total Size     : ${"%.2f".format(totalMib)} MiB (${"%.3f".format(totalGib)} GiB) across ${folders.size} 3-level folders
                Special Files  : 1x giant-chapter (${giantChapterMb}MB single ch), 2x large TXT (${largeFileMb}MB UTF-8 & GB18030)
                Data Gen Time  : ${genMs} ms
                Concurrency    : $concurrency workers (mode=hybrid)
                ------------------------------------------------------------------------
                Scan Time      : ${scanMs} ms (${"%.1f".format(fileCount / max(0.001, scanMs / 1000.0))} files/s)
                Parse Time     : ${parseMs} ms (${"%.1f".format(parseThroughputMbps)} MiB/s)
                Total Wall     : ${totalWallMs} ms
                Parsed / Fail  : ${finalStats.parsedCount} / ${finalStats.failedCount}
                ------------------------------------------------------------------------
                CPU Usage      : avg=${"%.1f".format(avgCpuPct)}%, peak=${"%.1f".format(maxCpuPct)}%, procCpuTime=${"%.2f".format(cpuTimeSec)}s
                JVM Heap Peak  : ${"%.1f".format(peakHeapBytes.get() / (1024.0 * 1024.0))} MiB (maxHeap=${Runtime.getRuntime().maxMemory() / (1024 * 1024)} MiB)
                SQLite Growth  : ${"%.2f".format(dbSizeBefore / (1024.0 * 1024.0))} MiB -> ${"%.2f".format(dbSizeAfter / (1024.0 * 1024.0))} MiB (+${"%.2f".format((dbSizeAfter - dbSizeBefore) / (1024.0 * 1024.0))} MiB, WAL=${"%.2f".format(walSize / (1024.0 * 1024.0))} MiB)
                EPUB Cache     : ${"%.2f".format(epubCacheBytes / (1024.0 * 1024.0))} MiB (fullCacheWalkCount=${service.cacheManager.fullCacheWalkCount.get()})
                Proc Disk I/O  : read_bytes=${if (ioBefore != null && ioAfter != null) "%.1f MiB".format((ioAfter.readBytes - ioBefore.readBytes) / (1024.0 * 1024.0)) else "N/A"}, write_bytes=${if (ioBefore != null && ioAfter != null) "%.1f MiB".format((ioAfter.writeBytes - ioBefore.writeBytes) / (1024.0 * 1024.0)) else "N/A"}, rchar=${if (ioBefore != null && ioAfter != null) "%.1f MiB".format((ioAfter.rchar - ioBefore.rchar) / (1024.0 * 1024.0)) else "N/A"}, wchar=${if (ioBefore != null && ioAfter != null) "%.1f MiB".format((ioAfter.wchar - ioBefore.wchar) / (1024.0 * 1024.0)) else "N/A"}
                ------------------------------------------------------------------------
                Read During Parse (${sortedReads.size} reads): min=${"%.2f".format(sortedReads.firstOrNull() ?: 0.0)}ms, p50=${"%.2f".format(pct(0.50))}ms, p95=${"%.2f".format(pct(0.95))}ms, max=${"%.2f".format(sortedReads.lastOrNull() ?: 0.0)}ms
                Random Page Qry: ${"%.2f".format(pageMs)} ms (seed=42, pageSize=48)
                Search Query   : ${"%.2f".format(searchMs)} ms (matched=${searchRes.total})
                Copied Origs   : $copiedFiles (zero-copy verified)
                ========================================================================
                """.trimIndent(),
            )
        } finally {
            sampling.set(false)
            samplerJob.cancel()
            service.stop()
            db.close()
        }
    }
}
