package io.legado.server

import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/**
 * 本地书库数据访问层（Local Library Store）。
 *
 * 复用 [Database.withRead] / [Database.withWrite] 的受控单写入锁与读连接池，
 * 所有批量章节写入均采用事务批处理，所有列表查询均为服务端分页 + JOIN（零 N+1）。
 */
class LocalLibraryStore(private val database: Database) {

    /** 供性能与取消回归测试观测 `isTaskCanceled` 的数据库访问次数。 */
    internal val isTaskCanceledQueryCount = java.util.concurrent.atomic.AtomicLong(0L)
    internal val listChaptersCallCount = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var ftsAvailable: Boolean = false

    /** 初始化 SQLite FTS5 索引（仅 SQLite，失败时静默降级为普通索引 LIKE 查询）。 */
    fun initializeFts() {
        if (database.databaseEngine != DatabaseEngine.SQLITE) return
        runCatching {
            database.withWrite { db ->
                db.createStatement().use { st ->
                    st.execute(
                        """
                        create virtual table if not exists library_books_fts using fts5(
                            book_id unindexed,
                            title,
                            author,
                            category,
                            tokenize = 'unicode61'
                        )
                        """.trimIndent()
                    )
                }
            }
            ftsAvailable = true
        }.onFailure {
            ftsAvailable = false
        }
    }

    private fun upsertFts(db: Connection, bookId: String, title: String, author: String, category: String) {
        if (!ftsAvailable) return
        runCatching {
            db.prepareStatement("delete from library_books_fts where book_id = ?").use {
                it.setString(1, bookId)
                it.executeUpdate()
            }
            db.prepareStatement("insert into library_books_fts(book_id, title, author, category) values(?, ?, ?, ?)").use {
                it.setString(1, bookId)
                it.setString(2, title)
                it.setString(3, author)
                it.setString(4, category)
                it.executeUpdate()
            }
        }
    }

    // ==================== 设置读写 ====================

