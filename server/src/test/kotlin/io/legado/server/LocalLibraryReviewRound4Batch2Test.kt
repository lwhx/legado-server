package io.legado.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 复审清单 4e5bb86 第二批回归测试（让手动操作和阅读结果一致）：
 * 5. 按需模式下的全部手动任务均可独立执行，且不误用低磁盘阅读例外，混合模式扫描结束后自动恢复
 * 6. 书架「重新解析本地文件」按 URL 分流新书库（返回 queued + taskId）并保持旧版上传书可用
 * 7. 章节目录与正文响应携带 contentVersion 与 tocRevision（换版/改分章规则时均变更）
 * 8. 低磁盘首次打开从未建索引的 EPUB 不整书落盘；完整性检测区分 unparsed / uncheckable / partial；阅读入口复用挂载保护
 */
class LocalLibraryReviewRound4Batch2Test {

    private fun newEnv(name: String): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("legado-r4-b2-$name-")
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)
        return Triple(root, dataDir, booksDir)
    }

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
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>$title</dc:title><dc:creator>作者</dc:creator></metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    $manifestItems
                    <item id="img0" href="images/pic.png" media-type="image/png"/>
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
                val imgTag = if (i == 0) """<img src="images/pic.png"/>""" else ""
                add(
                    "OEBPS/ch$i.xhtml",
                    """<html><body><h1>$chTitle</h1><p>$body</p>$imgTag</body></html>""".toByteArray(StandardCharsets.UTF_8)
                )
            }
            val png = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
            )
            add("OEBPS/images/pic.png", png)
        }
        return baos.toByteArray()
    }

    private suspend fun waitUntil(timeoutMs: Long = 5000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            delay(50)
        }
        return predicate()
    }

    // ==================== 5. 按需模式下的全部手动任务可执行且不误用低磁盘例外 ====================

    @Test
    fun `batch2-5 on_demand mode executes all manual actions while keeping auto-scanned books pending and respecting low disk`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("ondemand-manual")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var usableBytes = 50L * 1024L * 1024L * 1024L
            service.cacheManager.dataDiskUsableBytesOverride = { usableBytes }

            val names = listOf("自动书A", "批量重析B", "批量重识编码C", "重试失败D", "补全待析E", "全库重建F")
            names.forEach { n ->
                Files.writeString(booksDir.resolve("$n.txt"), "第一章 开篇\n这是 $n 的正文内容。\n", StandardCharsets.UTF_8)
            }

            service.updateSettings(
                service.getSettings().copy(
                    parseMode = "on_demand",
                    scanOnStartup = false,
                    autoScanEnabled = false,
                    fileStableWaitSeconds = 0,
                    minFreeDiskGb = 10.0,
                )
            )
            service.runScanNow("incremental", checkStability = false)
            service.start()
            delay(350)

            val booksByTitle = service.store.queryBooks(pageSize = 50).items.associateBy { it.title }
            assertEquals(6, booksByTitle.size)
            // 按需模式下后台不应自行解析扫描入库的书籍
            names.forEach { n ->
                assertEquals("Auto-scanned book $n must stay pending in on_demand mode", "pending", booksByTitle[n]!!.parseStatus)
            }

            // 1. 批量重析 (priority 70)
            val bId = booksByTitle["批量重析B"]!!.id
            service.executeBatch(LocalLibraryBatchRequest(bookIds = listOf(bId), action = "reparse"))
            assertTrue("Batch reparse must execute in on_demand mode", waitUntil { service.store.getBook(bId)?.parseStatus == "parsed" })

            // 2. 批量重新识别编码 (priority 75)
            val cId = booksByTitle["批量重识编码C"]!!.id
            service.executeBatch(LocalLibraryBatchRequest(bookIds = listOf(cId), action = "redetect_encoding"))
            assertTrue("Batch redetect_encoding must execute in on_demand mode", waitUntil { service.store.getBook(cId)?.parseStatus == "parsed" })

            // 3. 重试失败 (priority 60)
            val dId = booksByTitle["重试失败D"]!!.id
            service.store.updateBookParseStatus(dId, "failed", "simulated failure")
            service.retryFailedTasks()
            assertTrue("Retry failed must execute in on_demand mode", waitUntil { service.store.getBook(dId)?.parseStatus == "parsed" })

            // 自动书 A 此时仍未被后台自动解析
            assertEquals("Unrequested book A should still be pending", "pending", service.store.getBook(booksByTitle["自动书A"]!!.id)?.parseStatus)

            // 4. 补全未解析任务 (priority 55)
            val eId = booksByTitle["补全待析E"]!!.id
            service.resumePendingParseTasks()
            assertTrue("Resume pending tasks must execute in on_demand mode", waitUntil { service.store.getBook(eId)?.parseStatus == "parsed" })

            // 5. 低磁盘时手动批量重析绝不能误用阅读时的低磁盘例外
            usableBytes = 2L * 1024L * 1024L * 1024L
            val fId = booksByTitle["全库重建F"]!!.id
            service.store.updateBookParseStatus(fId, "pending", null)
            service.executeBatch(LocalLibraryBatchRequest(bookIds = listOf(fId), action = "reparse"))
            delay(350)
            assertEquals("Manual reparse must NOT run while disk space is low", "pending", service.store.getBook(fId)?.parseStatus)

            // 磁盘恢复后重建全部章节索引 (priority 55) 可正常执行
            usableBytes = 50L * 1024L * 1024L * 1024L
            service.rebuildAllChapterIndexes()
            assertTrue("Rebuild all chapter indexes must execute in on_demand mode after disk recovers", waitUntil { service.store.getBook(fId)?.parseStatus == "parsed" })
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== 6. 书架重新解析识别新书库并保留旧版上传书可用 ====================

    @Test
    fun `batch2-6 bookshelf reparse-local routes local library books to LocalLibraryService and keeps legacy uploads working`() = testApplication {
        val (_, dataDir, booksDir) = newEnv("shelf-reparse")
        val libNovel = booksDir.resolve("书架重析新书.txt")
        Files.writeString(libNovel, "第一章 初章\n独立本地书库正文。\n第二章 次章\n独立本地书库第二章。\n", StandardCharsets.UTF_8)

        val legacyDir = dataDir.resolve("local_books")
        Files.createDirectories(legacyDir)

        val config = ServerConfig(
            host = "127.0.0.1",
            port = 0,
            databasePath = dataDir.resolve("legado.sqlite").toString(),
            coverCacheDirectory = dataDir.resolve("covers"),
            webDavDirectory = dataDir.resolve("webdav"),
            localBooksDirectory = legacyDir,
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

        // 扫描并把新书库书籍加入书架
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
            if (body.contains("书架重析新书") && body.contains(""""parseStatus":"parsed"""")) {
                libBookId = Regex(""""id"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
                return@repeat
            }
            Thread.sleep(100)
        }
        assertNotNull(libBookId)
        val id = libBookId!!
        val libBookUrl = "local://lib/$id"
        assertEquals(HttpStatusCode.OK, client.post("/api/local-library/books/$id/shelf") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
        }.status)

        // 同时准备一本旧版上传本地书（local://<legacyId>）
        val legacyId = "legacybook01"
        val legacyBookUrl = "local://$legacyId"
        Files.writeString(legacyDir.resolve("$legacyId.txt"), "第一章 旧版章\n旧版上传本地书正文。\n", StandardCharsets.UTF_8)
        assertEquals(HttpStatusCode.OK, client.post("/api/bookshelf") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"loc_book","bookUrl":"$legacyBookUrl","name":"旧版上传书","tocUrl":"$legacyBookUrl/toc","bookKind":"local"}""")
        }.status)

        // 1. 从书架重析新书库书籍：必须识别 local://lib/<id> 并路由到书库重析服务（绝不能去 local_books 找 lib.* 报 skipped！）
        val libReparseResp = client.post("/api/bookshelf/reparse-local") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"loc_book","bookUrl":"$libBookUrl"}""")
        }
        assertEquals(HttpStatusCode.OK, libReparseResp.status)
        val libReparseBody = libReparseResp.bodyAsText()
        assertTrue("Expected queued status for local library book, got: $libReparseBody", libReparseBody.contains(""""status":"queued""""))
        assertFalse("Must NOT skip looking for lib.* in local_books: $libReparseBody", libReparseBody.contains("local_books"))

        // 确认在本地书库任务队列中针对同一个 bookId 创建了 reparse_book 任务
        val tasksBody = client.get("/api/local-library/tasks?limit=20") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
        assertTrue("Reparse task must target the exact same library bookId=$id, got: $tasksBody", tasksBody.contains(id))

        // 2. 旧版上传书重析保持可用（同步返回 reparsed）
        val legacyReparseResp = client.post("/api/bookshelf/reparse-local") {
            header(HttpHeaders.Cookie, cookie); header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"loc_book","bookUrl":"$legacyBookUrl"}""")
        }
        assertEquals(HttpStatusCode.OK, legacyReparseResp.status)
        val legacyReparseBody = legacyReparseResp.bodyAsText()
        assertTrue("Legacy uploaded book must still reparse synchronously, got: $legacyReparseBody", legacyReparseBody.contains(""""status":"reparsed""""))
    }

    // ==================== 7. 章节目录与正文响应携带 contentVersion 与 tocRevision ====================

    @Test
    fun `batch2-7 chapters and content responses include contentVersion and tocRevision that change on file replace and TOC regex change`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("chapter-version")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val novel = booksDir.resolve("版本化正文.txt")
            Files.writeString(
                novel,
                "第一章 起始\n第一版正文。\n=== 第二节 ===\n第一版第二节。\n第二章 尾声\n第一版尾声。\n",
                StandardCharsets.UTF_8,
            )
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id

            // v1
            val v1Chapters = service.getBookChaptersForReader(bookId)
            assertTrue(v1Chapters.isNotEmpty())
            val v1Ver = v1Chapters[0].contentVersion
            val v1Rev = v1Chapters[0].tocRevision
            assertNotNull("Chapter must include contentVersion", v1Ver)
            assertFalse("Chapter must include non-blank tocRevision", v1Rev.isNullOrBlank())
            val v1Content = service.readChapterContentForReader(bookId, v1Chapters[0].url, runner)
            assertEquals(v1Ver, v1Content.contentVersion)
            assertEquals(v1Rev, v1Content.tocRevision)

            // 1. 更换分章规则重新解析：书籍 ID 不变，contentVersion/tocRevision 必须改变
            service.requestReparseBook(bookId, LocalLibraryReparseRequest(customTocRegex = """^===\s*.+\s*===$""", priority = 95))
            service.parseBookInternal(bookId)
            val regexChapters = service.getBookChaptersForReader(bookId)
            val regexVer = regexChapters[0].contentVersion
            val regexRev = regexChapters[0].tocRevision
            assertNotNull(regexVer)
            assertNotEquals("tocRevision must change after customTocRegex reparse", v1Rev, regexRev)
            val regexContent = service.readChapterContentForReader(bookId, regexChapters[0].url, runner)
            assertEquals(regexVer, regexContent.contentVersion)
            assertEquals(regexRev, regexContent.tocRevision)

            // 2. 替换同路径文件：书籍 ID 不变，contentVersion 递增、tocRevision 变化
            Thread.sleep(20)
            Files.writeString(
                novel,
                "=== 全新第一卷 ===\n第二版全新正文内容，字数明显不同于上一版。\n=== 全新第二卷 ===\n第二版第二卷正文。\n",
                StandardCharsets.UTF_8,
            )
            val v2Chapters = service.getBookChaptersForReader(bookId)
            assertTrue("Book URL / ID must remain stable", v2Chapters[0].url.startsWith("local://lib/$bookId/chapter/"))
            val v2Ver = v2Chapters[0].contentVersion
            val v2Rev = v2Chapters[0].tocRevision
            assertNotNull(v2Ver)
            assertTrue("contentVersion must increase after file replacement ($regexVer -> $v2Ver)", v2Ver!! > regexVer!!)
            assertNotEquals("tocRevision must change after file replacement", regexRev, v2Rev)
            val v2Content = service.readChapterContentForReader(bookId, v2Chapters[0].url, runner)
            assertEquals(v2Ver, v2Content.contentVersion)
            assertEquals(v2Rev, v2Content.tocRevision)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== 8a. 低磁盘首次打开从未建索引的 EPUB 不整书落盘 ====================

    @Test
    fun `batch2-8a low disk first-open of never-indexed EPUB reads without dumping full EPUB cache to disk`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("low-disk-unindexed-epub")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val epubFile = booksDir.resolve("未索引低盘EPUB.epub")
            Files.write(
                epubFile,
                buildEpub(
                    "未索引低盘EPUB",
                    listOf(
                        "第一章 序幕" to "低磁盘环境下从未建索引的EPUB第一章正文。",
                        "第二章 终章" to "低磁盘环境下从未建索引的EPUB第二章正文。",
                    ),
                ),
            )
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", minFreeDiskGb = 10.0, fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            assertEquals("Book must start unindexed (pending)", "pending", service.store.getBook(bookId)!!.parseStatus)
            assertEquals(0, service.store.listChapters(bookId).size)

            // 模拟低磁盘空间（2GB < 10GB）
            service.cacheManager.dataDiskUsableBytesOverride = { 2L * 1024L * 1024L * 1024L }
            assertTrue(service.isLowDiskSpace())

            // 首次打开从未建过索引的 EPUB（目录 + 正文）
            val chapters = service.getBookChaptersForReader(bookId)
            assertEquals("Should still extract TOC metadata cleanly", 2, chapters.size)
            val ch0 = service.readChapterContentForReader(bookId, chapters[0].url, runner)
            assertTrue("Should read chapter on demand in memory", ch0.content.contains("第一章正文"))

            // 关键断言：低空间下绝不能把整本 EPUB 章节和图片落盘到 epubCacheRoot/<bookId>！
            val bookCacheDir = service.epubCacheRoot.resolve(bookId)
            assertFalse("Low disk first-open of unindexed EPUB must NOT dump full EPUB cache dir to disk", Files.exists(bookCacheDir))
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== 8b. 完整性检测区分未解析/无法抽检/部分检查 ====================

    @Test
    fun `batch2-8b integrity checker distinguishes unparsed, uncheckable, partial, and empty chapters`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("integrity-states")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))

            // 用例 1：空目录 / 未解析书籍 -> 不得报 healthy=true
            val txt1 = booksDir.resolve("空目录未解析.txt")
            Files.writeString(txt1, "第一章 存在内容\n正常文字。\n", StandardCharsets.UTF_8)
            service.runScanNow("incremental", checkStability = false)
            val unparsedBookId = service.store.queryBooks(keyword = "空目录未解析").items.single().id
            val unparsedReport = service.checkBookIntegrity(unparsedBookId)!!
            assertFalse("Unparsed / 0-chapter book must NOT be healthy", unparsedReport.healthy)
            assertEquals("unparsed", unparsedReport.status)

            // 用例 2：缺原件（已解析 TXT 但磁盘原件缺失，同时保留另一个文件避免空挂载点保护误触发）
            val txt2 = booksDir.resolve("缺原件测试.txt")
            Files.writeString(txt2, "第一章 起点\n原文很正常。\n第二章 延续\n原文很正常。\n", StandardCharsets.UTF_8)
            service.runScanNow("incremental", checkStability = false)
            val missingSrcId = service.store.queryBooks(keyword = "缺原件测试").items.single().id
            service.parseBookInternal(missingSrcId)
            Files.delete(txt2)
            val missingSrcReport = service.checkBookIntegrity(missingSrcId)!!
            assertFalse("Missing original file must NOT be healthy", missingSrcReport.healthy)
            assertEquals("uncheckable", missingSrcReport.status)
            assertEquals("Unreadable sample must NOT be misclassified as empty chapter", 0, missingSrcReport.emptyChapterCount)
            assertTrue(missingSrcReport.unreadableSampleChapters > 0)

            // 用例 3：缓存已清理的 EPUB（全清 -> uncheckable；部分清 -> partial）
            val epubFile = booksDir.resolve("缓存清理EPUB.epub")
            Files.write(
                epubFile,
                buildEpub(
                    "缓存清理EPUB",
                    listOf(
                        "第一章 甲" to "第一章正文内容",
                        "第二章 乙" to "第二章正文内容",
                        "第三章 丙" to "第三章正文内容",
                    ),
                ),
            )
            service.runScanNow("incremental", checkStability = false)
            val epubId = service.store.queryBooks(keyword = "缓存清理EPUB").items.single().id
            service.parseBookInternal(epubId)

            // 3a. 全部清理缓存 -> uncheckable
            service.cleanupCache(LocalLibraryCacheCleanupRequest(mode = "book", bookId = epubId))
            val clearedCacheReport = service.checkBookIntegrity(epubId)!!
            assertFalse("Cleared EPUB cache must NOT be healthy", clearedCacheReport.healthy)
            assertEquals("uncheckable", clearedCacheReport.status)
            assertEquals(0, clearedCacheReport.emptyChapterCount)

            // 3b. 重新解析后只删其中 1 章缓存 -> partial
            service.parseBookInternal(epubId)
            Files.delete(service.epubCacheRoot.resolve(epubId).resolve("chapters/1.txt"))
            val partialReport = service.checkBookIntegrity(epubId)!!
            assertFalse("Partially readable EPUB cache must NOT be healthy", partialReport.healthy)
            assertEquals("partial", partialReport.status)
            assertEquals(2, partialReport.checkedSampleChapters)
            assertEquals(1, partialReport.unreadableSampleChapters)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== 8c. 阅读入口复用挂载保护，临时断挂不标 missing，恢复挂载继续阅读 ====================

    @Test
    fun `batch2-8c reader open preserves index during temporary mount loss and resumes after mount recovers`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("mount-loss-reader")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val novel = booksDir.resolve("挂载保护测试.txt")
            val originalText = "第一章 挂载恢复\n这是存储在挂载卷上的小说正文。\n"
            Files.writeString(novel, originalText, StandardCharsets.UTF_8)

            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", fileStableWaitSeconds = 0))
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)
            assertEquals("parsed", service.store.getBook(bookId)!!.parseStatus)

            // 模拟挂载卷暂时掉线（整个挂载目录变为空目录，等效于 NFS/Docker bind mount 断开）
            Files.delete(novel)
            val err = runCatching {
                service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner)
            }.exceptionOrNull()
            assertTrue("Expected MountUnavailableException when mount dir is empty, got: $err", err is LocalLibraryService.MountUnavailableException)

            // 关键断言：索引与文件状态必须保持 parsed / active，绝不能被标成 missing！
            assertEquals("Book must NOT be marked missing during mount loss", "parsed", service.store.getBook(bookId)!!.parseStatus)
            assertTrue("File record must remain active during mount loss", service.store.listFilesForBook(bookId).all { it.status == "active" })

            // 模拟挂载恢复：无需重新扫描即可直接继续阅读！
            Files.writeString(novel, originalText, StandardCharsets.UTF_8)
            val content = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner).content
            assertTrue("Should seamlessly read after mount recovers", content.contains("挂载卷上的小说正文"))
        } finally {
            service.stop()
            db.close()
        }
    }
}
