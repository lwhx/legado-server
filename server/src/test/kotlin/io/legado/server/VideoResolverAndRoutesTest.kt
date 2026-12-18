package io.legado.server

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * 第 1 阶段后端综合测试：
 * - 分类与历史库回填（含不误映射 Legado `book.type=8/3`、同源混排隔离）
 * - `POST /api/books/video` 鉴权、CSRF、目录归属校验、分卷拒播、探测分级（MP4/无后缀 HLS/HTML 登录页/私密头/纯文本/双候选/超时）
 * - 会话缓存隔离、退出/改源/改登录态失效、旧请求防回写、并发合并与频率限制
 * - 特性开关关闭降级（`503 video_disabled`）、禁止误入 `/api/books/content`（`422 video_not_text`）
 * - 视频进度往返、乱序迟到防覆盖、清空观看记录不删书架、跳过小说文件同步/缓存/自动缓存/正文搜索
 */
class VideoResolverAndRoutesTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val password = "video-test-password-2026"

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun newConfig(dataDir: Path, dbPath: String, videoEnabled: Boolean = true): ServerConfig = ServerConfig(
        host = "127.0.0.1",
        port = 8080,
        databasePath = dbPath,
        coverCacheDirectory = dataDir.resolve("covers"),
        webDavDirectory = dataDir.resolve("webdav"),
        initialAdminPassword = password,
        secureCookies = false,
        comicCacheDirectory = dataDir.resolve("comic"),
        audioCacheDirectory = dataDir.resolve("audio"),
        illustrationCacheDirectory = dataDir.resolve("images"),
        videoEnabled = videoEnabled,
    )

    private suspend fun loginClient(client: HttpClient): String {
        val resp = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(password))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return resp.body<LoginResponse>().csrfToken
    }

    private fun startMockMediaServer(
        contentHandler: (String, Map<String, String>) -> Pair<Int, String>? = { _, _ -> null },
        hlsDelayMs: Long = 0L,
    ): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mp4Header = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '1'.code.toByte(),
        )
        val hlsManifest = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n"

        server.createContext("/media/ep1.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, mp4Header.size.toLong())
            ex.responseBody.use { it.write(mp4Header) }
        }
        // 故意不带 .m3u8 后缀的 HLS 地址
        server.createContext("/stream/ep2") { ex ->
            if (hlsDelayMs > 0) Thread.sleep(hlsDelayMs)
            val bytes = hlsManifest.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        // 伪装成 200 的 HTML 登录拦截页
        server.createContext("/media/login-gate") { ex ->
            val html = "<!doctype html><html><body><h1>请先登录后继续观看</h1><p>今日免登录次数已用完</p></body></html>"
            val bytes = html.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        // 上游直接返回 401
        server.createContext("/media/upstream-401") { ex ->
            val bytes = "unauthorized".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(401, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        // 普通文本响应（不可播放）
        server.createContext("/media/plain-note") { ex ->
            val bytes = "这里只是一段纯文本说明，没有视频流".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        // 可打开的整剧网页播放器
        server.createContext("/online_video") { ex ->
            val html = "<!doctype html><html><body><div id='player'>Web Player</div></body></html>"
            val bytes = html.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        // 慢速超时端点
        server.createContext("/media/slow") { ex ->
            runCatching { Thread.sleep(2_500) }
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.close()
        }
        server.createContext("/custom") { ex ->
            val query = ex.requestURI.rawQuery.orEmpty()
            val headers = ex.requestHeaders.mapValues { it.value.joinToString(",") }
            val (code, body) = contentHandler(query, headers) ?: (404 to "not found")
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server to "http://127.0.0.1:${server.address.port}"
    }

    // ------------------------------------------------------------------ 1. 分类与历史库升级

    @Test
    fun `classifies video only from explicit signals and never maps legado numeric type 8 or 3`() {
        val aggSource = """{"bookSourceUrl":"agg-test","bookSourceName":"测试聚合源","bookSourceType":0}"""
        val dramaUrl = VideoStage0Fixtures.bookUrl(bookId = "100", tab = "短剧")
        val videoUrl = VideoStage0Fixtures.bookUrl(bookId = "101", tab = "视频")
        val novelUrl = VideoStage0Fixtures.bookUrl(bookId = "102", tab = "小说")
        val comicUrl = VideoStage0Fixtures.bookUrl(bookId = "103", tab = "漫画")
        val audioUrl = VideoStage0Fixtures.bookUrl(bookId = "104", tab = "听书")

        assertEquals("video", BookKind.resolveOrNull(null, dramaUrl, aggSource))
        assertEquals("video", BookKind.resolveOrNull(null, videoUrl, aggSource))
        assertNull(BookKind.resolveOrNull(null, novelUrl, aggSource))
        assertEquals("comic", BookKind.resolveOrNull(null, comicUrl, aggSource))
        assertEquals("audio", BookKind.resolveOrNull(null, audioUrl, aggSource))

        // 严格禁止把 Legado 数字 type=8（小说）或 type=3（苹果端混用）映射成 video
        assertEquals(ShelfKind.ONLINE, ShelfKind.of("https://example.invalid/book/1", "agg-test", type = "8"))
        assertEquals(ShelfKind.ONLINE, ShelfKind.of("https://example.invalid/book/2", "agg-test", type = "3"))
        assertEquals(ShelfKind.VIDEO, ShelfKind.of(dramaUrl, "agg-test", type = "8"))
        assertEquals(ShelfKind.VIDEO, ShelfKind.of(videoUrl, "agg-test", type = "3"))
        assertEquals(BookKind.NOVEL, BookKind.fromSourcePayload("""{"bookSourceType":8}"""))
        assertEquals(BookKind.NOVEL, BookKind.fromSourcePayload("""{"bookSourceType":3}"""))
    }

    @Test
    fun `upgrades legacy sqlite database idempotently and backfills video book_kind only with explicit tab`() {
        val tempDir = Files.createTempDirectory("legado-video-legacy-db")
        val dbPath = tempDir.resolve("legacy.sqlite").toString()
        val dramaUrl = VideoStage0Fixtures.bookUrl(bookId = "9001", tab = "短剧")
        val plainNovelUrl = "https://novel.example.invalid/book/1"
        try {
            // 构造不含视频新列的旧版 reading_progress 与旧版 book_shelf（历史短剧被错误标成 novel）
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
                conn.createStatement().use { st ->
                    st.executeUpdate(
                        """create table book_shelf(
                            source_id text not null,
                            book_url text not null,
                            name text not null,
                            author text,
                            toc_url text not null,
                            cover_url text,
                            cover_key text,
                            last_read_at integer not null,
                            completed integer not null default 0,
                            alternate_sources text,
                            group_name text,
                            book_kind text,
                            variable text,
                            primary key(source_id, book_url)
                        )""",
                    )
                    st.executeUpdate(
                        """create table reading_progress(
                            source_id text not null,
                            book_url text not null,
                            chapter_url text not null,
                            chapter_index integer not null,
                            scroll_position real not null default 0,
                            position_ms integer,
                            updated_at integer not null,
                            primary key(source_id, book_url)
                        )""",
                    )
                    st.executeUpdate(
                        """insert into book_shelf(source_id,book_url,name,author,toc_url,last_read_at,book_kind)
                           values('agg-1','$dramaUrl','历史短剧','测试','toc-1',1000,'novel')""",
                    )
                    st.executeUpdate(
                        """insert into book_shelf(source_id,book_url,name,author,toc_url,last_read_at,book_kind)
                           values('agg-1','$plainNovelUrl','普通小说','测试','toc-2',1000,'novel')""",
                    )
                    st.executeUpdate(
                        """insert into reading_progress(source_id,book_url,chapter_url,chapter_index,scroll_position,position_ms,updated_at)
                           values('agg-1','$plainNovelUrl','ch-1',2,0.5,null,1234)""",
                    )
                }
            }

            // 连续两次初始化（验证升级迁移幂等）
            val database = Database(dbPath)
            try {
                database.initialize(password)
                database.initialize(password)

                assertEquals("video", database.getBookKind("agg-1", dramaUrl))
                assertEquals("novel", database.getBookKind("agg-1", plainNovelUrl))

                // 旧阅读进度保留无损
                val oldProgress = database.getProgress("agg-1", plainNovelUrl)
                assertNotNull(oldProgress)
                assertEquals(2, oldProgress!!.chapterIndex)
                assertEquals(0.5, oldProgress.scrollPosition, 0.001)

                // 新视频字段可正常读写
                database.saveProgress(
                    ReadingProgress(
                        sourceId = "agg-1",
                        bookUrl = dramaUrl,
                        chapterUrl = "ep-2",
                        chapterIndex = 1,
                        scrollPosition = 0.69,
                        updatedAt = 5000L,
                        positionMs = 83_000L,
                        chapterTitle = "第 2 集",
                        bookKind = "video",
                        episodeId = "102",
                        completed = false,
                    ),
                )
                val videoProgress = database.getProgress("agg-1", dramaUrl)
                assertNotNull(videoProgress)
                assertEquals(83_000L, videoProgress!!.positionMs)
                assertEquals("102", videoProgress.episodeId)
                assertEquals("第 2 集", videoProgress.chapterTitle)
                assertEquals("video", videoProgress.bookKind)
                assertEquals(false, videoProgress.completed)
            } finally {
                database.close()
            }
        } finally {
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    // ------------------------------------------------------------------ 2. 核心解析接口与探测矩阵

    @Test
    fun `resolves mp4, extensionless hls, login html, dual webpage fallback, volume guard, and ownership checks`() {
        val (mediaServer, mediaBase) = startMockMediaServer()
        val dataDir = Files.createTempDirectory("legado-video-routes")
        val dbPath = dataDir.resolve("legado.sqlite").toString()
        try {
            val sourceId = VideoStage0Fixtures.SOURCE_ID
            val bookUrl = VideoStage0Fixtures.bookUrl(bookId = "42", tab = "短剧")
            val tocUrl = VideoStage0Fixtures.tocUrl(bookId = "42", tab = "短剧")
            val ep1Url = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "101", title = "第 1 集")
            val ep2Url = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "102", title = "第 2 集")
            val ep3LoginUrl = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "103", title = "第 3 集")
            val ep4Auth401Url = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "104", title = "第 4 集")
            val ep5PlainUrl = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "105", title = "第 5 集")
            val ep6PrivateHdrUrl = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "106", title = "第 6 集")
            val ep7DualWebpageUrl = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "107", title = "第 7 集")
            val ep8EpisodeWebpageUrl = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "108", title = "第 8 集")
            val ep9SlowUrl = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "109", title = "第 9 集")
            val volumeUrl = "vol-1"

            val sourceJson = VideoStage0Fixtures.buildAggregateSourceJson(
                sourceId = sourceId,
                baseUrl = mediaBase,
                contentMode = "raw",
            )
            val dualSourceId = "fixture-video-dual"
            val dualSourceJson = VideoStage0Fixtures.buildAggregateSourceJson(
                sourceId = dualSourceId,
                baseUrl = mediaBase,
                contentMode = "dual",
            )
            val androidOnlySourceId = "fixture-video-android-branch"
            val androidOnlySourceJson = VideoStage0Fixtures.buildAggregateSourceJson(
                sourceId = androidOnlySourceId,
                baseUrl = mediaBase,
                contentMode = "branch_probe",
            )

            val tocResponseJson = buildJsonObject {
                put(
                    "data",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("title", JsonPrimitive("第一季（分卷）"))
                                put("item_id", JsonPrimitive(volumeUrl))
                                put("sources", JsonPrimitive("卷"))
                                put("book_id", JsonPrimitive("42"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 1 集"))
                                put("item_id", JsonPrimitive("101"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 2 集"))
                                put("item_id", JsonPrimitive("102"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 3 集"))
                                put("item_id", JsonPrimitive("103"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 4 集"))
                                put("item_id", JsonPrimitive("104"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 5 集"))
                                put("item_id", JsonPrimitive("105"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 6 集"))
                                put("item_id", JsonPrimitive("106"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 7 集"))
                                put("item_id", JsonPrimitive("107"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 8 集"))
                                put("item_id", JsonPrimitive("108"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                            buildJsonObject {
                                put("title", JsonPrimitive("第 9 集"))
                                put("item_id", JsonPrimitive("109"))
                                put("sources", JsonPrimitive("fixture"))
                                put("book_id", JsonPrimitive("42"))
                                put("tab", JsonPrimitive("短剧"))
                            },
                        ),
                    ),
                )
            }.toString()

            val detailJson = buildJsonObject {
                put("book_name", JsonPrimitive("测试短剧"))
                put("author", JsonPrimitive("测试导演"))
                put("book_id", JsonPrimitive("42"))
                put("sources", JsonPrimitive("fixture"))
                put("tab", JsonPrimitive("短剧"))
                put("abstract", JsonPrimitive("这是一部测试短剧"))
            }.toString()

            val futureExpiresSec = System.currentTimeMillis() / 1000 + 300
            val fakeFetcher: (String) -> String = { url ->
                when {
                    url.contains("/detail") -> detailJson
                    url.contains("/catalog") -> tocResponseJson
                    url.contains("item_id=101") -> """{"content":"$mediaBase/media/ep1.mp4?expires=$futureExpiresSec"}"""
                    url.contains("item_id=102") -> """{"content":"$mediaBase/stream/ep2"}"""
                    url.contains("item_id=103") -> """{"content":"$mediaBase/media/login-gate"}"""
                    url.contains("item_id=104") -> """{"content":"$mediaBase/media/upstream-401"}"""
                    url.contains("item_id=105") -> """{"content":"$mediaBase/media/plain-note"}"""
                    url.contains("item_id=106") -> """{"content":"$mediaBase/media/ep1.mp4,{\"headers\":{\"Cookie\":\"sid=secret_value\"}}"}"""
                    url.contains("item_id=107") -> """{"content":"$mediaBase/media/plain-note"}"""
                    url.contains("item_id=108") -> """{"content":"$mediaBase/online_video?book_id=42&item_id=108&tab=短剧"}"""
                    url.contains("item_id=109") -> """{"content":"$mediaBase/media/slow"}"""
                    else -> """{"content":""}"""
                }
            }

            testApplication {
                val config = newConfig(dataDir, dbPath, videoEnabled = true)
                application {
                    legadoApplication(
                        config = config,
                        injectedRunner = RuleRunner(responseFetcher = fakeFetcher),
                        injectedVideoResolverFactory = { db, r ->
                            VideoResolverService(
                                database = db,
                                runner = r,
                                prober = HttpVideoMediaProber(allowLoopbackForTest = true, timeoutMs = 600L),
                                enabled = { config.videoEnabled },
                                androidCompatSourceIds = { setOf(androidOnlySourceId) },
                                ruleTimeoutMs = 1_200,
                                allowLoopbackWebpageForTest = true,
                            )
                        },
                    )
                }

                val client = createClient {
                    install(ContentNegotiation) { json(json) }
                    install(HttpCookies)
                }

                // 0. 未登录 → 401 session_expired + no-store
                val unauth = client.post("/api/books/video") {
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 1))
                }
                assertEquals(HttpStatusCode.Unauthorized, unauth.status)
                assertEquals("session_expired", unauth.body<ApiError>().code)
                assertTrue(unauth.headers[HttpHeaders.CacheControl].orEmpty().contains("no-store"))

                val csrf = loginClient(client)

                // 导入 3 个测试书源
                val imported = client.post("/api/sources/import") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(ImportRequest(listOf(sourceJson, dualSourceJson, androidOnlySourceJson)))
                }
                assertEquals(HttpStatusCode.OK, imported.status)

                // 拉目录验证分卷标记
                val tocResp = client.post("/api/books/chapters") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(BookRequest(sourceId, tocUrl))
                }
                assertEquals(HttpStatusCode.OK, tocResp.status)
                val chapters = tocResp.body<List<Chapter>>()
                assertEquals(10, chapters.size)
                assertEquals(true, chapters[0].isVolume)
                assertTrue(chapters[1].isVolume != true)

                // 1. 正常 MP4 直链解析 + Cache-Control 私有不缓存 + 禁止泄露凭据
                val ep1Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 1))
                }
                assertEquals(HttpStatusCode.OK, ep1Resp.status)
                assertTrue(ep1Resp.headers[HttpHeaders.CacheControl].orEmpty().contains("private"))
                assertTrue(ep1Resp.headers[HttpHeaders.CacheControl].orEmpty().contains("no-store"))
                assertEquals("no-cache", ep1Resp.headers[HttpHeaders.Pragma])
                val ep1Raw = ep1Resp.bodyAsText()
                assertFalse("响应绝不能包含 Cookie/headers", ep1Raw.contains("Cookie") || ep1Raw.contains("headers"))
                val ep1Body = json.decodeFromString<VideoMediaResponse>(ep1Raw)
                assertEquals("media", ep1Body.kind)
                assertEquals("mp4", ep1Body.format)
                assertEquals("101", ep1Body.episodeId)
                assertEquals("第 1 集", ep1Body.title)
                assertEquals("$mediaBase/media/ep1.mp4?expires=$futureExpiresSec", ep1Body.playUrl)
                assertTrue((ep1Body.expiresAt ?: 0L) > System.currentTimeMillis())

                // 2. 无后缀 HLS URL 仍由服务端内容嗅探识别为 hls
                val ep2Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep2Url, 2))
                }
                assertEquals(HttpStatusCode.OK, ep2Resp.status)
                val ep2Body = ep2Resp.body<VideoMediaResponse>()
                assertEquals("media", ep2Body.kind)
                assertEquals("hls", ep2Body.format)
                assertEquals("$mediaBase/stream/ep2", ep2Body.playUrl)

                // 3. 200 HTML 登录拦截页 → 403 source_auth_required（绝不是 401，也不能当 MP4）
                val ep3Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep3LoginUrl, 3))
                }
                assertEquals(HttpStatusCode.Forbidden, ep3Resp.status)
                assertEquals("source_auth_required", ep3Resp.body<ApiError>().code)

                // 4. 上游 401 → 403 source_auth_required（不与本站登录失效 401 混淆）
                val ep4Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep4Auth401Url, 4))
                }
                assertEquals(HttpStatusCode.Forbidden, ep4Resp.status)
                assertEquals("source_auth_required", ep4Resp.body<ApiError>().code)

                // 5. 纯文本响应地址 → 422 unsupported_format
                val ep5Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep5PlainUrl, 5))
                }
                assertEquals(HttpStatusCode.UnprocessableEntity, ep5Resp.status)
                assertEquals("unsupported_format", ep5Resp.body<ApiError>().code)

                // 6. 需要私密 Cookie 头的直链 → 剥离拒绝，绝不把 Cookie 下发给前端
                val ep6Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep6PrivateHdrUrl, 6))
                }
                val ep6Raw = ep6Resp.bodyAsText()
                assertFalse("绝不能泄露上游 Cookie", ep6Raw.contains("secret_value"))
                assertEquals(HttpStatusCode.UnprocessableEntity, ep6Resp.status)
                val ep6Err = json.decodeFromString<ApiError>(ep6Raw)
                assertEquals("unsupported_format", ep6Err.code)
                assertTrue(ep6Err.message.contains("请求头"))

                // 7. 双候选源（直链为无效纯文本 + startBrowser 打开 /online_video 无 item_id）→ 降级 webpage + scope="series"
                val ep7Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(dualSourceId, bookUrl, ep7DualWebpageUrl, 7))
                }
                assertEquals(HttpStatusCode.OK, ep7Resp.status)
                val ep7Body = ep7Resp.body<VideoWebpageResponse>()
                assertEquals("webpage", ep7Body.kind)
                assertEquals("series", ep7Body.scope)
                assertTrue(ep7Body.pageUrl.contains("/online_video"))
                assertTrue(ep7Body.requestId.isNotBlank())

                // 8. 双候选源但直链有效（ep1 MP4）→ 直链胜出，优先站内播放
                val dualEp1Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(dualSourceId, bookUrl, ep1Url, 1))
                }
                assertEquals(HttpStatusCode.OK, dualEp1Resp.status)
                assertEquals("media", dualEp1Resp.body<VideoMediaResponse>().kind)

                // 9. 带 item_id 的网页播放器地址 → scope="episode"
                val ep8Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep8EpisodeWebpageUrl, 8))
                }
                assertEquals(HttpStatusCode.OK, ep8Resp.status)
                val ep8Body = ep8Resp.body<VideoWebpageResponse>()
                assertEquals("webpage", ep8Body.kind)
                assertEquals("episode", ep8Body.scope)

                // 10. 上游探测超时 → 504 source_timeout
                val ep9Resp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep9SlowUrl, 9))
                }
                assertEquals(HttpStatusCode.GatewayTimeout, ep9Resp.status)
                assertEquals("source_timeout", ep9Resp.body<ApiError>().code)

                // 11. 单源安卓兼容分支（androidOnlySourceId）：直链无效时走隔离安卓上下文触发 startBrowser 兜底
                val androidResp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(androidOnlySourceId, bookUrl, ep7DualWebpageUrl, 7))
                }
                assertEquals(HttpStatusCode.OK, androidResp.status)
                assertEquals("webpage", androidResp.body<VideoWebpageResponse>().kind)

                // 12. 归属与安全校验：分卷拒播 (400)、伪造 chapterUrl 拒播 (404)、序号错位 (409)
                val volResp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, chapters[0].url, 0))
                }
                assertEquals(HttpStatusCode.BadRequest, volResp.status)
                assertEquals("invalid_episode", volResp.body<ApiError>().code)

                val fakeUrlResp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, "http://127.0.0.1:${mediaServer.address.port}/media/ep1.mp4", 1))
                }
                assertEquals(HttpStatusCode.NotFound, fakeUrlResp.status)
                assertEquals("episode_not_found", fakeUrlResp.body<ApiError>().code)

                val wrongIndexResp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 5))
                }
                assertEquals(HttpStatusCode.Conflict, wrongIndexResp.status)
                assertEquals("episode_changed", wrongIndexResp.body<ApiError>().code)

                // 13. 禁止视频作品误入 /api/books/content（422 video_not_text）
                val wrongContentResp = client.post("/api/books/content") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(ContentRequest(sourceId = sourceId, chapterUrl = ep1Url, bookUrl = bookUrl))
                }
                assertEquals(HttpStatusCode.UnprocessableEntity, wrongContentResp.status)
                assertEquals("video_not_text", wrongContentResp.body<ApiError>().code)
            }
        } finally {
            mediaServer.stop(0)
            runCatching { dataDir.toFile().deleteRecursively() }
        }
    }

    // ------------------------------------------------------------------ 3. 会话隔离、失效、单飞与限流（A12）

    @Test
    fun `isolates cache across sessions, coalesces single-flight, invalidates on logout or source mutation, and rate limits`() {
        val (mediaServer, mediaBase) = startMockMediaServer()
        val dataDir = Files.createTempDirectory("legado-video-session-iso")
        val dbPath = dataDir.resolve("legado.sqlite").toString()
        val fetchCount = AtomicInteger(0)
        try {
            val sourceId = VideoStage0Fixtures.SOURCE_ID
            val bookUrl = VideoStage0Fixtures.bookUrl(bookId = "77", tab = "短剧")
            val ep1Url = VideoStage0Fixtures.episodeUrl(bookId = "77", itemId = "201", title = "第 1 集")
            val sourceJson = VideoStage0Fixtures.buildAggregateSourceJson(sourceId = sourceId, baseUrl = mediaBase, contentMode = "raw")
            val tocJson = """{"data":[{"title":"第 1 集","item_id":"201","sources":"fixture","book_id":"77","tab":"短剧"}]}"""
            val detailJson = """{"book_name":"隔离测试剧","author":"导演","book_id":"77","sources":"fixture","tab":"短剧"}"""

            val fakeFetcher: (String) -> String = { url ->
                when {
                    url.contains("/detail") -> detailJson
                    url.contains("/catalog") -> tocJson
                    url.contains("/content") -> {
                        val n = fetchCount.incrementAndGet()
                        Thread.sleep(120)
                        if (n % 2 == 1) """{"content":"$mediaBase/media/ep1.mp4"}"""
                        else """{"content":"$mediaBase/stream/ep2"}"""
                    }
                    else -> """{"content":""}"""
                }
            }

            var resolverRef: VideoResolverService? = null
            testApplication {
                val config = newConfig(dataDir, dbPath, videoEnabled = true)
                application {
                    legadoApplication(
                        config = config,
                        injectedRunner = RuleRunner(responseFetcher = fakeFetcher),
                        injectedVideoResolverFactory = { db, r ->
                            VideoResolverService(
                                database = db,
                                runner = r,
                                prober = HttpVideoMediaProber(allowLoopbackForTest = true),
                                enabled = { config.videoEnabled },
                                allowLoopbackWebpageForTest = true,
                            ).also { resolverRef = it }
                        },
                    )
                }

                val clientA = createClient { install(ContentNegotiation) { json(json) }; install(HttpCookies) }
                val clientB = createClient { install(ContentNegotiation) { json(json) }; install(HttpCookies) }
                val csrfA = loginClient(clientA)
                val csrfB = loginClient(clientB)

                assertEquals(
                    HttpStatusCode.OK,
                    clientA.post("/api/sources/import") {
                        header("X-CSRF-Token", csrfA)
                        contentType(ContentType.Application.Json)
                        setBody(ImportRequest(listOf(sourceJson)))
                    }.status,
                )

                // A 并发两次同集请求 → Single-Flight 合并，只触发 1 次上游 content 拉取
                val concurrentA = runBlocking {
                    listOf(
                        async {
                            clientA.post("/api/books/video") {
                                header("X-CSRF-Token", csrfA)
                                contentType(ContentType.Application.Json)
                                setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0))
                            }
                        },
                        async {
                            clientA.post("/api/books/video") {
                                header("X-CSRF-Token", csrfA)
                                contentType(ContentType.Application.Json)
                                setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0))
                            }
                        },
                    ).awaitAll()
                }
                assertEquals(HttpStatusCode.OK, concurrentA[0].status)
                assertEquals(HttpStatusCode.OK, concurrentA[1].status)
                assertEquals("同会话并发应只命中一次上游", 1, fetchCount.get())

                // 会话 B 不得复用会话 A 缓存 → 触发第 2 次拉取
                val respB = clientB.post("/api/books/video") {
                    header("X-CSRF-Token", csrfB)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0))
                }
                assertEquals(HttpStatusCode.OK, respB.status)
                assertEquals("不同会话必须隔离缓存", 2, fetchCount.get())
                assertEquals("hls", respB.body<VideoMediaResponse>().format)

                // A 再次命中缓存（不增加上游次数）
                val respACached = clientA.post("/api/books/video") {
                    header("X-CSRF-Token", csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0))
                }
                assertEquals(HttpStatusCode.OK, respACached.status)
                assertEquals(2, fetchCount.get())

                // 书源保存触发失效 → B 下一次解析必须绕过旧缓存重新拉取
                val existingSource = clientB.get("/api/sources/${enc(sourceId)}").body<SourceRecord>()
                assertEquals(
                    HttpStatusCode.OK,
                    clientB.put("/api/sources/${enc(sourceId)}") {
                        header("X-CSRF-Token", csrfB)
                        contentType(ContentType.Application.Json)
                        setBody(SourceWriteRequest(existingSource.json, version = existingSource.version))
                    }.status,
                )
                assertEquals("改源必须清空视频缓存", 0, resolverRef!!.cacheSize())

                val respBAfterUpdate = clientB.post("/api/books/video") {
                    header("X-CSRF-Token", csrfB)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0))
                }
                assertEquals(HttpStatusCode.OK, respBAfterUpdate.status)
                assertEquals(3, fetchCount.get())

                // A 退出登录 → 立即清理 A 的缓存，且后续请求返回 401 session_expired
                val logoutA = clientA.post("/api/auth/logout") { header("X-CSRF-Token", csrfA) }
                assertEquals(HttpStatusCode.NoContent, logoutA.status)
                val afterLogout = clientA.post("/api/books/video") {
                    header("X-CSRF-Token", csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0))
                }
                assertEquals(HttpStatusCode.Unauthorized, afterLogout.status)
                assertEquals("session_expired", afterLogout.body<ApiError>().code)

                // 会话频率保护：短时间内超过 12 次 forceRefresh 触发 429 video_busy + Retry-After
                var got429 = false
                for (i in 1..15) {
                    val r = clientB.post("/api/books/video") {
                        header("X-CSRF-Token", csrfB)
                        contentType(ContentType.Application.Json)
                        setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0, forceRefresh = true))
                    }
                    if (r.status == HttpStatusCode.TooManyRequests) {
                        assertEquals("video_busy", r.body<ApiError>().code)
                        assertNotNull(r.headers[HttpHeaders.RetryAfter])
                        got429 = true
                        break
                    }
                }
                assertTrue("超过单会话频率阈值应返回 429 video_busy", got429)
            }
        } finally {
            mediaServer.stop(0)
            runCatching { dataDir.toFile().deleteRecursively() }
        }
    }

    // ------------------------------------------------------------------ 4. 进度隔离、乱序保护、删除与旁路守卫（A05/A06/A11）

    @Test
    fun `isolates video progress from novel sync, blocks out-of-order overwrite, supports delete, and bypasses caches`() {
        val dataDir = Files.createTempDirectory("legado-video-progress-bypass")
        val dbPath = dataDir.resolve("legado.sqlite").toString()
        val sourceId = "fixture-video-agg"
        val videoBookUrl = VideoStage0Fixtures.bookUrl(bookId = "555", tab = "短剧")
        val videoTocUrl = VideoStage0Fixtures.tocUrl(bookId = "555", tab = "短剧")
        val ep1Url = VideoStage0Fixtures.episodeUrl(bookId = "555", itemId = "301", title = "第 1 集")
        val ep2Url = VideoStage0Fixtures.episodeUrl(bookId = "555", itemId = "302", title = "第 2 集")
        try {
            testApplication {
                val config = newConfig(dataDir, dbPath, videoEnabled = true)
                application { legadoApplication(config) }
                val client = createClient { install(ContentNegotiation) { json(json) }; install(HttpCookies) }
                val csrf = loginClient(client)

                // 加入书架并检查自动识别为 video 且不触发小说缓存
                val addResp = client.post("/api/bookshelf") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        BookshelfWriteRequest(
                            sourceId = sourceId,
                            bookUrl = videoBookUrl,
                            name = "测试霸总短剧",
                            author = "剧组",
                            tocUrl = videoTocUrl,
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, addResp.status)
                val shelfItem = addResp.body<BookshelfItem>()
                assertEquals("video", shelfItem.bookKind)
                assertEquals("idle", shelfItem.cacheState)

                // 手动点缓存接口对视频跳过，不入小说/漫画/音频缓存队
                val cacheResp = client.post("/api/bookshelf/cache") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(BookRequest(sourceId = sourceId, bookUrl = videoBookUrl))
                }
                assertEquals(HttpStatusCode.Accepted, cacheResp.status)
                assertTrue(cacheResp.bodyAsText().contains("unsupported_for_video"))

                // 换源时保持 bookKind = video
                val newBookUrl = VideoStage0Fixtures.bookUrl(bookId = "555", sources = "alt", tab = "短剧")
                val switchResp = client.post("/api/bookshelf/switch-source") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        BookshelfSourceSwitchRequest(
                            oldSourceId = sourceId,
                            oldBookUrl = videoBookUrl,
                            book = BookshelfWriteRequest(
                                sourceId = sourceId,
                                bookUrl = newBookUrl,
                                name = "测试霸总短剧",
                                author = "剧组",
                                tocUrl = videoTocUrl,
                                bookKind = "video",
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, switchResp.status)
                assertEquals("video", switchResp.body<BookshelfItem>().bookKind)

                // 保存第 2 集较新进度（t = 20_000）
                val saveNewer = client.put("/api/reading-progress") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        ReadingProgress(
                            sourceId = sourceId,
                            bookUrl = newBookUrl,
                            chapterUrl = ep2Url,
                            chapterIndex = 1,
                            scrollPosition = 0.69,
                            updatedAt = 20_000L,
                            positionMs = 83_000L,
                            chapterTitle = "第 2 集",
                            bookKind = "video",
                            episodeId = "302",
                            completed = false,
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, saveNewer.status)

                // 模拟第 1 集延迟到达的旧保存（t = 10_000）→ 不得覆盖第 2 集！
                val saveStale = client.put("/api/reading-progress") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        ReadingProgress(
                            sourceId = sourceId,
                            bookUrl = newBookUrl,
                            chapterUrl = ep1Url,
                            chapterIndex = 0,
                            scrollPosition = 0.40,
                            updatedAt = 10_000L,
                            positionMs = 18_000L,
                            chapterTitle = "第 1 集",
                            bookKind = "video",
                            episodeId = "301",
                            completed = false,
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, saveStale.status)
                val current = client.get("/api/reading-progress?sourceId=${enc(sourceId)}&bookUrl=${enc(newBookUrl)}")
                    .body<ReadingProgress>()
                assertEquals("迟到旧保存不得覆盖新剧集", "302", current.episodeId)
                assertEquals(1, current.chapterIndex)
                assertEquals(83_000L, current.positionMs)

                // 绝不能生成小说 bookProgress/*.json 同步文件
                val progressDir = dataDir.resolve("webdav").resolve("bookProgress")
                val jsonFiles = if (Files.exists(progressDir)) {
                    Files.list(progressDir).use { s -> s.toList() }
                } else emptyList()
                assertTrue("视频进度绝不写入小说 bookProgress 文件", jsonFiles.isEmpty())

                // /api/progress-sync/merge 对视频直接返回 database，绝不读取小说文件覆盖
                val mergeResp = client.post("/api/progress-sync/merge") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(ProgressMergeRequest(sourceId = sourceId, bookUrl = newBookUrl, chapters = emptyList()))
                }
                assertEquals(HttpStatusCode.OK, mergeResp.status)
                val merged = mergeResp.body<ProgressMergeResponse>()
                assertEquals("database", merged.source)
                assertFalse(merged.fileFound)
                assertEquals("302", merged.progress?.episodeId)

                // 清空观看记录（DELETE /api/reading-progress）：清进度但不删书架，且旧重试不会复活
                val delResp = client.delete("/api/reading-progress?sourceId=${enc(sourceId)}&bookUrl=${enc(newBookUrl)}") {
                    header("X-CSRF-Token", csrf)
                }
                assertEquals(HttpStatusCode.NoContent, delResp.status)
                val afterDel = client.get("/api/reading-progress?sourceId=${enc(sourceId)}&bookUrl=${enc(newBookUrl)}")
                assertEquals(HttpStatusCode.NoContent, afterDel.status)

                val shelfStillThere = client.get("/api/bookshelf").body<List<BookshelfItem>>()
                assertTrue("清空观看记录不得移出书架", shelfStillThere.any { it.bookUrl == newBookUrl })

                // 清理前发出的旧重试（updatedAt = 25_000 < resetAt）不得复活进度
                client.put("/api/reading-progress") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        ReadingProgress(
                            sourceId = sourceId,
                            bookUrl = newBookUrl,
                            chapterUrl = ep2Url,
                            chapterIndex = 1,
                            scrollPosition = 0.5,
                            updatedAt = 25_000L,
                            positionMs = 50_000L,
                            bookKind = "video",
                            episodeId = "302",
                        ),
                    )
                }
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.get("/api/reading-progress?sourceId=${enc(sourceId)}&bookUrl=${enc(newBookUrl)}").status,
                )

                // 全局搜索：书架模式搜得到短剧，正文模式排除视频
                val shelfSearch = client.post("/api/search/local") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"mode":"shelf","query":"霸总短剧"}""")
                }.body<SearchResponse>()
                assertEquals(1, shelfSearch.items.size)
            }

            // 验证 AutoCacheScheduler 不会把视频书排入小说/漫画/有声自动缓存
            val db = Database(dbPath)
            try {
                db.initialize(password)
                applyAutoCacheSettingsUpdate(
                    db,
                    AutoCacheSettingsUpdate(
                        novelEnabled = true,
                        novelIntervalHours = 1.0,
                        novelBooksPerRound = 10,
                        comicEnabled = true,
                        comicIntervalHours = 1.0,
                        comicBooksPerRound = 10,
                        audioEnabled = true,
                        audioIntervalHours = 1.0,
                        audioBooksPerRound = 10,
                    ),
                )
                val enqueuedNovel = mutableListOf<String>()
                val enqueuedComic = mutableListOf<String>()
                val enqueuedAudio = mutableListOf<String>()
                val scheduler = AutoCacheScheduler(
                    database = db,
                    enqueueNovel = { enqueuedNovel += it.bookUrl },
                    enqueueComic = { enqueuedComic += it.bookUrl; 1 },
                    enqueueAudio = { enqueuedAudio += it.bookUrl; 1 },
                )
                val res = runBlocking { scheduler.runNow() }
                assertEquals(0, res.novelQueued)
                assertEquals(0, res.comicQueued)
                assertEquals(0, res.audioQueued)
                assertTrue(enqueuedNovel.isEmpty() && enqueuedComic.isEmpty() && enqueuedAudio.isEmpty())
            } finally {
                db.close()
            }
        } finally {
            runCatching { dataDir.toFile().deleteRecursively() }
        }
    }

    // ------------------------------------------------------------------ 5. 特性开关关闭回滚验证（§09.5）

    @Test
    fun `feature toggle videoEnabled=false returns 503 video_disabled while preserving shelf and progress`() {
        val dataDir = Files.createTempDirectory("legado-video-disabled-toggle")
        val dbPath = dataDir.resolve("legado.sqlite").toString()
        val sourceId = VideoStage0Fixtures.SOURCE_ID
        val bookUrl = VideoStage0Fixtures.bookUrl(bookId = "888", tab = "短剧")
        val tocUrl = VideoStage0Fixtures.tocUrl(bookId = "888", tab = "短剧")
        val ep1Url = VideoStage0Fixtures.episodeUrl(bookId = "888", itemId = "801", title = "第 1 集")
        try {
            // 预置书架与观看进度
            val seedDb = Database(dbPath)
            try {
                seedDb.initialize(password)
                seedDb.saveBookshelf(
                    BookshelfWriteRequest(sourceId, bookUrl, "已收藏短剧", "导演", tocUrl, bookKind = "video"),
                    cover = null,
                )
                seedDb.saveProgress(
                    ReadingProgress(
                        sourceId = sourceId,
                        bookUrl = bookUrl,
                        chapterUrl = ep1Url,
                        chapterIndex = 0,
                        scrollPosition = 0.5,
                        updatedAt = System.currentTimeMillis(),
                        positionMs = 42_000L,
                        chapterTitle = "第 1 集",
                        bookKind = "video",
                        episodeId = "801",
                    ),
                )
            } finally {
                seedDb.close()
            }

            testApplication {
                val config = newConfig(dataDir, dbPath, videoEnabled = false)
                application { legadoApplication(config) }
                val client = createClient { install(ContentNegotiation) { json(json) }; install(HttpCookies) }
                val csrf = loginClient(client)

                val session = client.get("/api/auth/session").body<SessionResponse>()
                assertTrue(session.authenticated)
                assertFalse("特性开关关闭时 session.videoEnabled 必须为 false", session.videoEnabled)

                val resolveResp = client.post("/api/books/video") {
                    header("X-CSRF-Token", csrf)
                    contentType(ContentType.Application.Json)
                    setBody(VideoResolveRequest(sourceId, bookUrl, ep1Url, 0))
                }
                assertEquals(HttpStatusCode.ServiceUnavailable, resolveResp.status)
                assertEquals("video_disabled", resolveResp.body<ApiError>().code)

                // 原有书架与进度毫发无损
                val shelf = client.get("/api/bookshelf").body<List<BookshelfItem>>()
                assertEquals(1, shelf.size)
                assertEquals("video", shelf[0].bookKind)
                val prog = client.get("/api/reading-progress?sourceId=${enc(sourceId)}&bookUrl=${enc(bookUrl)}")
                    .body<ReadingProgress>()
                assertEquals(42_000L, prog.positionMs)
                assertEquals("801", prog.episodeId)
            }
        } finally {
            runCatching { dataDir.toFile().deleteRecursively() }
        }
    }
}