    fun getSettings(defaultRootDir: String): LocalLibrarySettings = database.withRead { db ->
        val map = mutableMapOf<String, String>()
        db.prepareStatement("select key, value from library_settings").use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    map[rs.getString(1)] = rs.getString(2)
                }
            }
        }
        LocalLibrarySettings(
            enabled = map["enabled"]?.toBooleanStrictOrNull() ?: true,
            scanRootDir = map["scanRootDir"]?.takeIf { it.isNotBlank() } ?: defaultRootDir,
            scanOnStartup = map["scanOnStartup"]?.toBooleanStrictOrNull() ?: true,
            autoScanEnabled = map["autoScanEnabled"]?.toBooleanStrictOrNull() ?: true,
            autoScanIntervalMinutes = (map["autoScanIntervalMinutes"]?.toIntOrNull() ?: 30).coerceIn(1, 1440),
            recursiveScan = map["recursiveScan"]?.toBooleanStrictOrNull() ?: true,
            incrementalScan = map["incrementalScan"]?.toBooleanStrictOrNull() ?: true,
            parseMode = map["parseMode"]?.takeIf { it in setOf("full", "on_demand", "hybrid") } ?: "hybrid",
            parseConcurrency = (map["parseConcurrency"]?.toIntOrNull() ?: 3).coerceIn(1, 4),
            maxFileSizeMb = (map["maxFileSizeMb"]?.toIntOrNull() ?: 100).coerceIn(1, 2048),
            fileStableWaitSeconds = (map["fileStableWaitSeconds"]?.toIntOrNull() ?: 60).coerceIn(0, 600),
            autoDeduplicate = map["autoDeduplicate"]?.toBooleanStrictOrNull() ?: true,
            autoCategorize = map["autoCategorize"]?.toBooleanStrictOrNull() ?: true,
            autoExtractCover = map["autoExtractCover"]?.toBooleanStrictOrNull() ?: true,
            autoAddToShelf = map["autoAddToShelf"]?.toBooleanStrictOrNull() ?: false,
            keepOriginalFiles = true, // 强制开启，禁止修改/删除原始文件
            maxRetries = (map["maxRetries"]?.toIntOrNull() ?: 3).coerceIn(0, 10),
            cacheQuotaGb = (map["cacheQuotaGb"]?.toDoubleOrNull() ?: 5.0).coerceIn(0.5, 500.0),
            minFreeDiskGb = (map["minFreeDiskGb"]?.toDoubleOrNull() ?: 10.0).coerceIn(0.0, 500.0),
            defaultPageSize = (map["defaultPageSize"]?.toIntOrNull() ?: 48).let {
                if (it in setOf(24, 48, 96, 192)) it else 48
            },
            customTocRegex = map["customTocRegex"] ?: "",
        )
    }

    fun saveSettings(settings: LocalLibrarySettings): LocalLibrarySettings = database.withWrite { db ->
        val safe = settings.copy(
            autoScanIntervalMinutes = settings.autoScanIntervalMinutes.coerceIn(1, 1440),
            parseMode = settings.parseMode.takeIf { it in setOf("full", "on_demand", "hybrid") } ?: "hybrid",
            parseConcurrency = settings.parseConcurrency.coerceIn(1, 4),
            maxFileSizeMb = settings.maxFileSizeMb.coerceIn(1, 2048),
            fileStableWaitSeconds = settings.fileStableWaitSeconds.coerceIn(0, 600),
            keepOriginalFiles = true,
            maxRetries = settings.maxRetries.coerceIn(0, 10),
            cacheQuotaGb = settings.cacheQuotaGb.coerceIn(0.5, 500.0),
            minFreeDiskGb = settings.minFreeDiskGb.coerceIn(0.0, 500.0),
            defaultPageSize = settings.defaultPageSize.takeIf { it in setOf(24, 48, 96, 192) } ?: 48,
        )
        val entries = mapOf(
            "enabled" to safe.enabled.toString(),
            "scanRootDir" to safe.scanRootDir,
            "scanOnStartup" to safe.scanOnStartup.toString(),
            "autoScanEnabled" to safe.autoScanEnabled.toString(),
            "autoScanIntervalMinutes" to safe.autoScanIntervalMinutes.toString(),
            "recursiveScan" to safe.recursiveScan.toString(),
            "incrementalScan" to safe.incrementalScan.toString(),
            "parseMode" to safe.parseMode,
            "parseConcurrency" to safe.parseConcurrency.toString(),
            "maxFileSizeMb" to safe.maxFileSizeMb.toString(),
            "fileStableWaitSeconds" to safe.fileStableWaitSeconds.toString(),
            "autoDeduplicate" to safe.autoDeduplicate.toString(),
            "autoCategorize" to safe.autoCategorize.toString(),
            "autoExtractCover" to safe.autoExtractCover.toString(),
            "autoAddToShelf" to safe.autoAddToShelf.toString(),
            "keepOriginalFiles" to "true",
            "maxRetries" to safe.maxRetries.toString(),
            "cacheQuotaGb" to safe.cacheQuotaGb.toString(),
            "minFreeDiskGb" to safe.minFreeDiskGb.toString(),
            "defaultPageSize" to safe.defaultPageSize.toString(),
            "customTocRegex" to safe.customTocRegex,
        )
        val now = System.currentTimeMillis()
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            db.prepareStatement(
                "insert into library_settings(key, value, updated_at) values(?, ?, ?) " +
                    "on conflict(key) do update set value = excluded.value, updated_at = excluded.updated_at"
            ).use { st ->
                for ((k, v) in entries) {
                    st.setString(1, k)
                    st.setString(2, v)
                    st.setLong(3, now)
                    st.addBatch()
                }
                st.executeBatch()
            }
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
        safe
    }

    fun getSettingRaw(key: String): String? = database.withRead { db ->
        db.prepareStatement("select value from library_settings where key = ?").use { st ->
            st.setString(1, key)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    fun putSettingRaw(key: String, value: String) = database.withWrite { db ->
        db.prepareStatement(
            "insert into library_settings(key, value, updated_at) values(?, ?, ?) " +
                "on conflict(key) do update set value = excluded.value, updated_at = excluded.updated_at"
        ).use { st ->
            st.setString(1, key)
            st.setString(2, value)
            st.setLong(3, System.currentTimeMillis())
            st.executeUpdate()
        }
    }

    // ==================== 书籍与文件索引 CRUD ====================

    data class FileRecord(
        val id: Long,
        val bookId: String,
        val relativePath: String,
        val fileName: String,
        val folderPath: String,
        val format: String,
        val fileSize: Long,
        val fileMtime: Long,
        val sha256: String?,
        val status: String,
        val isPrimary: Boolean,
        val lastSeenAt: Long,
    )

    fun listAllFileRecords(): List<FileRecord> = database.withRead { db ->
        val list = mutableListOf<FileRecord>()
        db.prepareStatement(
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at from library_files"
        ).use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(readFileRecord(rs))
                }
            }
        }
        list
    }

    /** 仅加载当前扫描范围的文件记录，避免多目录书库全量扫描时把无关索引也复制进内存。 */
    fun listFileRecordsUnderPrefix(prefix: String): List<FileRecord> = database.withRead { db ->
        val normalized = prefix.replace('\\', '/').trim('/')
        val sql = if (normalized.isBlank()) {
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at from library_files"
        } else {
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at from library_files where relative_path = ? or relative_path like ? escape '\\'"
        }
        val list = mutableListOf<FileRecord>()
        db.prepareStatement(sql).use { st ->
            if (normalized.isNotBlank()) {
                st.setString(1, normalized)
                st.setString(2, "${escapeLikeLiteral(normalized)}/%")
            }
            st.executeQuery().use { rs ->
                while (rs.next()) list.add(readFileRecord(rs))
            }
        }
        list
    }

    fun findFileByRelativePath(relativePath: String): FileRecord? = database.withRead { db ->
        db.prepareStatement(
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at from library_files where relative_path = ?"
        ).use { st ->
            st.setString(1, relativePath)
            st.executeQuery().use { rs -> if (rs.next()) readFileRecord(rs) else null }
        }
    }

    fun findPrimaryFileForBook(bookId: String): FileRecord? = database.withRead { db ->
        db.prepareStatement(
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at " +
                "from library_files where book_id = ? " +
                "order by case when status = 'active' then 0 when status = 'duplicate' then 1 when status != 'missing' then 2 else 3 end, " +
                "is_primary desc, id asc limit 1"
        ).use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs -> if (rs.next()) readFileRecord(rs) else null }
        }
    }

    fun listNonMissingFilesForBook(bookId: String): List<FileRecord> = database.withRead { db ->
        val list = mutableListOf<FileRecord>()
        db.prepareStatement(
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at " +
                "from library_files where book_id = ? and status != 'missing' " +
                "order by case when status = 'active' then 0 else 1 end, is_primary desc, id asc"
        ).use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs ->
                while (rs.next()) list.add(readFileRecord(rs))
            }
        }
        list
    }

    internal fun escapeLikeLiteral(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\', '%', '_' -> {
                    append('\\')
                    append(ch)
                }
                else -> append(ch)
            }
        }
    }

    fun countNonMissingFilesUnderPrefix(prefix: String): Long = database.withRead { db ->
        val sql = if (prefix.isBlank()) {
            "select count(*) from library_files where status != 'missing'"
        } else {
            "select count(*) from library_files where status != 'missing' and (relative_path like ? escape '\\' or folder_path = ?)"
        }
        db.prepareStatement(sql).use { st ->
            if (prefix.isNotBlank()) {
                val clean = prefix.replace('\\', '/').trim('/')
                st.setString(1, "${escapeLikeLiteral(clean)}/%")
                st.setString(2, clean)
            }
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    fun listFilesForBook(bookId: String): List<LocalLibraryFileInfo> = database.withRead { db ->
        val list = mutableListOf<LocalLibraryFileInfo>()
        db.prepareStatement(
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at " +
                "from library_files where book_id = ? order by is_primary desc, id asc"
        ).use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val r = readFileRecord(rs)
                    list.add(
                        LocalLibraryFileInfo(
                            id = r.id,
                            bookId = r.bookId,
                            relativePath = r.relativePath,
                            fileName = r.fileName,
                            folderPath = r.folderPath,
                            format = r.format,
                            fileSize = r.fileSize,
                            fileMtime = r.fileMtime,
                            sha256 = r.sha256,
                            status = r.status,
                            isPrimary = r.isPrimary,
                            lastSeenAt = r.lastSeenAt,
                        )
                    )
                }
            }
        }
        list
    }

    fun findFilesBySha256(sha256: String): List<FileRecord> = database.withRead { db ->
        val list = mutableListOf<FileRecord>()
        db.prepareStatement(
            "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at " +
                "from library_files where sha256 = ? order by is_primary desc, id asc"
        ).use { st ->
            st.setString(1, sha256)
            st.executeQuery().use { rs ->
                while (rs.next()) list.add(readFileRecord(rs))
            }
        }
        list
    }

    private fun readFileRecord(rs: ResultSet) = FileRecord(
        id = rs.getLong(1),
        bookId = rs.getString(2),
        relativePath = rs.getString(3),
        fileName = rs.getString(4),
        folderPath = rs.getString(5) ?: "",
        format = rs.getString(6) ?: "txt",
        fileSize = rs.getLong(7),
        fileMtime = rs.getLong(8),
        sha256 = rs.getString(9),
        status = rs.getString(10) ?: "active",
        isPrimary = rs.getInt(11) != 0,
        lastSeenAt = rs.getLong(12),
    )

    /** 新增扫描书籍及对应文件索引记录。 */
    fun insertScannedBook(
        bookId: String,
        title: String,
        author: String,
        category: String,
        versionTag: String,
        format: String,
        fileSize: Long,
        fileMtime: Long,
        sha256: String?,
        relativePath: String,
        fileName: String,
        folderPath: String,
        coverKey: String?,
        coverContentType: String?,
        parseStatus: String = "pending",
    ) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val bookUrl = "local://lib/$bookId"
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            db.prepareStatement(
                """
                insert into library_books(
                    id, book_url, source_type, title, author, category, version_tag, format,
                    cover_key, cover_content_type, file_size, parse_status, file_mtime,
                    content_hash, content_version, added_at, updated_at
                ) values(?, ?, 'scan', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setString(1, bookId)
                st.setString(2, bookUrl)
                st.setString(3, title)
                st.setString(4, author)
                st.setString(5, category)
                st.setString(6, versionTag)
                st.setString(7, format)
                st.setString(8, coverKey)
                st.setString(9, coverContentType)
                st.setLong(10, fileSize)
                st.setString(11, parseStatus)
                st.setLong(12, fileMtime)
                st.setString(13, sha256)
                st.setLong(14, now)
                st.setLong(15, now)
                st.executeUpdate()
            }
            db.prepareStatement(
                """
                insert into library_files(
                    book_id, relative_path, file_name, folder_path, format,
                    file_size, file_mtime, sha256, status, is_primary, last_seen_at, created_at, updated_at
                ) values(?, ?, ?, ?, ?, ?, ?, ?, 'active', 1, ?, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setString(1, bookId)
                st.setString(2, relativePath)
                st.setString(3, fileName)
                st.setString(4, folderPath)
                st.setString(5, format)
                st.setLong(6, fileSize)
                st.setLong(7, fileMtime)
                st.setString(8, sha256)
                st.setLong(9, now)
                st.setLong(10, now)
                st.setLong(11, now)
                st.executeUpdate()
            }
            upsertFts(db, bookId, title, author, category)
            val insertedFileId = db.prepareStatement("select id from library_files where relative_path = ?").use { st ->
                st.setString(1, relativePath)
                st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
            db.commit()
            insertedFileId
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }

    /** 文件重命名或移动：更新路径与分类（保留原书籍 ID、阅读记录和用户手动编辑的信息）。 */
    fun updateFileMovedOrRenamed(
        fileId: Long,
        bookId: String,
        newRelativePath: String,
        newFileName: String,
        newFolderPath: String,
        fileSize: Long,
        fileMtime: Long,
        sha256: String?,
        newMeta: LocalLibraryMetadata.ExtractedMeta?,
        autoCategorize: Boolean,
    ) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            val hasOtherActivePrimary = db.prepareStatement(
                "select 1 from library_files where book_id = ? and id != ? and is_primary = 1 and status = 'active' limit 1"
            ).use { st ->
                st.setString(1, bookId)
                st.setLong(2, fileId)
                st.executeQuery().use { it.next() }
            }
            val nextStatus = if (hasOtherActivePrimary) "duplicate" else "active"
            val nextIsPrimary = if (hasOtherActivePrimary) 0 else 1
            if (nextIsPrimary == 1) {
                db.prepareStatement("update library_files set is_primary = 0 where book_id = ? and id != ?").use { st ->
                    st.setString(1, bookId)
                    st.setLong(2, fileId)
                    st.executeUpdate()
                }
            }
            db.prepareStatement(
                """
                update library_files
                set relative_path = ?, file_name = ?, folder_path = ?, file_size = ?, file_mtime = ?,
                    sha256 = coalesce(?, sha256), status = ?, is_primary = ?, last_seen_at = ?, updated_at = ?
                where id = ?
                """.trimIndent()
            ).use { st ->
                st.setString(1, newRelativePath)
                st.setString(2, newFileName)
                st.setString(3, newFolderPath)
                st.setLong(4, fileSize)
                st.setLong(5, fileMtime)
                st.setString(6, sha256)
                st.setString(7, nextStatus)
                st.setInt(8, nextIsPrimary)
                st.setLong(9, now)
                st.setLong(10, now)
                st.setLong(11, fileId)
                st.executeUpdate()
            }
            // 若书籍之前标记为 missing，自动恢复为 parsed 或 pending
            var manualEdited = false
            var currentTitle = ""
            var currentAuthor = ""
            var currentCategory = ""
            var chapterCount = 0
            var parseStatus = "pending"
            db.prepareStatement("select manual_edited, title, author, category, chapter_count, parse_status from library_books where id = ?").use { st ->
                st.setString(1, bookId)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        manualEdited = rs.getInt(1) != 0
                        currentTitle = rs.getString(2) ?: ""
                        currentAuthor = rs.getString(3) ?: ""
                        currentCategory = rs.getString(4) ?: ""
                        chapterCount = rs.getInt(5)
                        parseStatus = rs.getString(6) ?: "pending"
                    }
                }
            }
            val restoredStatus = if (parseStatus == "missing") {
                if (chapterCount > 0) "parsed" else "pending"
            } else parseStatus
            val finalCategory = if (!manualEdited && autoCategorize && newMeta != null) {
                newMeta.category.ifBlank { newFolderPath }
            } else currentCategory

            db.prepareStatement(
                "update library_books set parse_status = ?, category = ?, file_mtime = ?, updated_at = ? where id = ?"
            ).use { st ->
                st.setString(1, restoredStatus)
                st.setString(2, finalCategory)
                st.setLong(3, fileMtime)
                st.setLong(4, now)
                st.setString(5, bookId)
                st.executeUpdate()
            }
            upsertFts(db, bookId, currentTitle, currentAuthor, finalCategory)
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }

    /** 标记文件已触达并同步未变内容的 mtime/size，避免后续扫描重复计算 SHA256；若原书缺失或无主文件则自动恢复为主文件。 */
    fun touchFileActive(
        fileId: Long,
        bookId: String,
        now: Long,
        fileSize: Long? = null,
        fileMtime: Long? = null,
        keepDuplicateStatus: Boolean = false,
    ) = database.withWrite { db ->
        val hasOtherActivePrimary = db.prepareStatement(
            "select 1 from library_files where book_id = ? and id != ? and is_primary = 1 and status = 'active' limit 1"
        ).use { st ->
            st.setString(1, bookId)
            st.setLong(2, fileId)
            st.executeQuery().use { it.next() }
        }
        val shouldBePrimary = !hasOtherActivePrimary || !keepDuplicateStatus
        val nextStatus = if (shouldBePrimary) "active" else "duplicate"
        val nextIsPrimary = if (shouldBePrimary) 1 else 0
        if (shouldBePrimary) {
            db.prepareStatement("update library_files set is_primary = 0 where book_id = ? and id != ?").use { st ->
                st.setString(1, bookId)
                st.setLong(2, fileId)
                st.executeUpdate()
            }
        }
        if (fileSize != null && fileMtime != null) {
            db.prepareStatement(
                "update library_files set status = ?, is_primary = ?, file_size = ?, file_mtime = ?, last_seen_at = ?, updated_at = ? where id = ?"
            ).use {
                it.setString(1, nextStatus)
                it.setInt(2, nextIsPrimary)
                it.setLong(3, fileSize)
                it.setLong(4, fileMtime)
                it.setLong(5, now)
                it.setLong(6, now)
                it.setLong(7, fileId)
                it.executeUpdate()
            }
            if (shouldBePrimary) {
                db.prepareStatement(
                    "update library_books set file_mtime = ?, updated_at = ?, " +
                        "parse_status = case when parse_status = 'missing' then (case when chapter_count > 0 then 'parsed' else 'pending' end) else parse_status end " +
                        "where id = ?"
                ).use {
                    it.setLong(1, fileMtime)
                    it.setLong(2, now)
                    it.setString(3, bookId)
                    it.executeUpdate()
                }
            }
        } else {
            db.prepareStatement("update library_files set status = ?, is_primary = ?, last_seen_at = ? where id = ?").use {
                it.setString(1, nextStatus)
                it.setInt(2, nextIsPrimary)
                it.setLong(3, now)
                it.setLong(4, fileId)
                it.executeUpdate()
            }
            db.prepareStatement(
                "update library_books set parse_status = case when chapter_count > 0 then 'parsed' else 'pending' end, updated_at = ? " +
                    "where id = ? and parse_status = 'missing'"
            ).use {
                it.setLong(1, now)
                it.setString(2, bookId)
                it.executeUpdate()
            }
        }
    }

    /** 附加精确重复文件路径到已有书籍（不重复解析），并写入 library_files。 */
    fun attachExactDuplicateFile(
        primaryBookId: String,
        relativePath: String,
        fileName: String,
        folderPath: String,
        format: String,
        fileSize: Long,
        fileMtime: Long,
        sha256: String,
    ) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        db.prepareStatement(
            """
            insert into library_files(
                book_id, relative_path, file_name, folder_path, format,
                file_size, file_mtime, sha256, status, is_primary, last_seen_at, created_at, updated_at
            ) values(?, ?, ?, ?, ?, ?, ?, ?, 'duplicate', 0, ?, ?, ?)
            on conflict(relative_path) do update set
                book_id = excluded.book_id,
                file_size = excluded.file_size,
                file_mtime = excluded.file_mtime,
                sha256 = excluded.sha256,
                status = 'duplicate',
                is_primary = 0,
                last_seen_at = excluded.last_seen_at,
                updated_at = excluded.updated_at
            """.trimIndent()
        ).use { st ->
            st.setString(1, primaryBookId)
            st.setString(2, relativePath)
            st.setString(3, fileName)
            st.setString(4, folderPath)
            st.setString(5, format)
            st.setLong(6, fileSize)
            st.setLong(7, fileMtime)
            st.setString(8, sha256)
            st.setLong(9, now)
            st.setLong(10, now)
            st.setLong(11, now)
            st.executeUpdate()
        }
    }

    /**
     * 重复文件内容发生变化后，自动拆分为独立新书籍（绝不修改原书籍任何字段、章节或阅读进度）。
     */
    fun detachFileToNewBook(
        fileId: Long,
        newBookId: String,
        title: String,
        author: String,
        category: String,
        versionTag: String,
        format: String,
        fileSize: Long,
        fileMtime: Long,
        sha256: String?,
        coverKey: String?,
        coverContentType: String?,
        parseStatus: String = "pending",
    ) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val bookUrl = "local://lib/$newBookId"
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            db.prepareStatement(
                """
                insert into library_books(
                    id, book_url, source_type, title, author, category, version_tag, format,
                    cover_key, cover_content_type, file_size, parse_status, file_mtime,
                    content_hash, content_version, added_at, updated_at
                ) values(?, ?, 'scan', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                """.trimIndent()
            ).use { st ->
                st.setString(1, newBookId)
                st.setString(2, bookUrl)
                st.setString(3, title)
                st.setString(4, author)
                st.setString(5, category)
                st.setString(6, versionTag)
                st.setString(7, format)
                st.setString(8, coverKey)
                st.setString(9, coverContentType)
                st.setLong(10, fileSize)
                st.setString(11, parseStatus)
                st.setLong(12, fileMtime)
                st.setString(13, sha256)
                st.setLong(14, now)
                st.setLong(15, now)
                st.executeUpdate()
            }
            db.prepareStatement(
                """
                update library_files
                set book_id = ?, file_size = ?, file_mtime = ?, sha256 = ?,
                    status = 'active', is_primary = 1, last_seen_at = ?, updated_at = ?
                where id = ?
                """.trimIndent()
            ).use { st ->
                st.setString(1, newBookId)
                st.setLong(2, fileSize)
                st.setLong(3, fileMtime)
                st.setString(4, sha256)
                st.setLong(5, now)
                st.setLong(6, now)
                st.setLong(7, fileId)
                st.executeUpdate()
            }
            upsertFts(db, newBookId, title, author, category)
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }

    /** 将内容变化后的副本改挂到另一个哈希匹配的已有书籍上，不触碰原书籍。 */
    fun reassignFileToExistingBook(
        fileId: Long,
        targetBookId: String,
        fileSize: Long,
        fileMtime: Long,
        sha256: String,
    ) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        db.prepareStatement(
            """
            update library_files
            set book_id = ?, file_size = ?, file_mtime = ?, sha256 = ?,
                status = 'duplicate', is_primary = 0, last_seen_at = ?, updated_at = ?
            where id = ?
            """.trimIndent()
        ).use { st ->
            st.setString(1, targetBookId)
            st.setLong(2, fileSize)
            st.setLong(3, fileMtime)
            st.setString(4, sha256)
            st.setLong(5, now)
            st.setLong(6, now)
            st.setLong(7, fileId)
            st.executeUpdate()
        }
    }

    /**
     * 记录文件内容变化或同内容重建：更新 size/mtime/hash、递增 content_version、清空过期章节索引。
     * - [resetManualEncoding] 为 true（文件内容真正替换）时清空旧编码与手动编码标记，按新内容重新检测；
     * - [resetManualEncoding] 为 false（相同内容哈希的全量重建）时保留用户手动指定的编码覆盖。
     */
    fun markFileModifiedForReparse(
        fileId: Long,
        bookId: String,
        fileSize: Long,
        fileMtime: Long,
        sha256: String?,
        resetManualEncoding: Boolean = true,
    ) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            db.prepareStatement(
                "update library_files set file_size = ?, file_mtime = ?, sha256 = ?, status = 'active', is_primary = 1, last_seen_at = ?, updated_at = ? where id = ?"
            ).use { st ->
                st.setLong(1, fileSize)
                st.setLong(2, fileMtime)
                st.setString(3, sha256)
                st.setLong(4, now)
                st.setLong(5, now)
                st.setLong(6, fileId)
                st.executeUpdate()
            }
            // 清除旧版本章节索引，杜绝 content_version 与 file_version 错位时读到旧索引
            db.prepareStatement("delete from library_chapters where book_id = ?").use { st ->
                st.setString(1, bookId)
                st.executeUpdate()
            }
            val updateBookSql = if (resetManualEncoding) {
                "update library_books set file_size = ?, file_mtime = ?, content_hash = ?, content_version = content_version + 1, toc_revision = '', " +
                    "encoding = '', manual_encoding = 0, chapter_count = 0, word_count = 0, parse_status = 'pending', parse_error = null, retry_count = 0, updated_at = ? where id = ?"
            } else {
                "update library_books set file_size = ?, file_mtime = ?, content_hash = ?, content_version = content_version + 1, toc_revision = '', " +
                    "chapter_count = 0, word_count = 0, parse_status = 'pending', parse_error = null, retry_count = 0, updated_at = ? where id = ?"
            }
            db.prepareStatement(updateBookSql).use { st ->
                st.setLong(1, fileSize)
                st.setLong(2, fileMtime)
                st.setString(3, sha256)
                st.setLong(4, now)
                st.setString(5, bookId)
                st.executeUpdate()
            }
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }

    /** P1-9：经 SHA256 哈希校验确认后，将历史相对路径显式迁移为相对授权根目录的规范路径。 */
    fun updateLegacyFileCanonicalPath(fileId: Long, newRelativePath: String, newFolderPath: String): Boolean = database.withWrite { db ->
        val conflict = db.prepareStatement("select 1 from library_files where relative_path = ? and id != ? limit 1").use { st ->
            st.setString(1, newRelativePath)
            st.setLong(2, fileId)
            st.executeQuery().use { it.next() }
        }
        if (conflict) return@withWrite false
        val now = System.currentTimeMillis()
        val updated = db.prepareStatement(
            "update library_files set relative_path = ?, folder_path = ?, updated_at = ? where id = ?"
        ).use { st ->
            st.setString(1, newRelativePath)
            st.setString(2, newFolderPath)
            st.setLong(3, now)
            st.setLong(4, fileId)
            st.executeUpdate()
        }
        updated > 0
    }

    /**
     * 标记未见到的文件为缺失；若某书的主文件缺失但仍有有效副本，自动将有效副本提升为主文件（active + is_primary=1）；
     * 只有当该书所有文件均缺失时才将书籍标记为 missing（并保留阅读记录与书签）。
     */
    fun markFilesMissing(missingFileIds: List<Long>) {
        if (missingFileIds.isEmpty()) return
        database.withWrite { db ->
            val now = System.currentTimeMillis()
            val affectedBooks = mutableSetOf<String>()
            val prevAutoCommit = db.autoCommit
            db.autoCommit = false
            try {
                db.prepareStatement("select book_id from library_files where id = ?").use { q ->
                    db.prepareStatement("update library_files set status = 'missing', is_primary = 0, updated_at = ? where id = ?").use { upd ->
                        for (fid in missingFileIds) {
                            q.setLong(1, fid)
                            q.executeQuery().use { rs ->
                                if (rs.next()) affectedBooks.add(rs.getString(1))
                            }
                            upd.setLong(1, now)
                            upd.setLong(2, fid)
                            upd.addBatch()
                        }
                        upd.executeBatch()
                    }
                }
                for (bookId in affectedBooks) {
                    val hasActivePrimary = db.prepareStatement(
                        "select 1 from library_files where book_id = ? and status = 'active' and is_primary = 1 limit 1"
                    ).use { st ->
                        st.setString(1, bookId)
                        st.executeQuery().use { it.next() }
                    }
                    if (!hasActivePrimary) {
                        val survivor = db.prepareStatement(
                            "select id, file_size, file_mtime from library_files where book_id = ? and status != 'missing' order by is_primary desc, id asc limit 1"
                        ).use { st ->
                            st.setString(1, bookId)
                            st.executeQuery().use { rs ->
                                if (rs.next()) Triple(rs.getLong(1), rs.getLong(2), rs.getLong(3)) else null
                            }
                        }
                        if (survivor != null) {
                            // 自动提升有效副本为主文件
                            db.prepareStatement(
                                "update library_files set status = 'active', is_primary = 1, updated_at = ? where id = ?"
                            ).use { st ->
                                st.setLong(1, now)
                                st.setLong(2, survivor.first)
                                st.executeUpdate()
                            }
                            db.prepareStatement(
                                "update library_books set file_size = ?, file_mtime = ?, updated_at = ? where id = ?"
                            ).use { st ->
                                st.setLong(1, survivor.second)
                                st.setLong(2, survivor.third)
                                st.setLong(3, now)
                                st.setString(4, bookId)
                                st.executeUpdate()
                            }
                        } else {
                            db.prepareStatement("update library_books set parse_status = 'missing', updated_at = ? where id = ?").use { st ->
                                st.setLong(1, now)
                                st.setString(2, bookId)
                                st.executeUpdate()
                            }
                        }
                    }
                }
                db.commit()
            } catch (t: Throwable) {
                runCatching { db.rollback() }
                throw t
            } finally {
                db.autoCommit = prevAutoCommit
            }
        }
    }

    /** 自动将指定有效副本提升为主文件（可选同时把已消失的旧文件标记为 missing）。 */
    fun promoteFileAsPrimary(
        bookId: String,
        newPrimaryFileId: Long,
        missingFileIds: List<Long> = emptyList(),
    ): FileRecord? =
        database.withWrite { db ->
            val now = System.currentTimeMillis()
            val prevAutoCommit = db.autoCommit
            db.autoCommit = false
            try {
                for (mid in missingFileIds) {
                    db.prepareStatement("update library_files set status = 'missing', is_primary = 0, updated_at = ? where id = ?").use { st ->
                        st.setLong(1, now)
                        st.setLong(2, mid)
                        st.executeUpdate()
                    }
                }
                db.prepareStatement("update library_files set is_primary = 0 where book_id = ? and id != ?").use { st ->
                    st.setString(1, bookId)
                    st.setLong(2, newPrimaryFileId)
                    st.executeUpdate()
                }
                db.prepareStatement(
                    "update library_files set status = 'active', is_primary = 1, last_seen_at = ?, updated_at = ? where id = ?"
                ).use { st ->
                    st.setLong(1, now)
                    st.setLong(2, now)
                    st.setLong(3, newPrimaryFileId)
                    st.executeUpdate()
                }
                val promoted = db.prepareStatement(
                    "select id, book_id, relative_path, file_name, folder_path, format, file_size, file_mtime, sha256, status, is_primary, last_seen_at from library_files where id = ?"
                ).use { st ->
                    st.setLong(1, newPrimaryFileId)
                    st.executeQuery().use { rs -> if (rs.next()) readFileRecord(rs) else null }
                }
                if (promoted != null) {
                    db.prepareStatement(
                        "update library_books set file_size = ?, file_mtime = ?, " +
                            "parse_status = case when parse_status = 'missing' then (case when chapter_count > 0 then 'parsed' else 'pending' end) else parse_status end, " +
                            "updated_at = ? where id = ?"
                    ).use { st ->
                        st.setLong(1, promoted.fileSize)
                        st.setLong(2, promoted.fileMtime)
                        st.setLong(3, now)
                        st.setString(4, bookId)
                        st.executeUpdate()
                    }
                }
                db.commit()
                promoted
            } catch (t: Throwable) {
                runCatching { db.rollback() }
                throw t
            } finally {
                db.autoCommit = prevAutoCommit
            }
        }

    fun getBookContentVersion(bookId: String): Int = database.withRead { db ->
        db.prepareStatement("select content_version from library_books where id = ?").use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 1 }
        }
    }

    enum class SaveParseOutcome {
        COMMITTED,
        STALE_VERSION,
        CANCELED,
        NOT_FOUND,
    }

    data class CandidateFileUpdate(
        val fileId: Long,
        val fileSize: Long,
        val fileMtime: Long,
        val sha256: String?,
        val resetManualEncoding: Boolean = true,
    )

    /**
     * P0-1 & P0-3：批量事务保存解析结果（章节索引 + 元数据 + 封面）。
     * - 在 SQLite 写事务内再次校验 `expectedContentVersion`、编码/目录正则快照与任务取消状态，不一致/已取消则回滚并丢弃旧结果；
     * - 支持 [candidateFileUpdate] 在校验通过后才原子切换文件元数据、递增 `content_version` 并替换章节索引；
     * - 支持 `onBeforeCommit` 回调在写锁保护下执行 EPUB 临时目录原子切换，并在提交异常时调用 `onAfterRollback` 回滚缓存。
     * - 用户手动编辑过的字段绝不被覆盖。
     */
    fun saveParseResult(
        bookId: String,
        indexResult: LocalLibraryParser.IndexResult,
        coverKey: String?,
        coverContentType: String?,
        expectedContentVersion: Int? = null,
        expectedManualEncoding: Boolean? = null,
        expectedManualEncodingValue: String? = null,
        expectedCustomTocRegex: String? = null,
        candidateFileUpdate: CandidateFileUpdate? = null,
        taskId: String? = null,
        isExternalCanceled: (() -> Boolean)? = null,
        onBeforeCommit: (() -> Unit)? = null,
        onAfterRollback: (() -> Unit)? = null,
    ): SaveParseOutcome = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        var preCommitRan = false
        try {
            if (isExternalCanceled?.invoke() == true) {
                runCatching { db.rollback() }
                return@withWrite SaveParseOutcome.CANCELED
            }
            if (taskId != null) {
                val canceled = db.prepareStatement("select status from library_tasks where id = ?").use { st ->
                    st.setString(1, taskId)
                    st.executeQuery().use { rs -> rs.next() && rs.getString(1) == "canceled" }
                }
                if (canceled) {
                    runCatching { db.rollback() }
                    return@withWrite SaveParseOutcome.CANCELED
                }
            }

            var manualEdited = false
            var curTitle = ""
            var curAuthor = ""
            var curIntro: String? = null
            var curCategory = ""
            var curCoverKey: String? = null
            var curCoverType: String? = null
            var contentVersion = 1
            var curManualEncoding = false
            var curEncoding = ""
            var curCustomRegex: String? = null

            val exists = db.prepareStatement(
                "select manual_edited, title, author, intro, category, cover_key, cover_content_type, content_version, manual_encoding, encoding, custom_toc_regex from library_books where id = ?"
            ).use { st ->
                st.setString(1, bookId)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        manualEdited = rs.getInt(1) != 0
                        curTitle = rs.getString(2) ?: ""
                        curAuthor = rs.getString(3) ?: ""
                        curIntro = rs.getString(4)
                        curCategory = rs.getString(5) ?: ""
                        curCoverKey = rs.getString(6)
                        curCoverType = rs.getString(7)
                        contentVersion = rs.getInt(8)
                        curManualEncoding = rs.getInt(9) != 0
                        curEncoding = rs.getString(10) ?: ""
                        curCustomRegex = rs.getString(11)
                        true
                    } else false
                }
            }
            if (!exists) {
                runCatching { db.rollback() }
                return@withWrite SaveParseOutcome.NOT_FOUND
            }
            if (expectedContentVersion != null && contentVersion != expectedContentVersion) {
                runCatching { db.rollback() }
                return@withWrite SaveParseOutcome.STALE_VERSION
            }
            if (expectedManualEncoding != null && curManualEncoding != expectedManualEncoding) {
                runCatching { db.rollback() }
                return@withWrite SaveParseOutcome.STALE_VERSION
            }
            if (expectedManualEncoding == true && expectedManualEncodingValue != null && curEncoding != expectedManualEncodingValue) {
                runCatching { db.rollback() }
                return@withWrite SaveParseOutcome.STALE_VERSION
            }
            if (expectedCustomTocRegex != null && (curCustomRegex ?: "") != expectedCustomTocRegex) {
                runCatching { db.rollback() }
                return@withWrite SaveParseOutcome.STALE_VERSION
            }

            val nextContentVersion = if (candidateFileUpdate != null) contentVersion + 1 else contentVersion
            val nextManualEncoding = if (candidateFileUpdate?.resetManualEncoding == true) false else curManualEncoding

            if (candidateFileUpdate != null) {
                db.prepareStatement(
                    "update library_files set file_size = ?, file_mtime = ?, sha256 = ?, status = 'active', is_primary = 1, last_seen_at = ?, updated_at = ? where id = ?"
                ).use { st ->
                    st.setLong(1, candidateFileUpdate.fileSize)
                    st.setLong(2, candidateFileUpdate.fileMtime)
                    st.setString(3, candidateFileUpdate.sha256)
                    st.setLong(4, now)
                    st.setLong(5, now)
                    st.setLong(6, candidateFileUpdate.fileId)
                    st.executeUpdate()
                }
            }

            val finalTitle = if (manualEdited) curTitle else (indexResult.title?.takeIf { it.isNotBlank() } ?: curTitle)
            val finalAuthor = if (manualEdited) curAuthor else (indexResult.author?.takeIf { it.isNotBlank() } ?: curAuthor)
            val finalIntro = if (manualEdited && !curIntro.isNullOrBlank()) curIntro else (indexResult.intro ?: curIntro)
            val finalCoverKey = if (manualEdited && !curCoverKey.isNullOrBlank()) curCoverKey else (coverKey ?: curCoverKey)
            val finalCoverType = if (manualEdited && !curCoverKey.isNullOrBlank()) curCoverType else (coverContentType ?: curCoverType)

            db.prepareStatement("delete from library_chapters where book_id = ?").use { st ->
                st.setString(1, bookId)
                st.executeUpdate()
            }

            db.prepareStatement(
                """
                insert into library_chapters(
                    book_id, chapter_index, title, start_offset, end_offset, word_count, epub_href, encoding, file_version
                ) values(?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { st ->
                var batchCount = 0
                for (ch in indexResult.chapters) {
                    st.setString(1, bookId)
                    st.setInt(2, ch.index)
                    st.setString(3, ch.title)
                    st.setLong(4, ch.startOffset)
                    st.setLong(5, ch.endOffset)
                    st.setLong(6, ch.wordCount)
                    st.setString(7, ch.epubHref)
                    st.setString(8, indexResult.encoding)
                    st.setInt(9, nextContentVersion)
                    st.addBatch()
                    batchCount++
                    if (batchCount % 500 == 0) {
                        st.executeBatch()
                    }
                }
                if (batchCount % 500 != 0) {
                    st.executeBatch()
                }
            }

            val computedTocRevision = computeTocRevisionFromParsed(nextContentVersion, indexResult.chapters)

            if (candidateFileUpdate != null) {
                db.prepareStatement(
                    """
                    update library_books
                    set title = ?, author = ?, intro = ?, cover_key = ?, cover_content_type = ?,
                        file_size = ?, file_mtime = ?, content_hash = ?, content_version = ?, toc_revision = ?,
                        chapter_count = ?, word_count = ?, encoding = ?, manual_encoding = ?,
                        parse_status = 'parsed', parse_error = null, retry_count = 0, updated_at = ?
                    where id = ?
                    """.trimIndent()
                ).use { st ->
                    st.setString(1, finalTitle)
                    st.setString(2, finalAuthor)
                    st.setString(3, finalIntro)
                    st.setString(4, finalCoverKey)
                    st.setString(5, finalCoverType)
                    st.setLong(6, candidateFileUpdate.fileSize)
                    st.setLong(7, candidateFileUpdate.fileMtime)
                    st.setString(8, candidateFileUpdate.sha256)
                    st.setInt(9, nextContentVersion)
                    st.setString(10, computedTocRevision)
                    st.setInt(11, indexResult.chapters.size)
                    st.setLong(12, indexResult.totalWordCount)
                    st.setString(13, indexResult.encoding)
                    st.setInt(14, if (nextManualEncoding) 1 else 0)
                    st.setLong(15, now)
                    st.setString(16, bookId)
                    st.executeUpdate()
                }
            } else {
                db.prepareStatement(
                    """
                    update library_books
                    set title = ?, author = ?, intro = ?, cover_key = ?, cover_content_type = ?,
                        toc_revision = ?, chapter_count = ?, word_count = ?, encoding = ?,
                        parse_status = 'parsed', parse_error = null, updated_at = ?
                    where id = ?
                    """.trimIndent()
                ).use { st ->
                    st.setString(1, finalTitle)
                    st.setString(2, finalAuthor)
                    st.setString(3, finalIntro)
                    st.setString(4, finalCoverKey)
                    st.setString(5, finalCoverType)
                    st.setString(6, computedTocRevision)
                    st.setInt(7, indexResult.chapters.size)
                    st.setLong(8, indexResult.totalWordCount)
                    st.setString(9, indexResult.encoding)
                    st.setLong(10, now)
                    st.setString(11, bookId)
                    st.executeUpdate()
                }
            }

            // 同步更新已在书架上的封面与元信息
            val bookUrl = "local://lib/$bookId"
            db.prepareStatement(
                "update book_shelf set name = ?, author = ?, cover_key = coalesce(?, cover_key) where source_id = ? and book_url = ?"
            ).use { st ->
                st.setString(1, finalTitle)
                st.setString(2, finalAuthor.ifBlank { null })
                st.setString(3, finalCoverKey)
                st.setString(4, LocalBookParser.LOC_BOOK_SOURCE_ID)
                st.setString(5, bookUrl)
                st.executeUpdate()
            }

            upsertFts(db, bookId, finalTitle, finalAuthor, curCategory)

            // 提交前最后一次检查取消标记，再执行 EPUB 临时目录原子切换
            if (isExternalCanceled?.invoke() == true) {
                runCatching { db.rollback() }
                return@withWrite SaveParseOutcome.CANCELED
            }
            if (onBeforeCommit != null) {
                onBeforeCommit()
                preCommitRan = true
            }

            db.commit()
            SaveParseOutcome.COMMITTED
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            if (preCommitRan) {
                runCatching { onAfterRollback?.invoke() }
            }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }

    fun updateBookParseStatus(bookId: String, status: String, error: String? = null, incrementRetry: Boolean = false) =
        database.withWrite { db ->
            val now = System.currentTimeMillis()
            val sql = if (incrementRetry) {
                "update library_books set parse_status = ?, parse_error = ?, retry_count = retry_count + 1, updated_at = ? where id = ?"
            } else {
                "update library_books set parse_status = ?, parse_error = ?, updated_at = ? where id = ?"
            }
            db.prepareStatement(sql).use { st ->
                st.setString(1, status)
                st.setString(2, error?.take(1000))
                st.setLong(3, now)
                st.setString(4, bookId)
                st.executeUpdate()
            }
        }

    /** 仅记录候选新版本解析错误信息，不改写已提交的 parse_status（如 parsed）与章节数。 */
    fun updateBookParseErrorOnly(bookId: String, error: String?) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        db.prepareStatement("update library_books set parse_error = ?, updated_at = ? where id = ?").use { st ->
            st.setString(1, error?.take(1000))
            st.setLong(2, now)
            st.setString(3, bookId)
            st.executeUpdate()
        }
    }

    /** 与 LocalLibraryService.computeTocRevision 完全一致的目录修订号摘要，供解析落盘同一事务持久化。 */
    internal fun computeTocRevisionFromParsed(
        contentVersion: Int,
        chapters: List<LocalLibraryParser.IndexedChapter>,
    ): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("v$contentVersion:${chapters.size}:".toByteArray(java.nio.charset.StandardCharsets.UTF_8))
        for (ch in chapters) {
            val sig = "${ch.index}|${ch.title}|${ch.startOffset}|${ch.endOffset}|${ch.epubHref.orEmpty()}|$contentVersion\n"
            md.update(sig.toByteArray(java.nio.charset.StandardCharsets.UTF_8))
        }
        val shortHash = md.digest().take(6).joinToString("") { "%02x".format(it) }
        return "v$contentVersion:${chapters.size}:$shortHash"
    }

    /** 单行主键点查获取书籍当前 content_version 与已持久化的 toc_revision，避免翻章加载整本目录。 */
    fun getBookVersionAndTocRevision(bookId: String): Pair<Int, String> = database.withRead { db ->
        db.prepareStatement("select content_version, toc_revision from library_books where id = ?").use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs ->
                if (rs.next()) (rs.getInt(1) to (rs.getString(2) ?: "")) else (1 to "")
            }
        }
    }

    /** 老数据首次读取补算 toc_revision 后按版本条件写回，防止覆盖更新中的新版本。 */
    fun updateBookTocRevision(bookId: String, expectedContentVersion: Int, tocRevision: String) = database.withWrite { db ->
        db.prepareStatement(
            "update library_books set toc_revision = ? where id = ? and content_version = ?"
        ).use { st ->
            st.setString(1, tocRevision)
            st.setString(2, bookId)
            st.setInt(3, expectedContentVersion)
            st.executeUpdate()
        }
    }

    // ==================== 章节读取 ====================

    data class StoredChapter(
        val bookId: String,
        val chapterIndex: Int,
        val title: String,
        val startOffset: Long,
        val endOffset: Long,
        val wordCount: Long,
        val epubHref: String?,
        val encoding: String?,
        val fileVersion: Int,
    )

    fun listChapters(bookId: String): List<StoredChapter> {
        listChaptersCallCount.incrementAndGet()
        return database.withRead { db ->
            val list = mutableListOf<StoredChapter>()
            db.prepareStatement(
                "select book_id, chapter_index, title, start_offset, end_offset, word_count, epub_href, encoding, file_version " +
                    "from library_chapters where book_id = ? order by chapter_index asc"
            ).use { st ->
                st.setString(1, bookId)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(readStoredChapter(rs))
                    }
                }
            }
            list
        }
    }

    fun getChapter(bookId: String, chapterIndex: Int): StoredChapter? = database.withRead { db ->
        db.prepareStatement(
            "select book_id, chapter_index, title, start_offset, end_offset, word_count, epub_href, encoding, file_version " +
                "from library_chapters where book_id = ? and chapter_index = ?"
        ).use { st ->
            st.setString(1, bookId)
            st.setInt(2, chapterIndex)
            st.executeQuery().use { rs -> if (rs.next()) readStoredChapter(rs) else null }
        }
    }

    private fun readStoredChapter(rs: ResultSet) = StoredChapter(
        bookId = rs.getString(1),
        chapterIndex = rs.getInt(2),
        title = rs.getString(3),
        startOffset = rs.getLong(4),
        endOffset = rs.getLong(5),
        wordCount = rs.getLong(6),
        epubHref = rs.getString(7),
        encoding = rs.getString(8),
        fileVersion = rs.getInt(9),
    )

    // ==================== 服务端分页查询 ====================

    fun getBook(bookId: String): LocalLibraryBookItem? = database.withRead { db ->
        val sql = """
            select b.id, b.book_url, b.source_type, b.title, b.author, b.intro, b.category, b.version_tag,
                   b.format, b.cover_key, b.file_size, b.chapter_count, b.word_count, b.encoding,
                   b.parse_status, b.parse_error, b.retry_count, b.is_favorite, b.read_status,
                   b.last_read_at, b.last_chapter_index, b.last_chapter_name, b.manual_edited,
                   b.hidden_duplicate, b.primary_book_id, b.custom_toc_regex, b.file_mtime,
                   b.content_hash, b.added_at, b.updated_at,
                   case when s.book_url is not null then 1 else 0 end as in_shelf,
                   coalesce((select f.relative_path from library_files f where f.book_id = b.id order by case when f.status != 'missing' then 0 else 1 end, f.is_primary desc, f.id asc limit 1), '') as rel_path,
                   b.content_version,
                   b.manual_encoding
            from library_books b
            left join book_shelf s on s.source_id = ? and s.book_url = b.book_url
            where b.id = ?
        """.trimIndent()
        db.prepareStatement(sql).use { st ->
            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
            st.setString(2, bookId)
            st.executeQuery().use { rs -> if (rs.next()) mapBookRow(rs) else null }
        }
    }

    fun queryBooks(
        keyword: String? = null,
        searchField: String? = null, // all | title | author
        category: String? = null,
        folder: String? = null,
        format: String? = null,
        parseStatus: String? = null,
        readStatus: String? = null,
        favorite: Boolean? = null,
        inShelf: Boolean? = null,
        minWords: Long? = null,
        maxWords: Long? = null,
        minSizeBytes: Long? = null,
        maxSizeBytes: Long? = null,
        includeHiddenDuplicates: Boolean = false,
        sort: String = "added_desc",
        randomSeed: Long? = null,
        page: Int = 1,
        pageSize: Int = 48,
    ): LocalLibraryBookListResponse = database.withRead { db ->
        val safePageSize = pageSize.coerceIn(1, 200)
        val safePage = page.coerceAtLeast(1)

        val where = mutableListOf<String>()
        val params = mutableListOf<Any>()

        if (!includeHiddenDuplicates) {
            where.add("b.hidden_duplicate = 0")
        }

        val trimmedKw = keyword?.trim().orEmpty()
        if (trimmedKw.isNotEmpty()) {
            val likeParam = "%${escapeLikeLiteral(trimmedKw.lowercase())}%"
            when (searchField?.lowercase()) {
                "title" -> {
                    where.add("lower(b.title) like ? escape '\\'")
                    params.add(likeParam)
                }
                "author" -> {
                    where.add("lower(b.author) like ? escape '\\'")
                    params.add(likeParam)
                }
                else -> {
                    if (ftsAvailable && trimmedKw.length >= 2 && !trimmedKw.any { it in "\"'*():^%_\\" }) {
                        where.add(
                            "(b.id in (select book_id from library_books_fts where library_books_fts match ?) " +
                                "or lower(b.title) like ? escape '\\' or lower(b.author) like ? escape '\\' or lower(b.category) like ? escape '\\')"
                        )
                        params.add("\"$trimmedKw\"*")
                        params.add(likeParam)
                        params.add(likeParam)
                        params.add(likeParam)
                    } else {
                        where.add("(lower(b.title) like ? escape '\\' or lower(b.author) like ? escape '\\' or lower(b.category) like ? escape '\\')")
                        params.add(likeParam)
                        params.add(likeParam)
                        params.add(likeParam)
                    }
                }
            }
        }

        val trimmedCat = category?.trim().orEmpty()
        if (trimmedCat.isNotEmpty()) {
            if (trimmedCat == "__uncategorized__") {
                where.add("b.category = ''")
            } else {
                where.add("(b.category = ? or b.category like ? escape '\\')")
                params.add(trimmedCat)
                params.add("${escapeLikeLiteral(trimmedCat)}/%")
            }
        }

        val trimmedFolder = folder?.replace('\\', '/')?.trim('/')?.trim().orEmpty()
        if (trimmedFolder.isNotEmpty()) {
            if (trimmedFolder == "__root__") {
                where.add("exists (select 1 from library_files f where f.book_id = b.id and f.status != 'missing' and f.folder_path = '')")
            } else {
                where.add("exists (select 1 from library_files f where f.book_id = b.id and f.status != 'missing' and (f.folder_path = ? or f.folder_path like ? escape '\\'))")
                params.add(trimmedFolder)
                params.add("${escapeLikeLiteral(trimmedFolder)}/%")
            }
        }

        if (!format.isNullOrBlank() && format != "all") {
            where.add("lower(b.format) = ?")
            params.add(format.trim().lowercase())
        }
        if (!parseStatus.isNullOrBlank() && parseStatus != "all") {
            where.add("b.parse_status = ?")
            params.add(parseStatus.trim().lowercase())
        }
        if (!readStatus.isNullOrBlank() && readStatus != "all") {
            where.add("b.read_status = ?")
            params.add(readStatus.trim().lowercase())
        }
        if (favorite != null) {
            where.add("b.is_favorite = ?")
            params.add(if (favorite) 1 else 0)
        }
        if (inShelf != null) {
            where.add(if (inShelf) "s.book_url is not null" else "s.book_url is null")
        }
        if (minWords != null && minWords > 0L) {
            where.add("b.word_count >= ?")
            params.add(minWords)
        }
        if (maxWords != null && maxWords > 0L) {
            where.add("b.word_count <= ?")
            params.add(maxWords)
        }
        if (minSizeBytes != null && minSizeBytes > 0L) {
            where.add("b.file_size >= ?")
            params.add(minSizeBytes)
        }
        if (maxSizeBytes != null && maxSizeBytes > 0L) {
            where.add("b.file_size <= ?")
            params.add(maxSizeBytes)
        }

        val whereClause = if (where.isEmpty()) "" else "where " + where.joinToString(" and ")

        val countSql = """
            select count(*)
            from library_books b
            left join book_shelf s on s.source_id = ? and s.book_url = b.book_url
            $whereClause
        """.trimIndent()

        val total = db.prepareStatement(countSql).use { st ->
            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
            bindParams(st, params, startIdx = 2)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

        // P2-11：固定随机种子排序（同种子翻页严格全序、零重复零遗漏，换一批只需更换种子）
        val effectiveSeed: Long? = if (sort == "random") {
            val raw = randomSeed ?: System.currentTimeMillis()
            val absVal = if (raw == Long.MIN_VALUE) 1L else kotlin.math.abs(raw)
            val mod = absVal % 2_147_483_647L
            if (mod == 0L) 1L else mod
        } else null

        val orderByParams = mutableListOf<Any>()
        val orderBy = when (sort) {
            "last_read_desc" -> "b.last_read_at desc, b.added_at desc"
            "mtime_desc" -> "b.file_mtime desc, b.added_at desc"
            "size_desc" -> "b.file_size desc, b.title asc"
            "size_asc" -> "b.file_size asc, b.title asc"
            "title_asc" -> "lower(b.title) asc, b.id asc"
            "author_asc" -> "lower(b.author) asc, lower(b.title) asc"
            "words_desc" -> "b.word_count desc, b.file_size desc"
            "random" -> {
                val seed = effectiveSeed!!
                if (database.databaseEngine == DatabaseEngine.SQLITE) {
                    val mult = ((seed % 1_000_003L) * 2L) + 1L
                    val add = (seed * 265_443L) % 2_147_483_647L
                    orderByParams.add(mult)
                    orderByParams.add(add)
                    """
                    abs((((
                        (unicode(substr(b.id, 1, 1)) * 131 +
                         unicode(substr(b.id, 2, 1)) * 257 +
                         unicode(substr(b.id, 3, 1)) * 521 +
                         unicode(substr(b.id, 4, 1)) * 1031 +
                         unicode(substr(b.id, 5, 1)) * 2053 +
                         unicode(substr(b.id, 6, 1)) * 4099 +
                         unicode(substr(b.id, 7, 1)) * 8209 +
                         unicode(substr(b.id, 8, 1)) * 16411 +
                         unicode(substr(b.id, max(1, length(b.id) - 3), 1)) * 32771 +
                         unicode(substr(b.id, max(1, length(b.id) - 2), 1)) * 65537 +
                         unicode(substr(b.id, max(1, length(b.id) - 1), 1)) * 131101 +
                         unicode(substr(b.id, length(b.id), 1)) * 262147 +
                         ((b.rowid % 4000000) * 524287)) % 2147483647
                    ) * ? + ?) % 2147483647)) asc, b.id asc
                    """.trimIndent()
                } else {
                    orderByParams.add(seed.toString())
                    "md5(b.id || ?) asc, b.id asc"
                }
            }
            else -> "b.added_at desc, b.id desc"
        }

        val totalPages = if (total == 0L) 1 else ((total + safePageSize - 1) / safePageSize).toInt()
        val effectivePage = safePage.coerceAtMost(totalPages)
        val offset = (effectivePage - 1) * safePageSize
        val listSql = """
            select b.id, b.book_url, b.source_type, b.title, b.author, b.intro, b.category, b.version_tag,
                   b.format, b.cover_key, b.file_size, b.chapter_count, b.word_count, b.encoding,
                   b.parse_status, b.parse_error, b.retry_count, b.is_favorite, b.read_status,
                   b.last_read_at, b.last_chapter_index, b.last_chapter_name, b.manual_edited,
                   b.hidden_duplicate, b.primary_book_id, b.custom_toc_regex, b.file_mtime,
                   b.content_hash, b.added_at, b.updated_at,
                   case when s.book_url is not null then 1 else 0 end as in_shelf,
                   coalesce((select f.relative_path from library_files f where f.book_id = b.id order by case when f.status != 'missing' then 0 else 1 end, f.is_primary desc, f.id asc limit 1), '') as rel_path,
                   b.content_version,
                   b.manual_encoding
            from library_books b
            left join book_shelf s on s.source_id = ? and s.book_url = b.book_url
            $whereClause
            order by $orderBy
            limit ? offset ?
        """.trimIndent()

        val items = mutableListOf<LocalLibraryBookItem>()
        db.prepareStatement(listSql).use { st ->
            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
            var nextIdx = bindParams(st, params, startIdx = 2)
            nextIdx = bindParams(st, orderByParams, startIdx = nextIdx)
            st.setInt(nextIdx, safePageSize)
            st.setInt(nextIdx + 1, offset)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    items.add(mapBookRow(rs))
                }
            }
        }

        LocalLibraryBookListResponse(
            items = items,
            total = total,
            page = effectivePage,
            pageSize = safePageSize,
            totalPages = totalPages,
            randomSeed = effectiveSeed,
        )
    }

    private fun bindParams(st: java.sql.PreparedStatement, params: List<Any>, startIdx: Int): Int {
        var idx = startIdx
        for (p in params) {
            when (p) {
                is String -> st.setString(idx, p)
                is Int -> st.setInt(idx, p)
                is Long -> st.setLong(idx, p)
                else -> st.setString(idx, p.toString())
            }
            idx++
        }
        return idx
    }

    private fun mapBookRow(rs: ResultSet): LocalLibraryBookItem {
        val coverKey = rs.getString(10)?.takeIf { it.isNotBlank() }
        val chapterCount = rs.getInt(12)
        val lastIdx = rs.getInt(21)
        val readStatus = rs.getString(19) ?: "unread"
        val progress = when {
            readStatus == "finished" -> 1.0
            chapterCount <= 0 -> 0.0
            readStatus == "unread" && lastIdx == 0 -> 0.0
            else -> ((lastIdx + 1).toDouble() / chapterCount.toDouble()).coerceIn(0.0, 1.0)
        }
        return LocalLibraryBookItem(
            id = rs.getString(1),
            bookUrl = rs.getString(2),
            sourceType = rs.getString(3) ?: "scan",
            title = rs.getString(4) ?: "",
            author = rs.getString(5) ?: "",
            intro = rs.getString(6),
            category = rs.getString(7) ?: "",
            versionTag = rs.getString(8) ?: "",
            format = rs.getString(9) ?: "txt",
            coverUrl = coverKey?.let { "/api/covers/$it" },
            fileSize = rs.getLong(11),
            chapterCount = chapterCount,
            wordCount = rs.getLong(13),
            encoding = rs.getString(14) ?: "",
            manualEncoding = rs.getInt(34) != 0,
            parseStatus = rs.getString(15) ?: "pending",
            parseError = rs.getString(16),
            retryCount = rs.getInt(17),
            isFavorite = rs.getInt(18) != 0,
            readStatus = readStatus,
            lastReadAt = rs.getLong(20),
            lastChapterIndex = lastIdx,
            lastChapterName = rs.getString(22) ?: "",
            readProgress = progress,
            manualEdited = rs.getInt(23) != 0,
            hiddenDuplicate = rs.getInt(24) != 0,
            primaryBookId = rs.getString(25),
            customTocRegex = rs.getString(26),
            fileMtime = rs.getLong(27),
            contentHash = rs.getString(28),
            addedAt = rs.getLong(29),
            updatedAt = rs.getLong(30),
            inBookshelf = rs.getInt(31) != 0,
            relativePath = rs.getString(32) ?: "",
            contentVersion = rs.getInt(33),
        )
    }

    // ==================== 分类树 ====================

    fun rebuildCategories() = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val counts = LinkedHashMap<String, Long>()
        db.prepareStatement("select category, count(*) from library_books where hidden_duplicate = 0 group by category").use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val cat = rs.getString(1)?.trim().orEmpty()
                    val cnt = rs.getLong(2)
                    if (cat.isNotEmpty()) {
                        counts[cat] = (counts[cat] ?: 0L) + cnt
                        // 冒泡累计到父级目录
                        var parent = cat
                        while (parent.contains('/')) {
                            parent = parent.substringBeforeLast('/')
                            counts[parent] = (counts[parent] ?: 0L) + cnt
                        }
                    }
                }
            }
        }
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            db.createStatement().use { it.executeUpdate("delete from library_categories") }
            db.prepareStatement(
                "insert into library_categories(path, name, parent_path, book_count, updated_at) values(?, ?, ?, ?, ?)"
            ).use { st ->
                for ((path, count) in counts) {
                    val name = path.substringAfterLast('/')
                    val parent = if (path.contains('/')) path.substringBeforeLast('/') else null
                    st.setString(1, path)
                    st.setString(2, name)
                    st.setString(3, parent)
                    st.setLong(4, count)
                    st.setLong(5, now)
                    st.addBatch()
                }
                st.executeBatch()
            }
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }

    fun listCategories(): List<LocalLibraryCategoryNode> = database.withRead { db ->
        val list = mutableListOf<LocalLibraryCategoryNode>()
        db.prepareStatement("select path, name, parent_path, book_count from library_categories order by path asc").use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(
                        LocalLibraryCategoryNode(
                            path = rs.getString(1),
                            name = rs.getString(2),
                            parentPath = rs.getString(3),
                            bookCount = rs.getLong(4),
                        )
                    )
                }
            }
        }
        list
    }

    /** P2-13：基于实际文件目录层级（`library_files.folder_path`）构建多级文件夹树统计节点（按 book_id 去重，与分页筛选总数严格一致）。 */
    fun listFolderTree(): List<LocalLibraryCategoryNode> = database.withRead { db ->
        val folderBooks = LinkedHashMap<String, MutableSet<String>>()
        db.prepareStatement(
            """
            select distinct f.folder_path, f.book_id
            from library_files f
            join library_books b on b.id = f.book_id
            where f.status != 'missing' and b.hidden_duplicate = 0
            """.trimIndent()
        ).use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val rawFolder = rs.getString(1)?.replace('\\', '/')?.trim('/')?.trim().orEmpty()
                    val bookId = rs.getString(2).orEmpty()
                    if (rawFolder.isEmpty() || bookId.isEmpty()) continue
                    folderBooks.computeIfAbsent(rawFolder) { HashSet() }.add(bookId)
                    var parent = rawFolder
                    while (parent.contains('/')) {
                        parent = parent.substringBeforeLast('/')
                        folderBooks.computeIfAbsent(parent) { HashSet() }.add(bookId)
                    }
                }
            }
        }
        folderBooks.entries
            .sortedBy { it.key }
            .map { (path, bookIds) ->
                LocalLibraryCategoryNode(
                    path = path,
                    name = path.substringAfterLast('/'),
                    parentPath = if (path.contains('/')) path.substringBeforeLast('/') else null,
                    bookCount = bookIds.size.toLong(),
                )
            }
    }

    // ==================== 书籍编辑、收藏、书架与阅读进度 ====================

    fun editBook(bookId: String, req: LocalLibraryBookEditRequest): LocalLibraryBookItem? {
        database.withWrite { db ->
            val now = System.currentTimeMillis()
            var title = ""
            var author = ""
            var category = ""
            var intro: String? = null
            var versionTag = ""
            var encoding = ""
            var manualEncoding = false
            var customRegex: String? = null
            val exists = db.prepareStatement(
                "select title, author, category, intro, version_tag, encoding, manual_encoding, custom_toc_regex from library_books where id = ?"
            ).use { st ->
                st.setString(1, bookId)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        title = rs.getString(1) ?: ""
                        author = rs.getString(2) ?: ""
                        category = rs.getString(3) ?: ""
                        intro = rs.getString(4)
                        versionTag = rs.getString(5) ?: ""
                        encoding = rs.getString(6) ?: ""
                        manualEncoding = rs.getInt(7) != 0
                        customRegex = rs.getString(8)
                        true
                    } else false
                }
            }
            if (!exists) return@withWrite

            val newTitle = req.title?.trim()?.takeIf { it.isNotEmpty() } ?: title
            val newAuthor = req.author?.trim() ?: author
            val newCategory = req.category?.trim() ?: category
            val newIntro = req.intro ?: intro
            val newVersionTag = req.versionTag?.trim() ?: versionTag
            val (newEncoding, newManualEncoding) = when {
                req.encoding == null -> encoding to manualEncoding
                req.encoding.trim().isEmpty() || req.encoding.trim().equals("auto", ignoreCase = true) -> "" to false
                else -> req.encoding.trim() to true
            }
            val newRegex = req.customTocRegex ?: customRegex
            val parseConfigChanged = newEncoding != encoding ||
                newManualEncoding != manualEncoding ||
                (newRegex ?: "") != (customRegex ?: "")

            val updateSql = if (parseConfigChanged) {
                """
                update library_books
                set title = ?, author = ?, category = ?, intro = ?, version_tag = ?,
                    encoding = ?, manual_encoding = ?, custom_toc_regex = ?,
                    content_version = content_version + 1, manual_edited = 1, updated_at = ?
                where id = ?
                """.trimIndent()
            } else {
                """
                update library_books
                set title = ?, author = ?, category = ?, intro = ?, version_tag = ?,
                    encoding = ?, manual_encoding = ?, custom_toc_regex = ?, manual_edited = 1, updated_at = ?
                where id = ?
                """.trimIndent()
            }
            db.prepareStatement(updateSql).use { st ->
                st.setString(1, newTitle)
                st.setString(2, newAuthor)
                st.setString(3, newCategory)
                st.setString(4, newIntro)
                st.setString(5, newVersionTag)
                st.setString(6, newEncoding)
                st.setInt(7, if (newManualEncoding) 1 else 0)
                st.setString(8, newRegex)
                st.setLong(9, now)
                st.setString(10, bookId)
                st.executeUpdate()
            }
            // 同步已加书架的书名作者
            db.prepareStatement(
                "update book_shelf set name = ?, author = ? where source_id = ? and book_url = ?"
            ).use { st ->
                st.setString(1, newTitle)
                st.setString(2, newAuthor.ifBlank { null })
                st.setString(3, LocalBookParser.LOC_BOOK_SOURCE_ID)
                st.setString(4, "local://lib/$bookId")
                st.executeUpdate()
            }
            upsertFts(db, bookId, newTitle, newAuthor, newCategory)
        }
        rebuildCategories()
        return getBook(bookId)
    }

    /** P1-4 / P2-14：重置单本书的编码设置（空串表示清空为自动重新检测，非空则标记为用户手动指定编码），同时递增 content_version 防止旧解析任务覆盖。 */
    fun setBookEncodingOverride(bookId: String, explicitEncoding: String? = null) = database.withWrite { db ->
        val clean = explicitEncoding?.trim().orEmpty()
        val isAuto = clean.isEmpty() || clean.equals("auto", ignoreCase = true)
        db.prepareStatement(
            "update library_books set encoding = ?, manual_encoding = ?, content_version = content_version + 1, updated_at = ? where id = ?"
        ).use { st ->
            st.setString(1, if (isAuto) "" else clean)
            st.setInt(2, if (isAuto) 0 else 1)
            st.setLong(3, System.currentTimeMillis())
            st.setString(4, bookId)
            st.executeUpdate()
        }
    }

    fun updateBookCover(bookId: String, coverKey: String, contentType: String) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        db.prepareStatement(
            "update library_books set cover_key = ?, cover_content_type = ?, manual_edited = 1, updated_at = ? where id = ?"
        ).use { st ->
            st.setString(1, coverKey)
            st.setString(2, contentType)
            st.setLong(3, now)
            st.setString(4, bookId)
            st.executeUpdate()
        }
        db.prepareStatement(
            "update book_shelf set cover_key = ? where source_id = ? and book_url = ?"
        ).use { st ->
            st.setString(1, coverKey)
            st.setString(2, LocalBookParser.LOC_BOOK_SOURCE_ID)
            st.setString(3, "local://lib/$bookId")
            st.executeUpdate()
        }
    }

    fun setFavorite(bookId: String, favorite: Boolean) = database.withWrite { db ->
        db.prepareStatement("update library_books set is_favorite = ?, updated_at = ? where id = ?").use { st ->
            st.setInt(1, if (favorite) 1 else 0)
            st.setLong(2, System.currentTimeMillis())
            st.setString(3, bookId)
            st.executeUpdate()
        }
    }

    fun setReadStatus(bookId: String, status: String) = database.withWrite { db ->
        val safe = status.takeIf { it in setOf("unread", "reading", "finished") } ?: "reading"
        val now = System.currentTimeMillis()
        db.prepareStatement(
            "update library_books set read_status = ?, last_read_at = case when ? = 'unread' then 0 else max(last_read_at, ?) end, updated_at = ? where id = ?"
        ).use { st ->
            st.setString(1, safe)
            st.setString(2, safe)
            st.setLong(3, now)
            st.setLong(4, now)
            st.setString(5, bookId)
            st.executeUpdate()
        }
    }

    fun getProgressResetAt(bookId: String): Long = database.withRead { db ->
        db.prepareStatement("select progress_reset_at from library_books where id = ?").use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    /** 显式清空单本本地书库书籍的阅读记录（按 bookId 持久化重置水位，阻止旧同步文件与离线旧进度回流，不按书名删除同步文件）。 */
    fun clearReadingProgress(bookId: String, resetAtFloorMs: Long = 0L): Long = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val resetAt = maxOf(now, resetAtFloorMs)
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            db.prepareStatement(
                "update library_books set read_status = 'unread', last_read_at = 0, last_chapter_index = 0, last_chapter_name = '', " +
                    "progress_reset_at = max(progress_reset_at, ?), updated_at = ? where id = ?"
            ).use { st ->
                st.setLong(1, resetAt)
                st.setLong(2, now)
                st.setString(3, bookId)
                st.executeUpdate()
            }
            val bookUrl = "local://lib/$bookId"
            db.prepareStatement("delete from reading_progress where source_id = ? and book_url = ?").use { st ->
                st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
                st.setString(2, bookUrl)
                st.executeUpdate()
            }
            db.prepareStatement("update book_shelf set last_read_at = 0 where source_id = ? and book_url = ?").use { st ->
                st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
                st.setString(2, bookUrl)
                st.executeUpdate()
            }
            db.commit()
            resetAt
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
    }

    /** 列出长期未增长（0 字节超时）且处于失败状态的空文件清单，供界面单独展示与恢复后重试。 */
    fun listEmptyFailedFiles(limit: Int = 100): List<LocalLibraryEmptyFileItem> = database.withRead { db ->
        val list = mutableListOf<LocalLibraryEmptyFileItem>()
        db.prepareStatement(
            """
            select b.id, coalesce(f.relative_path, ''), coalesce(f.file_name, b.title), coalesce(b.parse_error, ''), b.updated_at
            from library_books b
            left join library_files f on f.book_id = b.id and f.is_primary = 1
            where b.parse_status = 'failed' and b.file_size = 0
            order by b.updated_at desc
            limit ?
            """.trimIndent()
        ).use { st ->
            st.setInt(1, limit.coerceIn(1, 500))
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(
                        LocalLibraryEmptyFileItem(
                            bookId = rs.getString(1),
                            relativePath = rs.getString(2) ?: "",
                            fileName = rs.getString(3) ?: "",
                            errorMessage = rs.getString(4) ?: "",
                            updatedAt = rs.getLong(5),
                        )
                    )
                }
            }
        }
        list
    }

    fun countEmptyFailedFiles(): Long = database.withRead { db ->
        db.prepareStatement("select count(*) from library_books where parse_status = 'failed' and file_size = 0").use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    /** 按关键词搜索单本本地书库书籍的章节标题（支持阅读器与书库书内目录检索）。 */
    fun searchBookTocChapters(bookId: String, query: String, limit: Int): List<SearchHit> = database.withRead { db ->
        val needle = query.trim()
        if (needle.isEmpty() || limit <= 0) return@withRead emptyList()
        val likeParam = "%${escapeLikeLiteral(needle.lowercase())}%"
        db.prepareStatement(
            """
            select c.chapter_index, c.title, b.book_url, b.title, b.author, b.cover_key
            from library_chapters c
            join library_books b on b.id = c.book_id
            where c.book_id = ? and lower(c.title) like ? escape '\'
            order by c.chapter_index asc
            limit ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, bookId)
            st.setString(2, likeParam)
            st.setInt(3, limit)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val idx = rs.getInt(1)
                        val bookUrl = rs.getString(3)
                        add(
                            SearchHit(
                                kind = "toc",
                                sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                                bookUrl = bookUrl,
                                bookName = rs.getString(4).orEmpty(),
                                bookAuthor = rs.getString(5)?.takeIf { it.isNotBlank() },
                                coverKey = rs.getString(6)?.takeIf { it.isNotBlank() },
                                chapterIndex = idx,
                                chapterTitle = rs.getString(2).orEmpty(),
                                chapterUrl = "$bookUrl/chapter/$idx",
                            ),
                        )
                    }
                }
            }
        }
    }

    /** 书架全局目录搜索补充：覆盖已加入书架的独立本地书库书籍章节标题。 */
    fun searchShelfLocalLibraryToc(query: String, limit: Int): List<SearchHit> = database.withRead { db ->
        val needle = query.trim()
        if (needle.isEmpty() || limit <= 0) return@withRead emptyList()
        val likeParam = "%${escapeLikeLiteral(needle.lowercase())}%"
        db.prepareStatement(
            """
            select c.chapter_index, c.title, b.book_url, b.title, b.author, b.cover_key
            from library_chapters c
            join library_books b on b.id = c.book_id
            join book_shelf s on s.source_id = ? and s.book_url = b.book_url
            where lower(c.title) like ? escape '\'
            order by coalesce(s.last_read_at, 0) desc, c.chapter_index asc
            limit ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
            st.setString(2, likeParam)
            st.setInt(3, limit)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val idx = rs.getInt(1)
                        val bookUrl = rs.getString(3)
                        add(
                            SearchHit(
                                kind = "toc",
                                sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                                bookUrl = bookUrl,
                                bookName = rs.getString(4).orEmpty(),
                                bookAuthor = rs.getString(5)?.takeIf { it.isNotBlank() },
                                coverKey = rs.getString(6)?.takeIf { it.isNotBlank() },
                                chapterIndex = idx,
                                chapterTitle = rs.getString(2).orEmpty(),
                                chapterUrl = "$bookUrl/chapter/$idx",
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun classifyAnomalyType(parseStatus: String, fileSize: Long, parseError: String): String = when {
        parseStatus == "missing" -> "missing"
        fileSize <= 0L -> "empty"
        parseError.contains("超过配置上限") -> "oversized"
        else -> "parse_failed"
    }

    /** 汇总并列出所有异常/失效书籍记录（文件缺失、0 字节空文件、超限文件、解析失败）。 */
    fun listAnomalies(type: String = "all", limit: Int = 200): LocalLibraryAnomalyListResponse = database.withRead { db ->
        val safeLimit = limit.coerceIn(1, 500)
        val filterType = type.trim().lowercase()

        var missingCount = 0L
        var emptyCount = 0L
        var oversizedCount = 0L
        var parseFailedCount = 0L
        val allRows = mutableListOf<LocalLibraryAnomalyItem>()

        db.prepareStatement(
            """
            select b.id, b.title, b.format,
                   coalesce((select f.relative_path from library_files f where f.book_id = b.id order by f.is_primary desc, f.id asc limit 1), '') as rel_path,
                   b.file_size, b.parse_status, coalesce(b.parse_error, ''),
                   case when s.book_url is not null then 1 else 0 end as in_shelf,
                   b.updated_at
            from library_books b
            left join book_shelf s on s.source_id = ? and s.book_url = b.book_url
            where b.parse_status in ('missing', 'failed')
            order by case when b.parse_status = 'missing' then 0 else 1 end, b.updated_at desc
            """.trimIndent(),
        ).use { st ->
            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val parseStatus = rs.getString(6) ?: "failed"
                    val fileSize = rs.getLong(5)
                    val err = rs.getString(7) ?: ""
                    val aType = classifyAnomalyType(parseStatus, fileSize, err)
                    when (aType) {
                        "missing" -> missingCount++
                        "empty" -> emptyCount++
                        "oversized" -> oversizedCount++
                        else -> parseFailedCount++
                    }
                    if (allRows.size < safeLimit && (filterType == "all" || filterType.isEmpty() || filterType == aType || (filterType == "failed" && aType != "missing"))) {
                        allRows.add(
                            LocalLibraryAnomalyItem(
                                bookId = rs.getString(1),
                                title = rs.getString(2) ?: "",
                                format = rs.getString(3) ?: "txt",
                                relativePath = rs.getString(4) ?: "",
                                fileSize = fileSize,
                                parseStatus = parseStatus,
                                anomalyType = aType,
                                errorMessage = err,
                                inBookshelf = rs.getInt(8) == 1,
                                updatedAt = rs.getLong(9),
                            ),
                        )
                    }
                }
            }
        }

        val summary = LocalLibraryAnomalySummary(
            missingCount = missingCount,
            emptyCount = emptyCount,
            oversizedCount = oversizedCount,
            parseFailedCount = parseFailedCount,
            totalCount = missingCount + emptyCount + oversizedCount + parseFailedCount,
        )
        LocalLibraryAnomalyListResponse(summary = summary, items = allRows)
    }

    /** 查询当前处于 `parse_status = 'missing'` 的书籍 ID（可选限定在指定 [bookIds] 子集内）。 */
    fun listMissingBookIds(bookIds: List<String>? = null): List<String> = database.withRead { db ->
        if (bookIds != null && bookIds.isEmpty()) return@withRead emptyList()
        val sql = if (bookIds == null) {
            "select id from library_books where parse_status = 'missing'"
        } else {
            val placeholders = bookIds.joinToString(",") { "?" }
            "select id from library_books where parse_status = 'missing' and id in ($placeholders)"
        }
        db.prepareStatement(sql).use { st ->
            bookIds?.forEachIndexed { idx, id -> st.setString(idx + 1, id) }
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
    }

    /**
     * 仅从数据库清理已核实缺失原文件的失效书库索引记录（绝不删除磁盘原文件）。
     * 返回 `(cleanedBooks, removedShelfRows)`。
     */
    fun deleteMissingBooksFromDb(bookIds: List<String>, removeFromShelf: Boolean = true): Pair<Int, Int> = database.withWrite { db ->
        if (bookIds.isEmpty()) return@withWrite 0 to 0
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        var cleaned = 0
        var removedShelf = 0
        try {
            for (bookId in bookIds.distinct()) {
                val bookUrl = db.prepareStatement("select book_url from library_books where id = ? and parse_status = 'missing'").use { st ->
                    st.setString(1, bookId)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                } ?: continue

                db.prepareStatement("delete from library_chapters where book_id = ?").use { st ->
                    st.setString(1, bookId)
                    st.executeUpdate()
                }
                db.prepareStatement("delete from library_files where book_id = ?").use { st ->
                    st.setString(1, bookId)
                    st.executeUpdate()
                }
                db.prepareStatement("delete from library_duplicates where book_id = ?").use { st ->
                    st.setString(1, bookId)
                    st.executeUpdate()
                }
                db.prepareStatement("delete from library_scan_batch_items where book_id = ?").use { st ->
                    st.setString(1, bookId)
                    st.executeUpdate()
                }
                db.prepareStatement("delete from library_tasks where target_id = ? and task_type in ('parse_book', 'reparse_book')").use { st ->
                    st.setString(1, bookId)
                    st.executeUpdate()
                }
                if (ftsAvailable) {
                    runCatching {
                        db.prepareStatement("delete from library_books_fts where book_id = ?").use { st ->
                            st.setString(1, bookId)
                            st.executeUpdate()
                        }
                    }
                }
                val deletedBook = db.prepareStatement("delete from library_books where id = ? and parse_status = 'missing'").use { st ->
                    st.setString(1, bookId)
                    st.executeUpdate()
                }
                if (deletedBook > 0) {
                    cleaned++
                    if (removeFromShelf) {
                        removedShelf += db.prepareStatement("delete from book_shelf where source_id = ? and book_url = ?").use { st ->
                            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
                            st.setString(2, bookUrl)
                            st.executeUpdate()
                        }
                    }
                }
            }
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
        cleaned to removedShelf
    }

    fun updateReadingProgress(bookId: String, chapterIndex: Int, chapterName: String?) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val chapterCount = db.prepareStatement("select chapter_count from library_books where id = ?").use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
        val status = if (chapterCount > 0 && chapterIndex >= chapterCount - 1) "finished" else "reading"
        db.prepareStatement(
            """
            update library_books
            set read_status = ?, last_read_at = ?, last_chapter_index = ?,
                last_chapter_name = coalesce(?, last_chapter_name), updated_at = ?
            where id = ?
            """.trimIndent()
        ).use { st ->
            st.setString(1, status)
            st.setLong(2, now)
            st.setInt(3, chapterIndex.coerceAtLeast(0))
            st.setString(4, chapterName)
            st.setLong(5, now)
            st.setString(6, bookId)
            st.executeUpdate()
        }
    }

    fun addToBookshelf(bookId: String): Boolean {
        val book = getBook(bookId) ?: return false
        val coverPair = database.withRead { db ->
            db.prepareStatement("select cover_key, cover_content_type from library_books where id = ?").use { st ->
                st.setString(1, bookId)
                st.executeQuery().use { rs ->
                    if (rs.next()) rs.getString(1) to (rs.getString(2) ?: "image/svg+xml") else null
                }
            }
        }
        val cover = coverPair?.first?.takeIf { it.isNotBlank() }?.let { CachedCover(it, coverPair.second) }
        database.saveBookshelf(
            BookshelfWriteRequest(
                sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
                bookUrl = book.bookUrl,
                name = book.title,
                author = book.author.ifBlank { null },
                tocUrl = "${book.bookUrl}/toc",
                coverUrl = null,
                groupName = book.category.substringBefore('/').ifBlank { null },
                bookKind = "local",
            ),
            cover,
        )
        return true
    }

    /** 仅解除书架关联，绝不删除本地书库记录或原始文件。 */
    fun removeFromBookshelf(bookId: String) = database.withWrite { db ->
        db.prepareStatement("delete from book_shelf where source_id = ? and book_url = ?").use { st ->
            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
            st.setString(2, "local://lib/$bookId")
            st.executeUpdate()
        }
    }

    // ==================== 持久化任务队列 ====================

    private fun normalizeTriggerSource(source: String): String =
        when (source.lowercase()) {
            "reader" -> "reader"
            "manual" -> "manual"
            else -> "auto"
        }

    private fun triggerSourceRank(source: String): Int =
        when (source) {
            "reader" -> 3
            "manual" -> 2
            else -> 1
        }

    /** 防止同一目标重复进入待执行队列（parse_book 与 reparse_book 按同一本书去重，并保留最高优先级与最强触发来源）。 */
    private val taskSelectCols =
        "id, task_type, target_id, target_name, priority, status, retry_count, max_retries, " +
            "total_items, processed_items, succeeded_items, failed_items, current_item, error_message, " +
            "created_at, started_at, updated_at, finished_at, trigger_source, " +
            "stage, waiting_items, duplicate_items, walk_finished_at, ingest_finished_at, parse_finished_at"

    fun enqueueTask(
        taskType: String,
        targetId: String = "",
        targetName: String = "",
        priority: Int = 50,
        maxRetries: Int = 3,
        triggerSource: String = "auto",
    ): LocalLibraryTaskItem = database.withWrite { db ->
        val normSource = normalizeTriggerSource(triggerSource)
        val isParseType = taskType == "parse_book" || taskType == "reparse_book"
        val dedupSql = if (isParseType) {
            "select $taskSelectCols " +
                "from library_tasks where task_type in ('parse_book', 'reparse_book') and target_id = ? and status in ('pending', 'running', 'paused') limit 1"
        } else {
            "select $taskSelectCols " +
                "from library_tasks where task_type = ? and target_id = ? and status in ('pending', 'running', 'paused') limit 1"
        }
        db.prepareStatement(dedupSql).use { st ->
            if (isParseType) {
                st.setString(1, targetId)
            } else {
                st.setString(1, taskType)
                st.setString(2, targetId)
            }
            st.executeQuery().use { rs ->
                if (rs.next()) {
                    val existing = mapTaskRow(rs)
                    val newPriority = maxOf(existing.priority, priority)
                    val newSource = if (triggerSourceRank(normSource) > triggerSourceRank(existing.triggerSource)) {
                        normSource
                    } else {
                        existing.triggerSource
                    }
                    val shouldUnpause = existing.status == "paused" &&
                        (newSource == "reader" || newSource == "manual" || priority >= 90)
                    if (newPriority > existing.priority || newSource != existing.triggerSource || shouldUnpause) {
                        val nextStatus = if (shouldUnpause) "pending" else existing.status
                        db.prepareStatement(
                            "update library_tasks set priority = ?, trigger_source = ?, status = ?, updated_at = ? where id = ?"
                        ).use { u ->
                            u.setInt(1, newPriority)
                            u.setString(2, newSource)
                            u.setString(3, nextStatus)
                            u.setLong(4, System.currentTimeMillis())
                            u.setString(5, existing.id)
                            u.executeUpdate()
                        }
                        return@withWrite existing.copy(
                            priority = newPriority,
                            triggerSource = newSource,
                            status = nextStatus,
                        )
                    }
                    return@withWrite existing
                }
            }
        }

        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        db.prepareStatement(
            """
            insert into library_tasks(
                id, task_type, target_id, target_name, priority, trigger_source, status, stage, retry_count, max_retries,
                total_items, processed_items, succeeded_items, failed_items, waiting_items, duplicate_items, created_at, updated_at
            ) values(?, ?, ?, ?, ?, ?, 'pending', '', 0, ?, 0, 0, 0, 0, 0, 0, ?, ?)
            """.trimIndent()
        ).use { st ->
            st.setString(1, id)
            st.setString(2, taskType)
            st.setString(3, targetId)
            st.setString(4, targetName)
            st.setInt(5, priority)
            st.setString(6, normSource)
            st.setInt(7, maxRetries)
            st.setLong(8, now)
            st.setLong(9, now)
            st.executeUpdate()
        }
        LocalLibraryTaskItem(
            id = id,
            taskType = taskType,
            targetId = targetId,
            targetName = targetName,
            priority = priority,
            triggerSource = normSource,
            status = "pending",
            stage = "",
            maxRetries = maxRetries,
            createdAt = now,
            updatedAt = now,
        )
    }

    /** 服务重启恢复：将上次进程异常退出遗留的 running 扫描和解析任务重置为 pending。 */
    fun recoverRunningTasksOnStartup(): Int = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val recoveredTasks = db.prepareStatement("update library_tasks set status = 'pending', updated_at = ? where status = 'running'").use { st ->
            st.setLong(1, now)
            st.executeUpdate()
        }
        db.prepareStatement("update library_books set parse_status = 'pending', updated_at = ? where parse_status = 'parsing'").use { st ->
            st.setLong(1, now)
            st.executeUpdate()
        }
        recoveredTasks
    }

    /** 原子取出下一个待执行的扫描/重建任务并标记为 running（支持重启恢复与持久化队列）。 */
    fun claimNextScanTask(): LocalLibraryTaskItem? = database.withWrite { db ->
        val task = db.prepareStatement(
            "select $taskSelectCols " +
                "from library_tasks where task_type in ('scan_incremental', 'scan_full', 'scan_subdir', 'rebuild_index') and status = 'pending' " +
                "order by priority desc, created_at asc limit 1"
        ).use { st ->
            st.executeQuery().use { rs -> if (rs.next()) mapTaskRow(rs) else null }
        } ?: return@withWrite null

        val now = System.currentTimeMillis()
        db.prepareStatement("update library_tasks set status = 'running', stage = 'scanning', started_at = coalesce(started_at, ?), updated_at = ? where id = ?").use { st ->
            st.setLong(1, now)
            st.setLong(2, now)
            st.setString(3, task.id)
            st.executeUpdate()
        }
        task.copy(status = "running", stage = "scanning", startedAt = task.startedAt ?: now, updatedAt = now)
    }

    /**
     * 原子取出下一个最高优先级的解析任务并标记为 running（R5-P2-7）：
     * - 在同一写事务内按允许的 `reader` -> `manual` -> `auto` 顺序分别取队首，命中组合索引
     *   `idx_library_tasks_claim(status, trigger_source, priority desc, created_at asc)`，消除大量待解析任务下的临时排序；
     * - 组内严格保持 `priority desc, created_at asc`；
     * - 兼容旧库未标 `trigger_source` 的高优先级任务（`auto` 且 `priority >= 100` 视同 reader，`90..99` 视同 manual）。
     */
    fun claimNextParseTask(
        minPriority: Int = Int.MIN_VALUE,
        allowedTriggerSources: Set<String>? = null,
    ): LocalLibraryTaskItem? = database.withWrite { db ->
        if (allowedTriggerSources != null && allowedTriggerSources.isEmpty()) return@withWrite null
        val allowed = allowedTriggerSources?.map { normalizeTriggerSource(it) }?.toSet()

        fun probeLane(source: String, minPrio: Int, maxPrioExclusive: Int? = null): LocalLibraryTaskItem? {
            val upperClause = if (maxPrioExclusive != null) " and priority < ?" else ""
            val sql = "select $taskSelectCols from library_tasks " +
                "where status = 'pending' and trigger_source = ? and priority >= ?$upperClause " +
                "and task_type in ('parse_book', 'reparse_book') " +
                "order by priority desc, created_at asc limit 1"
            return db.prepareStatement(sql).use { st ->
                st.setString(1, source)
                st.setInt(2, minPrio)
                if (maxPrioExclusive != null) st.setInt(3, maxPrioExclusive)
                st.executeQuery().use { rs -> if (rs.next()) mapTaskRow(rs) else null }
            }
        }

        var task: LocalLibraryTaskItem? = null
        if (allowed == null || "reader" in allowed) {
            task = probeLane("reader", minPriority)
                ?: probeLane("auto", maxOf(minPriority, 100))
        }
        if (task == null && (allowed == null || "manual" in allowed)) {
            task = probeLane("manual", minPriority)
                ?: if (minPriority < 100) probeLane("auto", maxOf(minPriority, 90), maxPrioExclusive = 100) else null
        }
        if (task == null && (allowed == null || "auto" in allowed)) {
            task = probeLane("auto", minPriority)
        }
        val claimed = task ?: return@withWrite null

        val now = System.currentTimeMillis()
        db.prepareStatement("update library_tasks set status = 'running', started_at = coalesce(started_at, ?), updated_at = ? where id = ?").use { st ->
            st.setLong(1, now)
            st.setLong(2, now)
            st.setString(3, claimed.id)
            st.executeUpdate()
        }
        claimed.copy(status = "running", startedAt = claimed.startedAt ?: now, updatedAt = now)
    }

    /** 为用户主动阅读原子认领指定书籍的待解析任务，避免与后台 Worker 重复解析。 */
    fun claimSpecificParseTask(bookId: String): LocalLibraryTaskItem? = database.withWrite { db ->
        val task = db.prepareStatement(
            "select $taskSelectCols " +
                "from library_tasks where task_type in ('parse_book', 'reparse_book') and target_id = ? and status in ('pending', 'paused') " +
                "order by priority desc, created_at asc limit 1"
        ).use { st ->
            st.setString(1, bookId)
            st.executeQuery().use { rs -> if (rs.next()) mapTaskRow(rs) else null }
        } ?: return@withWrite null

        val now = System.currentTimeMillis()
        db.prepareStatement(
            "update library_tasks set status = 'running', priority = max(priority, 100), trigger_source = 'reader', started_at = coalesce(started_at, ?), updated_at = ? where id = ?"
        ).use { st ->
            st.setLong(1, now)
            st.setLong(2, now)
            st.setString(3, task.id)
            st.executeUpdate()
        }
        task.copy(status = "running", priority = maxOf(task.priority, 100), triggerSource = "reader", startedAt = task.startedAt ?: now, updatedAt = now)
    }

    fun getTask(taskId: String): LocalLibraryTaskItem? = database.withRead { db ->
        db.prepareStatement(
            "select $taskSelectCols from library_tasks where id = ?"
        ).use { st ->
            st.setString(1, taskId)
            st.executeQuery().use { rs -> if (rs.next()) mapTaskRow(rs) else null }
        }
    }

    fun isTaskCanceled(taskId: String): Boolean {
        isTaskCanceledQueryCount.incrementAndGet()
        return database.withRead { db ->
            db.prepareStatement("select status from library_tasks where id = ?").use { st ->
                st.setString(1, taskId)
                st.executeQuery().use { rs -> rs.next() && rs.getString(1) == "canceled" }
            }
        }
    }

    fun updateTaskProgress(
        taskId: String,
        status: String? = null,
        stage: String? = null,
        totalItems: Int? = null,
        processedItems: Int? = null,
        succeededItems: Int? = null,
        failedItems: Int? = null,
        waitingItems: Int? = null,
        duplicateItems: Int? = null,
        currentItem: String? = null,
        errorMessage: String? = null,
        retryCount: Int? = null,
        finished: Boolean = false,
        skipIfCanceled: Boolean = false,
    ) = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val sets = mutableListOf("updated_at = ?")
        val params = mutableListOf<Any>(now)
        if (status != null) { sets.add("status = ?"); params.add(status) }
        if (stage != null) { sets.add("stage = ?"); params.add(stage) }
        if (totalItems != null) { sets.add("total_items = ?"); params.add(totalItems) }
        if (processedItems != null) { sets.add("processed_items = ?"); params.add(processedItems) }
        if (succeededItems != null) { sets.add("succeeded_items = ?"); params.add(succeededItems) }
        if (failedItems != null) { sets.add("failed_items = ?"); params.add(failedItems) }
        if (waitingItems != null) { sets.add("waiting_items = ?"); params.add(waitingItems) }
        if (duplicateItems != null) { sets.add("duplicate_items = ?"); params.add(duplicateItems) }
        if (currentItem != null) { sets.add("current_item = ?"); params.add(currentItem) }
        if (errorMessage != null) { sets.add("error_message = ?"); params.add(errorMessage.take(1000)) }
        if (retryCount != null) { sets.add("retry_count = ?"); params.add(retryCount) }
        if (finished) { sets.add("finished_at = ?"); params.add(now) }
        if (status == "running") { sets.add("started_at = coalesce(started_at, ?)"); params.add(now) }

        val guard = if (skipIfCanceled) " and status != 'canceled'" else ""
        val sql = "update library_tasks set ${sets.joinToString(", ")} where id = ?$guard"
        db.prepareStatement(sql).use { st ->
            val idx = bindParams(st, params, 1)
            st.setString(idx, taskId)
            st.executeUpdate()
        }
    }

    // ==================== R5-P2-6：持久化扫描批次明细与四阶段聚合 ====================

    data class PersistedScanBatchItem(
        val taskId: String,
        val relativePath: String,
        val fileName: String,
        val folderPath: String,
        val format: String,
        val fileSize: Long,
        val fileMtime: Long,
        val firstObservedAt: Long,
        val lastCheckedAt: Long,
        val batchEpoch: Long,
        val mode: String,
        val state: String,
        val bookId: String?,
        val errorMessage: String?,
        val updatedAt: Long,
    )

    fun upsertScanBatchItem(
        taskId: String,
        relativePath: String,
        fileName: String,
        folderPath: String,
        format: String,
        fileSize: Long,
        fileMtime: Long,
        firstObservedAt: Long,
        lastCheckedAt: Long,
        batchEpoch: Long,
        mode: String,
        state: String,
        bookId: String? = null,
        errorMessage: String? = null,
        now: Long = System.currentTimeMillis(),
    ) = database.withWrite { db ->
        db.prepareStatement(
            """
            insert into library_scan_batch_items(
                task_id, relative_path, file_name, folder_path, format,
                file_size, file_mtime, first_observed_at, last_checked_at, batch_epoch,
                mode, state, book_id, error_message, updated_at
            ) values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict(task_id, relative_path) do update set
                file_name = excluded.file_name,
                folder_path = excluded.folder_path,
                format = excluded.format,
                file_size = excluded.file_size,
                file_mtime = excluded.file_mtime,
                first_observed_at = excluded.first_observed_at,
                last_checked_at = excluded.last_checked_at,
                batch_epoch = excluded.batch_epoch,
                mode = excluded.mode,
                state = excluded.state,
                book_id = coalesce(excluded.book_id, library_scan_batch_items.book_id),
                error_message = excluded.error_message,
                updated_at = excluded.updated_at
            """.trimIndent()
        ).use { st ->
            st.setString(1, taskId)
            st.setString(2, relativePath)
            st.setString(3, fileName)
            st.setString(4, folderPath)
            st.setString(5, format)
            st.setLong(6, fileSize)
            st.setLong(7, fileMtime)
            st.setLong(8, firstObservedAt)
            st.setLong(9, lastCheckedAt)
            st.setLong(10, batchEpoch)
            st.setString(11, mode)
            st.setString(12, state)
            if (bookId != null) st.setString(13, bookId) else st.setNull(13, java.sql.Types.VARCHAR)
            if (errorMessage != null) st.setString(14, errorMessage.take(1000)) else st.setNull(14, java.sql.Types.VARCHAR)
            st.setLong(15, now)
            st.executeUpdate()
        }
    }

    /** 文件在等待期内大小/mtime 变动时同步刷新持久化等待记录，保障重启后时间窗准确。 */
    fun updateWaitingScanBatchObservation(
        relativePath: String,
        fileSize: Long,
        fileMtime: Long,
        firstObservedAt: Long,
        lastCheckedAt: Long,
    ) = database.withWrite { db ->
        db.prepareStatement(
            """
            update library_scan_batch_items
            set file_size = ?, file_mtime = ?, first_observed_at = ?, last_checked_at = ?, updated_at = ?
            where relative_path = ? and state = 'waiting_stable'
            """.trimIndent()
        ).use { st ->
            st.setLong(1, fileSize)
            st.setLong(2, fileMtime)
            st.setLong(3, firstObservedAt)
            st.setLong(4, lastCheckedAt)
            st.setLong(5, lastCheckedAt)
            st.setString(6, relativePath)
            st.executeUpdate()
        }
    }

    /** 启动恢复：读取所有未取消且仍处于 waiting_stable 的扫描批次等待项（重启后无需重新扫描即可继续等待并入库）。 */
    fun listWaitingScanBatchItems(): List<PersistedScanBatchItem> = database.withRead { db ->
        val list = mutableListOf<PersistedScanBatchItem>()
        db.prepareStatement(
            """
            select i.task_id, i.relative_path, i.file_name, i.folder_path, i.format,
                   i.file_size, i.file_mtime, i.first_observed_at, i.last_checked_at, i.batch_epoch,
                   i.mode, i.state, i.book_id, i.error_message, i.updated_at
            from library_scan_batch_items i
            join library_tasks t on t.id = i.task_id
            where i.state = 'waiting_stable' and t.status in ('waiting_stable', 'running', 'paused')
            order by i.first_observed_at asc, i.updated_at asc
            """.trimIndent()
        ).use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(
                        PersistedScanBatchItem(
                            taskId = rs.getString(1),
                            relativePath = rs.getString(2),
                            fileName = rs.getString(3),
                            folderPath = rs.getString(4) ?: "",
                            format = rs.getString(5) ?: "txt",
                            fileSize = rs.getLong(6),
                            fileMtime = rs.getLong(7),
                            firstObservedAt = rs.getLong(8),
                            lastCheckedAt = rs.getLong(9),
                            batchEpoch = rs.getLong(10),
                            mode = rs.getString(11) ?: "incremental",
                            state = rs.getString(12),
                            bookId = rs.getString(13),
                            errorMessage = rs.getString(14),
                            updatedAt = rs.getLong(15),
                        ),
                    )
                }
            }
        }
        list
    }

    /** 将某相对路径下所有未取消批次的 waiting_stable 记录统一结算为最终结果，返回受影响的 taskId 列表。 */
    fun settleScanBatchItemsByPath(
        relativePath: String,
        outcomeState: String,
        bookId: String?,
        errorMessage: String?,
        now: Long,
    ): List<String> = database.withWrite { db ->
        val affectedTasks = mutableListOf<String>()
        db.prepareStatement(
            """
            select i.task_id from library_scan_batch_items i
            join library_tasks t on t.id = i.task_id
            where i.relative_path = ? and i.state = 'waiting_stable' and t.status != 'canceled'
            """.trimIndent()
        ).use { st ->
            st.setString(1, relativePath)
            st.executeQuery().use { rs ->
                while (rs.next()) affectedTasks.add(rs.getString(1))
            }
        }
        if (affectedTasks.isEmpty()) return@withWrite emptyList()
        db.prepareStatement(
            """
            update library_scan_batch_items
            set state = ?, book_id = coalesce(?, book_id), error_message = ?, updated_at = ?
            where relative_path = ? and state = 'waiting_stable'
              and task_id in (select id from library_tasks where status != 'canceled')
            """.trimIndent()
        ).use { st ->
            st.setString(1, outcomeState)
            if (bookId != null) st.setString(2, bookId) else st.setNull(2, java.sql.Types.VARCHAR)
            if (errorMessage != null) st.setString(3, errorMessage.take(1000)) else st.setNull(3, java.sql.Types.VARCHAR)
            st.setLong(4, now)
            st.setString(5, relativePath)
            st.executeUpdate()
        }
        affectedTasks.distinct()
    }

    /**
     * 按批次 + 相对路径去重汇总扫描任务四阶段状态与最终计数：
     * - 仍有 waiting_stable 项：status='waiting_stable', stage='waiting_stable', finished_at=NULL；
     * - 全部稳定项已结算：status='completed', ingest_finished_at=now；
     *   若本批次入库书籍仍有活跃解析任务 -> stage='ingested'；否则 -> stage='parse_completed' + parse_finished_at=now。
     */
    fun recomputeScanTaskSummary(
        taskId: String,
        now: Long,
        walkJustFinished: Boolean = false,
        discoveredTotal: Int? = null,
    ): LocalLibraryTaskItem? = database.withWrite { db ->
        val task = db.prepareStatement("select $taskSelectCols from library_tasks where id = ?").use { st ->
            st.setString(1, taskId)
            st.executeQuery().use { rs -> if (rs.next()) mapTaskRow(rs) else null }
        } ?: return@withWrite null
        if (task.status == "canceled" || task.status == "failed") return@withWrite task

        var succeeded = 0
        var duplicates = 0
        var failed = 0
        var waiting = 0
        db.prepareStatement("select state, count(*) from library_scan_batch_items where task_id = ? group by state").use { st ->
            st.setString(1, taskId)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val cnt = rs.getInt(2)
                    when (rs.getString(1)) {
                        "ingested", "unchanged", "moved" -> succeeded += cnt
                        "deduplicated" -> duplicates += cnt
                        "waiting_stable" -> waiting += cnt
                        "failed_empty", "failed_over_limit", "failed_error", "dropped" -> failed += cnt
                    }
                }
            }
        }
        val processed = succeeded + duplicates + failed
        val total = maxOf(discoveredTotal ?: task.totalItems, processed + waiting)
        val walkFinishedAt = task.walkFinishedAt ?: if (walkJustFinished) now else null

        val nextStatus: String
        val nextStage: String
        val ingestFinishedAt: Long?
        val parseFinishedAt: Long?
        val finishedAt: Long?

        if (waiting > 0) {
            nextStatus = "waiting_stable"
            nextStage = "waiting_stable"
            ingestFinishedAt = null
            parseFinishedAt = null
            finishedAt = null
        } else {
            nextStatus = "completed"
            ingestFinishedAt = task.ingestFinishedAt ?: now
            finishedAt = task.finishedAt ?: now
            val hasPendingParses = db.prepareStatement(
                """
                select 1 from library_scan_batch_items i
                join library_books b on b.id = i.book_id
                where i.task_id = ?
                  and i.state in ('ingested', 'unchanged', 'moved')
                  and b.parse_status in ('pending', 'parsing')
                limit 1
                """.trimIndent()
            ).use { st ->
                st.setString(1, taskId)
                st.executeQuery().use { it.next() }
            }
            if (hasPendingParses) {
                nextStage = "ingested"
                parseFinishedAt = null
            } else {
                nextStage = "parse_completed"
                parseFinishedAt = task.parseFinishedAt ?: now
            }
        }

        db.prepareStatement(
            """
            update library_tasks
            set status = ?, stage = ?, total_items = ?, processed_items = ?,
                succeeded_items = ?, failed_items = ?, waiting_items = ?, duplicate_items = ?,
                current_item = ?, walk_finished_at = ?, ingest_finished_at = ?, parse_finished_at = ?,
                finished_at = ?, updated_at = ?
            where id = ? and status != 'canceled'
            """.trimIndent()
        ).use { st ->
            st.setString(1, nextStatus)
            st.setString(2, nextStage)
            st.setInt(3, total)
            st.setInt(4, processed)
            st.setInt(5, succeeded)
            st.setInt(6, failed)
            st.setInt(7, waiting)
            st.setInt(8, duplicates)
            st.setString(9, if (waiting > 0) "等待文件稳定 ($waiting)" else "")
            if (walkFinishedAt != null) st.setLong(10, walkFinishedAt) else st.setNull(10, java.sql.Types.INTEGER)
            if (ingestFinishedAt != null) st.setLong(11, ingestFinishedAt) else st.setNull(11, java.sql.Types.INTEGER)
            if (parseFinishedAt != null) st.setLong(12, parseFinishedAt) else st.setNull(12, java.sql.Types.INTEGER)
            if (finishedAt != null) st.setLong(13, finishedAt) else st.setNull(13, java.sql.Types.INTEGER)
            st.setLong(14, now)
            st.setString(15, taskId)
            st.executeUpdate()
        }

        task.copy(
            status = nextStatus,
            stage = nextStage,
            totalItems = total,
            processedItems = processed,
            succeededItems = succeeded,
            failedItems = failed,
            waitingItems = waiting,
            duplicateItems = duplicates,
            walkFinishedAt = walkFinishedAt,
            ingestFinishedAt = ingestFinishedAt,
            parseFinishedAt = parseFinishedAt,
            finishedAt = finishedAt,
            updatedAt = now,
        )
    }

    /** 某本书解析完成/失败后，检查包含该书且处于 stage='ingested' 的扫描批次是否已全部解析完成。 */
    fun refreshScanBatchesParseStageForBook(bookId: String, now: Long) {
        val candidateTaskIds = database.withRead { db ->
            val ids = mutableListOf<String>()
            db.prepareStatement(
                """
                select distinct t.id
                from library_tasks t
                join library_scan_batch_items i on i.task_id = t.id
                where i.book_id = ? and t.status = 'completed' and t.stage = 'ingested'
                """.trimIndent()
            ).use { st ->
                st.setString(1, bookId)
                st.executeQuery().use { rs -> while (rs.next()) ids.add(rs.getString(1)) }
            }
            ids
        }
        for (tid in candidateTaskIds) {
            recomputeScanTaskSummary(tid, now)
        }
    }

    fun listTasks(limit: Int = 50): List<LocalLibraryTaskItem> = database.withRead { db ->
        val list = mutableListOf<LocalLibraryTaskItem>()
        db.prepareStatement(
            "select $taskSelectCols " +
                "from library_tasks order by case when status = 'running' then 0 when status = 'waiting_stable' then 1 when status = 'paused' then 2 when status = 'pending' then 3 else 4 end, updated_at desc limit ?"
        ).use { st ->
            st.setInt(1, limit.coerceIn(1, 200))
            st.executeQuery().use { rs ->
                while (rs.next()) list.add(mapTaskRow(rs))
            }
        }
        list
    }

    fun countParseTasksByStatus(): Pair<Int, Int> = database.withRead { db ->
        var pending = 0
        var running = 0
        db.prepareStatement(
            "select status, count(*) from library_tasks where task_type in ('parse_book', 'reparse_book') and status in ('pending', 'running') group by status"
        ).use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    when (rs.getString(1)) {
                        "pending" -> pending = rs.getInt(2)
                        "running" -> running = rs.getInt(2)
                    }
                }
            }
        }
        pending to running
    }

    fun pauseAllPendingTasks(): Int = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val p1 = db.prepareStatement("update library_tasks set status = 'paused', updated_at = ? where status = 'pending'").use { st ->
            st.setLong(1, now)
            st.executeUpdate()
        }
        val p2 = db.prepareStatement(
            "update library_tasks set status = 'paused', updated_at = ? " +
                "where status = 'running' and task_type in ('scan_incremental', 'scan_full', 'scan_subdir', 'rebuild_index')"
        ).use { st ->
            st.setLong(1, now)
            st.executeUpdate()
        }
        p1 + p2
    }

    fun resumeAllPausedTasks(excludeActiveScanTaskId: String? = null): Int = database.withWrite { db ->
        val now = System.currentTimeMillis()
        if (excludeActiveScanTaskId != null) {
            db.prepareStatement("update library_tasks set status = 'running', updated_at = ? where id = ? and status = 'paused'").use { st ->
                st.setLong(1, now)
                st.setString(2, excludeActiveScanTaskId)
                st.executeUpdate()
            }
            db.prepareStatement("update library_tasks set status = 'pending', updated_at = ? where status = 'paused' and id != ?").use { st ->
                st.setLong(1, now)
                st.setString(2, excludeActiveScanTaskId)
                st.executeUpdate()
            }
        } else {
            db.prepareStatement("update library_tasks set status = 'pending', updated_at = ? where status = 'paused'").use { st ->
                st.setLong(1, now)
                st.executeUpdate()
            }
        }
    }

    fun cancelAllActiveTasks(): Int = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val canceled = db.prepareStatement(
            "update library_tasks set status = 'canceled', waiting_items = 0, finished_at = ?, updated_at = ? " +
                "where status in ('pending', 'paused', 'running', 'waiting_stable')"
        ).use { st ->
            st.setLong(1, now)
            st.setLong(2, now)
            st.executeUpdate()
        }
        db.prepareStatement(
            "update library_scan_batch_items set state = 'canceled', updated_at = ? where state = 'waiting_stable'"
        ).use { st ->
            st.setLong(1, now)
            st.executeUpdate()
        }
        db.prepareStatement("update library_books set parse_status = 'pending', updated_at = ? where parse_status = 'parsing'").use { st ->
            st.setLong(1, now)
            st.executeUpdate()
        }
        canceled
    }

    fun retryFailedParseBooks(maxRetries: Int, triggerSource: String = "manual"): Int = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val normSource = normalizeTriggerSource(triggerSource)
        val failedIds = mutableListOf<Pair<String, String>>()
        db.prepareStatement("select id, title from library_books where parse_status = 'failed'").use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) failedIds.add(rs.getString(1) to (rs.getString(2) ?: ""))
            }
        }
        if (failedIds.isEmpty()) return@withWrite 0
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        try {
            db.prepareStatement("update library_books set parse_status = 'pending', parse_error = null, retry_count = 0, updated_at = ? where parse_status = 'failed'").use { st ->
                st.setLong(1, now)
                st.executeUpdate()
            }
            db.prepareStatement(
                "insert into library_tasks(id, task_type, target_id, target_name, priority, trigger_source, status, retry_count, max_retries, total_items, processed_items, succeeded_items, failed_items, created_at, updated_at) " +
                    "values(?, 'parse_book', ?, ?, 60, ?, 'pending', 0, ?, 1, 0, 0, 0, ?, ?)"
            ).use { st ->
                for ((bookId, title) in failedIds) {
                    st.setString(1, UUID.randomUUID().toString())
                    st.setString(2, bookId)
                    st.setString(3, title)
                    st.setString(4, normSource)
                    st.setInt(5, maxRetries)
                    st.setLong(6, now)
                    st.setLong(7, now)
                    st.addBatch()
                }
                st.executeBatch()
            }
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
        failedIds.size
    }

    /**
     * P1-10 & R4-5：补全所有处于 `pending` 状态但缺少有效后台解析任务（如先前被取消任务或按需模式扫描入库）的书籍；
     * 若由用户显式触发（`triggerSource = "manual"`），同时将已滞留的 `auto` 待解析任务提升为 `manual` 以便在按需模式下立即执行。
     */
    fun enqueuePendingBooksMissingTasks(
        maxRetries: Int,
        priority: Int = 50,
        triggerSource: String = "auto",
    ): Int = database.withWrite { db ->
        val now = System.currentTimeMillis()
        val normSource = normalizeTriggerSource(triggerSource)
        val orphaned = mutableListOf<Pair<String, String>>()
        db.prepareStatement(
            """
            select b.id, b.title
            from library_books b
            where b.parse_status = 'pending'
              and not exists (
                  select 1 from library_tasks t
                  where t.task_type in ('parse_book', 'reparse_book')
                    and t.target_id = b.id
                    and t.status in ('pending', 'running', 'paused')
              )
            order by b.added_at asc
            """.trimIndent()
        ).use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) orphaned.add(rs.getString(1) to (rs.getString(2) ?: ""))
            }
        }
        val prevAutoCommit = db.autoCommit
        db.autoCommit = false
        var upgraded = 0
        try {
            if (normSource == "manual") {
                db.prepareStatement(
                    "update library_tasks set trigger_source = 'manual', priority = max(priority, ?), status = 'pending', updated_at = ? " +
                        "where task_type in ('parse_book', 'reparse_book') and status in ('pending', 'paused') and trigger_source = 'auto'"
                ).use { st ->
                    st.setInt(1, priority)
                    st.setLong(2, now)
                    upgraded = st.executeUpdate()
                }
            }
            if (orphaned.isNotEmpty()) {
                db.prepareStatement(
                    "insert into library_tasks(id, task_type, target_id, target_name, priority, trigger_source, status, retry_count, max_retries, total_items, processed_items, succeeded_items, failed_items, created_at, updated_at) " +
                        "values(?, 'parse_book', ?, ?, ?, ?, 'pending', 0, ?, 1, 0, 0, 0, ?, ?)"
                ).use { st ->
                    var batch = 0
                    for ((bookId, title) in orphaned) {
                        st.setString(1, UUID.randomUUID().toString())
                        st.setString(2, bookId)
                        st.setString(3, title)
                        st.setInt(4, priority)
                        st.setString(5, normSource)
                        st.setInt(6, maxRetries)
                        st.setLong(7, now)
                        st.setLong(8, now)
                        st.addBatch()
                        batch++
                        if (batch % 500 == 0) st.executeBatch()
                    }
                    if (batch % 500 != 0) st.executeBatch()
                }
            }
            db.commit()
        } catch (t: Throwable) {
            runCatching { db.rollback() }
            throw t
        } finally {
            db.autoCommit = prevAutoCommit
        }
        orphaned.size + upgraded
    }

    private fun mapTaskRow(rs: ResultSet) = LocalLibraryTaskItem(
        id = rs.getString(1),
        taskType = rs.getString(2),
        targetId = rs.getString(3) ?: "",
        targetName = rs.getString(4) ?: "",
        priority = rs.getInt(5),
        triggerSource = rs.getString(19) ?: "auto",
        status = rs.getString(6),
        stage = rs.getString(20) ?: "",
        retryCount = rs.getInt(7),
        maxRetries = rs.getInt(8),
        totalItems = rs.getInt(9),
        processedItems = rs.getInt(10),
        succeededItems = rs.getInt(11),
        failedItems = rs.getInt(12),
        waitingItems = rs.getInt(21),
        duplicateItems = rs.getInt(22),
        currentItem = rs.getString(13),
        errorMessage = rs.getString(14),
        createdAt = rs.getLong(15),
        startedAt = rs.getObject(16)?.let { (it as Number).toLong() },
        walkFinishedAt = rs.getObject(23)?.let { (it as Number).toLong() },
        ingestFinishedAt = rs.getObject(24)?.let { (it as Number).toLong() },
        parseFinishedAt = rs.getObject(25)?.let { (it as Number).toLong() },
        updatedAt = rs.getLong(17),
        finishedAt = rs.getObject(18)?.let { (it as Number).toLong() },
    )

    // ==================== 日志与清理 ====================

    fun appendLog(taskId: String?, level: String, message: String) = database.withWrite { db ->
        db.prepareStatement("insert into library_scan_logs(task_id, level, message, created_at) values(?, ?, ?, ?)").use { st ->
            st.setString(1, taskId)
            st.setString(2, level)
            st.setString(3, message.take(2000))
            st.setLong(4, System.currentTimeMillis())
            st.executeUpdate()
        }
    }

    fun listLogs(limit: Int = 100): List<LocalLibraryLogItem> = database.withRead { db ->
        val list = mutableListOf<LocalLibraryLogItem>()
        db.prepareStatement("select id, task_id, level, message, created_at from library_scan_logs order by id desc limit ?").use { st ->
            st.setInt(1, limit.coerceIn(1, 500))
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(
                        LocalLibraryLogItem(
                            id = rs.getLong(1),
                            taskId = rs.getString(2),
                            level = rs.getString(3) ?: "info",
                            message = rs.getString(4) ?: "",
                            createdAt = rs.getLong(5),
                        )
                    )
                }
            }
        }
        list
    }

    /** 定期清理 14 天前的过期日志和已完成历史任务（避免数据库膨胀）。 */
    fun pruneOldLogsAndTasks(keepDays: Int = 14) = database.withWrite { db ->
        val cutoff = System.currentTimeMillis() - keepDays * 24L * 3600L * 1000L
        db.prepareStatement("delete from library_scan_logs where created_at < ?").use {
            it.setLong(1, cutoff)
            it.executeUpdate()
        }
        db.prepareStatement("delete from library_tasks where status in ('completed', 'canceled') and updated_at < ?").use {
            it.setLong(1, cutoff)
            it.executeUpdate()
        }
        db.prepareStatement("delete from library_scan_batch_items where task_id not in (select id from library_tasks)").use {
            it.executeUpdate()
        }
    }

    // ==================== 重复书籍检测与管理 ====================

    /** 扫描并更新疑似重复分组（同书名+同作者 或 归一化书名相同且字数接近），永久跳过用户已取消关联的忽略记录。 */
    fun detectSuspectedDuplicates() = database.withWrite { db ->
        data class Candidate(val id: String, val title: String, val author: String, val wordCount: Long, val fileSize: Long, val hash: String?)
        val books = mutableListOf<Candidate>()
        db.prepareStatement("select id, title, author, word_count, file_size, content_hash from library_books where parse_status != 'missing'").use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    books.add(Candidate(rs.getString(1), rs.getString(2) ?: "", rs.getString(3) ?: "", rs.getLong(4), rs.getLong(5), rs.getString(6)))
                }
            }
        }
        val ignoredPairs = mutableSetOf<Pair<String, String>>()
        db.prepareStatement("select group_key, book_id from library_duplicates where is_ignored = 1").use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    ignoredPairs.add(rs.getString(1) to rs.getString(2))
                }
            }
        }
        val byNormTitle = books.groupBy { LocalLibraryMetadata.normalizeForMatch(it.title) }.filterKeys { it.length >= 2 }
        val now = System.currentTimeMillis()
        val activeGroupKeys = mutableSetOf<String>()
        val maxCandidatesPerTitle = 200
        for ((normTitle, group) in byNormTitle) {
            if (group.size < 2) continue
            val groupKey = "suspected:$normTitle"
            val eligible = group.filter { (groupKey to it.id) !in ignoredPairs }
            if (eligible.size < 2) continue
            // 同名书可能来自错误导入或聚合书源，限制单组候选规模，避免 O(n²) 占满 CPU。
            val candidates = if (eligible.size > maxCandidatesPerTitle) {
                eligible.sortedWith(compareByDescending<Candidate> { it.hash != null }.thenByDescending { it.wordCount }.thenByDescending { it.fileSize })
                    .take(maxCandidatesPerTitle)
            } else eligible
            // 按「同作者」或「字数接近（相差 <= 20%）」聚合
            val matched = mutableListOf<Candidate>()
            for (i in candidates.indices) {
                for (j in i + 1 until candidates.size) {
                    val a = candidates[i]
                    val b = candidates[j]
                    val sameAuthor = a.author.isNotBlank() && a.author.equals(b.author, ignoreCase = true)
                    val wordsClose = a.wordCount > 0 && b.wordCount > 0 &&
                        kotlin.math.abs(a.wordCount - b.wordCount).toDouble() / maxOf(a.wordCount, b.wordCount).toDouble() <= 0.2
                    val sizeClose = a.fileSize > 0 && b.fileSize > 0 &&
                        kotlin.math.abs(a.fileSize - b.fileSize).toDouble() / maxOf(a.fileSize, b.fileSize).toDouble() <= 0.2
                    if (sameAuthor || wordsClose || sizeClose) {
                        if (a !in matched) matched.add(a)
                        if (b !in matched) matched.add(b)
                    }
                }
            }
            if (matched.size < 2) continue
            activeGroupKeys.add(groupKey)
            val best = matched.maxByOrNull { it.wordCount * 10 + it.fileSize }!!
            db.prepareStatement(
                """
                insert into library_duplicates(group_key, dup_type, book_id, is_primary, is_hidden, is_ignored, similarity, reason, created_at)
                values(?, 'suspected', ?, ?, 0, 0, ?, ?, ?)
                on conflict(group_key, book_id) do update set
                    dup_type = excluded.dup_type,
                    similarity = excluded.similarity,
                    reason = excluded.reason
                """.trimIndent()
            ).use { st ->
                for (c in matched) {
                    val reason = when {
                        c.hash != null && c.hash == best.hash -> "SHA256 完全一致"
                        c.author.isNotBlank() && c.author.equals(best.author, ignoreCase = true) -> "书名与作者相同"
                        else -> "书名相同且字数/体积接近"
                    }
                    st.setString(1, groupKey)
                    st.setString(2, c.id)
                    st.setInt(3, if (c.id == best.id) 1 else 0)
                    st.setDouble(4, if (c.hash != null && c.hash == best.hash) 1.0 else 0.85)
                    st.setString(5, reason)
                    st.setLong(6, now)
                    st.addBatch()
                }
                st.executeBatch()
            }
            // 同一分组中已不再匹配的成员也要删除，永久忽略记录保留。
            val matchedIds = matched.map { it.id }
            val placeholders = matchedIds.joinToString(",") { "?" }
            db.prepareStatement(
                "delete from library_duplicates where group_key = ? and is_ignored = 0 and book_id not in ($placeholders)"
            ).use { del ->
                del.setString(1, groupKey)
                matchedIds.forEachIndexed { index, id -> del.setString(index + 2, id) }
                del.executeUpdate()
            }
        }
        // 删除本轮已不再满足条件的自动关系，永久忽略记录保留。
        db.prepareStatement("select distinct group_key from library_duplicates where dup_type = 'suspected' and is_ignored = 0").use { st ->
            st.executeQuery().use { rs ->
                val staleGroups = mutableListOf<String>()
                while (rs.next()) {
                    val key = rs.getString(1)
                    if (key !in activeGroupKeys) staleGroups.add(key)
                }
                db.prepareStatement("delete from library_duplicates where group_key = ? and dup_type = 'suspected' and is_ignored = 0").use { del ->
                    for (key in staleGroups) {
                        del.setString(1, key)
                        del.addBatch()
                    }
                    del.executeBatch()
                }
            }
        }
    }

    fun listDuplicateGroups(): List<LocalLibraryDuplicateGroup> {
        val groups = LinkedHashMap<String, Pair<String, MutableList<LocalLibraryDuplicateMember>>>()

        // 1. 精确重复：同一 book_id 下关联了 >= 2 个非缺失文件路径
        val exactMultiFileBookIds = database.withRead { db ->
            val ids = mutableListOf<Pair<String, String>>()
            db.prepareStatement(
                "select book_id, min(sha256), max(sha256), count(*) from library_files where status != 'missing' group by book_id having count(*) > 1 and count(sha256) = count(*)"
            ).use { st ->
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        val bookId = rs.getString(1)
                        val minHash = rs.getString(2)
                        val maxHash = rs.getString(3)
                        if (!minHash.isNullOrBlank() && minHash == maxHash) ids.add(bookId to minHash)
                    }
                }
            }
            ids
        }
        for ((bookId, hash) in exactMultiFileBookIds) {
            val book = getBook(bookId) ?: continue
            val files = listFilesForBook(bookId).filter { it.status != "missing" }
            val members = files.map { f ->
                LocalLibraryDuplicateMember(
                    book = book.copy(relativePath = f.relativePath, fileSize = f.fileSize),
                    isPrimary = f.isPrimary,
                    isHidden = !f.isPrimary,
                    similarity = 1.0,
                    reason = "精确重复（SHA256 相同，未重复解析）",
                )
            }
            groups["exact:$hash"] = "exact" to members.toMutableList()
        }

        // 2. 疑似重复组（来自 library_duplicates 表，排除永久忽略的记录）
        data class DupRow(val groupKey: String, val dupType: String, val bookId: String, val isPrimary: Boolean, val isHidden: Boolean, val similarity: Double, val reason: String?)
        val rows = database.withRead { db ->
            val list = mutableListOf<DupRow>()
            db.prepareStatement(
                "select group_key, dup_type, book_id, is_primary, is_hidden, similarity, reason " +
                    "from library_duplicates where is_ignored = 0 order by group_key asc, is_primary desc"
            ).use { st ->
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            DupRow(
                                groupKey = rs.getString(1),
                                dupType = rs.getString(2),
                                bookId = rs.getString(3),
                                isPrimary = rs.getInt(4) != 0,
                                isHidden = rs.getInt(5) != 0,
                                similarity = rs.getDouble(6),
                                reason = rs.getString(7),
                            )
                        )
                    }
                }
            }
            list
        }
        for (row in rows) {
            val book = getBook(row.bookId) ?: continue
            val entry = groups.getOrPut(row.groupKey) { row.dupType to mutableListOf() }
            entry.second.add(
                LocalLibraryDuplicateMember(
                    book = book,
                    isPrimary = row.isPrimary,
                    isHidden = row.isHidden,
                    similarity = row.similarity,
                    reason = row.reason,
                )
            )
        }

        return groups.entries
            .filter { it.value.second.size >= 2 }
            .map { (key, pair) -> LocalLibraryDuplicateGroup(groupKey = key, dupType = pair.first, members = pair.second) }
    }

    fun applyDuplicateAction(req: LocalLibraryDuplicateActionRequest): Boolean = database.withWrite { db ->
        val now = System.currentTimeMillis()
        when (req.action) {
            "set_primary" -> {
                // 精确重复组的成员是同一书籍下的多个文件路径，前端传入的是同一个 bookId，
                // 没有可区分的文件主键时保持原有成功语义，避免把合法的精确组操作误判为越权。
                if (req.groupKey.startsWith("exact:")) return@withWrite true
                val belongsToGroup = db.prepareStatement(
                    "select 1 from library_duplicates where group_key = ? and book_id = ? and is_ignored = 0 limit 1"
                ).use {
                    it.setString(1, req.groupKey)
                    it.setString(2, req.bookId)
                    it.executeQuery().use { rs -> rs.next() }
                }
                if (!belongsToGroup) return@withWrite false
                db.prepareStatement("update library_duplicates set is_primary = case when book_id = ? then 1 else 0 end where group_key = ? and is_ignored = 0").use {
                    it.setString(1, req.bookId)
                    it.setString(2, req.groupKey)
                    it.executeUpdate()
                }
                // 统一重算整个分组，清理之前主书选择遗留的 hidden_duplicate/primary_book_id。
                db.prepareStatement(
                    """
                    update library_books
                    set hidden_duplicate = case when exists (
                        select 1 from library_duplicates d
                        where d.group_key = ? and d.book_id = library_books.id and d.is_ignored = 0 and d.is_hidden = 1
                    ) then 1 else 0 end,
                    primary_book_id = case when id = ? then null else ? end,
                    updated_at = ?
                    where id in (select book_id from library_duplicates where group_key = ? and is_ignored = 0)
                    """.trimIndent()
                ).use {
                    it.setString(1, req.groupKey)
                    it.setString(2, req.bookId)
                    it.setString(3, req.bookId)
                    it.setLong(4, now)
                    it.setString(5, req.groupKey)
                    it.executeUpdate()
                }
                true
            }
            "hide" -> {
                db.prepareStatement("update library_duplicates set is_hidden = 1 where group_key = ? and book_id = ? and is_ignored = 0").use {
                    it.setString(1, req.groupKey)
                    it.setString(2, req.bookId)
                    it.executeUpdate()
                }
                db.prepareStatement("update library_books set hidden_duplicate = 1, updated_at = ? where id = ?").use {
                    it.setLong(1, now)
                    it.setString(2, req.bookId)
                    it.executeUpdate()
                }
                true
            }
            "unhide" -> {
                db.prepareStatement("update library_duplicates set is_hidden = 0 where group_key = ? and book_id = ? and is_ignored = 0").use {
                    it.setString(1, req.groupKey)
                    it.setString(2, req.bookId)
                    it.executeUpdate()
                }
                db.prepareStatement("update library_books set hidden_duplicate = 0, updated_at = ? where id = ?").use {
                    it.setLong(1, now)
                    it.setString(2, req.bookId)
                    it.executeUpdate()
                }
                true
            }
            "unlink" -> {
                // P2-12：写入永久忽略标记（is_ignored = 1），后续定时扫描绝不重新关联
                db.prepareStatement(
                    """
                    insert into library_duplicates(group_key, dup_type, book_id, is_primary, is_hidden, is_ignored, similarity, reason, created_at)
                    values(?, 'suspected', ?, 0, 0, 1, 0.0, '用户取消关联（永久忽略）', ?)
                    on conflict(group_key, book_id) do update set is_ignored = 1, is_hidden = 0, is_primary = 0
                    """.trimIndent()
                ).use {
                    it.setString(1, req.groupKey)
                    it.setString(2, req.bookId)
                    it.setLong(3, now)
                    it.executeUpdate()
                }
                db.prepareStatement("update library_books set hidden_duplicate = 0, primary_book_id = null, updated_at = ? where id = ?").use {
                    it.setLong(1, now)
                    it.setString(2, req.bookId)
                    it.executeUpdate()
                }
                true
            }
            else -> false
        }
    }

    // ==================== 统计看板汇总 ====================

    data class DbStats(
        val totalBooks: Long,
        val totalOriginalBytes: Long,
        val txtCount: Long,
        val epubCount: Long,
        val parsedCount: Long,
        val pendingCount: Long,
        val parsingCount: Long,
        val failedCount: Long,
        val duplicateCount: Long,
        val missingCount: Long,
        val readCount: Long,
        val unreadCount: Long,
        val favoriteCount: Long,
        val inShelfCount: Long,
    )

    fun queryDbStats(): DbStats = database.withRead { db ->
        var total = 0L; var totalBytes = 0L; var txt = 0L; var epub = 0L
        var parsed = 0L; var pending = 0L; var parsing = 0L; var failed = 0L
        var missing = 0L; var read = 0L; var unread = 0L; var fav = 0L

        db.prepareStatement(
            """
            select
                count(*),
                coalesce(sum(file_size), 0),
                coalesce(sum(case when lower(format) in ('txt', 'text') then 1 else 0 end), 0),
                coalesce(sum(case when lower(format) = 'epub' then 1 else 0 end), 0),
                coalesce(sum(case when parse_status = 'parsed' then 1 else 0 end), 0),
                coalesce(sum(case when parse_status = 'pending' then 1 else 0 end), 0),
                coalesce(sum(case when parse_status = 'parsing' then 1 else 0 end), 0),
                coalesce(sum(case when parse_status = 'failed' then 1 else 0 end), 0),
                coalesce(sum(case when parse_status = 'missing' then 1 else 0 end), 0),
                coalesce(sum(case when read_status in ('reading', 'finished') then 1 else 0 end), 0),
                coalesce(sum(case when read_status = 'unread' then 1 else 0 end), 0),
                coalesce(sum(case when is_favorite = 1 then 1 else 0 end), 0)
            from library_books
            """.trimIndent()
        ).use { st ->
            st.executeQuery().use { rs ->
                if (rs.next()) {
                    total = rs.getLong(1)
                    totalBytes = rs.getLong(2)
                    txt = rs.getLong(3)
                    epub = rs.getLong(4)
                    parsed = rs.getLong(5)
                    pending = rs.getLong(6)
                    parsing = rs.getLong(7)
                    failed = rs.getLong(8)
                    missing = rs.getLong(9)
                    read = rs.getLong(10)
                    unread = rs.getLong(11)
                    fav = rs.getLong(12)
                }
            }
        }

        val dupFiles = db.prepareStatement("select count(*) from library_files where status = 'duplicate'").use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val dupSuspected = db.prepareStatement(
            "select count(*) from (select group_key from library_duplicates where is_ignored = 0 group by group_key having count(*) >= 2) t"
        ).use { st ->
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val inShelf = db.prepareStatement(
            "select count(*) from book_shelf where source_id = ? and book_url like 'local://lib/%'"
        ).use { st ->
            st.setString(1, LocalBookParser.LOC_BOOK_SOURCE_ID)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

        DbStats(
            totalBooks = total,
            totalOriginalBytes = totalBytes,
            txtCount = txt,
            epubCount = epub,
            parsedCount = parsed,
            pendingCount = pending,
            parsingCount = parsing,
            failedCount = failed,
            duplicateCount = dupFiles + dupSuspected,
            missingCount = missing,
            readCount = read,
            unreadCount = unread,
            favoriteCount = fav,
            inShelfCount = inShelf,
        )
    }

    /** 查询长期未阅读的 EPUB 书籍 ID 列表（用于按天清理可重建缓存）。 */
    fun listUnusedEpubBookIds(unusedDays: Int): List<String> = database.withRead { db ->
        val cutoff = System.currentTimeMillis() - unusedDays.coerceAtLeast(1) * 24L * 3600L * 1000L
        val ids = mutableListOf<String>()
        db.prepareStatement(
            "select id from library_books where lower(format) = 'epub' and last_read_at < ?"
        ).use { st ->
            st.setLong(1, cutoff)
            st.executeQuery().use { rs ->
                while (rs.next()) ids.add(rs.getString(1))
            }
        }
        ids
    }

    /** 列出所有待重建索引的活跃书籍 ID。 */
    fun listAllActiveBookIds(): List<Pair<String, String>> = database.withRead { db ->
        val list = mutableListOf<Pair<String, String>>()
        db.prepareStatement("select id, title from library_books where parse_status != 'missing'").use { st ->
            st.executeQuery().use { rs ->
                while (rs.next()) list.add(rs.getString(1) to (rs.getString(2) ?: ""))
            }
        }
        list
    }
}
