package io.legado.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * 复审清单 4e5bb86 第一批回归测试（保护已有数据、保证导入结果可信）：
 * 1. 统一移出书架行为（单本 / 本地书库批量 / 普通书架批量 / 混选）与全引用封面回收
 * 2. 稳定等待阶段：连续点文件名（完结..txt）、0 字节超时与恢复、超限文件失败误报、取消任务同步丢弃待稳定批次
 * 3. 覆盖上传中途阅读保护（防止提前清空旧索引与接收半本内容）
 * 4. 全量重建保留手动编码、显式自动识别解除覆盖、解析中改编码/正则不被旧任务覆盖
 */
class LocalLibraryReviewRound4Batch1Test {

    private fun newEnv(name: String): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("legado-r4-b1-$name-")
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)
        return Triple(root, dataDir, booksDir)
    }

    private suspend fun loginAsAdmin(client: io.ktor.client.HttpClient): Pair<String, String> {
        val loginResp = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"password":"admin123456789"}""")
        }
        assertEquals(HttpStatusCode.OK, loginResp.status)
        val cookie = loginResp.headers.getAll(HttpHeaders.SetCookie)?.firstOrNull()?.substringBefore(';') ?: ""
        val csrf = Regex(""""csrfToken"\s*:\s*"([^"]+)"""").find(loginResp.bodyAsText())?.groupValues?.get(1) ?: ""
        return cookie to csrf
    }

    // ==================== 1. 统一移出书架行为与封面全引用回收 ====================

    @Test
    fun `batch1-1 shelf batch delete preserves local library reading progress, favorite, cover and original file`() = testApplication {
        val (_, dataDir, booksDir) = newEnv("shelf-remove-unify")
        val novelFile = booksDir.resolve("长篇测试.txt")
        val sb = StringBuilder()
        for (i in 1..20) {
            sb.append("第${i}章 章节标题$i\n这是第 $i 章的正文内容，用于验证移出书架后的精确进度保留。\n")
        }
        Files.writeString(novelFile, sb.toString(), StandardCharsets.UTF_8)
        val originalSha = LocalLibraryParser.computeSha256(novelFile)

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

        val (cookie, csrf) = loginAsAdmin(client)

        // 关闭稳定等待以便快速扫描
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
        var coverUrl: String? = null
        repeat(40) {
            val body = client.get("/api/local-library/books") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            if (body.contains("长篇测试") && body.contains(""""parseStatus":"parsed"""")) {
                bookId = Regex(""""id"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
                coverUrl = Regex(""""coverUrl"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
                return@repeat
            }
            Thread.sleep(100)
        }
        assertNotNull("Scanned book should be parsed", bookId)
        assertNotNull("Scanned book should have coverUrl", coverUrl)
        val id = bookId!!
        val bookUrl = "local://lib/$id"

        // 加书架、加收藏、写入精确阅读进度（第 12 章，章内 62%）
        assertEquals(HttpStatusCode.OK, client.post("/api/local-library/books/$id/shelf") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
        }.status)
        assertEquals(HttpStatusCode.OK, client.post("/api/local-library/books/$id/favorite") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json); setBody("""{"favorite":true}""")
        }.status)
        assertEquals(HttpStatusCode.OK, client.put("/api/reading-progress") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"loc_book","bookUrl":"$bookUrl","chapterUrl":"$bookUrl/chapter/12","chapterIndex":12,"scrollPosition":0.62,"updatedAt":1700000000000}""")
        }.status)

        // 再加入一本网络书到书架，以便测试「混选」批量移出
        assertEquals(HttpStatusCode.OK, client.post("/api/bookshelf") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"net-src","bookUrl":"https://example.com/net-book","name":"网络测试书","tocUrl":"https://example.com/net-book/toc"}""")
        }.status)
        assertEquals(HttpStatusCode.OK, client.put("/api/reading-progress") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"net-src","bookUrl":"https://example.com/net-book","chapterUrl":"https://example.com/net-book/ch/3","chapterIndex":3,"scrollPosition":0.5,"updatedAt":1700000000000}""")
        }.status)

        // 入口 A：普通书架批量移出（混选网络书 + 本地书库书籍）
        val batchResp = client.post("/api/bookshelf/batch") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody(
                """{"action":"delete","items":[{"sourceId":"loc_book","bookUrl":"$bookUrl"},{"sourceId":"net-src","bookUrl":"https://example.com/net-book"}]}"""
            )
        }
        assertEquals(HttpStatusCode.OK, batchResp.status)

        // 网络书进度应被清除
        val netProg = client.get("/api/reading-progress?sourceId=net-src&bookUrl=${"https://example.com/net-book".encodeURLParameter()}") {
            header(HttpHeaders.Cookie, cookie)
        }
        assertEquals("Network book reading progress should be cleared on shelf removal", HttpStatusCode.NoContent, netProg.status)

        // 本地书库书籍：必须保留精确进度（第 12 章 62%）、收藏、封面与原文件！
        val libProg = client.get("/api/reading-progress?sourceId=loc_book&bookUrl=${bookUrl.encodeURLParameter()}") {
            header(HttpHeaders.Cookie, cookie)
        }
        assertEquals("Local library book precise reading_progress row must survive shelf batch delete", HttpStatusCode.OK, libProg.status)
        val libProgBody = libProg.bodyAsText()
        assertTrue("Expected chapterIndex 12 in $libProgBody", libProgBody.contains(""""chapterIndex":12"""))
        assertTrue("Expected scrollPosition 0.62 in $libProgBody", libProgBody.contains("0.62"))

        // 无缓存客户端访问封面必须返回 200
        val coverResp = client.get(coverUrl!!) { header(HttpHeaders.Cookie, cookie) }
        assertEquals("Cover referenced by library_books must NOT be purged on shelf batch delete", HttpStatusCode.OK, coverResp.status)

        val detailAfter = client.get("/api/local-library/books/$id") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
        assertTrue("Favorite must remain true", detailAfter.contains(""""isFavorite":true"""))
        assertTrue("inBookshelf must be false", detailAfter.contains(""""inBookshelf":false"""))
        assertEquals("Original file must remain untouched", originalSha, LocalLibraryParser.computeSha256(novelFile))

        // 入口 B：重新加回书架，再用单本移出（DELETE /api/bookshelf）验证同样保留
        assertEquals(HttpStatusCode.OK, client.post("/api/local-library/books/$id/shelf") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
        }.status)
        assertEquals(HttpStatusCode.OK, client.delete("/api/bookshelf?sourceId=loc_book&bookUrl=${bookUrl.encodeURLParameter()}") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
        }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/reading-progress?sourceId=loc_book&bookUrl=${bookUrl.encodeURLParameter()}") {
            header(HttpHeaders.Cookie, cookie)
        }.status)
        assertEquals(HttpStatusCode.OK, client.get(coverUrl) { header(HttpHeaders.Cookie, cookie) }.status)

        // 入口 C：重新加回书架，再用本地书库批量移出（remove_shelf）验证同样保留
        assertEquals(HttpStatusCode.OK, client.post("/api/local-library/books/$id/shelf") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
        }.status)
        assertEquals(HttpStatusCode.OK, client.post("/api/local-library/books/batch") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"bookIds":["$id"],"action":"remove_shelf"}""")
        }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/reading-progress?sourceId=loc_book&bookUrl=${bookUrl.encodeURLParameter()}") {
            header(HttpHeaders.Cookie, cookie)
        }.status)
        assertEquals(HttpStatusCode.OK, client.get(coverUrl) { header(HttpHeaders.Cookie, cookie) }.status)

        // 单独操作「清空阅读记录」：清空精确进度与书库进度，但保留封面、收藏和原文件
        assertEquals(HttpStatusCode.OK, client.delete("/api/local-library/books/$id/progress") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
        }.status)
        assertEquals(HttpStatusCode.NoContent, client.get("/api/reading-progress?sourceId=loc_book&bookUrl=${bookUrl.encodeURLParameter()}") {
            header(HttpHeaders.Cookie, cookie)
        }.status)
        val afterClearProg = client.get("/api/local-library/books/$id") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
        assertTrue(afterClearProg.contains(""""readStatus":"unread""""))
        assertTrue(afterClearProg.contains(""""isFavorite":true"""))
        assertEquals(HttpStatusCode.OK, client.get(coverUrl) { header(HttpHeaders.Cookie, cookie) }.status)
    }

    // ==================== 2. 稳定等待阶段：连续点文件名、0 字节超时、超限误报、取消丢弃 ====================

    @Test
    fun `batch1-2a consecutive dots in filename are accepted while parent traversal segments remain rejected`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("dots-filename")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 1_700_000_000_000L
            service.clock = { fakeNow }
            val subDir = booksDir.resolve("版本..合集")
            Files.createDirectories(subDir)
            val dottedFile = subDir.resolve("完结..txt")
            Files.writeString(dottedFile, "第一章 起点\n合法连续点文件名内容。\n", StandardCharsets.UTF_8)

            // 1. 直接路径校验：合法连续点放行，真正父目录穿越拦截
            assertNotNull("Valid filename with '..' inside name must be accepted", service.resolveSafeBookFile("版本..合集/完结..txt"))
            assertNull("Parent directory traversal must still be rejected", service.resolveSafeBookFile("../escape.txt"))
            assertNull("Nested parent traversal must still be rejected", service.resolveSafeBookFile("版本..合集/../escape.txt"))

            // 2. 经由默认 60s 稳定等待队列完成扫描与入库
            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 60, parseMode = "on_demand"))
            service.runScanNow("incremental", checkStability = true)
            assertEquals("File should enter stability queue", 1, service.pendingStableFiles.size)

            fakeNow += 65_000L
            val ingested = service.processStabilityWatchQueueOnce()
            assertEquals("Dotted filename must be ingested after stability wait", 1, ingested)
            assertEquals(1L, service.store.queryBooks().total)
            assertTrue(service.pendingStableFiles.isEmpty())
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `batch1-2b zero byte file times out instead of resetting forever and can recover when content arrives`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("zero-byte")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 1_700_000_000_000L
            service.clock = { fakeNow }
            val emptyFile = booksDir.resolve("空壳小说.txt")
            Files.write(emptyFile, ByteArray(0))

            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 60, parseMode = "on_demand"))
            service.runScanNow("incremental", checkStability = true)
            assertEquals(1, service.pendingStableFiles.size)

            // 30 秒时仍未超时，但 firstObservedAt 绝不能被重置！
            fakeNow += 30_000L
            val ingestedMid = service.processStabilityWatchQueueOnce()
            assertEquals(0, ingestedMid)
            assertEquals(1, service.pendingStableFiles.size)

            // 65 秒（超过 60s 等待）后：空文件必须超时移出等待队列，并记入失败/空文件状态，不能无限卡死
            fakeNow += 35_000L
            val ingestedAfter = service.processStabilityWatchQueueOnce()
            assertEquals("Timed-out 0-byte file must NOT be counted as ingested", 0, ingestedAfter)
            assertTrue("Timed-out 0-byte file must leave pendingStableFiles", service.pendingStableFiles.isEmpty())

            val failedBook = service.store.queryBooks(parseStatus = "failed").items.firstOrNull { it.relativePath == "空壳小说.txt" }
            assertNotNull("Timed-out 0-byte file should be visible with failed/empty status", failedBook)
            assertTrue("Error should mention empty/0-byte", failedBook!!.parseError.orEmpty().contains("0") || failedBook.parseError.orEmpty().contains("空"))

            // 文件恢复写入真实正文后，可重新扫描并成功解析
            Files.writeString(emptyFile, "第一章 恢复正文\n现在已经有真实小说内容了。\n", StandardCharsets.UTF_8)
            fakeNow += 5_000L
            service.runScanNow("incremental", checkStability = true)
            fakeNow += 65_000L
            val recoveredIngested = service.processStabilityWatchQueueOnce()
            assertEquals(1, recoveredIngested)
            val parsed = service.parseBookInternal(failedBook.id)
            assertEquals("parsed", parsed.parseStatus)
            assertTrue(parsed.chapterCount >= 1)
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `batch1-2c oversized file exiting stability queue is NOT falsely reported as ingested or logged as success`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("oversized-stability")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 1_700_000_000_000L
            service.clock = { fakeNow }
            // 配置上限 1MB，写入 1.5MB 文件（等价于默认 100MiB 上限下的 101MiB 文件）
            val bigFile = booksDir.resolve("超限大部头.txt")
            val payload = ByteArray(1536 * 1024) { 'a'.code.toByte() }
            Files.write(bigFile, payload)

            service.updateSettings(service.getSettings().copy(maxFileSizeMb = 1, fileStableWaitSeconds = 60, parseMode = "on_demand"))
            service.runScanNow("incremental", checkStability = true)
            assertEquals(1, service.pendingStableFiles.size)

            fakeNow += 65_000L
            val ingested = service.processStabilityWatchQueueOnce()
            assertEquals("Oversized file must NOT be counted as ingested", 0, ingested)

            val book = service.store.queryBooks().items.single()
            assertEquals("failed", book.parseStatus)
            val logs = service.store.listLogs(20)
            assertFalse(
                "Must NOT write false-positive auto-ingested success log for oversized file: ${logs.map { it.message }}",
                logs.any { it.level == "info" && it.message.contains("自动入库") && it.message.contains("超限大部头.txt") }
            )
            assertTrue(
                "Must record failure/warning log for oversized file: ${logs.map { it.message }}",
                logs.any { it.level != "info" && it.message.contains("超限大部头.txt") }
            )
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `batch1-2d canceling tasks discards pending stability batch and prevents delayed ingestion while allowing subsequent scan`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("cancel-stability")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 1_700_000_000_000L
            service.clock = { fakeNow }
            val f1 = booksDir.resolve("待稳定书籍1.txt")
            val f2 = booksDir.resolve("待稳定书籍2.txt")
            Files.writeString(f1, "第一章 甲\n内容甲。\n", StandardCharsets.UTF_8)
            Files.writeString(f2, "第一章 乙\n内容乙。\n", StandardCharsets.UTF_8)

            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 60, parseMode = "on_demand", autoScanEnabled = false))
            service.runScanNow("incremental", checkStability = true)
            assertEquals(2, service.pendingStableFiles.size)

            // 等待期间取消任务
            service.cancelTasks()
            assertTrue("Pending stability queue must be discarded on cancel", service.pendingStableFiles.isEmpty())

            // 跨过稳定时间并执行两次巡检：绝不能有任何旧批次书籍入库
            fakeNow += 65_000L
            assertEquals(0, service.processStabilityWatchQueueOnce())
            fakeNow += 20_000L
            assertEquals(0, service.processStabilityWatchQueueOnce())
            assertEquals("Canceled batch must NOT ingest any books", 0L, service.store.queryBooks().total)

            // 用户后续重新主动扫描：新批次必须能正常入库
            service.runScanNow("incremental", checkStability = true)
            assertEquals(2, service.pendingStableFiles.size)
            fakeNow += 65_000L
            assertEquals(2, service.processStabilityWatchQueueOnce())
            assertEquals(2L, service.store.queryBooks().total)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== 3. 覆盖上传中途防止提前重建与接受临时半本 ====================

    @Test
    fun `batch1-3 reader entry rejects unstable overwrite without wiping old index and switches atomically after upload stabilizes`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("overwrite-guard")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            var fakeNow = 1_700_000_000_000L
            service.clock = { fakeNow }
            val bookFile = booksDir.resolve("覆盖测试.txt")
            val v1Text = (1..5).joinToString("\n") { i -> "第${i}章 旧版标题$i\n旧版第${i}章正文内容很长很完整。" }
            Files.writeString(bookFile, v1Text, StandardCharsets.UTF_8)

            // 初始扫描与解析（先跳过等待，随后恢复 60s 默认等待）
            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 0, parseMode = "on_demand"))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)
            service.store.updateReadingProgress(bookId, 2, "第3章 旧版标题3")
            val chaptersBefore = service.store.listChapters(bookId)
            assertEquals(5, chaptersBefore.size)

            // 开启 60s 稳定等待
            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 60, parseMode = "on_demand"))

            // 模拟同名文件分段覆盖写了一半（仅写了第 1 章半截）
            val partialText = "第1章 新版半截\n只写了一部分..."
            Files.writeString(bookFile, partialText, StandardCharsets.UTF_8)
            fakeNow += 5_000L

            // 此时点开目录和正文：必须提示「文件正在更新」，既不接受半本也不清空旧章节索引！
            val tocErr = runCatching { service.getBookChaptersForReader(bookId) }.exceptionOrNull()
            assertNotNull("Opening TOC during unstable overwrite must be rejected", tocErr)
            assertTrue("Error should indicate file is updating, got: ${tocErr?.message}", tocErr!!.message.orEmpty().contains("更新"))

            val contentErr = runCatching {
                service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/2", runner)
            }.exceptionOrNull()
            assertNotNull("Reading chapter during unstable overwrite must be rejected", contentErr)
            assertTrue("Error should indicate file is updating, got: ${contentErr?.message}", contentErr!!.message.orEmpty().contains("更新"))

            // 旧索引不得被提前清空，也不得被替换成 1 章临时半本
            val chaptersDuring = service.store.listChapters(bookId)
            assertEquals("Old chapter index must NOT be wiped or replaced by partial upload", 5, chaptersDuring.size)

            // 模拟上传完成：写入完整新版（8 章），并跨过稳定等待期 60 秒
            val v2Text = (1..8).joinToString("\n") { i -> "第${i}章 新版完整$i\n新版第${i}章完整正文，上传结束。" }
            Files.writeString(bookFile, v2Text, StandardCharsets.UTF_8)
            fakeNow += 5_000L
            // 首次观察到最终大小（仍未满 60s）
            assertNotNull(runCatching { service.getBookChaptersForReader(bookId) }.exceptionOrNull())
            // 跨过 60s 稳定期
            fakeNow += 65_000L
            val v2Chapters = service.getBookChaptersForReader(bookId)
            assertEquals("Final stable upload should have 8 chapters", 8, v2Chapters.size)
            assertTrue(v2Chapters.last().title.contains("新版完整8"))
            val lastContent = service.readChapterContentForReader(bookId, v2Chapters.last().url, runner).content
            assertTrue(lastContent.contains("新版第8章完整正文"))
            // 原有阅读进度记录保留
            assertEquals(2, service.store.getBook(bookId)!!.lastChapterIndex)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== 4. 全量重建保留手动编码 & 显式自动识别 & 并发设置保护 ====================

    @Test
    fun `batch1-4 rebuild preserves manual encoding while explicit redetect and content replacement clear it`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("rebuild-manual-encoding")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val gbkFile = booksDir.resolve("编码保留测试.txt")
            val text = "第一章 初见\n这是一段用来验证全量重建保留手动编码的正文。\n第二章 再逢\n第二章正文。\n"
            Files.write(gbkFile, text.toByteArray(Charset.forName("GB18030")))

            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 0, parseMode = "on_demand"))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id

            // 手动指定 GB18030
            service.store.editBook(bookId, LocalLibraryBookEditRequest(encoding = "GB18030"))
            val beforeRebuild = service.store.getBook(bookId)!!
            assertEquals("GB18030", beforeRebuild.encoding)
            assertTrue("manualEncoding should be true", beforeRebuild.manualEncoding)

            // 1. 同内容哈希触发 mode=rebuild（全量重建）-> 必须保留手动编码与手动标记！
            service.runScanNow("rebuild", checkStability = false)
            val afterRebuildBeforeParse = service.store.getBook(bookId)!!
            assertEquals("Same-content rebuild must preserve manual encoding", "GB18030", afterRebuildBeforeParse.encoding)
            assertTrue("Same-content rebuild must preserve manualEncoding=true", afterRebuildBeforeParse.manualEncoding)

            val afterRebuildParsed = service.parseBookInternal(bookId)
            assertEquals("GB18030", afterRebuildParsed.encoding)
            assertTrue(afterRebuildParsed.manualEncoding)

            // 2. 明确点击自动识别编码 -> 手动覆盖解除
            service.requestReparseBook(bookId, LocalLibraryReparseRequest(redetectEncoding = true))
            val afterRedetect = service.store.getBook(bookId)!!
            assertFalse("Explicit redetectEncoding must clear manualEncoding", afterRedetect.manualEncoding)
            assertEquals("", afterRedetect.encoding)

            // 3. 再次手动设为 Big5，然后真正替换文件内容（哈希变化）-> 自动识别新内容编码
            service.store.editBook(bookId, LocalLibraryBookEditRequest(encoding = "Big5"))
            assertTrue(service.store.getBook(bookId)!!.manualEncoding)
            Files.writeString(gbkFile, "第一章 全新UTF8内容\n文件内容已经真正被替换成新版本了。\n", StandardCharsets.UTF_8)
            service.runScanNow("incremental", checkStability = false)
            // R5-P1-3：候选版本校验通过并原子提交时重置 manualEncoding 并自动识别新编码
            val parsedNew = service.parseBookInternal(bookId)
            assertFalse("True content replacement must reset manualEncoding upon atomic commit", parsedNew.manualEncoding)
            assertEquals("UTF-8", parsedNew.encoding)

            // 4. 解析中用户修改编码或目录正则 -> 旧解析任务必须无法覆盖较新设置
            service.parseMidpointHook = { bid ->
                if (bid == bookId) {
                    service.store.editBook(bid, LocalLibraryBookEditRequest(encoding = "GB18030", customTocRegex = "^自定义章.*"))
                }
            }
            val staleErr = runCatching { service.parseBookInternal(bookId) }.exceptionOrNull()
            service.parseMidpointHook = null
            assertTrue(
                "Stale parse must fail with StaleParseVersionException when encoding/regex changed mid-parse, got: $staleErr",
                staleErr is LocalLibraryService.StaleParseVersionException
            )
            val finalBook = service.store.getBook(bookId)!!
            assertEquals("Newer manual encoding must NOT be overwritten by stale parse", "GB18030", finalBook.encoding)
            assertTrue(finalBook.manualEncoding)
            assertEquals("^自定义章.*", finalBook.customTocRegex)
        } finally {
            service.stop()
            db.close()
        }
    }
}
