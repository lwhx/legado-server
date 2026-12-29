package io.legado.server

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.nio.file.Files

@Serializable
private data class FavoriteToggleRequest(val favorite: Boolean)

@Serializable
private data class ReadStatusUpdateRequest(val status: String)

/**
 * 独立本地书库 HTTP / SSE 路由模块。
 * 所有接口严格复用现有 [AuthService] 会话鉴权与 CSRF 防护。
 */
private fun readBoundedMultipartBytes(input: java.io.InputStream, maxBytes: Int): ByteArray? {
    val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        total += read
        if (total > maxBytes) return null
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

fun Route.localLibraryRoutes(
    auth: AuthService,
    service: LocalLibraryService,
    coverCache: CoverCache,
) {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    route("/api/local-library") {
        // 1. 服务端分页查询本地书库
        get("/books") {
            if (auth.requireSession(call) == null) return@get
            val q = call.request.queryParameters
            val settings = service.getSettings()
            val page = q["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val pageSize = q["pageSize"]?.toIntOrNull()?.let {
                if (it in setOf(24, 48, 96, 192)) it else it.coerceIn(1, 200)
            } ?: settings.defaultPageSize
            val resp = service.store.queryBooks(
                keyword = q["q"],
                searchField = q["field"],
                category = q["category"],
                folder = q["folder"],
                format = q["format"],
                parseStatus = q["parseStatus"],
                readStatus = q["readStatus"],
                favorite = q["favorite"]?.toBooleanStrictOrNull(),
                inShelf = q["inShelf"]?.toBooleanStrictOrNull(),
                minWords = q["minWords"]?.toLongOrNull(),
                maxWords = q["maxWords"]?.toLongOrNull(),
                minSizeBytes = q["minSizeBytes"]?.toLongOrNull(),
                maxSizeBytes = q["maxSizeBytes"]?.toLongOrNull(),
                includeHiddenDuplicates = q["includeHidden"]?.toBooleanStrictOrNull() ?: false,
                sort = q["sort"] ?: "added_desc",
                randomSeed = q["randomSeed"]?.toLongOrNull(),
                page = page,
                pageSize = pageSize,
            )
            call.respond(resp)
        }

        // 2. 单书详情（含文件列表）
        get("/books/{id}") {
            if (auth.requireSession(call) == null) return@get
            val id = call.parameters["id"].orEmpty()
            val book = service.store.getBook(id) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@get
            }
            val files = service.store.listFilesForBook(id)
            call.respond(LocalLibraryBookDetail(book = book, files = files))
        }

        // 3. 编辑书籍元数据（标记 manual_edited=1，不被后续扫描覆盖）
        put("/books/{id}") {
            if (auth.requireSession(call, true) == null) return@put
            val id = call.parameters["id"].orEmpty()
            val req = call.receive<LocalLibraryBookEditRequest>()
            val updated = service.store.editBook(id, req) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@put
            }
            call.respond(updated)
        }

        // 4. 修改封面
        post("/books/{id}/cover") {
            if (auth.requireSession(call, true) == null) return@post
            val id = call.parameters["id"].orEmpty()
            val book = service.store.getBook(id) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@post
            }
            val multipart = call.receiveMultipart()
            var uploadedBytes: ByteArray? = null
            var uploadedType = "image/jpeg"
            multipart.forEachPart { part ->
                if (part is PartData.FileItem && uploadedBytes == null) {
                    val bytes = readBoundedMultipartBytes(part.streamProvider(), 10 * 1024 * 1024)
                    if (bytes != null && bytes.isNotEmpty()) {
                        uploadedBytes = bytes
                        uploadedType = part.contentType?.toString() ?: "image/jpeg"
                    }
                }
                part.dispose()
            }
            val bytes = uploadedBytes ?: run {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_cover", "请上传有效的封面图片（不超过 10MB）"))
                return@post
            }
            val coverKey = coverCache.saveCoverBytes(
                bytes = bytes,
                contentType = uploadedType,
                book = CoverBookRef(book.title, LocalBookParser.LOC_BOOK_SOURCE_ID, book.bookUrl),
            )
            service.store.updateBookCover(id, coverKey, uploadedType)
            call.respond(service.store.getBook(id) ?: book)
        }

        // 5. 重新解析（支持手动指定编码、自动重新识别编码、自定义正则）
        post("/books/{id}/reparse") {
            if (auth.requireSession(call, true) == null) return@post
            val id = call.parameters["id"].orEmpty()
            val req = runCatching { call.receive<LocalLibraryReparseRequest>() }.getOrDefault(LocalLibraryReparseRequest())
            call.respond(service.requestReparseBook(id, req))
        }

        // 5.1 小说完整性检测（只读分析，不修改原文件）
        get("/books/{id}/integrity") {
            if (auth.requireSession(call) == null) return@get
            val id = call.parameters["id"].orEmpty()
            val report = service.checkBookIntegrity(id) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@get
            }
            call.respond(report)
        }

        // 5.2 分章正则只读试分章预览（不落库、不修改缓存与原文件）
        post("/books/{id}/preview-toc") {
            if (auth.requireSession(call, true) == null) return@post
            val id = call.parameters["id"].orEmpty()
            val req = runCatching { call.receive<LocalLibraryTocPreviewRequest>() }.getOrDefault(LocalLibraryTocPreviewRequest())
            val preview = service.previewBookToc(id, req) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@post
            }
            call.respond(preview)
        }

        // 6. 加入 / 移出书架
        post("/books/{id}/shelf") {
            if (auth.requireSession(call, true) == null) return@post
            val id = call.parameters["id"].orEmpty()
            if (!service.store.addToBookshelf(id)) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@post
            }
            call.respond(LocalLibrarySimpleResponse(ok = true, message = "已加入书架"))
        }
        delete("/books/{id}/shelf") {
            if (auth.requireSession(call, true) == null) return@delete
            val id = call.parameters["id"].orEmpty()
            service.store.removeFromBookshelf(id)
            call.respond(LocalLibrarySimpleResponse(ok = true, message = "已移出书架（保留本地书库记录与原始文件）"))
        }

        // 7. 收藏与阅读状态
        post("/books/{id}/favorite") {
            if (auth.requireSession(call, true) == null) return@post
            val id = call.parameters["id"].orEmpty()
            val req = call.receive<FavoriteToggleRequest>()
            service.store.setFavorite(id, req.favorite)
            call.respond(LocalLibrarySimpleResponse(ok = true, message = if (req.favorite) "已收藏" else "已取消收藏"))
        }
        post("/books/{id}/read-status") {
            if (auth.requireSession(call, true) == null) return@post
            val id = call.parameters["id"].orEmpty()
            val req = call.receive<ReadStatusUpdateRequest>()
            service.store.setReadStatus(id, req.status)
            call.respond(LocalLibrarySimpleResponse(ok = true, message = "已更新阅读状态"))
        }
        delete("/books/{id}/progress") {
            if (auth.requireSession(call, true) == null) return@delete
            val id = call.parameters["id"].orEmpty()
            if (service.store.getBook(id) == null) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@delete
            }
            service.clearBookReadingProgress(id)
            call.respond(LocalLibrarySimpleResponse(ok = true, message = "已清空阅读记录（保留书籍、收藏与原文件）"))
        }

        // 8. 批量操作
        post("/books/batch") {
            if (auth.requireSession(call, true) == null) return@post
            val req = call.receive<LocalLibraryBatchRequest>()
            call.respond(service.executeBatch(req))
        }

        // 9. 分类树、文件夹树与授权子目录列表
        get("/categories") {
            if (auth.requireSession(call) == null) return@get
            call.respond(service.store.listCategories())
        }
        get("/folders") {
            if (auth.requireSession(call) == null) return@get
            call.respond(service.store.listFolderTree())
        }
        get("/subdirs") {
            if (auth.requireSession(call) == null) return@get
            call.respond(service.listAuthorizedSubdirs())
        }

        // 10. 网页后台配置中心
        get("/settings") {
            if (auth.requireSession(call) == null) return@get
            call.respond(service.getSettings())
        }
        put("/settings") {
            if (auth.requireSession(call, true) == null) return@put
            val req = call.receive<LocalLibrarySettings>()
            call.respond(service.updateSettings(req))
        }

        // 11. 统计看板与空文件超时清单
        get("/stats") {
            if (auth.requireSession(call) == null) return@get
            call.respond(service.getStats())
        }
        get("/empty-files") {
            if (auth.requireSession(call) == null) return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            call.respond(service.store.listEmptyFailedFiles(limit))
        }
        get("/anomalies") {
            if (auth.requireSession(call) == null) return@get
            val type = call.request.queryParameters["type"] ?: "all"
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
            call.respond(service.listAnomalies(type, limit))
        }
        post("/anomalies/cleanup-missing") {
            if (auth.requireSession(call, true) == null) return@post
            val req = runCatching { call.receive<LocalLibraryCleanupMissingRequest>() }
                .getOrDefault(LocalLibraryCleanupMissingRequest())
            val res = service.cleanupMissingRecords(req)
            if (res.ok) {
                call.respond(res)
            } else {
                call.respond(HttpStatusCode.Conflict, res)
            }
        }

        // 12. 扫描与后台任务管理 + SSE 实时进度
        get("/tasks") {
            if (auth.requireSession(call) == null) return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            call.respond(service.store.listTasks(limit))
        }
        get("/tasks/progress") {
            if (auth.requireSession(call) == null) return@get
            call.respond(service.getCurrentProgress())
        }
        get("/tasks/stream") {
            if (auth.requireSession(call) == null) return@get
            call.response.header("X-Accel-Buffering", "no")
            call.response.header(HttpHeaders.CacheControl, "no-cache, no-transform")
            call.respondTextWriter(contentType = ContentType.Text.EventStream) {
                val initial = json.encodeToString(service.getCurrentProgress())
                write("event: progress\ndata: $initial\n\n")
                flush()
                service.progressFlow.collect { progress ->
                    val payload = json.encodeToString(progress)
                    write("event: progress\ndata: $payload\n\n")
                    flush()
                }
            }
        }
        post("/scan") {
            if (auth.requireSession(call, true) == null) return@post
            val req = runCatching { call.receive<LocalLibraryScanRequest>() }.getOrDefault(LocalLibraryScanRequest())
            call.respond(service.triggerScan(req))
        }
        post("/tasks/pause") {
            if (auth.requireSession(call, true) == null) return@post
            call.respond(service.pauseTasks())
        }
        post("/tasks/resume") {
            if (auth.requireSession(call, true) == null) return@post
            call.respond(service.resumeTasks())
        }
        post("/tasks/cancel") {
            if (auth.requireSession(call, true) == null) return@post
            call.respond(service.cancelTasks())
        }
        post("/tasks/retry-failed") {
            if (auth.requireSession(call, true) == null) return@post
            call.respond(service.retryFailedTasks())
        }
        post("/tasks/resume-pending") {
            if (auth.requireSession(call, true) == null) return@post
            call.respond(service.resumePendingParseTasks())
        }
        get("/logs") {
            if (auth.requireSession(call) == null) return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            call.respond(service.store.listLogs(limit))
        }

        // 13. 重复书籍管理
        get("/duplicates") {
            if (auth.requireSession(call) == null) return@get
            call.respond(service.store.listDuplicateGroups())
        }
        post("/duplicates/action") {
            if (auth.requireSession(call, true) == null) return@post
            val req = call.receive<LocalLibraryDuplicateActionRequest>()
            val ok = service.store.applyDuplicateAction(req)
            call.respond(LocalLibrarySimpleResponse(ok = ok, message = if (ok) "操作成功" else "无效操作"))
        }

        // 14. 缓存管理
        post("/cache/cleanup") {
            if (auth.requireSession(call, true) == null) return@post
            val req = runCatching { call.receive<LocalLibraryCacheCleanupRequest>() }.getOrDefault(LocalLibraryCacheCleanupRequest())
            val res = service.cleanupCache(req)
            if (res.ok) {
                call.respond(res)
            } else {
                call.respond(HttpStatusCode.BadRequest, res)
            }
        }
        post("/cache/rebuild-index") {
            if (auth.requireSession(call, true) == null) return@post
            call.respond(service.rebuildAllChapterIndexes())
        }

        // 15. EPUB 正文内嵌图片读取
        get("/epub-asset/{bookId}/{assetName}") {
            if (auth.requireSession(call) == null) return@get
            val bookId = call.parameters["bookId"].orEmpty()
            val assetName = call.parameters["assetName"].orEmpty()
            val asset = service.resolveEpubAsset(bookId, assetName) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "图片资源不存在"))
                return@get
            }
            val ct = when (assetName.substringAfterLast('.', "").lowercase()) {
                "png" -> ContentType.Image.PNG
                "gif" -> ContentType.Image.GIF
                "webp" -> ContentType.parse("image/webp")
                "svg" -> ContentType.Image.SVG
                else -> ContentType.Image.JPEG
            }
            call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
            call.respondBytes(Files.readAllBytes(asset), ct)
        }
    }
}
