package io.legado.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalLibraryReviewRound2Test {

    private fun newEnv(name: String): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("legado-r2-$name-")
        val dataDir = root.resolve("data")
        val booksDir = root.resolve("books")
        Files.createDirectories(dataDir)
        Files.createDirectories(booksDir)
        return Triple(root, dataDir, booksDir)
    }

    private fun buildEpub(title: String, ch1Text: String, ch2Text: String = "第二章内容"): ByteArray {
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
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title>
                    <dc:creator>测试作者</dc:creator>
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
                    <navPoint id="n1"><navLabel><text>第一章 开篇</text></navLabel><content src="ch1.xhtml"/></navPoint>
                    <navPoint id="n2"><navLabel><text>第二章 续篇</text></navLabel><content src="ch2.xhtml"/></navPoint>
                  </navMap>
                </ncx>""".trimIndent().toByteArray(StandardCharsets.UTF_8),
            )
            add("OEBPS/ch1.xhtml", "<html><body><p>$ch1Text</p></body></html>".toByteArray(StandardCharsets.UTF_8))
            add("OEBPS/ch2.xhtml", "<html><body><p>$ch2Text</p></body></html>".toByteArray(StandardCharsets.UTF_8))
        }
        return baos.toByteArray()
    }

    // ==================== P0-1: UTF-8 样本边界多字节中文检测 ====================

    @Test
    fun `P0-1 UTF-8 encoding detection never misclassifies Chinese text across 64KB byte boundaries`() {
        val (_, _, booksDir) = newEnv("utf8-boundary")
        // 构造不同前置 ASCII 偏移量（0, 1, 2, 3），使 3 字节中文字符和 4 字节 UTF-8 字符精准跨越 65532 和 65536 边界
        val chineseBlock = "修仙之路漫长而艰险，天地灵气汇聚于丹田之中。".repeat(2000) // > 120KB UTF-8
        for (pad in 0..5) {
            val file = booksDir.resolve("utf8-pad-$pad.txt")
            val text = "a".repeat(pad) + chineseBlock + "𠀀" + chineseBlock
            Files.writeString(file, text, StandardCharsets.UTF_8)
            val detected = LocalLibraryParser.detectEncoding(file)
            assertEquals("UTF-8 misdetected for ASCII pad=$pad", "UTF-8", detected.name)
        }

        // 专门构造 4 字节扩展汉字正好落在 65534..65537（跨越 65536 边界）
        val extFile = booksDir.resolve("utf8-4byte-boundary.txt")
        val prefix = "a".repeat(65534)
        Files.writeString(extFile, prefix + "\uD840\uDC00" + "后续中文内容", StandardCharsets.UTF_8)
        assertEquals("UTF-8", LocalLibraryParser.detectEncoding(extFile).name)

        // 同时确保 > 64KB 的真实 GB18030/GBK 文件仍正确识别为 GB18030
        val gbkFile = booksDir.resolve("gbk-large.txt")
        Files.write(gbkFile, ("a" + chineseBlock).toByteArray(Charset.forName("GB18030")))
        assertEquals("GB18030", LocalLibraryParser.detectEncoding(gbkFile).name)
    }

    // ==================== P0-2: 文件更新后版本失效（TXT 与 EPUB） ====================

    @Test
    fun `P0-2 updated TXT and EPUB files invalidate stale chapter index and EPUB cache`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("version-invalidation")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            // 1. TXT 版本更新测试
            val txtFile = booksDir.resolve("更新测试.txt")
            Files.writeString(txtFile, "第一章 旧开篇\n这是旧版本第一章正文。\n第二章 旧续篇\n旧版本第二章。\n", StandardCharsets.UTF_8)
            service.runScanNow("incremental", checkStability = false)
            val txtId = service.store.queryBooks().items.first { it.title == "更新测试" }.id
            service.parseBookInternal(txtId)
            val oldTxtCh = service.readChapterContentForReader(txtId, "local://lib/$txtId/chapter/0", runner)
            assertTrue(oldTxtCh.content.contains("旧版本第一章正文"))

            // 模拟文件修改后扫描更新（但尚未重新后台解析），此时 content_version 递增，读取必须触发重析并读到新正文
            Files.writeString(
                txtFile,
                "第一章 新开篇\n完全重写的新版本第一章正文，长度不同！\n第二章 新续篇\n新版本第二章。\n第三章 新增章\n这是新增的第三段正文内容。\n",
                StandardCharsets.UTF_8,
            )
            Files.setLastModifiedTime(txtFile, FileTime.fromMillis(System.currentTimeMillis() + 5000L))
            service.runScanNow("incremental", checkStability = false)

            // R5-P1-3：候选版本校验提交前保留 V1 索引与版本号，验证通过后原子切换至 version=2 与 V2 章节
            assertEquals(1, service.store.getBookContentVersion(txtId))
            assertEquals(2, service.store.listChapters(txtId).size)
            val newTxtChapters = service.getBookChaptersForReader(txtId)
            assertEquals(2, service.store.getBookContentVersion(txtId))
            assertEquals(3, newTxtChapters.size)
            assertEquals("第一章 新开篇", newTxtChapters[0].title)
            val newTxtCh = service.readChapterContentForReader(txtId, "local://lib/$txtId/chapter/0", runner)
            assertTrue("Expected new content, got: ${newTxtCh.content}", newTxtCh.content.contains("完全重写的新版本"))
            assertFalse(newTxtCh.content.contains("旧版本"))

            // 2. EPUB 版本更新测试（旧缓存必须失效，绝不读旧 chapters/0.txt）
            val epubFile = booksDir.resolve("更新EPUB.epub")
            Files.write(epubFile, buildEpub("更新EPUB", "EPUB旧版正文V1"))
            service.runScanNow("incremental", checkStability = false)
            val epubId = service.store.queryBooks().items.first { it.format == "epub" }.id
            service.parseBookInternal(epubId)
            val oldEpubCh = service.readChapterContentForReader(epubId, "local://lib/$epubId/chapter/0", runner)
            assertTrue(oldEpubCh.content.contains("EPUB旧版正文V1"))

            // 覆盖 EPUB 文件内容：在默认 60s 稳定等待期内直接读取应拦截提示「文件正在更新」；满稳定期后再读取则自动切换并读到 V2！
            var fakeNow = System.currentTimeMillis()
            service.clock = { fakeNow }
            Files.write(epubFile, buildEpub("更新EPUB", "EPUB新版正文V2_已失效旧缓存"))
            Files.setLastModifiedTime(epubFile, FileTime.fromMillis(fakeNow + 10_000L))
            val updatingErr = runCatching {
                service.readChapterContentForReader(epubId, "local://lib/$epubId/chapter/0", runner)
            }.exceptionOrNull()
            assertTrue("Unstable overwrite must raise FileUpdatingException, got: $updatingErr", updatingErr is LocalLibraryService.FileUpdatingException)
            fakeNow += 65_000L
            val newEpubCh = service.readChapterContentForReader(epubId, "local://lib/$epubId/chapter/0", runner)
            assertTrue("Expected V2 content, got: ${newEpubCh.content}", newEpubCh.content.contains("EPUB新版正文V2_已失效旧缓存"))
            assertFalse(newEpubCh.content.contains("V1"))
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P0-3: 重复书籍主文件删除后自动提升有效副本 ====================

    @Test
    fun `P0-3 deleting primary file of duplicate book promotes surviving copy and reads seamlessly`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("dup-primary-delete")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val dirA = booksDir.resolve("主目录")
            val dirB = booksDir.resolve("副本目录")
            Files.createDirectories(dirA)
            Files.createDirectories(dirB)
            val primaryFile = dirA.resolve("剑来.txt")
            val copyFile = dirB.resolve("剑来副本.txt")
            val body = "第一章 惊蛰\n陈平安推开院门。\n"
            Files.writeString(primaryFile, body, StandardCharsets.UTF_8)
            Files.writeString(copyFile, body, StandardCharsets.UTF_8)

            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)

            // 删除主文件，仅保留副本
            val primaryBefore = service.store.findPrimaryFileForBook(bookId)!!
            val primaryPathOnDisk = service.resolveSafeBookFile(primaryBefore.relativePath)!!
            Files.delete(primaryPathOnDisk)

            // 1) 即使尚未扫描，读取时也必须自动提升有效副本为主文件并成功读取正文
            val contentBeforeScan = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner)
            assertTrue(contentBeforeScan.content.contains("陈平安推开院门"))
            val promoted = service.store.findPrimaryFileForBook(bookId)!!
            assertEquals("active", promoted.status)
            assertTrue(promoted.isPrimary)
            assertNotEquals(primaryBefore.relativePath, promoted.relativePath)

            // 2) 再测试通过扫描删除主文件场景：再加一个副本，删掉当前主文件后跑扫描
            val copyFile2 = dirA.resolve("剑来副本2.txt")
            Files.writeString(copyFile2, body, StandardCharsets.UTF_8)
            service.runScanNow("incremental", checkStability = false)
            Files.delete(service.resolveSafeBookFile(promoted.relativePath)!!)
            service.runScanNow("incremental", checkStability = false)

            val promotedByScan = service.store.findPrimaryFileForBook(bookId)!!
            assertEquals("active", promotedByScan.status)
            assertTrue(promotedByScan.isPrimary)
            assertEquals("主目录/剑来副本2.txt", promotedByScan.relativePath)
            assertEquals("parsed", service.store.getBook(bookId)!!.parseStatus)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P0-4: 重复副本内容变化后自动拆分，绝不覆盖原书 ====================

    @Test
    fun `P0-4 modifying duplicate copy splits it into new book without touching original book`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("dup-split")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val f1 = booksDir.resolve("A/原书.txt")
            val f2 = booksDir.resolve("B/副本.txt")
            val f3 = booksDir.resolve("C/副本三.txt")
            Files.createDirectories(f1.parent)
            Files.createDirectories(f2.parent)
            Files.createDirectories(f3.parent)
            val originalText = "第一章 原书内容\n原书独有段落。\n"
            Files.writeString(f1, originalText, StandardCharsets.UTF_8)
            Files.writeString(f2, originalText, StandardCharsets.UTF_8)
            Files.writeString(f3, originalText, StandardCharsets.UTF_8)

            service.runScanNow("incremental", checkStability = false)
            assertEquals(1L, service.store.queryBooks().total)
            val origBookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(origBookId)
            service.store.updateReadingProgress(origBookId, 0, "第一章 原书内容")

            // 1) 修改非主副本文件内容 -> 自动拆分成新书，原书不受任何影响
            val files = service.store.listFilesForBook(origBookId)
            val dupRec = files.first { !it.isPrimary }
            val dupDiskPath = service.resolveSafeBookFile(dupRec.relativePath)!!
            Files.writeString(dupDiskPath, "第一章 全新小说\n这是被覆写后的全新故事。\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(dupDiskPath, FileTime.fromMillis(System.currentTimeMillis() + 5000L))

            service.runScanNow("incremental", checkStability = false)

            val afterFirstSplit = service.store.queryBooks().items
            assertEquals(2, afterFirstSplit.size)
            assertEquals("parsed", service.store.getBook(origBookId)!!.parseStatus)
            assertTrue(service.readChapterContentForReader(origBookId, "local://lib/$origBookId/chapter/0", runner).content.contains("原书独有段落"))
            val splitBook1 = afterFirstSplit.first { it.id != origBookId }
            assertTrue(service.readChapterContentForReader(splitBook1.id, "local://lib/${splitBook1.id}/chapter/0", runner).content.contains("全新故事"))

            // 2) 修改原主文件内容（同时还有第 3 份完好副本）-> 自动提升完好副本保护原书，将变化后的原主文件拆成第 3 本书
            val primaryRec = service.store.findPrimaryFileForBook(origBookId)!!
            val primaryDiskPath = service.resolveSafeBookFile(primaryRec.relativePath)!!
            Files.writeString(primaryDiskPath, "第一章 主文件改写\n主文件被替换成第三本小说。\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(primaryDiskPath, FileTime.fromMillis(System.currentTimeMillis() + 10_000L))

            service.runScanNow("incremental", checkStability = false)

            val afterSecondSplit = service.store.queryBooks().items
            assertEquals(3, afterSecondSplit.size)
            assertEquals("parsed", service.store.getBook(origBookId)!!.parseStatus)
            assertTrue(service.readChapterContentForReader(origBookId, "local://lib/$origBookId/chapter/0", runner).content.contains("原书独有段落"))
            val splitBook2 = afterSecondSplit.first { it.id != origBookId && it.id != splitBook1.id }
            assertTrue(service.readChapterContentForReader(splitBook2.id, "local://lib/${splitBook2.id}/chapter/0", runner).content.contains("第三本小说"))
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P0-5: 超过 16MB 单章节安全分段与完整读取 ====================

    @Test
    fun `P0-5 single chapter over 16MB is safely segmented and read completely without truncation`() {
        val (_, _, booksDir) = newEnv("giant-chapter")
        val giantFile = booksDir.resolve("超长单章.txt")

        // 生成超过 18MiB（> 16MiB 旧截断阈值）的单章节中文 UTF-8 文件
        val line = "这是一行用于测试超过十六兆字节单章节安全分段与完整无截断读取的中文正文内容。\n"
        val lineBytes = line.toByteArray(StandardCharsets.UTF_8).size
        val repeatCount = ((18 * 1024 * 1024) / lineBytes) + 1
        val tailMarker = "TAIL_MARKER_BEYOND_16MB_COMPLETE_END"

        Files.newBufferedWriter(giantFile, StandardCharsets.UTF_8).use { w ->
            w.write("第一章 巨型单章\n")
            w.write("HEAD_MARKER_START\n")
            repeat(repeatCount) { w.write(line) }
            w.write("$tailMarker\n")
        }
        val fileSize = Files.size(giantFile)
        assertTrue("Expected file > 17MiB, actual=$fileSize", fileSize > 17L * 1024 * 1024)

        // 1. 验证 indexTxtFile 自动安全分段（每段 <= 4MB，覆盖全部字节直到末尾标记）
        val idx = LocalLibraryParser.indexTxtFile(giantFile)
        assertTrue("Expected >= 5 segments for >17MiB chapter, got ${idx.chapters.size}", idx.chapters.size >= 5)
        assertTrue(idx.chapters.first().title.contains("(1/${idx.chapters.size})"))
        assertTrue(idx.chapters.last().title.contains("(${idx.chapters.size}/${idx.chapters.size})"))

        val firstPart = LocalLibraryParser.readTxtChapter(giantFile, idx.chapters.first().startOffset, idx.chapters.first().endOffset, idx.encoding)
        val lastPart = LocalLibraryParser.readTxtChapter(giantFile, idx.chapters.last().startOffset, idx.chapters.last().endOffset, idx.encoding)
        assertTrue(firstPart.contains("HEAD_MARKER_START"))
        assertTrue("Last segment must contain tail marker beyond 16MB", lastPart.contains(tailMarker))

        // 2. 验证直接调用 readTxtChapter 读取整个 >17MiB 字节区间绝不截断
        val fullRead = LocalLibraryParser.readTxtChapter(giantFile, 0L, fileSize, "UTF-8")
        assertTrue(fullRead.contains("HEAD_MARKER_START"))
        assertTrue("Direct readTxtChapter must not truncate past 16MB", fullRead.contains(tailMarker))
    }

    // ==================== P0-6: 数据库升级备份失败禁止迁移 + 回滚验证 ====================

    @Test
    fun `P0-6 database upgrade aborts when pre-migration backup fails and preserves legacy DB`() {
        val (root, dataDir, _) = newEnv("backup-fail")
        val dbFile = dataDir.resolve("legado.sqlite")
        val readOnlyBackupDir = root.resolve("ro-backup-dir")
        Files.createDirectories(readOnlyBackupDir)

        // 创建旧版本数据库（不含 library_books）
        java.sql.DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
            conn.createStatement().use { st ->
                st.execute("create table app_user (id integer primary key check (id = 1), password_hash text not null)")
                st.execute("insert into app_user(id, password_hash) values(1, 'legacy-hash')")
                st.execute(
                    "create table book_shelf (source_id text not null, book_url text not null, name text not null, " +
                        "author text, toc_url text not null, cover_url text, cover_key text, last_read_at integer not null, " +
                        "completed integer not null default 0, alternate_sources text, group_name text, primary key (source_id, book_url))"
                )
                st.execute("insert into book_shelf(source_id, book_url, name, toc_url, last_read_at) values('s1', 'http://b/1', '保护老书', 'http://b/1/toc', 1000)")
            }
        }

        // 将备份目标目录设为只读（r-xr-xr-x），使 WAL 正常打开并真正执行到 backupBeforeLocalLibraryMigration -> VACUUM INTO 失败
        Files.setPosixFilePermissions(readOnlyBackupDir, PosixFilePermissions.fromString("r-xr-xr-x"))
        val db = Database(dbFile.toString()).apply { preMigrationBackupDir = readOnlyBackupDir }
        try {
            var threw = false
            try {
                db.initialize("admin123456789")
            } catch (_: Database.DatabaseMigrationBackupException) {
                threw = true
            } finally {
                Files.setPosixFilePermissions(readOnlyBackupDir, PosixFilePermissions.fromString("rwxr-xr-x"))
            }
            assertTrue("Expected DatabaseMigrationBackupException when VACUUM INTO backup fails", threw)
        } finally {
            db.close()
        }

        // 确认自动迁移已中止：library_books 未被创建，原有 book_shelf 完整无损，且无残余空备份文件
        assertEquals(0L, Files.list(readOnlyBackupDir).use { it.count() })
        java.sql.DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
            val hasLibTable = conn.prepareStatement("select 1 from sqlite_master where type='table' and name='library_books'")
                .use { it.executeQuery().next() }
            assertFalse("Migration must not proceed after backup failure", hasLibTable)
            val shelfName = conn.prepareStatement("select name from book_shelf").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
            assertEquals("保护老书", shelfName)
        }

        // 恢复默认可写备份目录后正常升级，并用自动生成的 .bak 快照验证完整回滚
        val db2 = Database(dbFile.toString())
        val backupPath: Path
        try {
            db2.initialize("admin123456789")
            val backup = Files.list(dataDir).use { s ->
                s.filter { it.fileName.toString().startsWith("legado.sqlite.pre-local-library-") }.findFirst().orElse(null)
            }
            assertNotNull("Backup file should be created once writable", backup)
            backupPath = backup!!
            assertTrue(Files.size(backupPath) > 0L)
        } finally {
            db2.close()
        }

        // 模拟按回滚指南恢复备份文件，验证回滚后回到旧版表结构且数据完整
        Files.deleteIfExists(dataDir.resolve("legado.sqlite-wal"))
        Files.deleteIfExists(dataDir.resolve("legado.sqlite-shm"))
        Files.copy(backupPath, dbFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        java.sql.DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
            val hasLibTable = conn.prepareStatement("select 1 from sqlite_master where type='table' and name='library_books'")
                .use { it.executeQuery().next() }
            assertFalse("Rolled-back DB should match pre-upgrade schema", hasLibTable)
            val shelfName = conn.prepareStatement("select name from book_shelf").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
            assertEquals("保护老书", shelfName)
        }
    }

    // ==================== P1-7: cacheQuotaGb LRU 自动清理 ====================

    @Test
    fun `P1-7 cache quota automatically evicts least-recently-used EPUB caches`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("cache-lru")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val payload = "正文填充内容用于测试缓存配额自动淘汰。".repeat(400) // ~22KB per EPUB chapter
            for (i in 1..4) {
                Files.write(booksDir.resolve("epub$i.epub"), buildEpub("EPUB书$i", payload))
            }
            service.runScanNow("incremental", checkStability = false)
            val books = service.store.queryBooks().items.sortedBy { it.title }
            assertEquals(4, books.size)

            // 逐本解析，写入不同的 LRU 时间戳（书1最旧，书4最新）
            for ((idx, b) in books.withIndex()) {
                service.parseBookInternal(b.id)
                val marker = service.epubCacheRoot.resolve(b.id).resolve(LocalLibraryParser.EPUB_LAST_ACCESS_FILE)
                Files.writeString(marker, (1_000_000L + idx * 100_000L).toString(), StandardCharsets.UTF_8)
            }

            // 设定紧凑配额（大约仅容纳 1~2 本），触发自动 LRU 清理
            val oneBookSize = Files.walk(service.epubCacheRoot.resolve(books[0].id)).use { s ->
                s.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
            }
            service.cacheQuotaBytesOverride = (oneBookSize * 2.2).toLong()

            val res = service.enforceCacheQuota(protectBookId = books[3].id)
            assertTrue("Expected at least 2 oldest EPUB caches evicted, actual=${res.affectedBooks}", res.affectedBooks >= 2)
            assertFalse("Oldest book cache should be evicted", Files.exists(service.epubCacheRoot.resolve(books[0].id)))
            assertTrue("Newest protected book cache should remain", Files.exists(service.epubCacheRoot.resolve(books[3].id)))
            // 原始 EPUB 文件完好无损
            assertTrue(Files.exists(booksDir.resolve("epub1.epub")))
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-8: 统计接口缓存（禁止高频遍历磁盘） ====================

    @Test
    fun `P1-8 getStats uses cached storage metrics instead of walking disk on every call`() {
        val (_, dataDir, booksDir) = newEnv("stats-cache")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 10_000_000L
            service.clock = { fakeNow }
            service.storageMetricsTtlMs = 60_000L

            repeat(10) {
                service.getStats()
                fakeNow += 4_000L // 模拟前端每 4 秒轮询一次（共 40 秒 < 60s TTL）
            }
            assertEquals("10 polls within 60s TTL must only walk disk once", 1L, service.storageWalkCount.get())

            // 超过 60s TTL 后允许刷新一次
            fakeNow += 65_000L
            service.getStats()
            assertEquals(2L, service.storageWalkCount.get())
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-9: mtime 变化但哈希相同时更新 file_mtime ====================

    @Test
    fun `P1-9 mtime change with identical content updates file_mtime and avoids repeated SHA256`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("mtime-sync")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val file = booksDir.resolve("不变内容.txt")
            Files.writeString(file, "第一章 不变\n正文内容。\n", StandardCharsets.UTF_8)

            // 第 1 次扫描：新文件，算 1 次 SHA256
            service.runScanNow("incremental", checkStability = false)
            assertEquals(1L, service.sha256ComputeCount.get())

            // 仅修改 mtime，内容不变
            val newMtime = Files.getLastModifiedTime(file).toMillis() + 60_000L
            Files.setLastModifiedTime(file, FileTime.fromMillis(newMtime))

            // 第 2 次扫描：发现 mtime 变化 -> 算 1 次 SHA256 确认内容一致 -> 同步更新 file_mtime
            service.runScanNow("incremental", checkStability = false)
            assertEquals(2L, service.sha256ComputeCount.get())

            // 第 3 次扫描：file_mtime 已同步 -> 0 次 SHA256 计算！
            service.runScanNow("incremental", checkStability = false)
            assertEquals("Third scan must not recompute SHA256", 2L, service.sha256ComputeCount.get())
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-10 & P1-11: 暂停/取消/重启恢复 + 共享解析任务与并发上限 ====================

    @Test
    fun `P1-10 and P1-11 pause cancel restart recovery and shared reader parse task respect concurrency`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("queue-concurrency")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            val f1 = booksDir.resolve("并发测试1.txt")
            Files.writeString(f1, "第一章 开始\n内容一。\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(f1, FileTime.fromMillis(System.currentTimeMillis() - 120_000L))

            // 1. 模拟服务重启前遗留了一条 running 扫描任务
            val recoveredScan = service.store.enqueueTask("scan_incremental", "", "重启前扫描", priority = 80, maxRetries = 1)
            service.store.updateTaskProgress(recoveredScan.id, status = "running")

            service.updateSettings(service.getSettings().copy(scanOnStartup = false, parseConcurrency = 2, fileStableWaitSeconds = 0))
            service.start()

            // 等待重启恢复的扫描任务自动完成并索引 f1
            var recoveredDone = false
            repeat(40) {
                val t = service.store.getTask(recoveredScan.id)
                if (t?.status == "completed" && service.store.queryBooks().total == 1L) {
                    recoveredDone = true
                    return@repeat
                }
                delay(100)
            }
            assertTrue("Recovered scan task must automatically execute and finish after start()", recoveredDone)

            // 2. 测试暂停 -> 恢复 -> 取消
            val dummyBookId = service.store.queryBooks().items.single().id
            service.pauseTasks()
            val pausedTask = service.store.enqueueTask("reparse_book", dummyBookId, "并发测试1", priority = 50, maxRetries = 3)
            service.pauseTasks()
            assertEquals("paused", service.store.getTask(pausedTask.id)?.status)
            service.cancelTasks()
            assertEquals("canceled", service.store.getTask(pausedTask.id)?.status)

            // 3. 测试用户主动并发打开同一未解析书籍（5 个并发请求共享同一解析任务，只解析 1 次，且不突破并发上限）
            val f2 = booksDir.resolve("共享解析.txt")
            Files.writeString(f2, "第一章 共享\n高优正文。\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(f2, FileTime.fromMillis(System.currentTimeMillis() - 120_000L))
            service.updateSettings(service.getSettings().copy(parseMode = "on_demand", parseConcurrency = 2))
            service.runScanNow("incremental", checkStability = false)
            val sharedId = service.store.queryBooks(keyword = "共享解析").items.single().id

            val beforeCount = service.parseExecutionCount.get()
            val results = (1..5).map {
                async(Dispatchers.IO) { service.getBookChaptersForReader(sharedId) }
            }.awaitAll()
            results.forEach { assertEquals(1, it.size) }
            val executions = service.parseExecutionCount.get() - beforeCount
            assertEquals("Concurrent reader opens for same book must share one parse execution", 1L, executions)
            assertTrue("Observed parse concurrency must not exceed configured limit (2)", service.maxObservedParseConcurrency.get() <= 2)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-12: 读取章节正文绝不篡改阅读进度 ====================

    @Test
    fun `P1-12 reading chapter content does not mutate reading progress`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("progress-pure")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val file = booksDir.resolve("进度隔离.txt")
            Files.writeString(file, "第一章 一\n一\n第二章 二\n二\n第三章 三\n三\n", StandardCharsets.UTF_8)
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)

            // 模拟预加载第 3 章（index = 2）正文
            val ch2 = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/2", runner)
            assertTrue(ch2.content.contains("三"))

            // 阅读进度必须仍为 unread / index 0，绝不被预加载篡改
            val bookAfterPrefetch = service.store.getBook(bookId)!!
            assertEquals("unread", bookAfterPrefetch.readStatus)
            assertEquals(0, bookAfterPrefetch.lastChapterIndex)

            // 只有显式更新进度才改变状态
            service.store.updateReadingProgress(bookId, 1, "第二章 二")
            val bookAfterExplicit = service.store.getBook(bookId)!!
            assertEquals("reading", bookAfterExplicit.readStatus)
            assertEquals(1, bookAfterExplicit.lastChapterIndex)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-13: 文件完整稳定等待周期 ====================

    @Test
    fun `P1-13 uploading file is not indexed until full stability wait window passes unchanged`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("stability")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            var fakeNow = 1_700_000_000_000L
            service.clock = { fakeNow }
            service.updateSettings(service.getSettings().copy(fileStableWaitSeconds = 60))

            val file = booksDir.resolve("上传中.txt")
            Files.writeString(file, "第一章 上传中\n第一段\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(file, FileTime.fromMillis(fakeNow - 1_000L))

            // t = 0s: 首次发现，未满 60s -> 跳过
            service.runScanNow("incremental", checkStability = true)
            assertEquals(0L, service.store.queryBooks().total)

            // t = 5s: 连续扫一次但仅过 5s（远小于 60s）-> 仍必须跳过！
            fakeNow += 5_000L
            service.runScanNow("incremental", checkStability = true)
            assertEquals("Must not index after only 5s of 60s stability window", 0L, service.store.queryBooks().total)

            // t = 30s: 上传又写入新数据 -> 重置稳定计时
            fakeNow += 25_000L
            Files.writeString(file, "第一章 上传中\n第一段\n第二段追加\n", StandardCharsets.UTF_8)
            Files.setLastModifiedTime(file, FileTime.fromMillis(fakeNow))
            service.runScanNow("incremental", checkStability = true)
            assertEquals(0L, service.store.queryBooks().total)

            // t = 30s + 65s: 完整稳定等待超过 60s 无变化 -> 允许索引
            fakeNow += 65_000L
            service.runScanNow("incremental", checkStability = true)
            assertEquals(1L, service.store.queryBooks().total)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-14: 空挂载目录异常保护 ====================

    @Test
    fun `P1-14 empty mount directory anomaly aborts scan without marking existing books missing`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("empty-mount")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        try {
            for (i in 1..5) {
                Files.writeString(booksDir.resolve("书$i.txt"), "第一章 第$i\n内容。\n", StandardCharsets.UTF_8)
            }
            service.runScanNow("incremental", checkStability = false)
            assertEquals(5L, service.store.queryBooks().total)

            // 模拟挂载卷意外掉盘变成空目录（目录本身仍存在且可读，但内部 0 条目）
            Files.list(booksDir).use { s -> s.forEach { Files.deleteIfExists(it) } }
            val task = service.runScanNow("incremental", checkStability = false)

            assertEquals("failed", task.status)
            assertEquals(0L, service.store.queryDbStats().missingCount)
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== P1-15: 切换扫描子目录不发生同名文件碰撞 ====================

    @Test
    fun `P1-15 switching scanRootDir between subdirectories does not collide same-named files`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("subdir-switch")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val dirA = booksDir.resolve("dirA")
            val dirB = booksDir.resolve("dirB")
            Files.createDirectories(dirA)
            Files.createDirectories(dirB)
            Files.writeString(dirA.resolve("same.txt"), "第一章 A书\n来自目录A。\n", StandardCharsets.UTF_8)
            Files.writeString(dirB.resolve("same.txt"), "第一章 B书\n来自目录B。\n", StandardCharsets.UTF_8)

            // 先扫描 dirA
            service.updateSettings(service.getSettings().copy(scanRootDir = dirA.toString()))
            service.runScanNow("incremental", checkStability = false)
            assertEquals(1L, service.store.queryBooks().total)
            val bookA = service.store.queryBooks().items.single()
            assertEquals("dirA/same.txt", bookA.relativePath)

            // 切换 scanRootDir 到 dirB 再扫描
            service.updateSettings(service.getSettings().copy(scanRootDir = dirB.toString()))
            service.runScanNow("incremental", checkStability = false)

            // 两本书应独立共存，互不覆盖，且 dirA 的书不会被误标缺失
            val all = service.store.queryBooks().items
            assertEquals(2, all.size)
            assertEquals(setOf("dirA/same.txt", "dirB/same.txt"), all.map { it.relativePath }.toSet())
            assertEquals(0L, service.store.queryDbStats().missingCount)

            val bookB = all.first { it.relativePath == "dirB/same.txt" }
            assertTrue(service.readChapterContentForReader(bookA.id, "local://lib/${bookA.id}/chapter/0", runner).content.contains("来自目录A"))
            assertTrue(service.readChapterContentForReader(bookB.id, "local://lib/${bookB.id}/chapter/0", runner).content.contains("来自目录B"))
        } finally {
            service.stop()
            db.close()
        }
    }

    // ==================== 真实文件批量扫描与并发解析基准测试 ====================

    @Test
    fun `real-file batch scan and concurrent parse benchmark for 200 mixed TXT and EPUB files`() = runBlocking {
        val (_, dataDir, booksDir) = newEnv("real-batch-200")
        val db = Database(dataDir.resolve("legado.sqlite").toString())
        db.initialize("admin123456789")
        val coverCache = CoverCache(dataDir.resolve("covers"), database = db)
        val service = LocalLibraryService(db, coverCache, booksDir, dataDir)
        val runner = RuleRunner(db)
        try {
            val categories = listOf("玄幻小说", "都市小说", "历史小说", "科幻小说")
            val pastTime = FileTime.fromMillis(System.currentTimeMillis() - 120_000L)
            for (i in 1..200) {
                val dir = booksDir.resolve(categories[i % categories.size])
                Files.createDirectories(dir)
                if (i % 10 == 0) {
                    val f = dir.resolve("真实测试书_$i.epub")
                    Files.write(f, buildEpub("真实EPUB_$i", "第${i}本EPUB正文内容。".repeat(30)))
                    Files.setLastModifiedTime(f, pastTime)
                } else {
                    val f = dir.resolve("《真实小说$i》作者：测试$i.txt")
                    val body = buildString {
                        for (c in 1..10) {
                            append("第").append(c).append("章 章节$c\n")
                            append("这是真实文件批量扫描与解析测试的正文段落，编号$i-$c。\n".repeat(15))
                        }
                    }
                    val charset = if (i % 4 == 0) Charset.forName("GB18030") else StandardCharsets.UTF_8
                    Files.write(f, body.toByteArray(charset))
                    Files.setLastModifiedTime(f, pastTime)
                }
            }

            service.updateSettings(service.getSettings().copy(scanOnStartup = false, parseConcurrency = 3, parseMode = "hybrid", fileStableWaitSeconds = 0))

            // 1. 真实文件批量扫描计时
            val scanStart = System.nanoTime()
            service.runScanNow("incremental", checkStability = true)
            val scanMs = (System.nanoTime() - scanStart) / 1_000_000L
            assertEquals(200L, service.store.queryBooks().total)

            // 2. 启动后台 3 并发 Worker 完成全部 200 本真实文件解析
            val parseStart = System.nanoTime()
            service.start()
            var allParsed = false
            repeat(200) {
                val stats = service.store.queryDbStats()
                if (stats.parsedCount == 200L) {
                    allParsed = true
                    return@repeat
                }
                delay(100)
            }
            val parseMs = (System.nanoTime() - parseStart) / 1_000_000L
            assertTrue("Expected all 200 real files parsed, parsed=${service.store.queryDbStats().parsedCount}", allParsed)
            assertTrue("Max concurrency must stay <= 3, actual=${service.maxObservedParseConcurrency.get()}", service.maxObservedParseConcurrency.get() <= 3)

            // 3. 真实文件增量二次扫描（未改动文件 0 次重算哈希、0 次重解析）
            val shaBefore = service.sha256ComputeCount.get()
            val incStart = System.nanoTime()
            service.runScanNow("incremental", checkStability = true)
            val incMs = (System.nanoTime() - incStart) / 1_000_000L
            assertEquals("Incremental rescan of unchanged files must compute 0 SHA256", shaBefore, service.sha256ComputeCount.get())

            // 4. 真实章节读取延迟
            val sampleBook = service.store.queryBooks().items.first { it.format == "txt" }
            val readStart = System.nanoTime()
            val ch = service.readChapterContentForReader(sampleBook.id, "local://lib/${sampleBook.id}/chapter/5", runner)
            val readMs = (System.nanoTime() - readStart) / 1_000_000L
            assertTrue(ch.content.contains("真实文件批量扫描与解析测试"))

            println(
                "[REAL-BENCH] 200 real files (180 TXT UTF-8/GB18030 + 20 EPUB): " +
                    "initialScan=${scanMs}ms, concurrentParse(c=3)=${parseMs}ms, incrementalRescan=${incMs}ms, realChapterRead=${readMs}ms"
            )
        } finally {
            service.stop()
            db.close()
        }
    }
}
