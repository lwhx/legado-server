package io.legado.server

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong

/**
 * 第四轮复审（600fd55）第二批 P2 回归测试（TDD 先红后绿）：
 * - P2-4：单章阅读不得重复加载整本目录或重算全目录 SHA-256（解析时同事务持久化 toc_revision，老数据首次补算一次）；
 * - P2-6：扫描任务严格区分「遍历完成」「等待稳定」「入库完成」「解析完成」，持久化等待队列支持等待中重启恢复、
 *         取消、并发再扫与按批次+相对路径去重的准确汇总（120 样本 = 110 成功 / 8 副本 / 2 预期异常）。
 */
class LocalLibraryReviewRound5P2Test {

    private suspend fun waitUntil(timeoutMs: Long = 15_000L, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            delay(40)
        }
        return cond()
    }

    @Test
    fun `p2-4 single chapter reads must NOT call listChapters or recompute full TOC SHA-256, and TOC load must not duplicate listChapters`() = runBlocking {
        val dir = Files.createTempDirectory("r5-p2-4-single-chapter")
        val booksDir = dir.resolve("books").also { Files.createDirectories(it) }
        val dataDir = dir.resolve("data").also { Files.createDirectories(it) }
        val dbPath = dataDir.resolve("app.sqlite")
        val db = Database(dbPath.toString()).apply { initialize("test-password") }
        val runner = RuleRunner(db)
        val service = LocalLibraryService(
            database = db,
            coverCache = CoverCache(dataDir.resolve("covers")),
            booksRootDirectory = booksDir,
            dataDirectory = dataDir,
        )
        try {
            service.updateSettings(
                service.getSettings().copy(
                    scanOnStartup = false,
                    autoScanEnabled = false,
                    parseMode = "on_demand",
                    fileStableWaitSeconds = 0,
                ),
            )
            // 构造 1,000 章长篇小说
            val sb = StringBuilder()
            for (i in 1..1000) {
                sb.append("第").append(i).append("章 章节标题").append(i).append("\n")
                sb.append("这是第").append(i).append("章正文内容，用于验证常规翻章只做单章点查。\n")
            }
            Files.writeString(booksDir.resolve("千章长篇.txt"), sb.toString(), StandardCharsets.UTF_8)
            service.runScanNow("incremental", checkStability = false)
            val bookId = service.store.queryBooks().items.single().id
            service.parseBookInternal(bookId)

            // 1. 首次拉取目录：只查一次 listChapters（消除重复查询），且复用已持久化的 toc_revision 不重算哈希
            service.store.listChaptersCallCount.set(0)
            service.computeTocRevisionCallCount.set(0)
            val toc = service.getBookChaptersForReader(bookId)
            assertEquals(1000, toc.size)
            val expectedRevision = toc.first().tocRevision
            assertFalse("tocRevision must be non-blank", expectedRevision.isNullOrBlank())
            assertEquals("Initial TOC read must call listChapters at most once (no duplicate query)", 1L, service.store.listChaptersCallCount.get())
            assertEquals("Initial TOC read on freshly parsed book must reuse persisted toc_revision", 0L, service.computeTocRevisionCallCount.get())

            // 2. 连续翻阅 50 章：零次 listChapters、零次 computeTocRevision
            service.store.listChaptersCallCount.set(0)
            service.computeTocRevisionCallCount.set(0)
            for (idx in 0 until 50) {
                val ch = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/$idx", runner)
                assertEquals(expectedRevision, ch.tocRevision)
                assertTrue(ch.content.contains("这是第${idx + 1}章正文内容"))
            }
            assertEquals("50 chapter flips must perform 0 listChapters calls", 0L, service.store.listChaptersCallCount.get())
            assertEquals("50 chapter flips must perform 0 computeTocRevision calls", 0L, service.computeTocRevisionCallCount.get())

            // 3. 模拟老库升级数据（toc_revision 为空）：首次读正文补算一次并回写，后续 20 章零 listChapters / 零重算
            db.withWrite { conn ->
                conn.prepareStatement("update library_books set toc_revision = '' where id = ?").use { st ->
                    st.setString(1, bookId)
                    st.executeUpdate()
                }
            }
            service.store.listChaptersCallCount.set(0)
            service.computeTocRevisionCallCount.set(0)
            val firstLegacyRead = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/0", runner)
            assertEquals(expectedRevision, firstLegacyRead.tocRevision)
            assertEquals("Legacy empty toc_revision should backfill listChapters once", 1L, service.store.listChaptersCallCount.get())
            assertEquals("Legacy empty toc_revision should compute hash once", 1L, service.computeTocRevisionCallCount.get())
            for (idx in 1..20) {
                val ch = service.readChapterContentForReader(bookId, "local://lib/$bookId/chapter/$idx", runner)
                assertEquals(expectedRevision, ch.tocRevision)
            }
            assertEquals("Subsequent 20 reads after backfill must NOT call listChapters again", 1L, service.store.listChaptersCallCount.get())
            assertEquals("Subsequent 20 reads after backfill must NOT recompute TOC hash", 1L, service.computeTocRevisionCallCount.get())
        } finally {
            service.stop()
            db.close()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `p2-6 scan task must stay waiting_stable until stability settles, survive restart, and reconcile 120 samples as 110 succeeded + 8 duplicates + 2 failed`() = runBlocking {
        val dir = Files.createTempDirectory("r5-p2-6-batch-stages")
        val booksDir = dir.resolve("books").also { Files.createDirectories(it) }
        val dataDir = dir.resolve("data").also { Files.createDirectories(it) }
        val dbPath = dataDir.resolve("app.sqlite")
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val db = Database(dbPath.toString()).apply { initialize("test-password") }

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
                    autoDeduplicate = true,
                ),
            )

            // 构造 120 个受支持文件：110 唯一有效 TXT + 8 精确副本 + 1 超限（6MB 稀疏）+ 1 空文件（0 字节）
            val baseDir = booksDir.resolve("玄幻").also { Files.createDirectories(it) }
            val dupDir = booksDir.resolve("副本区").also { Files.createDirectories(it) }
            for (i in 1..110) {
                val content = "第一章 开篇$i\n这是第 $i 本唯一小说的正文内容，确保内容哈希互不相同。\n第二章 续篇$i\n继续正文内容 $i。\n"
                Files.writeString(baseDir.resolve("小说_${"%03d".format(i)}.txt"), content, StandardCharsets.UTF_8)
            }
            for (i in 1..8) {
                Files.copy(
                    baseDir.resolve("小说_${"%03d".format(i)}.txt"),
                    dupDir.resolve("副本_${"%03d".format(i)}.txt"),
                )
            }
            // 1 个 6MB 稀疏超限文件
            val oversized = booksDir.resolve("超限大书.txt")
            Files.newByteChannel(
                oversized,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { ch ->
                ch.position(6L * 1024L * 1024L)
                ch.write(ByteBuffer.wrap(byteArrayOf('A'.code.toByte())))
            }
            // 1 个 0 字节空文件
            Files.write(booksDir.resolve("空文件.txt"), ByteArray(0))

            // 1. 执行遍历（开启 60s 稳定等待）：遍历完成时，任务绝不能提前标 completed！
            val walkTask = service.runScanNow("incremental", checkStability = true)
            assertEquals("Scan task must remain waiting_stable before files settle", "waiting_stable", walkTask.status)
            assertEquals("waiting_stable", walkTask.stage)
            assertNotNull("walkFinishedAt must be recorded when directory walk completes", walkTask.walkFinishedAt)
            assertNull("ingestFinishedAt must remain null while waiting_stable", walkTask.ingestFinishedAt)
            assertNull("finishedAt must remain null while waiting_stable", walkTask.finishedAt)
            assertEquals(120, walkTask.totalItems)
            assertEquals(120, walkTask.waitingItems)
            assertEquals(0, walkTask.processedItems)
            assertEquals(0, walkTask.succeededItems)
            assertEquals(0, walkTask.duplicateItems)
            assertEquals(0, walkTask.failedItems)
            assertEquals(120, service.pendingStableFiles.size)

            // 2. 模拟等待期服务重启（不触发开机扫描），验证等待队列从 SQLite 恢复并继续等待剩余时间
            service.stop()
            service = newService()
            service.start()
            assertEquals("Waiting stability entries must be restored from DB on restart", 120, service.pendingStableFiles.size)

            // 3. 推进时钟过 60s -> 稳定巡检自动入库并补回原扫描任务准确汇总
            fakeNow.addAndGet(65_000L)
            service.processStabilityWatchQueueOnce()

            val afterIngestTask = service.store.getTask(walkTask.id)!!
            assertEquals("Scan task must complete once all waiting files settle", "completed", afterIngestTask.status)
            assertNotNull(afterIngestTask.finishedAt)
            assertNotNull(afterIngestTask.ingestFinishedAt)
            assertTrue("Ingest completion timestamp must be strictly after walk completion (not walk duration)", afterIngestTask.ingestFinishedAt!! > afterIngestTask.walkFinishedAt!!)
            assertEquals(120, afterIngestTask.totalItems)
            assertEquals(0, afterIngestTask.waitingItems)
            assertEquals(120, afterIngestTask.processedItems)
            assertEquals("110 unique books must be counted as succeeded", 110, afterIngestTask.succeededItems)
            assertEquals("8 exact duplicates must be counted as duplicateItems", 8, afterIngestTask.duplicateItems)
            assertEquals("2 expected anomalies (1 oversized + 1 empty) must be counted as failed", 2, afterIngestTask.failedItems)

            // 等待全部 110 本解析完成，验证阶段推进至 parse_completed
            assertTrue(
                "All 110 unique books must finish parsing and advance batch stage to parse_completed",
                waitUntil(20_000L) {
                    val st = service.store.queryDbStats()
                    val t = service.store.getTask(walkTask.id)
                    st.parsedCount == 110L && st.pendingCount == 0L && st.parsingCount == 0L && t?.stage == "parse_completed"
                },
            )
            val finalTask = service.store.getTask(walkTask.id)!!
            assertEquals("parse_completed", finalTask.stage)
            assertNotNull(finalTask.parseFinishedAt)
            assertTrue(finalTask.parseFinishedAt!! >= finalTask.ingestFinishedAt!!)
        } finally {
            service.stop()
            db.close()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `p2-6b waiting_stable cancel and concurrent rescan handle deduplicated outcomes cleanly`() = runBlocking {
        val dir = Files.createTempDirectory("r5-p2-6-cancel-rescan")
        val booksDir = dir.resolve("books").also { Files.createDirectories(it) }
        val dataDir = dir.resolve("data").also { Files.createDirectories(it) }
        val dbPath = dataDir.resolve("app.sqlite")
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val db = Database(dbPath.toString()).apply { initialize("test-password") }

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
                    parseMode = "on_demand",
                    fileStableWaitSeconds = 60,
                ),
            )

            // Part 1: 等待稳定期取消 -> 重启 + 推进时间后仍绝不入库
            for (i in 1..4) {
                Files.writeString(booksDir.resolve("取消测试$i.txt"), "第一章 标题$i\n内容$i\n", StandardCharsets.UTF_8)
            }
            val canceledTask = service.runScanNow("incremental", checkStability = true)
            assertEquals("waiting_stable", canceledTask.status)
            service.cancelTasks()
            assertEquals("canceled", service.store.getTask(canceledTask.id)!!.status)
            assertEquals(0, service.pendingStableFiles.size)

            service.stop()
            service = newService()
            service.start()
            assertEquals("Canceled waiting entries must NOT be restored on restart", 0, service.pendingStableFiles.size)
            fakeNow.addAndGet(65_000L)
            service.processStabilityWatchQueueOnce()
            assertEquals("0 books should be ingested after canceling waiting batch", 0L, service.store.queryBooks().total)

            // Part 2: 等待稳定期间再次扫描 -> 两批次均正确去重完成且只入库一次（4 本书）
            service.stop()
            service = newService()
            val t1 = service.runScanNow("incremental", checkStability = true)
            assertEquals("waiting_stable", t1.status)
            fakeNow.addAndGet(20_000L)
            val t2 = service.runScanNow("incremental", checkStability = true)
            assertEquals("waiting_stable", t2.status)
            assertEquals(4, service.pendingStableFiles.size)

            // 再过 45s（距首次观测已满 65s，不被第二次扫描重置计时）
            fakeNow.addAndGet(45_000L)
            service.processStabilityWatchQueueOnce()
            assertEquals(4L, service.store.queryBooks().total)
            val t1Done = service.store.getTask(t1.id)!!
            val t2Done = service.store.getTask(t2.id)!!
            assertEquals("completed", t1Done.status)
            assertEquals(4, t1Done.succeededItems)
            assertEquals("completed", t2Done.status)
            assertEquals(4, t2Done.succeededItems)
        } finally {
            service.stop()
            db.close()
            dir.toFile().deleteRecursively()
        }
    }
}
