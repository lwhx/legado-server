package io.legado.server

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID

/**
 * 第四轮复审（600fd55）第 7 项：任务领取 SQL 量化对照与组合索引验证（TDD 先红后绿）。
 *
 * 验证内容：
 * 1. 5,000 条 pending 任务下，对比旧 CASE 表达式排序与按来源分道（reader -> manual -> auto）
 *    + 组合索引 (status, trigger_source, priority DESC, created_at ASC) 的 SQLite EXPLAIN QUERY PLAN 与真实批量耗时；
 * 2. 校验生产实现 LocalLibraryStore.claimNextParseTask：
 *    - 同一事务内按允许的 reader > legacy reader (auto, >=100) > manual > legacy manual (auto, 90..99) > auto 顺序领取；
 *    - 组内严格保持 priority DESC, created_at ASC；
 *    - 保留 on_demand 模式（跳过普通 auto）与低磁盘保护（仅放行 reader + legacy reader）；
 *    - 保留 minPriority 过滤语义；
 *    - 旧版（无 trigger_source 列）数据库升级至本版本时平滑创建 idx_library_tasks_claim 不报错。
 */
class LocalLibraryReviewRound5QueueBenchmarkTest {

    private fun explainPlan(db: Database, sql: String, vararg params: Any): List<String> = db.withRead { conn ->
        conn.prepareStatement("EXPLAIN QUERY PLAN $sql").use { st ->
            params.forEachIndexed { idx, p ->
                when (p) {
                    is Int -> st.setInt(idx + 1, p)
                    is Long -> st.setLong(idx + 1, p)
                    is String -> st.setString(idx + 1, p)
                    else -> st.setObject(idx + 1, p)
                }
            }
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.getString("detail") ?: rs.getString(4) ?: "")
                }
            }
        }
    }

    private fun seedBulkTasks(db: Database, autoCount: Int, manualCount: Int, readerCount: Int) {
        val baseTime = 1_760_000_000_000L
        db.withWrite { conn ->
            val prev = conn.autoCommit
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    """
                    insert into library_tasks(
                        id, task_type, target_id, target_name, priority, trigger_source, status,
                        retry_count, max_retries, total_items, processed_items, succeeded_items, failed_items,
                        created_at, updated_at
                    ) values(?, 'parse_book', ?, ?, ?, ?, 'pending', 0, 3, 1, 0, 0, 0, ?, ?)
                    """.trimIndent(),
                ).use { st ->
                    var seq = 0
                    fun addRow(prefix: String, idx: Int, priority: Int, source: String) {
                        seq++
                        val ts = baseTime + seq
                        st.setString(1, "$prefix-$idx-${UUID.randomUUID()}")
                        st.setString(2, "book-$prefix-$idx")
                        st.setString(3, "Book $prefix $idx")
                        st.setInt(4, priority)
                        st.setString(5, source)
                        st.setLong(6, ts)
                        st.setLong(7, ts)
                        st.addBatch()
                        if (seq % 1000 == 0) st.executeBatch()
                    }
                    for (i in 1..autoCount) addRow("auto", i, 50, "auto")
                    for (i in 1..manualCount) addRow("manual", i, listOf(55, 60, 70, 75)[i % 4], "manual")
                    for (i in 1..readerCount) addRow("reader", i, 100, "reader")
                    st.executeBatch()
                }
                conn.commit()
            } finally {
                conn.autoCommit = prev
            }
        }
    }

    private fun claimWithLegacyCaseSql(
        db: Database,
        minPriority: Int = Int.MIN_VALUE,
        allowedTriggerSources: Set<String>? = null,
    ): String? = db.withWrite { conn ->
        val params = mutableListOf<Any>(minPriority)
        val sourceFilter = if (allowedTriggerSources != null) {
            val parts = mutableListOf<String>()
            val normalized = allowedTriggerSources.distinct()
            parts.add("trigger_source in (${normalized.joinToString(", ") { "?" }})")
            params.addAll(normalized)
            if ("reader" in normalized) parts.add("(trigger_source = 'auto' and priority >= 100)")
            if ("manual" in normalized) parts.add("(trigger_source = 'auto' and priority >= 90 and priority < 100)")
            " and (${parts.joinToString(" or ")})"
        } else ""
        val sql = "select id from library_tasks " +
            "where task_type in ('parse_book', 'reparse_book') and status = 'pending' and priority >= ?$sourceFilter " +
            "order by case trigger_source when 'reader' then 3 when 'manual' then 2 else 1 end desc, priority desc, created_at asc limit 1"
        val id = conn.prepareStatement(sql).use { st ->
            params.forEachIndexed { i, p ->
                when (p) {
                    is Int -> st.setInt(i + 1, p)
                    is String -> st.setString(i + 1, p)
                    else -> st.setObject(i + 1, p)
                }
            }
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: return@withWrite null
        conn.prepareStatement("update library_tasks set status = 'running', updated_at = ? where id = ?").use { st ->
            st.setLong(1, System.currentTimeMillis())
            st.setString(2, id)
            st.executeUpdate()
        }
        id
    }

    @Test
    fun `p2-7 quantitative 5000-task A-B benchmark and query plan verification`() {
        val dir = Files.createTempDirectory("r5-p2-7-queue-bench-")
        val dbA = Database(dir.resolve("baseline-a.sqlite").toString())
        val dbB = Database(dir.resolve("tuned-b.sqlite").toString())
        try {
            dbA.initialize("admin123456789")
            dbB.initialize("admin123456789")
            // 在基线库 A 上显式移除 idx_library_tasks_claim，确保严格对比「旧索引 + CASE 排序」
            dbA.withWrite { conn ->
                conn.createStatement().use { it.executeUpdate("drop index if exists idx_library_tasks_claim") }
            }

            // 验证目标库 B 确实包含组合索引 idx_library_tasks_claim
            val hasClaimIndex = dbB.withRead { conn ->
                conn.prepareStatement(
                    "select 1 from sqlite_master where type = 'index' and name = 'idx_library_tasks_claim'"
                ).use { it.executeQuery().use { rs -> rs.next() } }
            }
            assertTrue("Production schema migration must create idx_library_tasks_claim", hasClaimIndex)

            val autoCount = 5_000
            val manualCount = 50
            val readerCount = 50
            seedBulkTasks(dbA, autoCount, manualCount, readerCount)
            seedBulkTasks(dbB, autoCount, manualCount, readerCount)
            dbA.withWrite { it.createStatement().use { st -> st.execute("ANALYZE") } }
            dbB.withWrite { it.createStatement().use { st -> st.execute("ANALYZE") } }

            // 1. 查询计划对照
            val legacyPlanAll = explainPlan(
                dbA,
                "select id from library_tasks where task_type in ('parse_book', 'reparse_book') and status = 'pending' and priority >= ? " +
                    "order by case trigger_source when 'reader' then 3 when 'manual' then 2 else 1 end desc, priority desc, created_at asc limit 1",
                Int.MIN_VALUE,
            )
            val legacyPlanReader = explainPlan(
                dbA,
                "select id from library_tasks where task_type in ('parse_book', 'reparse_book') and status = 'pending' and priority >= ? " +
                    "and (trigger_source in (?) or (trigger_source = 'auto' and priority >= 100)) " +
                    "order by case trigger_source when 'reader' then 3 when 'manual' then 2 else 1 end desc, priority desc, created_at asc limit 1",
                Int.MIN_VALUE,
                "reader",
            )
            val tunedPlanReader = explainPlan(
                dbB,
                "select id from library_tasks where status = 'pending' and trigger_source = ? and priority >= ? " +
                    "and task_type in ('parse_book', 'reparse_book') order by priority desc, created_at asc limit 1",
                "reader",
                Int.MIN_VALUE,
            )
            val tunedPlanLegacyReader = explainPlan(
                dbB,
                "select id from library_tasks where status = 'pending' and trigger_source = 'auto' and priority >= ? " +
                    "and task_type in ('parse_book', 'reparse_book') order by priority desc, created_at asc limit 1",
                100,
            )
            val tunedPlanLegacyManual = explainPlan(
                dbB,
                "select id from library_tasks where status = 'pending' and trigger_source = 'auto' and priority >= ? and priority < 100 " +
                    "and task_type in ('parse_book', 'reparse_book') order by priority desc, created_at asc limit 1",
                90,
            )
            val tunedPlanAuto = explainPlan(
                dbB,
                "select id from library_tasks where status = 'pending' and trigger_source = ? and priority >= ? " +
                    "and task_type in ('parse_book', 'reparse_book') order by priority desc, created_at asc limit 1",
                "auto",
                Int.MIN_VALUE,
            )

            assertTrue(
                "Baseline CASE SQL should exhibit TEMP B-TREE sort under 5000 tasks, got: $legacyPlanAll",
                legacyPlanAll.any { it.contains("TEMP B-TREE", ignoreCase = true) },
            )
            for ((label, plan) in listOf(
                "reader" to tunedPlanReader,
                "legacy_reader" to tunedPlanLegacyReader,
                "legacy_manual" to tunedPlanLegacyManual,
                "auto" to tunedPlanAuto,
            )) {
                assertFalse(
                    "Tuned $label probe must NOT use TEMP B-TREE, got: $plan",
                    plan.any { it.contains("TEMP B-TREE", ignoreCase = true) },
                )
                assertTrue(
                    "Tuned $label probe must use an ordered task index, got: $plan",
                    plan.any {
                        it.contains("idx_library_tasks_claim", ignoreCase = true) ||
                            (label.startsWith("legacy_") && it.contains("idx_library_tasks_status", ignoreCase = true))
                    },
                )
            }

            // 2. 真实批量领取 A/B 耗时对照（50 reader + 50 manual + 50 空 reader 探测（低磁盘/按需常见场景）+ 200 auto = 350 次真实写事务领取）
            val storeB = LocalLibraryStore(dbB)

            // Warm-up SQLite page cache on both
            dbA.withRead { it.createStatement().use { st -> st.executeQuery("select count(*) from library_tasks").use { rs -> rs.next() } } }
            dbB.withRead { it.createStatement().use { st -> st.executeQuery("select count(*) from library_tasks").use { rs -> rs.next() } } }

            val tA0 = System.nanoTime()
            var claimedA = 0
            repeat(50) { if (claimWithLegacyCaseSql(dbA, allowedTriggerSources = setOf("reader")) != null) claimedA++ }
            repeat(50) { claimWithLegacyCaseSql(dbA, allowedTriggerSources = setOf("reader")) } // 50 empty reader-only probes over 5050 pending rows
            repeat(50) { if (claimWithLegacyCaseSql(dbA, allowedTriggerSources = setOf("reader", "manual")) != null) claimedA++ }
            repeat(200) { if (claimWithLegacyCaseSql(dbA, allowedTriggerSources = null) != null) claimedA++ }
            val elapsedAMs = (System.nanoTime() - tA0) / 1_000_000.0

            val tB0 = System.nanoTime()
            var claimedB = 0
            repeat(50) { if (storeB.claimNextParseTask(allowedTriggerSources = setOf("reader")) != null) claimedB++ }
            repeat(50) { storeB.claimNextParseTask(allowedTriggerSources = setOf("reader")) }
            repeat(50) { if (storeB.claimNextParseTask(allowedTriggerSources = setOf("reader", "manual")) != null) claimedB++ }
            repeat(200) { if (storeB.claimNextParseTask(allowedTriggerSources = null) != null) claimedB++ }
            val elapsedBMs = (System.nanoTime() - tB0) / 1_000_000.0

            assertEquals(300, claimedA)
            assertEquals(300, claimedB)
            val speedup = if (elapsedBMs > 0.0) elapsedAMs / elapsedBMs else 0.0
            println(
                """
                ========================================================================
                [R5-P2-7 QUEUE CLAIM A/B BENCHMARK (5,100 PENDING TASKS, 350 PROBES)]
                ------------------------------------------------------------------------
                Baseline A (CASE SQL, no claim idx) : ${"%.2f".format(elapsedAMs)} ms (${"%.3f".format(elapsedAMs / 350.0)} ms/probe)
                  EXPLAIN (all)    : ${legacyPlanAll.joinToString(" | ")}
                  EXPLAIN (reader) : ${legacyPlanReader.joinToString(" | ")}
                Tuned B (Per-source + claim idx)    : ${"%.2f".format(elapsedBMs)} ms (${"%.3f".format(elapsedBMs / 350.0)} ms/probe)
                  EXPLAIN (reader) : ${tunedPlanReader.joinToString(" | ")}
                  EXPLAIN (auto)   : ${tunedPlanAuto.joinToString(" | ")}
                Speedup (A / B)                     : ${"%.2f".format(speedup)}x
                ========================================================================
                """.trimIndent(),
            )
            assertTrue(
                "Tuned claimNextParseTask (${"%.2f".format(elapsedBMs)}ms) must measurably beat legacy CASE SQL (${"%.2f".format(elapsedAMs)}ms)",
                elapsedBMs < elapsedAMs,
            )
        } finally {
            dbA.close()
            dbB.close()
            runCatching { Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun `p2-7 ordering legacy compatibility on_demand low_disk minPriority and pre-R4 schema migration`() {
        val dir = Files.createTempDirectory("r5-p2-7-queue-compat-")
        val legacyDbPath = dir.resolve("pre-r4.sqlite")
        // 1. 模拟旧版数据库（library_tasks 尚无 trigger_source / stage / waiting_items 列），确认平滑升级不报 SQL 错误
        DriverManager.getConnection("jdbc:sqlite:$legacyDbPath").use { conn ->
            conn.createStatement().use { st ->
                st.executeUpdate(
                    """
                    create table library_tasks (
                      id text primary key,
                      task_type text not null,
                      target_id text not null default '',
                      target_name text not null default '',
                      priority integer not null default 50,
                      status text not null default 'pending',
                      retry_count integer not null default 0,
                      max_retries integer not null default 3,
                      total_items integer not null default 0,
                      processed_items integer not null default 0,
                      succeeded_items integer not null default 0,
                      failed_items integer not null default 0,
                      current_item text,
                      error_message text,
                      created_at integer not null,
                      started_at integer,
                      updated_at integer not null,
                      finished_at integer
                    )
                    """.trimIndent(),
                )
                // 插入两条旧版高优任务（无 trigger_source，升级后默认为 'auto'）
                st.executeUpdate(
                    "insert into library_tasks(id, task_type, target_id, target_name, priority, status, created_at, updated_at) " +
                        "values('legacy-reader', 'parse_book', 'b-lr', 'LegacyReader', 100, 'pending', 1000, 1000)"
                )
                st.executeUpdate(
                    "insert into library_tasks(id, task_type, target_id, target_name, priority, status, created_at, updated_at) " +
                        "values('legacy-manual', 'parse_book', 'b-lm', 'LegacyManual', 95, 'pending', 1001, 1001)"
                )
                st.executeUpdate(
                    "insert into library_tasks(id, task_type, target_id, target_name, priority, status, created_at, updated_at) " +
                        "values('legacy-auto', 'parse_book', 'b-la', 'LegacyAuto', 50, 'pending', 1002, 1002)"
                )
            }
        }

        val db = Database(legacyDbPath.toString())
        try {
            db.initialize("admin123456789")
            val store = LocalLibraryStore(db)

            // 再插入显式 reader / manual（含不同优先级与同优先级 FIFO）/ auto 与一个 scan pending 任务
            fun insertTask(id: String, type: String, priority: Int, source: String, createdAt: Long) {
                db.withWrite { conn ->
                    conn.prepareStatement(
                        "insert into library_tasks(id, task_type, target_id, target_name, priority, trigger_source, status, created_at, updated_at) " +
                            "values(?, ?, ?, ?, ?, ?, 'pending', ?, ?)"
                    ).use { st ->
                        st.setString(1, id)
                        st.setString(2, type)
                        st.setString(3, "target-$id")
                        st.setString(4, id)
                        st.setInt(5, priority)
                        st.setString(6, source)
                        st.setLong(7, createdAt)
                        st.setLong(8, createdAt)
                        st.executeUpdate()
                    }
                }
            }
            insertTask("scan-noise", "scan_incremental", 200, "reader", 500L)
            insertTask("r-late", "parse_book", 100, "reader", 2000L)
            insertTask("r-early", "parse_book", 100, "reader", 1500L)
            insertTask("m-75", "reparse_book", 75, "manual", 3000L)
            insertTask("m-70-a", "parse_book", 70, "manual", 3100L)
            insertTask("m-70-b", "parse_book", 70, "manual", 3200L)
            insertTask("m-55", "parse_book", 55, "manual", 3300L)
            insertTask("a-50-new", "parse_book", 50, "auto", 4000L)

            // 1) 低磁盘保护（仅 reader）：先拿显式 reader (FIFO)，再拿 legacy-reader (auto >= 100)，随后返回 null（跳过 manual 与 auto）
            assertEquals("r-early", store.claimNextParseTask(allowedTriggerSources = setOf("reader"))?.id)
            assertEquals("r-late", store.claimNextParseTask(allowedTriggerSources = setOf("reader"))?.id)
            assertEquals("legacy-reader", store.claimNextParseTask(allowedTriggerSources = setOf("reader"))?.id)
            assertNull("Low-disk reader-only mode must NOT claim manual or normal auto", store.claimNextParseTask(allowedTriggerSources = setOf("reader")))

            // 2) 按需模式（reader + manual）：按优先级降序 + FIFO 领取显式 manual，再领 legacy-manual (95)，最后跳过普通 auto
            assertEquals("m-75", store.claimNextParseTask(allowedTriggerSources = setOf("reader", "manual"))?.id)
            assertEquals("m-70-a", store.claimNextParseTask(allowedTriggerSources = setOf("reader", "manual"))?.id)
            assertEquals("m-70-b", store.claimNextParseTask(allowedTriggerSources = setOf("reader", "manual"))?.id)
            // 验证 minPriority 过滤：minPriority=70 时跳过 m-55，但能领到 legacy-manual (priority=95)
            assertEquals("legacy-manual", store.claimNextParseTask(minPriority = 70, allowedTriggerSources = setOf("reader", "manual"))?.id)
            assertEquals("m-55", store.claimNextParseTask(allowedTriggerSources = setOf("reader", "manual"))?.id)
            assertNull("on_demand mode must NOT claim normal auto tasks", store.claimNextParseTask(allowedTriggerSources = setOf("reader", "manual")))

            // 3) 正常模式（all）：按 FIFO 领取剩余普通 auto 任务（且不误领 scan-noise）
            assertEquals("legacy-auto", store.claimNextParseTask(allowedTriggerSources = null)?.id)
            assertEquals("a-50-new", store.claimNextParseTask(allowedTriggerSources = null)?.id)
            assertNull(store.claimNextParseTask(allowedTriggerSources = null))
        } finally {
            db.close()
            runCatching { Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
