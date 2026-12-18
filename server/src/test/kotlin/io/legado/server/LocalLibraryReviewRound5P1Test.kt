package io.legado.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 第四轮复审（600fd55）第一批 P1 回归测试（TDD 先红后绿）：
 * - P1-2：清空阅读记录后按 bookId 持久记录重置水位，阻止旧手机同步文件与离线设备旧进度回流，
 *         不按书名删除同步文件，支持重启与清空后主动读到新位置；
 * - P1-3：后台稳定巡检与阅读入口共用同一套候选版本提交流程：
 *         保留已提交元数据/目录/缓存直至新版校验通过原子切换；禁止用旧偏移读新文件；
 *         覆盖后台巡检先接管、损坏 EPUB、取消、重启、超限、再次覆写及读者并发限额。
 */
class LocalLibraryReviewRound5P1Test {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun buildValidEpub(title: String, author: String, chapterCount: Int, prefix: String = "正文"): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("mimetype"))
            zos.write("application/epub+zip".toByteArray(StandardCharsets.US_ASCII))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>""".trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            zos.closeEntry()

            val manifestItems = (1..chapterCount).joinToString("\n") { i ->
                """<item id="ch$i" href="ch$i.xhtml" media-type="application/xhtml+xml"/>"""
            }
            val spineItems = (1..chapterCount).joinToString("\n") { i ->
                """<itemref idref="ch$i"/>"""
            }
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title>
                    <dc:creator>$author</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    $manifestItems
                  </manifest>
                  <spine toc="ncx">
                    $spineItems
                  </spine>
                </package>""".trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            zos.closeEntry()

            val navPoints = (1..chapterCount).joinToString("\n") { i ->
                """<navPoint id="np-$i" playOrder="$i"><navLabel><text>第${i}章 章节$i</text></navLabel><content src="ch$i.xhtml"/></navPoint>"""
            }
            zos.putNextEntry(ZipEntry("OEBPS/toc.ncx"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>$navPoints</navMap>
                </ncx>""".trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            zos.closeEntry()

            for (i in 1..chapterCount) {
                zos.putNextEntry(ZipEntry("OEBPS/ch$i.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>第${i}章 章节$i</title></head>
                    <body><h1>第${i}章 章节$i</h1><p>${prefix}第${i}章详细内容，足够长以便正常读取和校验。</p></body></html>""".trimIndent()
                        .toByteArray(StandardCharsets.UTF_8),
                )
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun buildTxtNovel(chapterCount: Int, tag: String): String {
        val sb = StringBuilder()
        for (i in 1..chapterCount) {
            sb.append("第").append(i).append("章 ").append(tag).append("测试章节").append("\n")
            sb.append("这是").append(tag).append("版本的第").append(i).append("章正文内容，包含足够的文字用于字节偏移校验与读取测试。\n\n")
        }
        return sb.toString()
    }

    private suspend fun loginSession(client: io.ktor.client.HttpClient): Pair<String, String> {
        val loginResp = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.OK, loginResp.status)
        val cookie = loginResp.headers.getAll(HttpHeaders.SetCookie)
            ?.firstOrNull { it.startsWith("legado_session=") }
            ?.substringBefore(';')
            ?: error("missing session cookie")
        val csrf = json.parseToJsonElement(loginResp.bodyAsText()).jsonObject["csrfToken"]!!.jsonPrimitive.content
        return cookie to csrf
    }

    private suspend fun waitUntil(timeoutMs: Long = 10_000L, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            delay(40)
        }
        return cond()
    }

    @Test
    fun `p1-2 clearReadingProgress blocks old sync file and stale offline device progress across restart without deleting sync file`() {
        val dir = Files.createTempDirectory("r5-p1-2-progress-reset")
        val booksDir = dir.resolve("books").also { Files.createDirectories(it) }
        val dataDir = dir.resolve("data").also { Files.createDirectories(it) }
        val dbPath = dataDir.resolve("app.sqlite")
        val bookFile = booksDir.resolve("雪中悍刀行_烽火戏诸侯.txt")
        Files.writeString(bookFile, buildTxtNovel(20, "初始"), StandardCharsets.UTF_8)

        var bookId = ""
        var bookUrl = ""
        var chapters: List<Chapter> = emptyList()
        var preResetTimestamp = 0L

        val config = ServerConfig(
            host = "127.0.0.1",
            port = 0,
            databasePath = dbPath.toString(),
            coverCacheDirectory = dataDir.resolve("covers"),
            webDavDirectory = dataDir.resolve("webdav"),
            localBooksDirectory = dataDir.resolve("local_books"),
            booksRootDirectory = booksDir,
            initialAdminPassword = "test-password",
            secureCookies = false,
            coverSelfHealEnabled = false,
        )

        // Phase 1: 启动服务、扫描入库、加书架、读到第 12 章（同步生成 bookProgress 文件），然后清空阅读记录
        testApplication {
            application { legadoApplication(config) }

            val (cookie, csrf) = loginSession(client)
            // 关闭稳定等待以便快速扫描
            val curSettings = client.get("/api/local-library/settings") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            client.put("/api/local-library/settings") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    curSettings
                        .replace(Regex(""""fileStableWaitSeconds"\s*:\s*\d+"""), """"fileStableWaitSeconds":0""")
                        .replace(Regex(""""parseMode"\s*:\s*"[^"]+""""), """"parseMode":"full""""),
                )
            }
            client.post("/api/local-library/scan") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"incremental"}""")
            }
            assertTrue(
                "Book must be parsed after scan",
                waitUntil(10_000L) {
                    val body = runBlocking { client.get("/api/local-library/books") { header(HttpHeaders.Cookie, cookie) }.bodyAsText() }
                    if (body.contains("雪中悍刀行") && body.contains(""""parseStatus":"parsed"""")) {
                        bookId = Regex(""""id"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1) ?: ""
                        bookUrl = "local://lib/$bookId"
                        bookId.isNotBlank()
                    } else false
                },
            )
            val chaptersResp = client.post("/api/books/chapters") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"sourceId":"loc_book","bookUrl":"$bookUrl/toc"}""")
            }
            assertEquals(HttpStatusCode.OK, chaptersResp.status)
            chapters = json.decodeFromString<List<Chapter>>(chaptersResp.bodyAsText())
            assertEquals(20, chapters.size)

            // 加入书架
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/local-library/books/$bookId/shelf") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                }.status,
            )

            // 保存进度到第 12 章 -> 自动镜像写入 bookProgress/雪中悍刀行_烽火戏诸侯.json
            preResetTimestamp = System.currentTimeMillis() - 5_000L
            val saveResp = client.put("/api/reading-progress") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    json.encodeToString(
                        ReadingProgress(
                            sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                            bookUrl = bookUrl,
                            chapterUrl = chapters[12].url,
                            chapterIndex = 12,
                            scrollPosition = 0.65,
                            updatedAt = preResetTimestamp,
                            chapterTitle = chapters[12].title,
                            bookKind = "local",
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, saveResp.status)

            val syncDir = dataDir.resolve("webdav").resolve("legado").resolve("bookProgress")
            val syncFilesBefore = Files.list(syncDir).use { s -> s.filter { it.fileName.toString().endsWith(".json") }.toList() }
            assertTrue("Progress sync JSON file must be created when saving shelf book progress", syncFilesBefore.isNotEmpty())

            // 执行「清空阅读记录」
            val clearResp = client.delete("/api/local-library/books/$bookId/progress") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }
            assertEquals(HttpStatusCode.OK, clearResp.status)

            // 同步文件不能按书名被删除（可能被同名书共用）
            assertTrue("bookProgress sync file must NOT be deleted by book name", Files.exists(syncFilesBefore.first()))

            // 从书库查看应为 unread / 第 0 章
            val bookDetailAfterClear = client.get("/api/local-library/books/$bookId") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()
            assertTrue("Library book must be unread after clear", bookDetailAfterClear.contains(""""readStatus":"unread""""))
            assertTrue("Library book lastChapterIndex must be 0 after clear", bookDetailAfterClear.contains(""""lastChapterIndex":0"""))

            // 从书架开书调用 /api/progress-sync/merge：旧同步文件绝不能把第 12 章写回！
            val mergeResp = client.post("/api/progress-sync/merge") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    json.encodeToString(
                        ProgressMergeRequest(
                            sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                            bookUrl = bookUrl,
                            chapters = chapters,
                            bookKind = "local",
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, mergeResp.status)
            val mergeResult = json.decodeFromString<ProgressMergeResponse>(mergeResp.bodyAsText())
            assertEquals("Old sync file must NOT win after clearReadingProgress", "database", mergeResult.source)
            assertNull("Database progress must remain null after merge", mergeResult.progress)
            assertEquals(
                "GET /api/reading-progress must remain 204 NoContent",
                HttpStatusCode.NoContent,
                client.get("/api/reading-progress?sourceId=loc_book&bookUrl=$bookUrl") {
                    header(HttpHeaders.Cookie, cookie)
                }.status,
            )

            // 旧设备离线重连补传清空前的待上传进度（第 10 章，updatedAt < resetAt）：必须被拒绝/忽略
            val staleUploadResp = client.put("/api/reading-progress") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(
                    json.encodeToString(
                        ReadingProgress(
                            sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                            bookUrl = bookUrl,
                            chapterUrl = chapters[10].url,
                            chapterIndex = 10,
                            scrollPosition = 0.4,
                            updatedAt = preResetTimestamp,
                            chapterTitle = chapters[10].title,
                            bookKind = "local",
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, staleUploadResp.status)
            assertEquals(
                "Stale offline device progress predating clear MUST NOT resurrect DB progress",
                HttpStatusCode.NoContent,
                client.get("/api/reading-progress?sourceId=loc_book&bookUrl=$bookUrl") {
                    header(HttpHeaders.Cookie, cookie)
                }.status,
            )
            val bookDetailAfterStale = client.get("/api/local-library/books/$bookId") {
                header(HttpHeaders.Cookie, cookie)
            }.bodyAsText()
            assertTrue("Library book must remain unread after stale offline flush", bookDetailAfterStale.contains(""""readStatus":"unread""""))
        }

        // Phase 2: 模拟服务重启后再次验证：仍拦截旧同步文件；主动读到第 3 章后正常保存且旧文件不再覆盖回第 12 章
        try {
            testApplication {
                application { legadoApplication(config) }

                val (cookie, csrf) = loginSession(client)

                // 重启后从书架打开 -> 旧同步文件仍不得生效
                val mergeAfterRestart = client.post("/api/progress-sync/merge") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ProgressMergeRequest(
                                sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                                bookUrl = bookUrl,
                                chapters = chapters,
                                bookKind = "local",
                            ),
                        ),
                    )
                }
                val parsedRestart = json.decodeFromString<ProgressMergeResponse>(mergeAfterRestart.bodyAsText())
                assertEquals("database", parsedRestart.source)
                assertNull("Reset marker must persist across restart", parsedRestart.progress)

                // 用户在清空后主动读到第 3 章（新的时间戳 > resetAt）
                val freshTs = System.currentTimeMillis() + 2_000L
                assertEquals(
                    HttpStatusCode.OK,
                    client.put("/api/reading-progress") {
                        header(HttpHeaders.Cookie, cookie)
                        header("X-CSRF-Token", csrf)
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                ReadingProgress(
                                    sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                                    bookUrl = bookUrl,
                                    chapterUrl = chapters[3].url,
                                    chapterIndex = 3,
                                    scrollPosition = 0.25,
                                    updatedAt = freshTs,
                                    chapterTitle = chapters[3].title,
                                    bookKind = "local",
                                ),
                            ),
                        )
                    }.status,
                )
                val savedResp = client.get("/api/reading-progress?sourceId=loc_book&bookUrl=$bookUrl") {
                    header(HttpHeaders.Cookie, cookie)
                }
                assertEquals(HttpStatusCode.OK, savedResp.status)
                val saved = json.decodeFromString<ReadingProgress>(savedResp.bodyAsText())
                assertEquals(3, saved.chapterIndex)

                // 若另一个同名书旧同步文件仍停留在第 12 章且时间为清空前，也不应覆盖第 3 章
                val syncFile = Files.list(dataDir.resolve("webdav").resolve("legado").resolve("bookProgress")).use {
                    it.filter { p -> p.fileName.toString().endsWith(".json") }.findFirst().orElseThrow()
                }
                Files.writeString(
                    syncFile,
                    """{"author":"烽火戏诸侯","durChapterIndex":12,"durChapterPos":0,"durChapterTime":$preResetTimestamp,"durChapterTitle":"${chapters[12].title}","name":"雪中悍刀行"}""",
                )
                val mergeWithOldFileAgain = client.post("/api/progress-sync/merge") {
                    header(HttpHeaders.Cookie, cookie)
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ProgressMergeRequest(
                                sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                                bookUrl = bookUrl,
                                chapters = chapters,
                                bookKind = "local",
                            ),
                        ),
                    )
                }
                val resWithOld = json.decodeFromString<ProgressMergeResponse>(mergeWithOldFileAgain.bodyAsText())
                assertEquals("database", resWithOld.source)
                assertEquals(3, resWithOld.progress?.chapterIndex)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `p1-3a background watcher takeover preserves committed chapters and cache on corrupted EPUB, oversized file, cancel, restart, and re-overwrite`() = runBlocking {
        val dir = Files.createTempDirectory("r5-p1-3-bg-candidate")
        val booksDir = dir.resolve("books").also { Files.createDirectories(it) }
        val dataDir = dir.resolve("data").also { Files.createDirectories(it) }
        val dbPath = dataDir.resolve("app.sqlite")
        val epubFile = booksDir.resolve("候选换版小说.epub")
        val v1Bytes = buildValidEpub("候选换版小说", "作者甲", 15, prefix = "V1版本")
        Files.write(epubFile, v1Bytes)

        val fakeNow = AtomicLong(1_700_000_000_000L)
        val db = Database(dbPath.toString()).apply { initialize("test-password") }
        val runner = RuleRunner(db)
        fun newService() = LocalLibraryService(
            database = db,
            coverCache = CoverCache(dataDir.resolve("covers")),
            booksRootDirectory = booksDir,
            dataDirectory = dataDir,
        ).apply { clock = { fakeNow.get() } }

        var service = newService()
        try {
            service.updateSettings(
                service.getSettings().copy(
                    scanOnStartup = false,
                    autoScanEnabled = false,
                    parseMode = "hybrid",
                    parseConcurrency = 2,
                    fileStableWaitSeconds = 60,
                    maxFileSizeMb = 5,
                    maxRetries = 0,
                ),
            )

            // 1. 初始 V1 解析（15 章）+ EPUB 缓存落地
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.first().id
            service.parseBookInternal(bookId)
            val v1Chapters = service.store.listChapters(bookId)
            assertEquals(15, v1Chapters.size)
            val epubCacheDir = service.cacheManager.resolveValidatedBookCacheDir(bookId)
            assertTrue("V1 EPUB cache must exist", Files.isRegularFile(epubCacheDir.resolve("chapters").resolve("0.txt")))

            // 2. 用损坏 EPUB 覆写原路径，由后台稳定队列先接管
            Files.write(epubFile, "NOT A VALID ZIP/EPUB CORRUPTED BYTES".toByteArray(StandardCharsets.UTF_8))
            Files.setLastModifiedTime(epubFile, java.nio.file.attribute.FileTime.fromMillis(fakeNow.get() + 1_000L))
            service.runScanNow("incremental", checkStability = true)
            assertEquals(1, service.pendingStableFiles.size)

            // 等待满 60s -> 后台巡检先接管（未启动 worker 前检查，索引绝不可被提前清空！）
            fakeNow.addAndGet(65_000L)
            service.processStabilityWatchQueueOnce()
            assertEquals(
                "Background watcher MUST NOT wipe committed 15 chapters before candidate validation succeeds",
                15,
                service.store.listChapters(bookId).size,
            )
            assertTrue(
                "Background watcher MUST NOT delete committed V1 EPUB cache before candidate validation succeeds",
                Files.isRegularFile(epubCacheDir.resolve("chapters").resolve("0.txt")),
            )

            // 启动 worker 尝试解析损坏 EPUB -> 解析失败后，已提交的 V1 15 章与缓存仍必须完整保留！
            service.start()
            assertTrue(
                waitUntil(8_000L) {
                    val pending = service.store.countParseTasksByStatus()
                    pending.first == 0 && pending.second == 0
                },
            )
            assertEquals(
                "Committed 15 chapters must survive failed corrupted EPUB replacement",
                15,
                service.store.listChapters(bookId).size,
            )
            assertEquals(15, service.store.getBook(bookId)!!.chapterCount)
            assertTrue(
                "Committed V1 EPUB cache must survive failed corrupted EPUB replacement",
                Files.isRegularFile(epubCacheDir.resolve("chapters").resolve("0.txt")),
            )
            // 磁盘原文件已被损坏覆写时，阅读入口不得用旧偏移直接返回错误正文
            val readCorrupted = runCatching {
                service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner)
            }
            assertTrue("Reading while file is overwritten by corrupted EPUB must fail instead of misreading", readCorrupted.isFailure)

            // 3. 超限文件覆写（> 5MB）：后台巡检接管后也不得清空已提交 15 章与缓存
            service.stop()
            val oversizedPath = epubFile
            Files.newByteChannel(
                oversizedPath,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
            ).use { ch ->
                ch.position(6L * 1024L * 1024L)
                ch.write(java.nio.ByteBuffer.wrap(byteArrayOf(1)))
            }
            Files.setLastModifiedTime(oversizedPath, java.nio.file.attribute.FileTime.fromMillis(fakeNow.get() + 2_000L))
            service = newService()
            service.runScanNow("incremental", checkStability = true)
            fakeNow.addAndGet(65_000L)
            service.processStabilityWatchQueueOnce()
            assertEquals("Oversized overwrite must NOT wipe committed 15 chapters", 15, service.store.listChapters(bookId).size)
            assertTrue("Oversized overwrite must NOT delete committed V1 EPUB cache", Files.isRegularFile(epubCacheDir.resolve("chapters").resolve("0.txt")))

            // 4. 覆写为有效 V2（20 章），但在解析中段取消 -> V1 15 章与缓存完整保留
            val v2Bytes = buildValidEpub("候选换版小说", "作者甲", 20, prefix = "V2版本")
            Files.write(epubFile, v2Bytes)
            Files.setLastModifiedTime(epubFile, java.nio.file.attribute.FileTime.fromMillis(fakeNow.get() + 3_000L))
            service.runScanNow("incremental", checkStability = true)
            fakeNow.addAndGet(65_000L)
            service.processStabilityWatchQueueOnce()

            val hitMidpointCancel = AtomicBoolean(false)
            service.parseMidpointHook = {
                if (hitMidpointCancel.compareAndSet(false, true)) {
                    service.cancelTasks()
                }
            }
            service.start()
            assertTrue(waitUntil(8_000L) { hitMidpointCancel.get() })
            delay(200)
            assertEquals("Canceled candidate parse must keep V1 15 chapters intact", 15, service.store.listChapters(bookId).size)
            assertTrue("Canceled candidate parse must keep V1 EPUB cache intact", Files.isRegularFile(epubCacheDir.resolve("chapters").resolve("0.txt")))

            // 5. 模拟等待/排队中服务重启，随后后台 worker 接管，并在解析 V2 中段被再次覆写为 V3（22 章）
            service.stop()
            service = newService()
            service.runScanNow("incremental", checkStability = true)
            fakeNow.addAndGet(65_000L)
            service.processStabilityWatchQueueOnce()

            // 重启前任务已入队但未执行 -> 停止并新建服务实例验证重启恢复
            service.stop()
            service = newService()
            assertEquals("Committed V1 chapters must still exist across restart before V2 commits", 15, service.store.listChapters(bookId).size)

            val v3Bytes = buildValidEpub("候选换版小说", "作者甲", 22, prefix = "V3最终版本")
            val reOverwritten = AtomicBoolean(false)
            service.parseMidpointHook = {
                if (reOverwritten.compareAndSet(false, true)) {
                    // 解析 V2 中段文件被再次覆写为 V3
                    Files.write(epubFile, v3Bytes)
                    Files.setLastModifiedTime(epubFile, java.nio.file.attribute.FileTime.fromMillis(fakeNow.get() + 5_000L))
                }
            }
            service.start()
            assertTrue("Mid-parse re-overwrite must trigger", waitUntil(8_000L) { reOverwritten.get() })
            // 放行时间推进以完成 V3 稳定校验并提交
            fakeNow.addAndGet(65_000L)
            service.processStabilityWatchQueueOnce()
            assertTrue(
                "V3 candidate must commit atomically with 22 chapters",
                waitUntil(10_000L) {
                    service.store.listChapters(bookId).size == 22 && service.store.getBook(bookId)?.parseStatus == "parsed"
                },
            )
            val contentV3 = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner)
            assertTrue("Reader must read V3 content after atomic switch", contentV3.content.contains("V3最终版本"))
        } finally {
            service.stop()
            db.close()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `p1-3b reader-triggered candidate replacement must respect global parseConcurrency limit`() = runBlocking {
        val dir = Files.createTempDirectory("r5-p1-3-reader-concurrency")
        val booksDir = dir.resolve("books").also { Files.createDirectories(it) }
        val dataDir = dir.resolve("data").also { Files.createDirectories(it) }
        val dbPath = dataDir.resolve("app.sqlite")
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val db = Database(dbPath.toString()).apply { initialize("test-password") }
        val service = LocalLibraryService(
            database = db,
            coverCache = CoverCache(dataDir.resolve("covers")),
            booksRootDirectory = booksDir,
            dataDirectory = dataDir,
        ).apply { clock = { fakeNow.get() } }
        try {
            service.updateSettings(
                service.getSettings().copy(
                    scanOnStartup = false,
                    autoScanEnabled = false,
                    parseMode = "on_demand",
                    parseConcurrency = 1, // 全局并发严格限制为 1
                    fileStableWaitSeconds = 0,
                ),
            )
            val files = (1..3).map { i ->
                val f = booksDir.resolve("并发换版$i.txt")
                Files.writeString(f, buildTxtNovel(5, "V1-$i"), StandardCharsets.UTF_8)
                f
            }
            service.runScanNow("incremental", checkStability = false)
            val books = service.store.queryBooks().items
            assertEquals(3, books.size)
            for (b in books) {
                service.parseBookInternal(b.id)
            }

            // 同时覆写 3 本书为 V2
            for ((idx, f) in files.withIndex()) {
                Files.writeString(f, buildTxtNovel(8, "V2-${idx + 1}"), StandardCharsets.UTF_8)
                Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(fakeNow.get() + 2_000L))
            }

            service.maxObservedParseConcurrency.set(0)
            service.parseMidpointHook = { delay(180) }

            // 3 个读者并发打开 3 本换版书，必须经过全局并发限额（maxObservedParseConcurrency <= 1）
            val results = books.map { b ->
                async { service.getBookChaptersForReader(b.id) }
            }.awaitAll()

            results.forEach { chs -> assertEquals(8, chs.size) }
            assertEquals(
                "Reader-triggered candidate replacements must obey global parseConcurrency=1 limit",
                1,
                service.maxObservedParseConcurrency.get(),
            )
        } finally {
            service.stop()
            db.close()
            dir.toFile().deleteRecursively()
        }
    }
}
