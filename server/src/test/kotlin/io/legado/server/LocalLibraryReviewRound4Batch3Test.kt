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
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * 复审清单 4e5bb86 第三批回归测试（性能优化与体验）：
 * 1. 取消章节请求的整架查询：书架存在 5,000 行时，独立书库章节读取的 listBookshelf 查询次数必须为 0；旧版上传书按键查询
 * 2. 减少解析时的数据库访问：大 TXT 分块循环保留每块内存取消检查，但按时间合并 SQL isTaskCanceled 查询，同时保持低取消延迟
 * 3. 目录筛选按字面匹配：A_B 不命中 A1B/完结，100% 不命中 1000/言情，覆盖 folder、category、keyword 与前缀计数
 * 4. 进度推送显式区分 waiting_stable 状态并在入库/解析完成时推进 libraryRevision
 */
class LocalLibraryReviewRound4Batch3Test {

    private fun newEnv(name: String): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("legado-r4-b3-$name-")
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)
        return Triple(root, dataDir, booksDir)
    }

    @Test
    fun `batch3-1 chapter content request makes zero full bookshelf scans even with 5000 shelf rows`() = testApplication {
        val (_, dataDir, booksDir) = newEnv("no-full-shelf-scan")
        val dbPath = dataDir.resolve("legado.sqlite").toString()
        val novel = booksDir.resolve("零整架扫描小说.txt")
        Files.writeString(novel, "第一章 极速直连\n独立本地书库正文无需扫描 5000 行书架。\n", StandardCharsets.UTF_8)

        // 预先在 SQLite book_shelf 中写入 5,000 行模拟重度书架
        val seedDb = Database(dbPath)
        seedDb.initialize("admin123456789")
        seedDb.withWrite { conn ->
            val prev = conn.autoCommit
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    "insert into book_shelf(source_id, book_url, name, author, toc_url, last_read_at, completed, book_kind) values(?, ?, ?, ?, ?, ?, 0, 'novel')"
                ).use { st ->
                    val now = System.currentTimeMillis()
                    for (i in 1..5000) {
                        st.setString(1, "https://example.com/src")
                        st.setString(2, "https://example.com/book/$i")
                        st.setString(3, "网络书$i")
                        st.setString(4, "作者$i")
                        st.setString(5, "https://example.com/book/$i/toc")
                        st.setLong(6, now - i)
                        st.addBatch()
                        if (i % 500 == 0) st.executeBatch()
                    }
                    st.executeBatch()
                }
                conn.commit()
            } finally {
                conn.autoCommit = prev
            }
        }
        // 同时准备一本旧版上传书，验证旧入口也走按键查询而不全表扫书架
        val legacyBytes = "第一章 旧版直读\n旧版上传本地书正文。\n".toByteArray(StandardCharsets.UTF_8)
        val parsedLegacy = LocalBookParser.parse("旧版书.txt", legacyBytes)
        seedDb.importLocalBook(
            bookId = "legacy5000",
            parsed = parsedLegacy,
            coverKey = null,
        )
        seedDb.close()

        val config = ServerConfig(
            host = "127.0.0.1",
            port = 0,
            databasePath = dbPath,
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

        // 扫描入库本地书库小说
        val curSettings = client.get("/api/local-library/settings") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
        client.put("/api/local-library/settings") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody(curSettings.replace(Regex(""""fileStableWaitSeconds"\s*:\s*\d+"""), """"fileStableWaitSeconds":0"""))
        }
        client.post("/api/local-library/scan") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json); setBody("""{"mode":"incremental"}""")
        }
        var libBookId: String? = null
        repeat(40) {
            val body = client.get("/api/local-library/books") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            if (body.contains("零整架扫描小说") && body.contains(""""parseStatus":"parsed"""")) {
                libBookId = Regex(""""id"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
                return@repeat
            }
            Thread.sleep(100)
        }
        assertNotNull(libBookId)
        val id = libBookId!!

        // 重置计数器，连续请求 10 次独立本地书库正文 -> listBookshelf 调用次数必须严格为 0！
        val beforeLib = Database.listBookshelfCallCounter.get()
        repeat(10) {
            val resp = client.post("/api/books/content") {
                header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"sourceId":"loc_book","bookUrl":"local://lib/$id","chapterUrl":"local://lib/$id/chapter/0"}""")
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            assertTrue(resp.bodyAsText().contains("无需扫描 5000 行书架"))
        }
        val libDelta = Database.listBookshelfCallCounter.get() - beforeLib
        assertEquals("Standalone local library chapter requests must perform ZERO full bookshelf scans", 0L, libDelta)

        // 旧版上传书请求正文也必须按键查询，listBookshelf 调用次数为 0！
        val beforeLegacy = Database.listBookshelfCallCounter.get()
        val legacyResp = client.post("/api/books/content") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"loc_book","bookUrl":"local://legacy5000","chapterUrl":"local://legacy5000/chapter_1"}""")
        }
        assertEquals(HttpStatusCode.OK, legacyResp.status)
        assertTrue(legacyResp.bodyAsText().contains("旧版上传本地书正文"))
        val legacyDelta = Database.listBookshelfCallCounter.get() - beforeLegacy
        assertEquals("Legacy local book chapter request must also use keyed lookup instead of full bookshelf scan", 0L, legacyDelta)
    }

    @Test
    fun `batch3-2 large TXT parse throttles DB cancel checks while preserving immediate cancellation`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("throttle-cancel-db")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            // 构造约 4.5 MiB TXT（超过 70 个 64 KiB 分块）
            val bigTxt = booksDir.resolve("大体积分块测试.txt")
            val line = "这是一段用于验证大体积小说解析取消检查频率的中文测试正文内容，共五十余字。\n"
            Files.newBufferedWriter(bigTxt, StandardCharsets.UTF_8).use { w ->
                for (ch in 1..40) {
                    w.write("第${ch}章 章节测试$ch\n")
                    repeat(1000) { w.write(line) }
                }
            }
            val fileSizeBytes = Files.size(bigTxt)
            assertTrue("Expected > 3 MiB test file, got $fileSizeBytes", fileSizeBytes > 3L * 1024L * 1024L)

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            val task = service.store.enqueueTask("parse_book", bookId, "大体积分块测试", priority = 70, maxRetries = 1, triggerSource = "manual")

            service.store.isTaskCanceledQueryCount.set(0L)
            val parsed = service.parseBookInternal(bookId = bookId, taskId = task.id)
            val dbCancelQueries = service.store.isTaskCanceledQueryCount.get()
            assertEquals("parsed", parsed.parseStatus)
            assertEquals(40, parsed.chapterCount)
            assertTrue(
                "Expected throttled DB isTaskCanceled queries (<= 10) for ${fileSizeBytes / 1024} KiB file, but got $dbCancelQueries",
                dbCancelQueries <= 10L,
            )

            // 验证取消延迟：通过 midpoint hook 或取消任务快速中断且不提交
            val task2 = service.store.enqueueTask("reparse_book", bookId, "大体积分块测试", priority = 70, maxRetries = 1, triggerSource = "manual")
            service.store.updateBookParseStatus(bookId, "pending", null)
            var cancelLatencyMs = -1L
            service.parseMidpointHook = {
                val t0 = System.nanoTime()
                service.cancelTasks()
                cancelLatencyMs = (System.nanoTime() - t0) / 1_000_000L
            }
            val cancelErr = runCatching {
                service.parseBookInternal(bookId = bookId, taskId = task2.id)
            }.exceptionOrNull()
            assertTrue("Expected CancellationException when canceled mid-parse, got: $cancelErr", cancelErr is CancellationException)
            assertTrue("Expected fast cancel latency (< 500ms), got ${cancelLatencyMs}ms", cancelLatencyMs in 0..500)
        } finally {
            service.parseMidpointHook = null
            service.stop()
            db.close()
        }
    }

    @Test
    fun `batch3-3 folder, category, keyword, and prefix counts match wildcards literally`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("literal-like")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val f1 = booksDir.resolve("A_B/完结/书一.txt")
            val f2 = booksDir.resolve("A1B/完结/书二.txt")
            val f3 = booksDir.resolve("100%/言情/100%纯爱.txt")
            val f4 = booksDir.resolve("1000/言情/1000夜.txt")
            listOf(f1, f2, f3, f4).forEachIndexed { idx, p ->
                Files.createDirectories(p.parent)
                Files.writeString(p, "第一章 测试\n这是第 ${idx + 1} 本不同内容的书。\n", StandardCharsets.UTF_8)
            }

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0, autoCategorize = true))
            service.runScanNow("incremental", checkStability = false)

            // 1. folder = "A_B" 只能命中 A_B/完结，绝不能命中 A1B/完结
            val folderAB = service.store.queryBooks(folder = "A_B")
            assertEquals("folder='A_B' must match only A_B, got: ${folderAB.items.map { it.relativePath }}", 1L, folderAB.total)
            assertEquals("A_B/完结/书一.txt", folderAB.items.single().relativePath)

            // 2. category = "A_B" 只能命中 A_B/完结
            val catAB = service.store.queryBooks(category = "A_B")
            assertEquals("category='A_B' must match only A_B, got: ${catAB.items.map { it.category }}", 1L, catAB.total)
            assertEquals("A_B/完结/书一.txt", catAB.items.single().relativePath)

            // 3. folder = "100%" 只能命中 100%/言情，绝不能命中 1000/言情
            val folderPct = service.store.queryBooks(folder = "100%")
            assertEquals("folder='100%' must match only 100%, got: ${folderPct.items.map { it.relativePath }}", 1L, folderPct.total)
            assertEquals("100%/言情/100%纯爱.txt", folderPct.items.single().relativePath)

            // 4. category = "100%" 只能命中 100%/言情
            val catPct = service.store.queryBooks(category = "100%")
            assertEquals("category='100%' must match only 100%, got: ${catPct.items.map { it.category }}", 1L, catPct.total)
            assertEquals("100%/言情/100%纯爱.txt", catPct.items.single().relativePath)

            // 5. countNonMissingFilesUnderPrefix 字面匹配
            assertEquals("countNonMissingFilesUnderPrefix('A_B') must be 1", 1L, service.store.countNonMissingFilesUnderPrefix("A_B"))
            assertEquals("countNonMissingFilesUnderPrefix('100%') must be 1", 1L, service.store.countNonMissingFilesUnderPrefix("100%"))

            // 6. 目录树与分类统计数字必须与筛选结果严格一致
            val folderTree = service.store.listFolderTree().associateBy { it.path }
            assertEquals(1L, folderTree["A_B"]?.bookCount)
            assertEquals(1L, folderTree["A1B"]?.bookCount)
            assertEquals(1L, folderTree["100%"]?.bookCount)
            assertEquals(1L, folderTree["1000"]?.bookCount)

            val catTree = service.store.listCategories().associateBy { it.path }
            assertEquals(1L, catTree["A_B"]?.bookCount)
            assertEquals(1L, catTree["100%"]?.bookCount)

            // 7. keyword = "100%" 按字面匹配（绝不因为未转义 % 而匹配到 1000夜）
            val kwPct = service.store.queryBooks(keyword = "100%", searchField = "title")
            assertEquals("keyword='100%' must match literal 100% only", 1L, kwPct.total)
            assertEquals("100%纯爱", kwPct.items.single().title)
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `batch3-4 progress reports explicit waiting_stable state and advances libraryRevision on ingestion and parse`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("waiting-stable-progress")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var now = 1_760_000_000_000L
            service.clock = { now }
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 60))

            val f = booksDir.resolve("等待稳定新书.txt")
            Files.writeString(f, "第一章 新书\n正在等待文件稳定。\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(f, FileTime.fromMillis(now))

            val rev0 = service.getCurrentProgress().libraryRevision
            service.runScanNow("incremental", checkStability = true)

            val waitingProgress = service.getCurrentProgress()
            assertEquals("Progress must explicitly report waiting_stable when pending upload files exist", "waiting_stable", waitingProgress.state)
            assertEquals(1, waitingProgress.pendingUploadFiles)

            // 跨过稳定等待时间后巡检入库 -> libraryRevision 必须递增且不再 waiting_stable
            now += 65_000L
            val ingested = service.processStabilityWatchQueueOnce()
            assertEquals(1, ingested)
            val afterIngest = service.getCurrentProgress()
            assertEquals(0, afterIngest.pendingUploadFiles)
            assertNotEquals("waiting_stable", afterIngest.state)
            assertTrue("libraryRevision must advance after stability ingestion ($rev0 -> ${afterIngest.libraryRevision})", afterIngest.libraryRevision > rev0)

            // 解析完成后 libraryRevision 再次递增
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)
            val afterParse = service.getCurrentProgress()
            assertTrue("libraryRevision must advance after parse commit (${afterIngest.libraryRevision} -> ${afterParse.libraryRevision})", afterParse.libraryRevision > afterIngest.libraryRevision)
        } finally {
            service.stop()
            db.close()
        }
    }
}
