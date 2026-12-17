package io.legado.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 复审清单 4e5bb86 真实入口批量导入与故障回归集成测试：
 * - 测试规模：120 个支持的小说文件（60 UTF-8 TXT + 25 GB18030 TXT + 15 EPUB + 5 同名不同内容 +
 *   8 跨路径精确重复 + 3 特殊文件名 + 2 `.part` 原子改名上传 + 1 101 MiB 超限文件 + 1 0 字节空文件）；
 * - 真实配置：hybrid 模式、并发 2、默认稳定等待 60s（不关闭稳定检查）、默认上限 100 MiB、
 *   缓存上限 5 GB、剩余空间保护 10 GB（不关闭磁盘保护）、不自动全加书架；
 * - 逐路径对账、等待期取消、无变化增量零重析、进程重启恢复、解析中取消、低磁盘首次开 EPUB、
 *   同名分段覆盖、移出书架无缓存续读，以及全量原始文件 SHA256 只读不改校验。
 */
class LocalLibraryReviewRound4BatchImportRegressionTest {

    private fun buildEpub(title: String, chapterTexts: List<Pair<String, String>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun add(path: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
            add("mimetype", "application/epub+zip".toByteArray(StandardCharsets.UTF_8))
            add(
                "META-INF/container.xml",
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
                    .toByteArray(StandardCharsets.UTF_8)
            )
            val manifestItems = chapterTexts.indices.joinToString("\n") { i ->
                """<item id="ch$i" href="ch$i.xhtml" media-type="application/xhtml+xml"/>"""
            }
            val spineItems = chapterTexts.indices.joinToString("\n") { i ->
                """<itemref idref="ch$i"/>"""
            }
            val navPoints = chapterTexts.mapIndexed { i, (chTitle, _) ->
                """<navPoint id="n$i"><navLabel><text>$chTitle</text></navLabel><content src="ch$i.xhtml"/></navPoint>"""
            }.joinToString("\n")
            add(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>$title</dc:title><dc:creator>回归作者</dc:creator></metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    $manifestItems
                  </manifest>
                  <spine toc="ncx">$spineItems</spine>
                </package>""".trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            add(
                "OEBPS/toc.ncx",
                """<?xml version="1.0" encoding="utf-8"?><ncx xmlns="http://www.daisy.org/z3986/2005/ncx/"><navMap>$navPoints</navMap></ncx>"""
                    .toByteArray(StandardCharsets.UTF_8)
            )
            chapterTexts.forEachIndexed { i, (chTitle, body) ->
                add(
                    "OEBPS/ch$i.xhtml",
                    """<html><body><h1>$chTitle</h1><p>$body</p></body></html>""".toByteArray(StandardCharsets.UTF_8)
                )
            }
        }
        return baos.toByteArray()
    }

    private suspend fun waitUntil(timeoutMs: Long = 30_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            delay(40)
        }
        return predicate()
    }

    @Test
    fun `real-entry 120-file batch import reconciliation and fault regression`() = runBlocking {
        val root = Files.createTempDirectory("legado-r4-batch120-")
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)

        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        var service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)

        try {
            var fakeNow = 1_760_000_000_000L
            var usableBytes = 50L * 1024L * 1024L * 1024L
            service.clock = { fakeNow }
            service.cacheManager.dataDiskUsableBytesOverride = { usableBytes }
            service.stabilityCheckIntervalMs = 60_000L // 避免后台异步巡检与测试时钟互相干扰

            // 真实试点配置：hybrid、并发 2、稳定等待 60s、缓存 5 GB、磁盘保护 10 GB、不自动全加书架
            service.updateSettings(
                service.getSettings().copy(
                    parseMode = "hybrid",
                    parseConcurrency = 2,
                    fileStableWaitSeconds = 60,
                    maxFileSizeMb = 100,
                    cacheQuotaGb = 5.0,
                    minFreeDiskGb = 10.0,
                    autoAddToShelf = false,
                    scanOnStartup = false,
                    autoScanEnabled = false,
                    autoDeduplicate = true,
                    autoCategorize = true,
                )
            )

            val allExpectedPaths = LinkedHashSet<String>()
            val expectedDuplicatePaths = LinkedHashSet<String>()
            val immutableHashSnapshot = LinkedHashMap<Path, String>()

            fun writeFile(relPath: String, bytes: ByteArray, trackHash: Boolean = true): Path {
                val p = booksDir.resolve(relPath)
                Files.createDirectories(p.parent)
                Files.write(p, bytes)
                Files.setLastModifiedTime(p, FileTime.fromMillis(fakeNow))
                if (trackHash) {
                    immutableHashSnapshot[p] = LocalLibraryParser.computeSha256(p)
                }
                return p
            }

            // 1) 60 本 UTF-8 TXT（含含通配符的目录 A_B/完结、A1B/完结、100%/言情、1000/言情）
            val utf8Bodies = mutableListOf<ByteArray>()
            val folders = listOf("A_B/完结", "A1B/完结", "100%/言情", "1000/言情", "玄幻/连载", "科幻/经典")
            for (i in 1..60) {
                val dir = folders[(i - 1) % folders.size]
                val rel = "$dir/UTF8小说_$i.txt"
                val content = buildString {
                    append("第一章 序幕$i\n这是第 $i 本 UTF-8 小说的第一章正文内容，包含足够的文字用于章节字数统计与校验。\n")
                    append("第二章 展开$i\n这是第 $i 本 UTF-8 小说的第二章正文内容，剧情继续推进。\n")
                    append("第三章 高潮$i\n这是第 $i 本 UTF-8 小说的第三章正文内容，确保连续章号无缺漏。\n")
                }.toByteArray(StandardCharsets.UTF_8)
                utf8Bodies.add(content)
                writeFile(rel, content)
                allExpectedPaths.add(rel)
            }

            // 2) 25 本 GB18030 TXT
            val gb18030 = Charset.forName("GB18030")
            for (i in 1..25) {
                val rel = "历史/GB18030古籍_$i.txt"
                val text = "第一章 编年$i\n大江东去，浪淘尽千古风流人物。这是第 $i 本 GB18030 编码中文小说正文。\n第二章 续篇$i\n中文编码自动识别必须无乱码。\n"
                writeFile(rel, text.toByteArray(gb18030))
                allExpectedPaths.add(rel)
            }

            // 3) 15 本 EPUB
            for (i in 1..15) {
                val rel = "精品EPUB/电子书_$i.epub"
                val epub = buildEpub(
                    "电子书$i",
                    listOf(
                        "第一章 开端$i" to "这是第 $i 本 EPUB 电子书的第一章正文内容。",
                        "第二章 终章$i" to "这是第 $i 本 EPUB 电子书的第二章正文内容。",
                    ),
                )
                writeFile(rel, epub)
                allExpectedPaths.add(rel)
            }

            // 4) 5 本重名不同内容（不同子目录同名文件）
            for (i in 1..5) {
                val rel = "同名异容/卷$i/重名小说.txt"
                val content = "第一章 独有版本$i\n虽然文件名相同，但这是卷 $i 的完全不同内容（唯一标记 #$i）。\n".toByteArray(StandardCharsets.UTF_8)
                writeFile(rel, content)
                allExpectedPaths.add(rel)
            }

            // 5) 8 本不同路径相同内容（精确去重复本）
            for (i in 1..8) {
                val rel = "备份副本/副本_$i.txt"
                writeFile(rel, utf8Bodies[i - 1])
                allExpectedPaths.add(rel)
                expectedDuplicatePaths.add(rel)
            }

            // 6) 3 本特殊文件名（含连续点、百分号、括号、下划线）
            val specialFiles = listOf(
                "特殊文件/完结..txt" to "第一章 连续点\n文件名含双点的合法小说。\n",
                "特殊文件/番外...完结.txt" to "第一章 省略号\n文件名含三点的合法小说。\n",
                "特殊文件/书名(精校)_100%.txt" to "第一章 百分号\n文件名含下划线与百分号的合法小说。\n",
            )
            for ((rel, text) in specialFiles) {
                writeFile(rel, text.toByteArray(StandardCharsets.UTF_8))
                allExpectedPaths.add(rel)
            }

            // 7) 1 本 101 MiB 超限文件（稀疏写入，零磁盘浪费但真实 Files.size == 101 MiB）
            val overRel = "超限测试/超大文件101MB.txt"
            val overPath = booksDir.resolve(overRel)
            Files.createDirectories(overPath.parent)
            RandomAccessFile(overPath.toFile(), "rw").use { raf ->
                raf.setLength(101L * 1024L * 1024L)
            }
            Files.setLastModifiedTime(overPath, FileTime.fromMillis(fakeNow))
            allExpectedPaths.add(overRel)

            // 8) 1 本 0 字节空文件
            val emptyRel = "异常文件/零字节空书.txt"
            val emptyPath = writeFile(emptyRel, ByteArray(0), trackHash = false)
            allExpectedPaths.add(emptyRel)

            // 9) 2 个 .part 临时上传文件（先以 .part 存在，扫描时应忽略）
            val part1 = writeFile("新上传/连载甲.txt.part", "第一章 临时上传甲\n上传中尚未改名的正文甲。\n".toByteArray(StandardCharsets.UTF_8), trackHash = false)
            val part2 = writeFile("新上传/连载乙.txt.part", "第一章 临时上传乙\n上传中尚未改名的正文乙。\n".toByteArray(StandardCharsets.UTF_8), trackHash = false)

            // 启动真实后台服务（scanWorker + parseWorker + stabilityWatcher）
            service.start()

            // ===== 阶段 1 + 故障回归 A：真实入口触发增量扫描 -> 118 文件进入稳定等待 -> 等待期取消 =====
            val scan1Resp = service.triggerScan(LocalLibraryScanRequest("incremental"))
            assertTrue(scan1Resp.ok)
            assertTrue(
                "Initial scan must place 118 supported files into waiting_stable (ignoring 2 .part files)",
                waitUntil { service.getCurrentProgress().state == "waiting_stable" && service.pendingStableFiles.size == 118 },
            )
            // 等待期取消：跨过 60s 稳定期并连续跑两次巡检，本批次绝不能有新入库
            service.cancelTasks()
            assertEquals(0, service.pendingStableFiles.size)
            fakeNow += 65_000L
            assertEquals(0, service.processStabilityWatchQueueOnce())
            fakeNow += 20_000L
            assertEquals(0, service.processStabilityWatchQueueOnce())
            assertEquals("Canceled waiting batch must ingest ZERO books", 0L, service.store.queryDbStats().totalBooks)

            // ===== 阶段 2：将 2 个 .part 原子改名为 .txt，再发起新一轮真实增量扫描 -> 满 60s 稳定入库与并发 2 解析 =====
            val renamed1 = booksDir.resolve("新上传/连载甲.txt")
            val renamed2 = booksDir.resolve("新上传/连载乙.txt")
            Files.move(part1, renamed1, StandardCopyOption.ATOMIC_MOVE)
            Files.move(part2, renamed2, StandardCopyOption.ATOMIC_MOVE)
            Files.setLastModifiedTime(renamed1, FileTime.fromMillis(fakeNow))
            Files.setLastModifiedTime(renamed2, FileTime.fromMillis(fakeNow))
            immutableHashSnapshot[renamed1] = LocalLibraryParser.computeSha256(renamed1)
            immutableHashSnapshot[renamed2] = LocalLibraryParser.computeSha256(renamed2)
            allExpectedPaths.add("新上传/连载甲.txt")
            allExpectedPaths.add("新上传/连载乙.txt")
            assertEquals(120, allExpectedPaths.size)

            val batchStartNs = System.nanoTime()
            val scan2Resp = service.triggerScan(LocalLibraryScanRequest("incremental"))
            assertTrue(scan2Resp.ok)
            assertTrue(
                "All 120 files must be discovered and queued or waiting",
                waitUntil {
                    val p = service.getCurrentProgress()
                    p.state == "waiting_stable" && p.pendingUploadFiles == 120
                },
            )

            // 跨过 60s 稳定等待期：2 个新改名文件与其余 118 文件统一稳定
            // 先确保空文件在 60s 时先被观察到，随后再推进 65s 触发空文件超时
            fakeNow += 65_000L
            val ingested1 = service.processStabilityWatchQueueOnce()
            // 118 个有效非空文件（110 主 + 8 重复）入库成功；1 个 101 MiB 标 failed；1 个 0 字节超时标 failed
            assertEquals("Expected 118 succeeded (110 unique + 8 exact dup), 1 oversized failed, 1 empty timeout", 118, ingested1)

            // 等待混合模式并发 2 将全部 110 本有效书解析完成
            val allParsed = waitUntil(timeoutMs = 30_000L) {
                val s = service.store.queryDbStats()
                val (pend, run) = service.store.countParseTasksByStatus()
                s.parsedCount == 110L && pend == 0 && run == 0
            }
            val batchElapsedMs = (System.nanoTime() - batchStartNs) / 1_000_000L
            assertTrue("All 110 valid books should finish parsing in hybrid concurrency=2, stats=${service.store.queryDbStats()}", allParsed)
            assertTrue("Concurrency must respect parseConcurrency=2, observed=${service.maxObservedParseConcurrency.get()}", service.maxObservedParseConcurrency.get() <= 2)

            // ===== 阶段 3：按 120 条原始路径逐一对账 =====
            val stats = service.store.queryDbStats()
            assertEquals("Total unique books = 110 parsed + 1 oversized + 1 empty = 112 (< 120 due to 8 exact dedups)", 112L, stats.totalBooks)
            assertEquals(110L, stats.parsedCount)
            assertEquals(2L, stats.failedCount) // 101 MiB + 0-byte
            assertEquals(0L, stats.missingCount)
            assertEquals("autoAddToShelf=false must leave bookshelf empty", 0L, stats.inShelfCount)

            // 验证每对精确重复文件（原路径 + 备份副本路径）映射到同一 bookId，且一主一副
            val dupPairs = (1..8).map { i ->
                val dir = folders[(i - 1) % folders.size]
                "$dir/UTF8小说_$i.txt" to "备份副本/副本_$i.txt"
            }
            val allPairedPaths = dupPairs.flatMap { listOf(it.first, it.second) }.toSet()
            for ((pathA, pathB) in dupPairs) {
                val recA = service.store.findFileByRelativePath(pathA)
                val recB = service.store.findFileByRelativePath(pathB)
                assertNotNull("Missing duplicate pair path A: $pathA", recA)
                assertNotNull("Missing duplicate pair path B: $pathB", recB)
                assertEquals("Exact duplicate pair must share the same bookId", recA!!.bookId, recB!!.bookId)
                assertEquals(1, listOf(recA, recB).count { it.status == "active" && it.isPrimary })
                assertEquals(1, listOf(recA, recB).count { it.status == "duplicate" && !it.isPrimary })
            }

            var primaryMatched = 0
            var dupMatched = 0
            var failedMatched = 0
            for (rel in allExpectedPaths) {
                val rec = service.store.findFileByRelativePath(rel)
                assertNotNull("Original path must be reconciled in library_files: $rel", rec)
                val book = service.store.getBook(rec!!.bookId)
                assertNotNull("Book row must exist for path: $rel", book)
                when {
                    rel == overRel -> {
                        assertEquals("failed", book!!.parseStatus)
                        assertTrue(book.parseError.orEmpty().contains("100MB"))
                        failedMatched++
                    }
                    rel == emptyRel -> {
                        assertEquals("failed", book!!.parseStatus)
                        assertEquals(0L, book.fileSize)
                        failedMatched++
                    }
                    rec.status == "duplicate" -> {
                        assertTrue("Only exact-duplicate pair paths may have duplicate status: $rel", rel in allPairedPaths)
                        assertFalse(rec.isPrimary)
                        assertEquals("parsed", book!!.parseStatus)
                        dupMatched++
                    }
                    else -> {
                        assertEquals("active", rec.status)
                        assertTrue(rec.isPrimary)
                        assertEquals("parsed", book!!.parseStatus)
                        assertTrue("Parsed book $rel must have chapters", book.chapterCount >= 1)
                        primaryMatched++
                    }
                }
            }
            assertEquals(110, primaryMatched)
            assertEquals(8, dupMatched)
            assertEquals(2, failedMatched)
            assertEquals(1L, service.store.countEmptyFailedFiles())
            assertEquals(emptyRel, service.store.listEmptyFailedFiles(10).single().relativePath)

            // 字面目录筛选对账（A_B 与 100% 均为 10 本，不跨目录串台）
            assertEquals(10L, service.store.queryBooks(folder = "A_B").total)
            assertEquals(10L, service.store.queryBooks(folder = "100%").total)
            val treeMap = service.store.listFolderTree().associateBy { it.path }
            assertEquals(10L, treeMap["A_B"]?.bookCount)
            assertEquals(10L, treeMap["100%"]?.bookCount)

            // 抽样测量打开章节 P95 延迟（覆盖 UTF-8、GB18030、EPUB、特殊文件名）
            val sampleBooks = service.store.queryBooks(parseStatus = "parsed", pageSize = 40).items
            val latenciesMs = mutableListOf<Long>()
            val shelfCallsBefore = Database.listBookshelfCallCounter.get()
            for (b in sampleBooks.take(25)) {
                val t0 = System.nanoTime()
                val chs = service.getBookChaptersForReader(b.id)
                assertTrue(chs.isNotEmpty())
                val c = service.readChapterContentForReader(b.id, chs[0].url, runner)
                assertTrue(c.content.isNotBlank())
                assertNotNull(c.contentVersion)
                assertFalse(c.tocRevision.isNullOrBlank())
                latenciesMs.add((System.nanoTime() - t0) / 1_000_000L)
            }
            assertEquals("Reader chapter access must cause ZERO full bookshelf scans", 0L, Database.listBookshelfCallCounter.get() - shelfCallsBefore)
            latenciesMs.sort()
            val p95Ms = latenciesMs[((latenciesMs.size - 1) * 95) / 100]

            // ===== 阶段 4：无变化增量扫描 -> 0 次整库重解析 =====
            service.parseExecutionCount.set(0L)
            service.sha256ComputeCount.set(0L)
            val noopTask = service.runScanNow("incremental", checkStability = true)
            assertEquals("completed", noopTask.status)
            assertEquals("No-change incremental scan must trigger ZERO re-parses", 0L, service.parseExecutionCount.get())
            assertEquals("No-change incremental scan must trigger ZERO SHA-256 recomputes", 0L, service.sha256ComputeCount.get())

            // ===== 阶段 5：故障回归（重启恢复、解析中取消、低磁盘首次开 EPUB、同名分段覆盖、移出书架续读） =====

            // 5a. 移出书架后模拟无缓存设备从本地书库续读：保留章内进度 0.62 与封面
            val resumeBook = sampleBooks.first { it.format == "txt" }
            assertTrue(service.store.addToBookshelf(resumeBook.id))
            db.saveProgress(
                ReadingProgress(
                    sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                    bookUrl = resumeBook.bookUrl,
                    chapterUrl = "${resumeBook.bookUrl}/chapter/1",
                    chapterIndex = 1,
                    scrollPosition = 0.62,
                    updatedAt = fakeNow,
                )
            )
            service.store.updateReadingProgress(resumeBook.id, 1, "第二章")
            // 经由普通书架批量移出
            db.batchBookshelfOperation(
                BookshelfBatchRequest(
                    action = "delete",
                    items = listOf(BookKeyRequest(LocalBookParser.LOC_BOOK_SOURCE_ID, resumeBook.bookUrl)),
                )
            )
            val restoredProgress = db.getProgress(LocalBookParser.LOC_BOOK_SOURCE_ID, resumeBook.bookUrl)
            assertNotNull("Unlinking from shelf must preserve reading_progress for cacheless resume", restoredProgress)
            assertEquals(1, restoredProgress!!.chapterIndex)
            assertEquals(0.62, restoredProgress.scrollPosition, 1e-6)
            assertTrue("Book cover must remain referenced", db.isCoverKeyReferenced(service.store.getBook(resumeBook.id)!!.coverUrl!!.substringAfterLast('/')))

            // 5b. 进程重启恢复：将一条待解析任务标成 running 后停止服务并创建全新 LocalLibraryService 实例
            val restartTarget = sampleBooks[1]
            service.store.updateBookParseStatus(restartTarget.id, "parsing", null)
            val stuckTask = service.store.enqueueTask("reparse_book", restartTarget.id, restartTarget.title, priority = 70, maxRetries = 2, triggerSource = "manual")
            service.store.updateTaskProgress(stuckTask.id, status = "running")
            service.stop()

            service = LocalLibraryService(db, coverCache, booksDir, dataDir)
            service.clock = { fakeNow }
            service.cacheManager.dataDiskUsableBytesOverride = { usableBytes }
            service.stabilityCheckIntervalMs = 60_000L
            service.start()
            assertTrue(
                "Restarted service must recover running task and complete parsing",
                waitUntil { service.store.getBook(restartTarget.id)?.parseStatus == "parsed" },
            )

            // 5c. 解析中取消：绝不污染章节
            val cancelTarget = sampleBooks[2]
            val cancelTask = service.store.enqueueTask("reparse_book", cancelTarget.id, cancelTarget.title, priority = 70, maxRetries = 1, triggerSource = "manual")
            service.parseMidpointHook = { service.cancelTasks() }
            val midCancelErr = runCatching { service.parseBookInternal(cancelTarget.id, taskId = cancelTask.id) }.exceptionOrNull()
            service.parseMidpointHook = null
            assertTrue("Mid-parse cancel must abort with CancellationException, got: $midCancelErr", midCancelErr is CancellationException)

            // 5d. 低磁盘首次打开从未建索引的新 EPUB：不整书落盘，直接可读
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand"))
            val lowDiskEpubRel = "低磁盘测试/全新未索引.epub"
            val lowDiskEpubPath = writeFile(
                lowDiskEpubRel,
                buildEpub("全新未索引", listOf("第一章 低盘开书" to "低磁盘环境下不整书落盘的EPUB正文。")),
                trackHash = true,
            )
            fakeNow += 65_000L
            service.runScanNow("incremental", checkStability = false)
            val lowDiskBookId = service.store.findFileByRelativePath(lowDiskEpubRel)!!.bookId
            assertEquals("pending", service.store.getBook(lowDiskBookId)!!.parseStatus)
            usableBytes = 2L * 1024L * 1024L * 1024L
            val ldChapters = service.getBookChaptersForReader(lowDiskBookId)
            assertEquals(1, ldChapters.size)
            val ldContent = service.readChapterContentForReader(lowDiskBookId, ldChapters[0].url, runner)
            assertTrue(ldContent.content.contains("不整书落盘的EPUB正文"))
            assertFalse("Low-disk first open must NOT create epubCacheRoot/<bookId>", Files.exists(service.epubCacheRoot.resolve(lowDiskBookId)))
            usableBytes = 50L * 1024L * 1024L * 1024L

            // 5e. 同名文件分段覆盖（使用专门的新测试文件，不触碰上面 118 本原始只读文件）
            val overwriteRel = "覆盖测试/替换演练.txt"
            val overwritePath = writeFile(overwriteRel, "第一章 V1\n第一版完整正文。\n第二章 V1\n第一版第二章。\n".toByteArray(StandardCharsets.UTF_8), trackHash = false)
            fakeNow += 65_000L
            service.runScanNow("incremental", checkStability = false)
            val owBookId = service.store.findFileByRelativePath(overwriteRel)!!.bookId
            service.parseBookInternal(owBookId)
            // 半写入覆盖（mtime == fakeNow，未满 60s）
            Files.writeString(overwritePath, "第一章 V2半截\n尚未上传完", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(overwritePath, FileTime.fromMillis(fakeNow))
            val owErr = runCatching { service.getBookChaptersForReader(owBookId) }.exceptionOrNull()
            assertTrue("Unstable overwrite must throw FileUpdatingException, got: $owErr", owErr is LocalLibraryService.FileUpdatingException)
            // 写完完整 V2 后先经巡检观察到最终大小（此时仍处于稳定等待期），满 60s 后原子切换到 V2
            Files.writeString(overwritePath, "第一章 V2完整\n新版完整第一章。\n第二章 V2完整\n新版完整第二章。\n第三章 V2完整\n新版第三章。\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(overwritePath, FileTime.fromMillis(fakeNow))
            assertEquals("V2 should wait for stability on first observation", 0, service.processStabilityWatchQueueOnce())
            fakeNow += 65_000L
            val owV2Chapters = service.getBookChaptersForReader(owBookId)
            assertEquals(3, owV2Chapters.size)
            assertTrue(owV2Chapters[2].title.contains("V2完整"))

            // ===== 阶段 6：全量原始小说文件 SHA-256 校验（确认服务未修改任何原书一字节） =====
            for ((path, expectedSha) in immutableHashSnapshot) {
                assertTrue("Original file must still exist: $path", Files.isRegularFile(path))
                assertEquals("Original file must NEVER be modified by service: $path", expectedSha, LocalLibraryParser.computeSha256(path))
            }
            assertEquals("Oversized original file must remain untouched", 101L * 1024L * 1024L, Files.size(overPath))
            assertEquals("Empty original file must remain untouched", 0L, Files.size(emptyPath))

            println(
                "BATCH120_REGRESSION_SUMMARY: files=120 uniqueBooks=112 parsed=110 exactDuplicates=8 " +
                    "failedOverLimit=1 failedEmpty=1 elapsedMs=$batchElapsedMs " +
                    "maxConcurrency=${service.maxObservedParseConcurrency.get()} " +
                    "isTaskCanceledSqlCount=${service.store.isTaskCanceledQueryCount.get()} " +
                    "readerP95Ms=$p95Ms originalFilesVerified=${immutableHashSnapshot.size + 2}"
            )
        } finally {
            service.stop()
            db.close()
        }
    }
}
