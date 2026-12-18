package io.legado.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 本地书库三大拓展能力闭环测试：
 * 1. 书内全文与目录搜索（TXT 流式 / EPUB 缓存与无缓存只读回退 / 未加书架直搜 / 全局书架目录合并）
 * 2. 筛选增强（字数区间 / 大小区间 / 书架状态 / 正序大小）+ 分章正则只读试分章预览（零落库零改盘）
 * 3. 异常清单分类统计 + `missing` 失效记录安全清理（挂载保护 / 磁盘复活跳过 / 仅清索引绝不删原文件）
 */
class LocalLibraryEnhancementsTest {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private fun newEnv(name: String): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("legado-locallib-enh-$name-")
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)
        return Triple(root, dataDir, booksDir)
    }

    private fun buildSampleEpub(
        title: String = "星海远征",
        author: String = "星际旅人",
        ch1Body: String = "飞船穿过星云，雷达捕获了未知脉冲信号。",
        ch2Body: String = "指挥官下令开启曲率引擎，驶向天鹅座悬臂。",
    ): ByteArray {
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
                    .toByteArray(StandardCharsets.UTF_8),
            )
            add(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title>
                    <dc:creator>$author</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>""".trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            add(
                "OEBPS/toc.ncx",
                """<?xml version="1.0" encoding="utf-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/">
                  <navMap>
                    <navPoint id="n1"><navLabel><text>第一章 星云脉冲</text></navLabel><content src="ch1.xhtml"/></navPoint>
                    <navPoint id="n2"><navLabel><text>第二章 曲率跃迁</text></navLabel><content src="ch2.xhtml"/></navPoint>
                  </navMap>
                </ncx>""".trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            add(
                "OEBPS/ch1.xhtml",
                """<html><body><h1>第一章 星云脉冲</h1><p>$ch1Body</p></body></html>""".toByteArray(StandardCharsets.UTF_8),
            )
            add(
                "OEBPS/ch2.xhtml",
                """<html><body><h1>第二章 曲率跃迁</h1><p>$ch2Body</p></body></html>""".toByteArray(StandardCharsets.UTF_8),
            )
        }
        return baos.toByteArray()
    }

    @Test
    fun `in-book full-text and TOC search works for TXT and EPUB local library books via HTTP`() = testApplication {
        val (_, dataDir, booksDir) = newEnv("search")
        val txtFile = booksDir.resolve("玄幻/剑道长歌.txt")
        Files.createDirectories(txtFile.parent)
        Files.writeString(
            txtFile,
            """
            第一章 初入山门
            少年背负铁剑登上青云峰，雾气缭绕间听见钟声回荡。
            第二章 剑气初成
            演武场上银光一闪，青云峰顶落下鹅毛大雪，剑气震碎青石。
            第三章 秘境试炼
            秘境深处古碑林立，记载着失传千年的青云峰剑诀。
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        val epubFile = booksDir.resolve("科幻/星海远征.epub")
        Files.createDirectories(epubFile.parent)
        Files.write(epubFile, buildSampleEpub())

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
        assertEquals(HttpStatusCode.OK, loginResp.status)
        val cookie = loginResp.headers.getAll(HttpHeaders.SetCookie)?.firstOrNull()?.substringBefore(';') ?: ""
        val csrf = Regex(""""csrfToken"\s*:\s*"([^"]+)"""").find(loginResp.bodyAsText())?.groupValues?.get(1) ?: ""

        // 关闭上传稳定等待并扫描
        val settingsJson = client.get("/api/local-library/settings") { header(HttpHeaders.Cookie, cookie) }
            .bodyAsText()
            .replace(Regex(""""fileStableWaitSeconds"\s*:\s*\d+"""), """"fileStableWaitSeconds":0""")
        assertEquals(
            HttpStatusCode.OK,
            client.put("/api/local-library/settings") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody(settingsJson)
            }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/local-library/scan") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"incremental"}""")
            }.status,
        )

        var listResp = LocalLibraryBookListResponse(emptyList(), 0, 1, 48, 1)
        repeat(30) {
            val body = client.get("/api/local-library/books") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            listResp = json.decodeFromString<LocalLibraryBookListResponse>(body)
            if (listResp.items.size >= 2) return@repeat
            Thread.sleep(150)
        }
        val txtBook = listResp.items.first { it.format == "txt" }
        val epubBook = listResp.items.first { it.format == "epub" }
        assertFalse("本地书默认未加入书架", txtBook.inBookshelf)

        // 1) 未加书架的 TXT 书内全文搜索
        val txtContentSearch = client.post("/api/search/local") {
            header(HttpHeaders.Cookie, cookie)
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"content","query":"青云峰","sourceId":"loc_book","bookUrl":"${txtBook.bookUrl}"}""")
        }
        assertEquals(HttpStatusCode.OK, txtContentSearch.status)
        val txtHits = json.decodeFromString<SearchResponse>(txtContentSearch.bodyAsText())
        assertEquals(3, txtHits.items.size)
        assertFalse(txtHits.truncated)
        assertTrue(txtHits.items.all { it.kind == "content" && it.snippet?.contains("青云峰") == true })
        assertEquals(0, txtHits.items[0].chapterIndex)
        assertEquals(2, txtHits.items[2].chapterIndex)

        // 2) limit=1 截断标记准确
        val txtLimited = json.decodeFromString<SearchResponse>(
            client.post("/api/search/local") {
                header(HttpHeaders.Cookie, cookie)
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"content","query":"青云峰","sourceId":"loc_book","bookUrl":"${txtBook.bookUrl}","limit":1}""")
            }.bodyAsText(),
        )
        assertEquals(1, txtLimited.items.size)
        assertTrue(txtLimited.truncated)

        // 3) 单书目录搜索（mode="toc" + bookUrl）
        val txtToc = json.decodeFromString<SearchResponse>(
            client.post("/api/search/local") {
                header(HttpHeaders.Cookie, cookie)
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"toc","query":"秘境","sourceId":"loc_book","bookUrl":"${txtBook.bookUrl}"}""")
            }.bodyAsText(),
        )
        assertEquals(1, txtToc.items.size)
        assertEquals("toc", txtToc.items.first().kind)
        assertEquals(2, txtToc.items.first().chapterIndex)

        // 4) EPUB 清空磁盘缓存后仍可只读搜索全文，且不重新写盘缓存
        val cleanupResp = client.post("/api/local-library/cache/cleanup") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"all"}""")
        }
        assertEquals(HttpStatusCode.OK, cleanupResp.status)
        val epubCacheDir = dataDir.resolve("library_cache").resolve("epub").resolve(epubBook.id)
        assertFalse("缓存已清理", Files.exists(epubCacheDir))

        val epubSearch = json.decodeFromString<SearchResponse>(
            client.post("/api/search/local") {
                header(HttpHeaders.Cookie, cookie)
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"content","query":"曲率引擎","sourceId":"loc_book","bookUrl":"${epubBook.bookUrl}"}""")
            }.bodyAsText(),
        )
        assertEquals(1, epubSearch.items.size)
        assertEquals(1, epubSearch.items.first().chapterIndex)
        assertTrue(epubSearch.items.first().snippet?.contains("曲率引擎") == true)
        assertFalse("无缓存 EPUB 搜索绝不写盘重建缓存", Files.exists(epubCacheDir))

        // 5) 加入书架后，全局目录搜索（无 bookUrl）能命中本地书库章节
        assertEquals(
            HttpStatusCode.OK,
            client.post("/api/local-library/books/${txtBook.id}/shelf") {
                header(HttpHeaders.Cookie, cookie)
                header("X-CSRF-Token", csrf)
            }.status,
        )
        val globalToc = json.decodeFromString<SearchResponse>(
            client.post("/api/search/local") {
                header(HttpHeaders.Cookie, cookie)
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"toc","query":"剑气初成"}""")
            }.bodyAsText(),
        )
        assertTrue(
            "全局目录搜索应包含已加书架的本地书库章节: ${globalToc.items}",
            globalToc.items.any { it.bookUrl == txtBook.bookUrl && it.chapterIndex == 1 },
        )
    }

    @Test
    fun `queryBooks supports word and size ranges, inShelf filter, and ascending size sort`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("filters")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val now = System.currentTimeMillis()
            data class SeedBook(val id: String, val title: String, val words: Long, val size: Long, val shelf: Boolean)
            val seeds = listOf(
                SeedBook("f-short", "短篇集", 80_000L, 120_000L, true),
                SeedBook("f-medium", "中篇记", 500_000L, 900_000L, false),
                SeedBook("f-long", "长篇志", 2_000_000L, 4_500_000L, true),
                SeedBook("f-epic", "超长史诗", 4_500_000L, 12_000_000L, false),
            )
            db.withWrite { conn ->
                conn.prepareStatement(
                    "insert into library_books(id, book_url, source_type, title, author, category, format, file_size, chapter_count, word_count, parse_status, added_at, updated_at) " +
                        "values(?, ?, 'scanned', ?, '测试作者', '小说', 'txt', ?, 10, ?, 'parsed', ?, ?)",
                ).use { st ->
                    for (s in seeds) {
                        st.setString(1, s.id)
                        st.setString(2, "local://lib/${s.id}")
                        st.setString(3, s.title)
                        st.setLong(4, s.size)
                        st.setLong(5, s.words)
                        st.setLong(6, now)
                        st.setLong(7, now)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
            }
            seeds.filter { it.shelf }.forEach { service.store.addToBookshelf(it.id) }

            val shortBooks = service.store.queryBooks(maxWords = 200_000L)
            assertEquals(listOf("f-short"), shortBooks.items.map { it.id })

            val mediumToLong = service.store.queryBooks(minWords = 200_000L, maxWords = 2_500_000L, sort = "size_asc")
            assertEquals(listOf("f-medium", "f-long"), mediumToLong.items.map { it.id })

            val bigOnly = service.store.queryBooks(minSizeBytes = 4_000_000L, maxSizeBytes = 15_000_000L, sort = "size_asc")
            assertEquals(listOf("f-long", "f-epic"), bigOnly.items.map { it.id })

            val onShelf = service.store.queryBooks(inShelf = true, sort = "size_asc")
            assertEquals(listOf("f-short", "f-long"), onShelf.items.map { it.id })

            val notOnShelf = service.store.queryBooks(inShelf = false, sort = "size_asc")
            assertEquals(listOf("f-medium", "f-epic"), notOnShelf.items.map { it.id })
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `previewBookToc validates regex and previews TXT and EPUB read-only without mutating DB or cache`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("preview")
        val txtFile = booksDir.resolve("编号小说.txt")
        val txtContent = """
            001. 序幕开始
            这是第一部分的正文内容，用于测试数字编号分章。
            002. 踏上旅途
            这是第二部分的正文内容，验证只读预览不会修改数据库。
            003. 最终决战
            这是第三部分的正文内容，故事画上句号。
        """.trimIndent() + "\n"
        Files.writeString(txtFile, txtContent, StandardCharsets.UTF_8)
        val epubFile = booksDir.resolve("预览样本.epub")
        Files.write(epubFile, buildSampleEpub(title = "预览EPUB"))

        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 0, parseMode = "on_demand"))
            service.runScanNow("incremental", checkStability = false)

            val books = service.store.queryBooks(pageSize = 24).items
            val txtBook = books.first { it.format == "txt" }
            val epubBook = books.first { it.format == "epub" }
            val versionBefore = service.store.getBookContentVersion(txtBook.id)

            // 1) 非法正则返回明确的 regexValid=false 语法错误
            val invalidResp = service.previewBookToc(
                txtBook.id,
                LocalLibraryTocPreviewRequest(customTocRegex = "[invalid("),
            )
            assertNotNull(invalidResp)
            assertFalse(invalidResp!!.ok)
            assertFalse(invalidResp.regexValid)
            assertTrue(invalidResp.errorMessage.orEmpty().contains("正则语法错误"))

            // 2) 合法自定义正则成功预览 3 章，且数据库与原文件纹丝未动
            val validResp = service.previewBookToc(
                txtBook.id,
                LocalLibraryTocPreviewRequest(
                    encoding = "auto",
                    customTocRegex = """^\s*[0-9]{3}\.\s*.+$""",
                    maxChapters = 2,
                ),
            )
            assertNotNull(validResp)
            assertTrue("预览应成功: ${validResp!!.errorMessage}", validResp.ok)
            assertTrue(validResp.regexValid)
            assertEquals(3, validResp.totalChapters)
            assertEquals(2, validResp.previewChapters.size)
            assertEquals("001. 序幕开始", validResp.previewChapters[0].title)
            assertEquals("002. 踏上旅途", validResp.previewChapters[1].title)

            // 确认数据库状态与内容版本均未被试分章修改
            val txtAfter = service.store.getBook(txtBook.id)!!
            assertEquals("pending", txtAfter.parseStatus)
            assertEquals(0, txtAfter.chapterCount)
            assertNull(txtAfter.customTocRegex)
            assertEquals(versionBefore, service.store.getBookContentVersion(txtBook.id))
            assertEquals(txtContent, Files.readString(txtFile, StandardCharsets.UTF_8))

            // 3) EPUB 只读试分章：返回目录且绝不落盘 EPUB 缓存目录
            val epubPreview = service.previewBookToc(epubBook.id, LocalLibraryTocPreviewRequest(maxChapters = 10))
            assertNotNull(epubPreview)
            assertTrue(epubPreview!!.ok)
            assertEquals(2, epubPreview.totalChapters)
            assertEquals("第一章 星云脉冲", epubPreview.previewChapters[0].title)
            val epubCacheDir = dataDir.resolve("library_cache").resolve("epub").resolve(epubBook.id)
            assertFalse("EPUB 只读预览不得写入磁盘缓存", Files.exists(epubCacheDir))
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `anomalies listing and cleanupMissingRecords enforce mount and disk guards and never delete disk files`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("anomalies")
        val healthyFile = booksDir.resolve("正常小说.txt")
        val missingFile = booksDir.resolve("将被移除.txt")
        val emptyFile = booksDir.resolve("零字节.txt")
        val oversizedFile = booksDir.resolve("超限文件.txt")
        val brokenEpub = booksDir.resolve("损坏书籍.epub")

        Files.writeString(healthyFile, "第一章 开始\n一切正常。\n", StandardCharsets.UTF_8)
        Files.writeString(missingFile, "第一章 消失\n马上被移走。\n", StandardCharsets.UTF_8)
        Files.write(emptyFile, ByteArray(0))
        Files.write(oversizedFile, ByteArray(2 * 1024 * 1024) { 'A'.code.toByte() })
        Files.writeString(brokenEpub, "not a valid zip epub archive", StandardCharsets.UTF_8)

        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            // 1MB 上限，使 oversizedFile 触发超限失败
            service.updateSettings(
                service.getSettings().copy(
                    fileStableWaitSeconds = 0,
                    maxFileSizeMb = 1,
                    parseMode = "on_demand",
                ),
            )
            service.runScanNow("incremental", checkStability = false)

            val initialBooks = service.store.queryBooks(pageSize = 50).items
            val healthyBook = initialBooks.first { it.title == "正常小说" }
            val missingBook = initialBooks.first { it.title == "将被移除" }
            val brokenBook = initialBooks.first { it.title == "损坏书籍" }

            // 解析正常书和损坏书
            service.parseBookInternal(healthyBook.id)
            runCatching { service.parseBookInternal(brokenBook.id) }
            service.store.updateBookParseStatus(brokenBook.id, "failed", "无效的 EPUB 压缩结构")

            // 把即将缺失的书加入书架，并制造一条孤立 EPUB 缓存目录，然后删除其磁盘文件再增量扫描
            service.store.addToBookshelf(missingBook.id)
            val orphanCache = dataDir.resolve("library_cache").resolve("epub").resolve(missingBook.id)
            Files.createDirectories(orphanCache)
            Files.writeString(orphanCache.resolve("dummy.txt"), "cached", StandardCharsets.UTF_8)
            Files.delete(missingFile)
            service.runScanNow("incremental", checkStability = false)

            // 1) 验证异常清单汇总与按类型筛选
            val allAnomalies = service.listAnomalies("all", 100)
            assertEquals(1L, allAnomalies.summary.missingCount)
            assertEquals(1L, allAnomalies.summary.emptyCount)
            assertEquals(1L, allAnomalies.summary.oversizedCount)
            assertEquals(1L, allAnomalies.summary.parseFailedCount)
            assertEquals(4L, allAnomalies.summary.totalCount)
            assertEquals(4, allAnomalies.items.size)

            assertEquals(listOf(missingBook.id), service.listAnomalies("missing").items.map { it.bookId })
            assertEquals(1, service.listAnomalies("empty").items.size)
            assertEquals(1, service.listAnomalies("oversized").items.size)
            assertEquals(listOf(brokenBook.id), service.listAnomalies("parse_failed").items.map { it.bookId })

            // 2) 安全守卫 A：如果缺失文件在磁盘重新出现，清理必须跳过且不删除该书记录和磁盘文件
            Files.writeString(missingFile, "第一章 失而复得\n又回来了。\n", StandardCharsets.UTF_8)
            val skipResp = service.cleanupMissingRecords(LocalLibraryCleanupMissingRequest())
            assertTrue(skipResp.ok)
            assertEquals(0, skipResp.cleanedBooks)
            assertEquals(1, skipResp.skippedPresent)
            assertNotNull("磁盘已复活的书籍记录不得被删除", service.store.getBook(missingBook.id))
            assertTrue("磁盘文件绝不能被清理逻辑删除", Files.isRegularFile(missingFile))

            // 3) 安全守卫 B：确认磁盘确实消失后执行清理，仅删除 DB 失效记录 + 孤立书架项 + 孤立缓存，其他磁盘文件全部 intact
            Files.delete(missingFile)
            val cleanResp = service.cleanupMissingRecords(LocalLibraryCleanupMissingRequest(removeFromShelf = true))
            assertTrue(cleanResp.ok)
            assertEquals(1, cleanResp.cleanedBooks)
            assertEquals(0, cleanResp.skippedPresent)
            assertEquals(1, cleanResp.removedShelfRows)
            assertNull("已确认缺失的 DB 记录应已清理", service.store.getBook(missingBook.id))
            assertFalse("孤立缓存目录应已释放", Files.exists(orphanCache))
            assertTrue("孤立书架条目应同步移除", db.listBookshelf().none { it.bookUrl == missingBook.bookUrl })

            // 其余书籍和磁盘文件毫发无损
            assertNotNull(service.store.getBook(healthyBook.id))
            assertTrue(Files.isRegularFile(healthyFile))
            assertTrue(Files.isRegularFile(emptyFile))
            assertTrue(Files.isRegularFile(oversizedFile))
            assertTrue(Files.isRegularFile(brokenEpub))

            // 4) 安全守卫 C：当挂载根目录不可访问时，直接拒绝清理
            val unmountedDir = dataDir.resolve("missing-mount-point")
            val unmountedService = LocalLibraryService(db, coverCache, unmountedDir, dataDir)
            try {
                val refused = unmountedService.cleanupMissingRecords(LocalLibraryCleanupMissingRequest())
                assertFalse("挂载不可访问时必须拒绝清理", refused.ok)
                assertTrue(refused.message.contains("挂载目录"))
            } finally {
                unmountedService.stop()
            }
        } finally {
            service.stop()
            db.close()
        }
    }
}
