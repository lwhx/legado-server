package io.legado.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 第三轮代码优化回归测试（覆盖 P0-1~P0-3、P1-4~P1-10、P2-11~P2-15 全部 15 项修复）。
 */
class LocalLibraryReviewRound3Test {
    private val tempDirs = mutableListOf<Path>()

    private fun newEnv(prefix: String): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("legado-r3-$prefix-")
        tempDirs.add(root)
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)
        return Triple(root, dataDir, booksDir)
    }

    @After
    fun cleanup() {
        for (dir in tempDirs) {
            runCatching {
                Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        tempDirs.clear()
    }

    private fun buildEpub(
        title: String,
        bodyText: String,
        chapterCount: Int = 2,
        includeImage: Boolean = false,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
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
            val manifestItems = buildString {
                for (i in 1..chapterCount) {
                    append("""<item id="ch$i" href="ch$i.xhtml" media-type="application/xhtml+xml"/>""")
                }
                if (includeImage) {
                    append("""<item id="img1" href="pic.png" media-type="image/png"/>""")
                }
            }
            val spineItems = buildString {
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
                    <dc:creator>测试作者</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    $manifestItems
                  </manifest>
                  <spine toc="ncx">$spineItems</spine>
                </package>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            val navPoints = buildString {
                for (i in 1..chapterCount) {
                    append(
                        """
                        <navPoint id="n$i" playOrder="$i">
                          <navLabel><text>第${i}章 测试章节$i</text></navLabel>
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
            if (includeImage) {
                // 最小有效 1x1 PNG
                put(
                    "OEBPS/pic.png",
                    byteArrayOf(
                        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                    ),
                )
            }
            for (i in 1..chapterCount) {
                val imgTag = if (includeImage && i == 1) """<p><img src="pic.png" alt="pic"/></p>""" else ""
                put(
                    "OEBPS/ch$i.xhtml",
                    """
                    <html xmlns="http://www.w3.org/1999/xhtml"><body>
                    <h1>第${i}章 测试章节$i</h1>
                    $imgTag
                    <p>$bodyText（第${i}章）</p>
                    </body></html>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                )
            }
        }
        return baos.toByteArray()
    }

    // ==================== P0-1: 解析期间文件变更丢弃旧结果 + EPUB 临时目录原子切换 ====================

    @Test
    fun `P0-1 mid-parse file modification discards stale TXT result and commits new version`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p0-1-txt")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val file = booksDir.resolve("并发变更.txt")
            Files.writeString(file, "第一章 旧版标题\n旧版正文内容。\n", StandardCharsets.UTF_8)
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id

            // 在首次解析完成、提交写库前，修改磁盘文件为新版内容
            val mutated = AtomicBoolean(false)
            service.parseMidpointHook = { id ->
                if (id == bookId && mutated.compareAndSet(false, true)) {
                    Files.writeString(
                        file,
                        "第一章 新版标题\n新版正文第一段。\n第二章 增补章节\n增补内容。\n",
                        StandardCharsets.UTF_8,
                    )
                    Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5_000L))
                }
            }

            var staleCaught = false
            try {
                service.parseBookInternal(bookId)
            } catch (_: LocalLibraryService.StaleParseVersionException) {
                staleCaught = true
            }
            assertTrue("Stale parse result must be rejected when file changed mid-parse", staleCaught)
            // 旧版章节绝不可被写入
            assertTrue("Stale v1 chapters must NOT be committed", service.store.listChapters(bookId).isEmpty())
            assertEquals("content_version must have bumped to v2", 2, service.store.getBookContentVersion(bookId))

            // 清除 hook 后解析新版（v2）应成功提交
            service.parseMidpointHook = null
            val parsed = service.parseBookInternal(bookId)
            assertEquals("parsed", parsed.parseStatus)
            val chapters = service.store.listChapters(bookId)
            assertEquals(2, chapters.size)
            assertTrue(chapters[0].title.contains("新版标题"))
            val ch1Text = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/1", runner).content
            assertTrue(ch1Text.contains("增补内容"))
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `P0-1 EPUB uses staging directory with atomic swap and rollback on version conflict`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p0-1-epub")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val epubFile = booksDir.resolve("原子切换测试.epub")
            Files.write(epubFile, buildEpub("原子切换测试", "第一版EPUB正文", includeImage = true))
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id

            // v1 正常解析，建立正式缓存
            service.parseBookInternal(bookId)
            val liveDir = service.epubCacheRoot.resolve(bookId)
            assertTrue(LocalLibraryParser.isEpubCacheValid(liveDir, 1))
            assertTrue(service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner).content.contains("第一版EPUB正文"))

            // 磁盘更新为 v2；R5-P1-3 扫描阶段保留已提交 v1 索引与缓存，待候选验证通过后再原子切换
            Files.write(epubFile, buildEpub("原子切换测试", "第二版EPUB正文", includeImage = true))
            Files.setLastModifiedTime(epubFile, FileTime.fromMillis(System.currentTimeMillis() + 5_000L))
            service.runScanNow("incremental", checkStability = false)
            assertEquals("Scan must preserve committed v1 before candidate parse succeeds", 1, service.store.getBookContentVersion(bookId))
            assertTrue("v1 live EPUB cache must remain valid before candidate commit", LocalLibraryParser.isEpubCacheValid(liveDir, 1))

            val fileRec = service.store.findPrimaryFileForBook(bookId)!!
            val bumped = AtomicBoolean(false)
            service.parseMidpointHook = { id ->
                if (id == bookId && bumped.compareAndSet(false, true)) {
                    // 模拟在提交写事务前，文件又更新成 v3
                    val v3Bytes = buildEpub("原子切换测试", "第三版EPUB正文", includeImage = true)
                    Files.write(epubFile, v3Bytes)
                    Files.setLastModifiedTime(epubFile, FileTime.fromMillis(System.currentTimeMillis() + 10_000L))
                    service.store.markFileModifiedForReparse(
                        fileRec.id,
                        bookId,
                        v3Bytes.size.toLong(),
                        Files.getLastModifiedTime(epubFile).toMillis(),
                        LocalLibraryParser.computeSha256(epubFile),
                    )
                }
            }

            var staleCaught = false
            try {
                service.parseBookInternal(bookId)
            } catch (_: LocalLibraryService.StaleParseVersionException) {
                staleCaught = true
            }
            assertTrue("EPUB stale version conflict must discard v2", staleCaught)
            // .staging 不得残留临时目录
            val stagingLeftovers = Files.list(service.cacheManager.stagingRoot).use { it.count() }
            assertEquals("No staging directory leftovers allowed after conflict", 0L, stagingLeftovers)
            // 正式缓存目录不得被 v2 污染（应仍保持 v1 直到 v3 提交）
            assertFalse("v2 must not have overwritten live cache", LocalLibraryParser.isEpubCacheValid(liveDir, 2))

            // 再次解析 v3 应原子切换成功
            service.parseMidpointHook = null
            service.parseBookInternal(bookId)
            val finalVersion = service.store.getBookContentVersion(bookId)
            assertTrue("Final version must advance after v3 commit", finalVersion >= 2)
            assertTrue(LocalLibraryParser.isEpubCacheValid(liveDir, finalVersion))
            assertTrue(service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner).content.contains("第三版EPUB正文"))
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P0-2: 统一缓存清理严格边界校验与防误删 ====================

    @Test
    fun `P0-2 unified cache cleanup rejects traversal invalid bookId symlinks and protects critical dirs`() = runBlocking {
        val (root, dataDir, booksDir) = newEnv("p0-2-cache-safety")
        val dbPath = dataDir.resolve("legado.sqlite")
        val db = Database(dbPath.toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val origBook = booksDir.resolve("珍贵原书.epub")
            Files.write(origBook, buildEpub("珍贵原书", "绝不可删除的原书内容"))
            val coverSentinel = dataDir.resolve("covers").resolve("sentinel.jpg")
            Files.createDirectories(coverSentinel.parent)
            Files.writeString(coverSentinel, "cover-data")
            val externalSecretDir = root.resolve("external_secret")
            Files.createDirectories(externalSecretDir)
            val secretFile = externalSecretDir.resolve("important.txt")
            Files.writeString(secretFile, "DO_NOT_DELETE")

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)

            // 在缓存根目录下故意放置一个指向外部敏感目录的符号链接
            val symLink = service.epubCacheRoot.resolve("sym_escape_id")
            Files.createSymbolicLink(symLink, externalSecretDir)

            // 1. 各种非法 bookId / 路径穿越 / 未关联数据库 ID / 非法 mode 均必须返回 ok = false 且带真实错误信息
            val badCases = listOf(
                LocalLibraryCacheCleanupRequest(mode = "book", bookId = ""),
                LocalLibraryCacheCleanupRequest(mode = "book", bookId = ".."),
                LocalLibraryCacheCleanupRequest(mode = "book", bookId = "../covers"),
                LocalLibraryCacheCleanupRequest(mode = "book", bookId = ".staging"),
                LocalLibraryCacheCleanupRequest(mode = "book", bookId = "a/b"),
                LocalLibraryCacheCleanupRequest(mode = "book", bookId = "not_in_db_book_id"),
                LocalLibraryCacheCleanupRequest(mode = "book", bookId = "sym_escape_id"),
                LocalLibraryCacheCleanupRequest(mode = "drop_everything"),
            )
            for (req in badCases) {
                val res = service.cleanupCache(req)
                assertFalse("Expected rejection for $req, got $res", res.ok)
                assertTrue("Expected real error message for $req", res.message.isNotBlank())
            }

            // 2. 符号链接越界直接调用 resolveValidatedBookCacheDir 也必须抛 SecurityException
            var secEx = false
            try {
                service.cacheManager.resolveValidatedBookCacheDir("sym_escape_id")
            } catch (_: SecurityException) {
                secEx = true
            }
            assertTrue("Symlink cache target must throw SecurityException", secEx)

            // 3. 合法清理 all 仅删除合法的书籍缓存子目录，绝不破坏缓存根目录、数据库、封面、原书或符号链接外部目标
            val cleanAll = service.cleanupCache(LocalLibraryCacheCleanupRequest(mode = "all"))
            assertTrue(cleanAll.ok)
            assertEquals(1, cleanAll.affectedBooks)
            assertTrue("Cache root itself must remain", Files.isDirectory(service.epubCacheRoot))
            assertTrue("SQLite DB must remain intact", Files.isRegularFile(dbPath))
            assertTrue("Original /books file must remain intact", Files.isRegularFile(origBook))
            assertTrue("Cover sentinel must remain intact", Files.isRegularFile(coverSentinel))
            assertTrue("Symlink external target must remain intact", Files.isRegularFile(secretFile))
            assertFalse("Valid book cache dir should be cleaned", Files.exists(service.epubCacheRoot.resolve(bookId)))
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P0-3: 任务取消协作中止，严禁写入已取消结果 ====================

    @Test
    fun `P0-3 canceling active parse aborts before commit and leaves zero chapters and zero cache`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p0-3-cancel")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val epub = booksDir.resolve("取消保护.epub")
            Files.write(epub, buildEpub("取消保护", "不应被提交的正文内容", chapterCount = 3))
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            val task = service.store.enqueueTask("parse_book", bookId, "取消保护", priority = 50, maxRetries = 3)

            // 解析到写库前触发全局取消
            service.parseMidpointHook = {
                service.cancelTasks()
            }

            var canceled = false
            try {
                service.parseBookInternal(bookId, taskId = task.id)
            } catch (_: CancellationException) {
                canceled = true
            }
            assertTrue("Canceled parse must abort with CancellationException", canceled)
            assertTrue("Canceled parse must write 0 chapters", service.store.listChapters(bookId).isEmpty())
            assertNotEquals("Canceled book must not be marked parsed", "parsed", service.store.getBook(bookId)?.parseStatus)
            assertFalse("Canceled EPUB must not publish live cache", Files.exists(service.epubCacheRoot.resolve(bookId)))
            val leftovers = Files.list(service.cacheManager.stagingRoot).use { it.count() }
            assertEquals("Canceled EPUB must clean staging dir", 0L, leftovers)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-4: 区分自动识别与手动指定编码，文件变更后重新识别 ====================

    @Test
    fun `P1-4 distinguishes auto vs manual encoding and redetects encoding after file content change`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p1-4-encoding")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val file = booksDir.resolve("编码演变.txt")
            val gbContent = "第一章 初识编码\n这是一段简体中文编码测试文本，采用国标编码存储。\n"
            Files.write(file, gbContent.toByteArray(Charset.forName("GB18030")))
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id

            // 1. 首次自动识别为 GB18030，manualEncoding 必须为 false
            val p1 = service.parseBookInternal(bookId)
            assertEquals("GB18030", p1.encoding)
            assertFalse("Auto-detected encoding must keep manualEncoding=false", p1.manualEncoding)
            assertTrue(service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner).content.contains("国标编码"))

            // 2. 文件内容替换为 UTF-8 文本，R5-P1-3 扫描阶段保留已提交元信息，候选解析提交时不得沿用旧 GB18030，必须重新自动识别为 UTF-8
            val utf8Content = "第一章 切换为万国码\n文件内容已经转换为标准UTF8编码，应该正常无乱码显示。\n"
            Files.write(file, utf8Content.toByteArray(StandardCharsets.UTF_8))
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5_000L))
            service.runScanNow("incremental", checkStability = false)
            val afterScan = service.store.getBook(bookId)!!
            assertEquals("GB18030", afterScan.encoding)
            assertFalse(afterScan.manualEncoding)

            val p2 = service.parseBookInternal(bookId)
            assertEquals("UTF-8", p2.encoding)
            assertFalse(p2.manualEncoding)
            val chText = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner).content
            assertTrue("Expected clean UTF-8 decoding, got: $chText", chText.contains("标准UTF8编码"))

            // 3. 手动指定编码后 manualEncoding = true，文件内容再次变更时在候选解析提交后清空并重新识别
            service.requestReparseBook(bookId, LocalLibraryReparseRequest(encoding = "UTF-8"))
            assertTrue(service.store.getBook(bookId)!!.manualEncoding)
            Files.write(file, "第一章 再次切回国标\n手动编码应在文件内容变化后自动失效。\n".toByteArray(Charset.forName("GB18030")))
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 10_000L))
            service.runScanNow("incremental", checkStability = false)
            val p3 = service.parseBookInternal(bookId)
            assertFalse("File change must reset manualEncoding upon candidate commit", p3.manualEncoding)
            assertEquals("GB18030", p3.encoding)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-5: EPUB 增量缓存统计、单实例 LRU 与活跃解析/阅读保护 ====================

    @Test
    fun `P1-5 incremental cache tracking avoids full walk per EPUB and LRU protects active books`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p1-5-lru-protect")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 1_700_000_000_000L
            service.clock = { fakeNow }
            val bigText = "这是一个用于验证增量容量统计和LRU保护的长段落。".repeat(300)
            for (i in 1..4) {
                Files.write(booksDir.resolve("书$i.epub"), buildEpub("书$i", bigText, chapterCount = 2))
            }
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val books = service.store.queryBooks(sort = "title_asc").items
            assertEquals(4, books.size)

            // 解析全部 4 本 EPUB，不应触发任何整目录递归遍历（fullCacheWalkCount == 0）
            for (b in books) {
                fakeNow += 10_000L
                service.parseBookInternal(b.id)
            }
            assertEquals("Parsing EPUBs must use O(1) incremental tracking without full cache walks", 0L, service.cacheManager.fullCacheWalkCount.get())
            val trackedBefore = service.cacheManager.getTotalEpubCacheBytes()
            assertTrue("Tracked EPUB cache size should be positive", trackedBefore > 20_000L)

            // 给最旧的 2 本书加上活跃阅读/解析锁，同时设置极紧配额触发 LRU 淘汰
            val oldestReading = books[0].id
            val secondParsing = books[1].id
            val idleEvictable = books[2].id
            service.cacheManager.acquireReading(oldestReading)
            service.cacheManager.acquireParsing(secondParsing)
            try {
                service.cacheQuotaBytesOverride = trackedBefore / 2
                service.enforceCacheQuota()
                assertTrue("Actively reading book must NOT be evicted by LRU", Files.exists(service.epubCacheRoot.resolve(oldestReading)))
                assertTrue("Actively parsing book must NOT be evicted by LRU", Files.exists(service.epubCacheRoot.resolve(secondParsing)))
                assertFalse("Oldest idle unprotected book should be evicted by LRU", Files.exists(service.epubCacheRoot.resolve(idleEvictable)))
            } finally {
                service.cacheManager.releaseReading(oldestReading)
                service.cacheManager.releaseParsing(secondParsing)
            }

            // 定时校准应只做 1 次全量遍历并同步准确容量
            service.cacheManager.calibrateCacheIndex()
            assertEquals(1L, service.cacheManager.fullCacheWalkCount.get())
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-6: 真正区分 full / hybrid / on_demand 三种模式 ====================

    @Test
    fun `P1-6 parse modes full hybrid and on_demand behave distinctly under load`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p1-6-modes")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            Files.writeString(booksDir.resolve("模式测试.txt"), "第一章 测试\n正文内容。\n", StandardCharsets.UTF_8)

            // 1. on_demand：扫描后不自动创建后台解析任务
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", parseConcurrency = 4, fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            assertEquals("on_demand must not enqueue background parse tasks", 0, service.store.countParseTasksByStatus().first)
            assertEquals(0, service.effectiveBackgroundConcurrency())

            // 2. hybrid：低负载用全并发；高 CPU / 高堆内存负载自动降并发保护阅读体验
            service.updateSettings(service.getSettings().copy(parseMode = "hybrid", parseConcurrency = 4, fileStableWaitSeconds = 0))
            service.systemLoadProvider = { LocalLibraryService.SystemLoadSnapshot(normalizedCpuLoad = 0.20, heapUsageRatio = 0.30) }
            assertEquals(4, service.effectiveBackgroundConcurrency())

            service.systemLoadProvider = { LocalLibraryService.SystemLoadSnapshot(normalizedCpuLoad = 0.92, heapUsageRatio = 0.40) }
            assertEquals("hybrid must throttle concurrency to 1 under heavy CPU load", 1, service.effectiveBackgroundConcurrency())

            service.systemLoadProvider = { LocalLibraryService.SystemLoadSnapshot(normalizedCpuLoad = 0.30, heapUsageRatio = 0.88) }
            assertEquals("hybrid must throttle concurrency to 1 under high heap usage", 1, service.effectiveBackgroundConcurrency())

            // 3. full：优先全并发完成解析
            service.updateSettings(service.getSettings().copy(parseMode = "full", parseConcurrency = 4, fileStableWaitSeconds = 0))
            service.systemLoadProvider = { LocalLibraryService.SystemLoadSnapshot(normalizedCpuLoad = 0.70, heapUsageRatio = 0.60) }
            assertEquals("full mode should keep configured concurrency", 4, service.effectiveBackgroundConcurrency())
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-7: 独立上传稳定性等待队列（不信任旧 mtime，15秒巡检满60秒自动入库） ====================

    @Test
    fun `P1-7 stability watch queue ignores old mtime shortcut and auto-ingests after 60s without full scan`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p1-7-stability-queue")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 1_750_000_000_000L
            service.clock = { fakeNow }
            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 60, parseMode = "on_demand"))

            val file = booksDir.resolve("历史时间戳上传.txt")
            Files.writeString(file, "第一章 古老时间戳\n模拟 rsync -a 或保留旧 mtime 上传的文件。\n", StandardCharsets.UTF_8)
            // 故意将 mtime 设为 5 年前！P1-7 严禁仅凭旧 mtime 放行
            Files.setLastModifiedTime(file, FileTime.fromMillis(fakeNow - 5L * 365 * 86_400_000L))

            service.runScanNow("incremental", checkStability = true)
            assertEquals("Old mtime alone must NOT bypass stability watch queue", 0L, service.store.queryBooks().total)
            assertEquals("File must enter dedicated stability watch queue", 1, service.pendingStableFiles.size)

            // 经过 30 秒，watcher 巡检一次 -> 仍未满 60 秒，不入库
            fakeNow += 30_000L
            assertEquals(0, service.processStabilityWatchQueueOnce())
            assertEquals(0L, service.store.queryBooks().total)

            // 再经过 35 秒（累计 65 秒无大小与 mtime 变动）-> 仅靠 watcher 巡检自动入库，无需再次全目录扫描！
            fakeNow += 35_000L
            val ingested = service.processStabilityWatchQueueOnce()
            assertEquals(1, ingested)
            assertEquals(1L, service.store.queryBooks().total)
            assertTrue(service.pendingStableFiles.isEmpty())
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-8: 磁盘剩余空间保护暂停后台解析与缓存写入、保留正常阅读、恢复后自动继续 ====================

    @Test
    fun `P1-8 low disk space pauses bg parsing and EPUB cache writes while keeping reading functional`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p1-8-low-disk")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val txtFile = booksDir.resolve("低盘可读TXT.txt")
            val epubFile = booksDir.resolve("低盘可读EPUB.epub")
            val bgPendingFile = booksDir.resolve("待后台解析.txt")
            Files.writeString(txtFile, "第一章 正常阅读\n磁盘不足时TXT依然流畅阅读。\n", StandardCharsets.UTF_8)
            Files.write(epubFile, buildEpub("低盘可读EPUB", "磁盘不足时EPUB直读不写缓存"))
            Files.writeString(bgPendingFile, "第一章 后台队列\n恢复空间后再解析。\n", StandardCharsets.UTF_8)

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", minFreeDiskGb = 10.0, fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val txtBook = service.store.queryBooks(keyword = "低盘可读TXT").items.single()
            val epubBook = service.store.queryBooks(keyword = "低盘可读EPUB").items.single()
            val bgBook = service.store.queryBooks(keyword = "待后台解析").items.single()

            // 先完成 TXT 与 EPUB 索引，并清掉 EPUB 缓存模拟冷读
            service.parseBookInternal(txtBook.id)
            service.parseBookInternal(epubBook.id)
            service.cleanupCache(LocalLibraryCacheCleanupRequest(mode = "book", bookId = epubBook.id))
            assertFalse(Files.exists(service.epubCacheRoot.resolve(epubBook.id)))

            // 模拟磁盘仅剩 2GB（低于 10GB 保护阈值），并切换到 full 模式启动后台调度
            var usableBytes = 2L * 1024L * 1024L * 1024L
            service.cacheManager.dataDiskUsableBytesOverride = { usableBytes }
            service.updateSettings(service.getSettings().copy(parseMode = "full", scanOnStartup = false, minFreeDiskGb = 10.0, fileStableWaitSeconds = 0))
            service.store.enqueueTask("parse_book", bgBook.id, bgBook.title, priority = 50, maxRetries = 3)
            assertTrue("Should detect low disk space", service.isLowDiskSpace())
            assertTrue("Stats should report lowDiskSpacePaused=true", service.getStats().lowDiskSpacePaused)

            service.start()
            delay(400)
            // 低空间期间后台解析任务不得被执行
            assertEquals("Background book must remain pending while disk space is low", "pending", service.store.getBook(bgBook.id)?.parseStatus)

            // 正常阅读 TXT 与 EPUB 均必须可用，且 EPUB 直读不得向缓存目录写入新文件！
            val txtContent = service.readChapterContentForReader(txtBook.id, "local://lib/${txtBook.id}/chapter/0", runner).content
            assertTrue(txtContent.contains("流畅阅读"))
            val epubContent = service.readChapterContentForReader(epubBook.id, "local://lib/${epubBook.id}/chapter/0", runner).content
            assertTrue(epubContent.contains("直读不写缓存"))
            assertFalse("Low disk space must skip writing new EPUB cache files", Files.exists(service.epubCacheRoot.resolve(epubBook.id)))

            // 恢复磁盘空间到 50GB -> 后台解析自动恢复并完成 bgBook
            usableBytes = 50L * 1024L * 1024L * 1024L
            assertFalse(service.isLowDiskSpace())
            var resumed = false
            repeat(40) {
                if (service.store.getBook(bgBook.id)?.parseStatus == "parsed") {
                    resumed = true
                    return@repeat
                }
                delay(100)
            }
            assertTrue("Background parse must auto-resume after disk space recovers", resumed)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-9: 历史相对路径修复（移除不安全兜底 + SHA256 精确迁移） ====================

    @Test
    fun `P1-9 legacy relative paths never falsely link across subdirs and migrate strictly by SHA256`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p1-9-legacy-path")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val dirA = booksDir.resolve("分类A")
            val dirB = booksDir.resolve("分类B")
            Files.createDirectories(dirA)
            Files.createDirectories(dirB)
            val fileA = dirA.resolve("同名小说.txt")
            val fileB = dirB.resolve("同名小说.txt")
            Files.writeString(fileA, "第一章 A书\n这是分类A的书。\n", StandardCharsets.UTF_8)
            Files.writeString(fileB, "第一章 B书\n这是分类B的书，内容完全不同。\n", StandardCharsets.UTF_8)
            val shaB = LocalLibraryParser.computeSha256(fileB)

            // 配置 scanRootDir 指向 分类A，但插入一条历史无子目录前缀的记录（属于 分类B 的哈希）
            service.updateSettings(service.getSettings().copy(scanRootDir = dirA.toString(), fileStableWaitSeconds = 0))
            val legacyBookId = "legacy-b"
            service.store.insertScannedBook(
                bookId = legacyBookId,
                title = "同名小说",
                author = "未知作者",
                category = "",
                versionTag = "",
                format = "txt",
                fileSize = Files.size(fileB),
                fileMtime = Files.getLastModifiedTime(fileB).toMillis(),
                sha256 = shaB,
                relativePath = "同名小说.txt",
                fileName = "同名小说.txt",
                folderPath = "",
                coverKey = null,
                coverContentType = null,
            )
            // 同时插入一条哈希完全不匹配任何磁盘文件的历史缺失记录
            val unmatchedBookId = "legacy-missing"
            service.store.insertScannedBook(
                bookId = unmatchedBookId,
                title = "同名小说",
                author = "未知作者",
                category = "",
                versionTag = "",
                format = "txt",
                fileSize = 9999L,
                fileMtime = 1000L,
                sha256 = "0000000000000000000000000000000000000000000000000000000000000000",
                relativePath = "不存在的旧路径.txt",
                fileName = "同名小说.txt",
                folderPath = "",
                coverKey = null,
                coverContentType = null,
            )

            // 1. resolveSafeBookFile 不得回退到 scanRootDir (分类A/同名小说.txt)！
            assertNull("Must NOT fall back to scanRootDir for missing root-level path", service.resolveSafeBookFile("同名小说.txt"))

            // 2. 执行 SHA256 精确迁移：仅迁移 legacy-b -> 分类B/同名小说.txt，绝不误迁移到 分类A，也不误迁移哈希不匹配的记录
            val migrated = service.migrateLegacyRelativePaths()
            assertEquals(1, migrated)
            assertEquals("分类B/同名小说.txt", service.store.findPrimaryFileForBook(legacyBookId)?.relativePath)
            assertEquals("不存在的旧路径.txt", service.store.findPrimaryFileForBook(unmatchedBookId)?.relativePath)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-10: 取消任务后补全未解析任务 + 增量扫描自动补全 ====================

    @Test
    fun `P1-10 resumePendingParseTasks and incremental scan backfill pending books after cancel`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p1-10-resume-pending")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            for (i in 1..3) {
                Files.writeString(booksDir.resolve("补全测试$i.txt"), "第一章 第$i\n正文。\n", StandardCharsets.UTF_8)
            }
            service.updateSettings(service.getSettings().copy(parseMode = "hybrid", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            assertEquals(3, service.store.countParseTasksByStatus().first)

            // 取消全部任务后，3 本书滞留在 pending 状态且队列为空
            service.cancelTasks()
            assertEquals(0, service.store.countParseTasksByStatus().first)
            assertEquals(3L, service.store.queryDbStats().pendingCount)

            // 方式 A：显式调用 resumePendingParseTasks() 补全缺失的解析任务
            val res = service.resumePendingParseTasks()
            assertTrue(res.ok)
            assertEquals(3, service.store.countParseTasksByStatus().first)

            // 再次取消后，验证方式 B：增量扫描也会自动补全未解析且无活跃任务的书籍
            service.cancelTasks()
            assertEquals(0, service.store.countParseTasksByStatus().first)
            service.runScanNow("incremental", checkStability = false)
            assertEquals("Incremental scan must backfill orphaned pending books", 3, service.store.countParseTasksByStatus().first)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P2-11: 固定种子随机分页（不重复、不遗漏、支持换一批） ====================

    @Test
    fun `P2-11 fixed-seed random sorting has zero duplicates zero omissions across pages and supports reshuffle`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p2-11-random-seed")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            for (i in 1..35) {
                Files.writeString(booksDir.resolve("随机书_%02d.txt".format(i)), "第一章 内容$i\n文本$i\n", StandardCharsets.UTF_8)
            }
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)

            val seed1 = 20261217L
            val collected = mutableListOf<String>()
            for (p in 1..4) {
                val resp = service.store.queryBooks(sort = "random", randomSeed = seed1, page = p, pageSize = 10)
                assertEquals(seed1, resp.randomSeed)
                collected.addAll(resp.items.map { it.id })
            }
            assertEquals("All 35 books must be covered across 4 pages", 35, collected.size)
            assertEquals("Zero duplicates across fixed-seed random pages", 35, collected.toSet().size)

            // 相同种子重复查第 1 页顺序完全一致
            val repeatPage1 = service.store.queryBooks(sort = "random", randomSeed = seed1, page = 1, pageSize = 10).items.map { it.id }
            assertEquals(collected.take(10), repeatPage1)

            // 换一批（不同种子）顺序发生变化
            val seed2 = 987654321L
            val otherPage1 = service.store.queryBooks(sort = "random", randomSeed = seed2, page = 1, pageSize = 10).items.map { it.id }
            assertNotEquals("Different random seed must produce a different order", repeatPage1, otherPage1)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P2-12: 疑似重复取消关联后永久忽略 ====================

    @Test
    fun `P2-12 unlinking suspected duplicate permanently ignores it across subsequent scans`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p2-12-dup-ignore")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val d1 = booksDir.resolve("版本A")
            val d2 = booksDir.resolve("版本B")
            Files.createDirectories(d1)
            Files.createDirectories(d2)
            Files.writeString(d1.resolve("《遮天》作者：辰东.txt"), "第一章 九龙拉棺\n冰冷与黑暗并存的宇宙深处。\n", StandardCharsets.UTF_8)
            Files.writeString(d2.resolve("遮天 - 辰东（精校版）.txt"), "第一章 九龙拉棺\n冰冷与黑暗并存的宇宙深处（精校修订）。\n", StandardCharsets.UTF_8)

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0, autoDeduplicate = true))
            service.runScanNow("incremental", checkStability = false)

            val initialGroups = service.store.listDuplicateGroups().filter { it.dupType == "suspected" }
            assertEquals("Should detect 1 suspected duplicate group", 1, initialGroups.size)
            val group = initialGroups.single()
            assertEquals(2, group.members.size)

            // 取消其中一个版本的重复关联 -> 写入永久忽略标记
            val targetBookId = group.members.last().book.id
            assertTrue(service.store.applyDuplicateAction(LocalLibraryDuplicateActionRequest(group.groupKey, targetBookId, "unlink")))
            assertTrue("Group with <2 non-ignored members should disappear", service.store.listDuplicateGroups().none { it.groupKey == group.groupKey })

            // 再次执行疑似去重检测与全量增量扫描 -> 绝不能重新关联！
            service.store.detectSuspectedDuplicates()
            service.runScanNow("incremental", checkStability = false)
            assertTrue(
                "Unlinked suspected duplicate must stay permanently ignored after rescan",
                service.store.listDuplicateGroups().none { it.groupKey == group.groupKey },
            )
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P2-13: 多级文件夹树形导航与递归筛选 ====================

    @Test
    fun `P2-13 folder tree builds multi-level counts and filters recursively`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p2-13-folder-tree")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val p1 = booksDir.resolve("玄幻/东方/古典/书1.txt")
            val p2 = booksDir.resolve("玄幻/西方/书2.txt")
            val p3 = booksDir.resolve("科幻/书3.txt")
            listOf(p1, p2, p3).forEachIndexed { idx, path ->
                Files.createDirectories(path.parent)
                Files.writeString(path, "第一章 开篇_${idx + 1}\n这是第 ${idx + 1} 本独立书籍的正文内容。\n", StandardCharsets.UTF_8)
            }
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)

            val tree = service.store.listFolderTree().associateBy { it.path }
            assertEquals(2L, tree["玄幻"]?.bookCount)
            assertEquals(1L, tree["玄幻/东方"]?.bookCount)
            assertEquals(1L, tree["玄幻/东方/古典"]?.bookCount)
            assertEquals(1L, tree["玄幻/西方"]?.bookCount)
            assertEquals(1L, tree["科幻"]?.bookCount)

            assertEquals(2L, service.store.queryBooks(folder = "玄幻").total)
            assertEquals(1L, service.store.queryBooks(folder = "玄幻/东方").total)
            assertEquals(1L, service.store.queryBooks(folder = "玄幻/东方/古典").total)
            assertEquals(1L, service.store.queryBooks(folder = "科幻").total)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P2-14: 批量重新识别编码及重新解析 ====================

    @Test
    fun `P2-14 batch redetect_encoding clears wrong manual encoding and re-detects real charset`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p2-14-batch-encoding")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val f1 = booksDir.resolve("批量编码1.txt")
            val f2 = booksDir.resolve("批量编码2.txt")
            Files.write(f1, "第一章 批量测试一\n国标简体中文正文内容一。\n".toByteArray(Charset.forName("GB18030")))
            Files.write(f2, "第一章 批量测试二\n国标简体中文正文内容二。\n".toByteArray(Charset.forName("GB18030")))

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val ids = service.store.queryBooks().items.map { it.id }
            assertEquals(2, ids.size)

            // 故意错误地手动指定为 UTF-8
            ids.forEach { id -> service.store.editBook(id, LocalLibraryBookEditRequest(encoding = "UTF-8")) }
            ids.forEach { id -> assertTrue(service.store.getBook(id)!!.manualEncoding) }

            // 批量执行 redetect_encoding（encoding=null -> 清空手动编码并重新自动检测）
            val res = service.executeBatch(LocalLibraryBatchRequest(bookIds = ids, action = "redetect_encoding"))
            assertEquals(2, res.affected)
            ids.forEach { id ->
                assertFalse(service.store.getBook(id)!!.manualEncoding)
                val parsed = service.parseBookInternal(id)
                assertEquals("GB18030", parsed.encoding)
                assertTrue(service.readChapterContentForReader(id, "local://lib/$id/chapter/0", runner).content.contains("国标简体中文"))
            }
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P2-15: 只读小说完整性检测（缺章/重复/空章/乱码，不修改原文件） ====================

    @Test
    fun `P2-15 read-only integrity check detects missing duplicate empty and garbled chapters without modifying file`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("p2-15-integrity")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val file = booksDir.resolve("体检测试.txt")
            val content = buildString {
                append("第一章 开端\n正常的一段中文小说正文内容，描写主角踏入江湖。\n")
                append("第二章 发展\n正常发展的故事情节，没有乱码也没有缺失。\n")
                // 故意跳号缺失第 3、4 章
                append("第五章 突转\n这里是第五章的正文内容，情节跌宕起伏。\n")
                // 重复章节名
                append("第五章 突转\n这里是重复出现的第五章正文内容。\n")
                // 空章节
                append("第六章 空章节\n\n")
                // 疑似乱码章节（大量替换符 U+FFFD）
                append("第七章 乱码章节\n")
                append("\uFFFD".repeat(60)).append("一些残留字符\n")
            }
            Files.writeString(file, content, StandardCharsets.UTF_8)
            val shaBefore = LocalLibraryParser.computeSha256(file)
            val mtimeBefore = Files.getLastModifiedTime(file).toMillis()

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)

            val report = service.checkBookIntegrity(bookId)
            assertNotNull(report)
            assertFalse("Expected integrity issues to be reported", report!!.healthy)
            assertTrue("Expected missing chapter detected (3..4)", report.missingChapterCount >= 1)
            assertTrue("Expected duplicate chapter detected", report.duplicateChapterCount >= 1)
            assertTrue("Expected empty chapter detected", report.emptyChapterCount >= 1)
            assertTrue("Expected garbled chapter detected", report.garbledChapterCount >= 1)

            // 原始文件严禁被任何方式修改
            assertEquals("Original file SHA256 must remain untouched", shaBefore, LocalLibraryParser.computeSha256(file))
            assertEquals("Original file mtime must remain untouched", mtimeBefore, Files.getLastModifiedTime(file).toMillis())
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== HTTP 路由端到端验证（Round-3 新增端点） ====================

    @Test
    fun `round-3 HTTP routes expose folders integrity resume-pending randomSeed and cleanup error feedback`() = testApplication {
        val (_, dataDir, booksDir) = newEnv("r3-routes")
        val novel = booksDir.resolve("玄幻/东方/路由测试.txt")
        Files.createDirectories(novel.parent)
        Files.writeString(novel, "第一章 起点\n正常正文内容。\n第三章 跳跃\n这里缺了第二章。\n", StandardCharsets.UTF_8)

        val config = ServerConfig(
            host = "127.0.0.1",
            port = 0,
            databasePath = dataDir.resolve("legado.sqlite").toString(),
            coverCacheDirectory = dataDir.resolve("covers"),
            webDavDirectory = dataDir.resolve("webdav"),
            localBooksDirectory = dataDir.resolve("local_books"),
            booksRootDirectory = booksDir,
            initialAdminPassword = "admin123456789",
            secureCookies = false,
            coverSelfHealEnabled = false,
        )
        application { legadoApplication(config) }

        val loginResp = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"password":"admin123456789"}""")
        }
        val cookie = loginResp.headers.getAll(HttpHeaders.SetCookie)?.firstOrNull()?.substringBefore(';') ?: ""
        val csrf = Regex(""""csrfToken"\s*:\s*"([^"]+)"""").find(loginResp.bodyAsText())?.groupValues?.get(1) ?: ""

        // 关闭上传等待窗口，触发扫描
        val curSettings = client.get("/api/local-library/settings") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
        client.put("/api/local-library/settings") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody(curSettings.replace(Regex(""""fileStableWaitSeconds"\s*:\s*\d+"""), """"fileStableWaitSeconds":0"""))
        }
        client.post("/api/local-library/scan") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"incremental"}""")
        }

        var bookId: String? = null
        repeat(30) {
            val body = client.get("/api/local-library/books?sort=random&randomSeed=12345") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()
            if (body.contains("路由测试")) {
                assertTrue("randomSeed should be echoed in response", body.contains("12345"))
                bookId = Regex(""""id"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
                return@repeat
            }
            Thread.sleep(100)
        }
        assertNotNull("Scanned book should appear", bookId)

        // /folders 返回多级目录
        val foldersBody = client.get("/api/local-library/folders") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
        assertTrue(foldersBody.contains("玄幻/东方"))

        // /tasks/resume-pending 可正常调用
        val resumePendingResp = client.post("/api/local-library/tasks/resume-pending") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
        }
        assertEquals(HttpStatusCode.OK, resumePendingResp.status)

        // 等待解析完成后调用 /books/{id}/integrity
        repeat(30) {
            val detail = client.get("/api/local-library/books/$bookId") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            if (detail.contains(""""parseStatus":"parsed"""")) return@repeat
            Thread.sleep(100)
        }
        val integrityResp = client.get("/api/local-library/books/$bookId/integrity") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, integrityResp.status)
        val integrityBody = integrityResp.bodyAsText()
        assertTrue("Expected missingChapterCount >= 1 in integrity report: $integrityBody", integrityBody.contains("missing_chapter"))

        // /cache/cleanup 非法 bookId 必须返回 400 + 真实错误反馈
        val badCleanup = client.post("/api/local-library/cache/cleanup") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"book","bookId":"../evil"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badCleanup.status)
        assertTrue(badCleanup.bodyAsText().contains(""""ok":false"""))
    }

    @Test
    fun `B2 regression - stopping LocalLibraryService before db close never leaks uncaught coroutine exceptions into subsequent testApplication`() {
        // 先执行一次 testApplication，与完整套件中已有前置协程测试的环境一致（不修改全局异常处理器）
        testApplication { application { } }
        repeat(25) { idx ->
            val (_, dataDir, booksDir) = newEnv("b2-stop-race-$idx")
            val db = Database(dataDir.resolve("legado.sqlite").toString())
            db.initialize("admin123456789")
            val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
            val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
            try {
                service.start()
            } finally {
                service.stop()
                db.close()
            }
        }
        // 若 stop() 未等待后台协程退出即 close DB，这里会立刻以 UncaughtExceptionsBeforeTest 失败
        testApplication { application { } }
    }
}
