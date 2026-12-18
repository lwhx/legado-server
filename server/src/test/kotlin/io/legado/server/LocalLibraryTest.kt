package io.legado.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalLibraryTest {

    private fun newEnv(name: String): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("legado-locallib-$name-")
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)
        return Triple(root, dataDir, booksDir)
    }

    private fun buildSampleEpub(title: String = "测试EPUB", author: String = "测试作者"): ByteArray {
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
            add(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title>
                    <dc:creator>$author</dc:creator>
                    <dc:description>这是一本测试简介</dc:description>
                    <meta name="cover" content="cover-img"/>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="cover-img" href="images/cover.png" media-type="image/png"/>
                    <item id="pic1" href="images/pic1.png" media-type="image/png"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>""".trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            add(
                "OEBPS/toc.ncx",
                """<?xml version="1.0" encoding="utf-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/">
                  <navMap>
                    <navPoint id="n1"><navLabel><text>第一章 启程</text></navLabel><content src="ch1.xhtml"/></navPoint>
                    <navPoint id="n2"><navLabel><text>第二章 归途</text></navLabel><content src="ch2.xhtml"/></navPoint>
                  </navMap>
                </ncx>""".trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            add(
                "OEBPS/ch1.xhtml",
                """<html><body><h1>第一章 启程</h1><p>第一段正文内容。</p><img src="images/pic1.png"/><p>第二段正文内容。</p></body></html>"""
                    .toByteArray(StandardCharsets.UTF_8)
            )
            add(
                "OEBPS/ch2.xhtml",
                """<html><body><h1>第二章 归途</h1><p>尾声段落。</p></body></html>"""
                    .toByteArray(StandardCharsets.UTF_8)
            )
            // 1x1 PNG bytes
            val png = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
            )
            add("OEBPS/images/cover.png", png)
            add("OEBPS/images/pic1.png", png)
        }
        return baos.toByteArray()
    }

    @Test
    fun `smart metadata extraction handles all filename patterns and cleans noise`() {
        val m1 = LocalLibraryMetadata.parseFilename("《遮天》作者：辰东.txt")
        assertEquals("遮天", m1.title)
        assertEquals("辰东", m1.author)

        val m2 = LocalLibraryMetadata.parseFilename("遮天 - 辰东.txt")
        assertEquals("遮天", m2.title)
        assertEquals("辰东", m2.author)

        val m3 = LocalLibraryMetadata.parseFilename("遮天_辰东.txt")
        assertEquals("遮天", m3.title)
        assertEquals("辰东", m3.author)

        val m4 = LocalLibraryMetadata.parseFilename("[玄幻]遮天（全本）.txt")
        assertEquals("遮天", m4.title)
        assertEquals("玄幻", m4.category)
        assertEquals("全本", m4.versionTag)
        assertEquals("", m4.author)

        val m5 = LocalLibraryMetadata.parseFilename("《遮天》辰东著.epub")
        assertEquals("遮天", m5.title)
        assertEquals("辰东", m5.author)

        val m6 = LocalLibraryMetadata.parseFilename("遮天（精校版）.txt")
        assertEquals("遮天", m6.title)
        assertEquals("精校版", m6.versionTag)

        val m7 = LocalLibraryMetadata.parseFilename("遮天.txt", folderCategory = "玄幻小说")
        assertEquals("遮天", m7.title)
        assertEquals("玄幻小说", m7.category)
    }

    @Test
    fun `txt byte-offset parser supports UTF-8 BOM, GB18030, GBK, UTF-16LE and reads chapters accurately`() {
        val (_, _, booksDir) = newEnv("encoding")
        val content = "序章 开篇\n天地初开，万物生发。\n第一章 少年\n少年踏上旅途，心怀天下。\n第002章 问道\n问道长生路漫漫。\n"

        // 1. UTF-8 with BOM
        val utf8BomFile = booksDir.resolve("utf8bom.txt")
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        Files.write(utf8BomFile, bom + content.toByteArray(StandardCharsets.UTF_8))
        val idx1 = LocalLibraryParser.indexTxtFile(utf8BomFile)
        assertEquals("UTF-8", idx1.encoding)
        assertEquals(3, idx1.chapters.size)
        val ch1Text = LocalLibraryParser.readTxtChapter(utf8BomFile, idx1.chapters[1].startOffset, idx1.chapters[1].endOffset, idx1.encoding)
        assertTrue(ch1Text.contains("少年踏上旅途"))

        // 2. GB18030 / GBK
        val gbkFile = booksDir.resolve("gbk.txt")
        Files.write(gbkFile, content.toByteArray(Charset.forName("GB18030")))
        val idx2 = LocalLibraryParser.indexTxtFile(gbkFile)
        assertEquals("GB18030", idx2.encoding)
        assertEquals(3, idx2.chapters.size)
        val gbkCh2 = LocalLibraryParser.readTxtChapter(gbkFile, idx2.chapters[2].startOffset, idx2.chapters[2].endOffset, idx2.encoding)
        assertTrue(gbkCh2.contains("问道长生路漫漫"))

        // 3. UTF-16LE with BOM
        val u16File = booksDir.resolve("u16le.txt")
        val u16Bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        Files.write(u16File, u16Bom + content.toByteArray(StandardCharsets.UTF_16LE))
        val idx3 = LocalLibraryParser.indexTxtFile(u16File)
        assertEquals("UTF-16LE", idx3.encoding)
        assertEquals(3, idx3.chapters.size)
        val u16Ch0 = LocalLibraryParser.readTxtChapter(u16File, idx3.chapters[0].startOffset, idx3.chapters[0].endOffset, idx3.encoding)
        assertTrue(u16Ch0.contains("天地初开"))
    }

    @Test
    fun `epub parser preserves metadata, cover, chapters, and inline images`() {
        val (_, dataDir, booksDir) = newEnv("epub")
        val epubFile = booksDir.resolve("test.epub")
        Files.write(epubFile, buildSampleEpub("凡人修仙传", "忘语"))

        val cacheDir = dataDir.resolve("library_cache/epub/book-1")
        val idx = LocalLibraryParser.indexEpubFile("book-1", epubFile, cacheDir, extractCover = true)
        assertEquals("凡人修仙传", idx.title)
        assertEquals("忘语", idx.author)
        assertNotNull(idx.coverBytes)
        assertEquals(2, idx.chapters.size)
        assertEquals("第一章 启程", idx.chapters[0].title)

        val ch0Text = Files.readString(cacheDir.resolve("chapters/0.txt"), StandardCharsets.UTF_8)
        assertTrue(ch0Text.contains("第一段正文内容"))
        assertTrue(ch0Text.contains("/api/local-library/epub-asset/book-1/"))
        assertTrue(ch0Text.contains("第二段正文内容"))
    }

    @Test
    fun `incremental scan handles rename, move, exact duplicate, missing, recovery, and unreadable root`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("lifecycle")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        service.store.initializeFts()

        try {
            val catDir = booksDir.resolve("玄幻小说")
            Files.createDirectories(catDir)
            val f1 = catDir.resolve("《遮天》作者：辰东.txt")
            Files.writeString(f1, "第一章 星空古路\n九龙拉棺降临泰山。\n第二章 荒古禁地\n圣果飘香。\n", StandardCharsets.UTF_8)
            // 忽略隐藏文件与临时文件
            Files.writeString(catDir.resolve(".hidden.txt"), "should ignore")
            Files.writeString(catDir.resolve("uploading.txt.part"), "should ignore")

            // 1. 首次扫描
            service.runScanNow("incremental", checkStability = false)
            val list1 = service.store.queryBooks()
            assertEquals(1L, list1.total)
            val bookId = list1.items[0].id
            assertEquals("遮天", list1.items[0].title)
            assertEquals("辰东", list1.items[0].author)

            // 解析并写入阅读进度
            service.parseBookInternal(bookId)
            service.store.updateReadingProgress(bookId, 1, "第二章 荒古禁地")

            // 2. 精确重复文件（同内容放到另一目录）：不应新建重复书籍
            val dupDir = booksDir.resolve("备份")
            Files.createDirectories(dupDir)
            val dupFile = dupDir.resolve("遮天副本.txt")
            Files.copy(f1, dupFile)
            service.runScanNow("incremental", checkStability = false)
            assertEquals(1L, service.store.queryBooks().total)
            assertEquals(2, service.store.listFilesForBook(bookId).size)

            // 移除副本，测试重命名/移动保留阅读记录
            Files.delete(dupFile)
            service.runScanNow("incremental", checkStability = false)

            val movedDir = booksDir.resolve("仙侠")
            Files.createDirectories(movedDir)
            val movedFile = movedDir.resolve("遮天精校版.txt")
            Files.move(f1, movedFile)
            service.runScanNow("incremental", checkStability = false)
            val afterMove = service.store.getBook(bookId)!!
            assertEquals(1, afterMove.lastChapterIndex)
            assertEquals("仙侠/遮天精校版.txt", afterMove.relativePath)

            // 3. 文件消失 -> 标记 missing，保留阅读进度
            val savedBytes = Files.readAllBytes(movedFile)
            Files.delete(movedFile)
            service.runScanNow("incremental", checkStability = false)
            val missingBook = service.store.getBook(bookId)!!
            assertEquals("missing", missingBook.parseStatus)
            assertEquals(1, missingBook.lastChapterIndex)

            // 4. 文件重新出现 -> 自动恢复
            Files.write(movedFile, savedBytes)
            service.runScanNow("incremental", checkStability = false)
            val recovered = service.store.getBook(bookId)!!
            assertEquals("parsed", recovered.parseStatus)
            assertEquals(1, recovered.lastChapterIndex)

            // 5. 任务重启恢复测试
            val task = service.store.enqueueTask("parse_book", bookId, "遮天", 50, 3)
            service.store.updateTaskProgress(task.id, status = "running")
            service.store.recoverRunningTasksOnStartup()
            val afterRecoverTask = service.store.listTasks(10).first { it.id == task.id }
            assertEquals("pending", afterRecoverTask.status)

            // 6. 挂载目录不可访问时保护性中止，不误标缺失
            val badRoot = dataDir.resolve("non_existent_mount_dir")
            val badService = LocalLibraryService(db, coverCache, badRoot, dataDir)
            val resp = badService.triggerScan(LocalLibraryScanRequest("incremental"))
            assertFalse(resp.ok)
            assertEquals("parsed", service.store.getBook(bookId)!!.parseStatus)
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `performance benchmark for 10000 indexed books pagination, search, and chapter read`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("perf")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        service.store.initializeFts()

        try {
            // 批量写入 10,000 条本地书库索引记录
            val now = System.currentTimeMillis()
            db.withWrite { conn ->
                val prev = conn.autoCommit
                conn.autoCommit = false
                try {
                    conn.prepareStatement(
                        """
                        insert into library_books(
                            id, book_url, source_type, title, author, category, format,
                            file_size, chapter_count, word_count, parse_status,
                            file_mtime, added_at, updated_at
                        ) values(?, ?, 'scan', ?, ?, ?, ?, ?, ?, ?, 'parsed', ?, ?, ?)
                        """.trimIndent()
                    ).use { st ->
                        for (i in 1..10000) {
                            val id = "perf-book-$i"
                            st.setString(1, id)
                            st.setString(2, "local://lib/$id")
                            st.setString(3, if (i == 7777) "完美世界特别版" else "玄幻奇侠传第${i}部")
                            st.setString(4, "作者${i % 200}")
                            st.setString(5, "玄幻小说/子分类${i % 10}")
                            st.setString(6, if (i % 5 == 0) "epub" else "txt")
                            st.setLong(7, (i % 50 + 1) * 1024L * 1024L)
                            st.setInt(8, 200 + (i % 800))
                            st.setLong(9, (200L + i) * 1000L)
                            st.setLong(10, now - i * 1000L)
                            st.setLong(11, now - i * 1000L)
                            st.setLong(12, now)
                            st.addBatch()
                            if (i % 1000 == 0) st.executeBatch()
                        }
                    }
                    conn.commit()
                } finally {
                    conn.autoCommit = prev
                }
            }

            // 1. 万本书籍分页查询目标 < 500ms
            val t0 = System.nanoTime()
            val pageRes = service.store.queryBooks(page = 50, pageSize = 48, sort = "added_desc")
            val pageMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals(10000L, pageRes.total)
            assertEquals(48, pageRes.items.size)
            println("[BENCH] 10,000 books pagination took ${pageMs}ms (target < 500ms)")
            assertTrue("Pagination took ${pageMs}ms > 500ms", pageMs < 500)

            // 2. 普通书名搜索目标 < 1000ms
            val t1 = System.nanoTime()
            val searchRes = service.store.queryBooks(keyword = "完美世界", searchField = "title", page = 1, pageSize = 48)
            val searchMs = (System.nanoTime() - t1) / 1_000_000L
            assertEquals(1L, searchRes.total)
            println("[BENCH] 10,000 books title search took ${searchMs}ms (target < 1000ms)")
            assertTrue("Search took ${searchMs}ms > 1000ms", searchMs < 1000)

            // 3. 大文件（~5MB）流式索引与单章 O(1) 读取目标 < 300ms
            val bigTxt = booksDir.resolve("大文件测试.txt")
            val sb = StringBuilder()
            for (c in 1..200) {
                sb.append("第").append(c).append("章 风起云涌\n")
                repeat(200) { sb.append("这是一段用于测试大文件流式字节偏移量索引和快速读取的正文内容。\n") }
            }
            Files.writeString(bigTxt, sb.toString(), StandardCharsets.UTF_8)
            val idx = LocalLibraryParser.indexTxtFile(bigTxt)
            assertEquals(200, idx.chapters.size)

            val t2 = System.nanoTime()
            val ch150 = LocalLibraryParser.readTxtChapter(bigTxt, idx.chapters[149].startOffset, idx.chapters[149].endOffset, idx.encoding)
            val readMs = (System.nanoTime() - t2) / 1_000_000L
            assertTrue(ch150.contains("流式字节偏移量索引"))
            println("[BENCH] Big TXT chapter byte-offset read took ${readMs}ms (target < 300ms)")
            assertTrue("Chapter read took ${readMs}ms > 300ms", readMs < 300)
        } finally {
            service.stop()
            db.close()
        }
    }

    @Test
    fun `legacy sqlite database upgrade creates automatic backup and preserves existing data`() {
        val (_, dataDir, _) = newEnv("upgrade")
        val dbFile = dataDir.resolve("legado.sqlite")

        // 构造一个不含 library_* 表的旧版数据库
        java.sql.DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
            conn.createStatement().use { st ->
                st.execute("create table app_user (id integer primary key check (id = 1), password_hash text not null)")
                st.execute("insert into app_user(id, password_hash) values(1, 'legacy-hash')")
                st.execute(
                    "create table book_shelf (source_id text not null, book_url text not null, name text not null, " +
                        "author text, toc_url text not null, cover_url text, cover_key text, last_read_at integer not null, " +
                        "completed integer not null default 0, alternate_sources text, group_name text, primary key (source_id, book_url))"
                )
                st.execute("insert into book_shelf(source_id, book_url, name, toc_url, last_read_at) values('s1', 'http://b/1', '老书架书籍', 'http://b/1/toc', 1000)")
            }
        }

        val db = Database(dbFile.toString())
        try {
            db.initialize("admin123456789")
            // 检查是否自动生成了升级前一致性备份
            val backups = Files.list(dataDir).use { stream ->
                stream.filter { it.fileName.toString().startsWith("legado.sqlite.pre-local-library-") }.toList()
            }
            assertTrue("Expected automatic pre-migration backup file", backups.isNotEmpty())
            // 检查原有书架数据完整保留
            val shelf = db.listBookshelf()
            assertEquals(1, shelf.size)
            assertEquals("老书架书籍", shelf[0].name)
        } finally {
            db.close()
        }
    }

    @Test
    fun `local library HTTP routes require auth and support direct reading without bookshelf`() = testApplication {
        val (_, dataDir, booksDir) = newEnv("routes")
        val novel = booksDir.resolve("都市小说/都市测试.txt")
        Files.createDirectories(novel.parent)
        Files.writeString(novel, "第一章 相遇\n故事开始了。\n第二章 相知\n故事继续。\n", StandardCharsets.UTF_8)
        Files.setLastModifiedTime(novel, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 120_000L))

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

        // 未登录访问必须 401
        val unauth = client.get("/api/local-library/books")
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        // 登录获取 session cookie & csrf token
        val loginResp = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"password":"admin123456789"}""")
        }
        assertEquals(HttpStatusCode.OK, loginResp.status)
        val cookie = loginResp.headers.getAll(HttpHeaders.SetCookie)?.firstOrNull()?.substringBefore(';') ?: ""
        val csrf = Regex(""""csrfToken"\s*:\s*"([^"]+)"""").find(loginResp.bodyAsText())?.groupValues?.get(1) ?: ""

        // 关闭上传稳定等待，以便单次扫描立即入库（P1-7 禁止仅凭旧 mtime 直接跳过观察窗口）
        val settingsResp = client.get("/api/local-library/settings") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, settingsResp.status)
        val settingsJson = settingsResp.bodyAsText().replace(Regex(""""fileStableWaitSeconds"\s*:\s*\d+"""), """"fileStableWaitSeconds":0""")
        val putSettingsResp = client.put("/api/local-library/settings") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody(settingsJson)
        }
        assertEquals(HttpStatusCode.OK, putSettingsResp.status)

        // 发起扫描并获取书籍列表
        val scanResp = client.post("/api/local-library/scan") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"incremental"}""")
        }
        assertEquals(HttpStatusCode.OK, scanResp.status)

        // 等待异步扫描落库
        var booksBody = ""
        repeat(20) {
            booksBody = client.get("/api/local-library/books") { header(HttpHeaders.Cookie, cookie) }.bodyAsText()
            if (booksBody.contains("都市测试")) return@repeat
            Thread.sleep(150)
        }
        assertTrue("Expected scanned book in list: $booksBody", booksBody.contains("都市测试"))

        val bookUrl = Regex(""""bookUrl"\s*:\s*"(local://lib/[^"]+)"""").find(booksBody)?.groupValues?.get(1)
        assertNotNull(bookUrl)

        // 不加入书架也能直接打开阅读器（获取详情、目录与正文）
        val chaptersResp = client.post("/api/books/chapters") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"loc_book","bookUrl":"$bookUrl"}""")
        }
        assertEquals(HttpStatusCode.OK, chaptersResp.status)
        val chaptersText = chaptersResp.bodyAsText()
        assertTrue(chaptersText.contains("第一章 相遇"))

        val contentResp = client.post("/api/books/content") {
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"sourceId":"loc_book","bookUrl":"$bookUrl","chapterUrl":"$bookUrl/chapter/0"}""")
        }
        assertEquals(HttpStatusCode.OK, contentResp.status)
        assertTrue(contentResp.bodyAsText().contains("故事开始了"))
    }

    @Test
    fun `queryBooks clamps out-of-range page to totalPages and returns last page items`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("page-clamp")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            // 空书库请求第 5 页：夹取为 page=1, totalPages=1
            val emptyRes = service.store.queryBooks(page = 5, pageSize = 24)
            assertEquals(0L, emptyRes.total)
            assertEquals(1, emptyRes.page)
            assertEquals(1, emptyRes.totalPages)
            assertTrue(emptyRes.items.isEmpty())

            // 写入 50 本书，每页 24 本 -> totalPages = 3（末页 2 本）
            val now = System.currentTimeMillis()
            db.withWrite { conn ->
                conn.prepareStatement(
                    "insert into library_books(id, book_url, source_type, title, author, category, format, file_size, chapter_count, word_count, parse_status, added_at, updated_at) " +
                        "values(?, ?, 'scanned', ?, '作者', '玄幻', 'txt', 1024, 10, 5000, 'parsed', ?, ?)"
                ).use { st ->
                    for (i in 1..50) {
                        val id = "clamp-book-${"%03d".format(i)}"
                        st.setString(1, id)
                        st.setString(2, "local://lib/$id")
                        st.setString(3, "分页书_${"%03d".format(i)}")
                        st.setLong(4, now - i * 1000L)
                        st.setLong(5, now)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
            }

            // 请求超页 page=9 -> 自动夹取为 page=3，并返回第 3 页真实数据（2 本）
            val clamped = service.store.queryBooks(page = 9, pageSize = 24, sort = "added_desc")
            assertEquals(50L, clamped.total)
            assertEquals(3, clamped.totalPages)
            assertEquals(3, clamped.page)
            assertEquals(2, clamped.items.size)

            // 请求 page=0 / 负数 -> 夹取为 page=1
            val lowClamped = service.store.queryBooks(page = -3, pageSize = 24, sort = "added_desc")
            assertEquals(1, lowClamped.page)
            assertEquals(24, lowClamped.items.size)
        } finally {
            service.stop()
            db.close()
        }
    }
}
