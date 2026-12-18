package io.legado.server

import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 视频与短剧播放第 2 阶段自动化测试：
 * - RFC 8216 HLS 清单解析与重写（含主清单/相对路径/变体/音轨/字幕/初始化段/BYTERANGE/加密拒绝）；
 * - 受控媒体转发默认关闭、按来源域名+端口+协议白名单、请求头隔离、MP4 HEAD/Range 206/416、
 *   HLS 链路重写、重定向目标校验、并发限流 429、会话隔离与登出撤销 401、脱敏诊断；
 * - 逐集观看历史、跨设备 revision 冲突 409、forceOverwrite 显式覆盖、清空记录 reset_revision 防复活。
 */
class VideoStage2ProxyAndHistoryTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun encodeDataPayload(jsonBody: String, type: String): String =
        "data:;base64," + Base64.getEncoder().encodeToString(jsonBody.toByteArray(Charsets.UTF_8)) + ",{\"type\":\"$type\"}"

    @Test
    fun `HlsPlaylistRewriter handles master variants media map byterange query params and rejects encryption`() {
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Chinese",DEFAULT=YES,URI="audio/zh.m3u8?sig=a1"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="sub",NAME="zh-CN",URI="../subs/cn.m3u8?lang=zh"
            #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=86000,URI="iframes.m3u8?k=1"
            #EXT-X-STREAM-INF:BANDWIDTH=1280000,AUDIO="aud",SUBTITLES="sub"
            variants/720p.m3u8?token=tok-1&exp=999
        """.trimIndent()
        val seen = mutableListOf<Pair<String, HlsPlaylistRewriter.ChildKind>>()
        val rewrittenMaster = HlsPlaylistRewriter.rewrite(
            master,
            URI("https://cdn.example.test/vod/ep2/master.m3u8?from=redirect"),
        ) { uri, kind ->
            seen += uri.toString() to kind
            "/api/video/media/tok-${seen.size}"
        }
        assertEquals(4, seen.size)
        assertEquals("https://cdn.example.test/vod/ep2/audio/zh.m3u8?sig=a1", seen[0].first)
        assertEquals(HlsPlaylistRewriter.ChildKind.PLAYLIST, seen[0].second)
        assertEquals("https://cdn.example.test/vod/subs/cn.m3u8?lang=zh", seen[1].first)
        assertEquals("https://cdn.example.test/vod/ep2/iframes.m3u8?k=1", seen[2].first)
        assertEquals("https://cdn.example.test/vod/ep2/variants/720p.m3u8?token=tok-1&exp=999", seen[3].first)
        assertTrue(rewrittenMaster.contains("URI=\"/api/video/media/tok-1\""))
        assertTrue(rewrittenMaster.contains("URI=\"/api/video/media/tok-2\""))
        assertTrue(rewrittenMaster.contains("URI=\"/api/video/media/tok-3\""))
        assertTrue(rewrittenMaster.contains("/api/video/media/tok-4"))

        val mediaPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXT-X-KEY:METHOD=NONE
            #EXT-X-MAP:URI="init.mp4?v=2",BYTERANGE="720@0"
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:1024@720
            seg_001.m4s?part=1
        """.trimIndent()
        val segSeen = mutableListOf<Pair<String, HlsPlaylistRewriter.ChildKind>>()
        val rewrittenMedia = HlsPlaylistRewriter.rewrite(
            mediaPlaylist,
            URI("https://cdn.example.test/vod/ep2/variants/720p.m3u8"),
        ) { uri, kind ->
            segSeen += uri.toString() to kind
            "/api/video/media/seg-${segSeen.size}"
        }
        assertEquals(2, segSeen.size)
        assertEquals("https://cdn.example.test/vod/ep2/variants/init.mp4?v=2", segSeen[0].first)
        assertEquals(HlsPlaylistRewriter.ChildKind.SEGMENT, segSeen[0].second)
        assertEquals("https://cdn.example.test/vod/ep2/variants/seg_001.m4s?part=1", segSeen[1].first)
        assertEquals(HlsPlaylistRewriter.ChildKind.SEGMENT, segSeen[1].second)
        assertTrue(rewrittenMedia.contains("#EXT-X-BYTERANGE:1024@720"))
        assertTrue(rewrittenMedia.contains("BYTERANGE=\"720@0\""))

        val encrypted = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.test/key.bin"
            #EXTINF:4.0,
            seg_001.ts
        """.trimIndent()
        assertThrows(UnsupportedHlsEncryptionException::class.java) {
            HlsPlaylistRewriter.rewrite(encrypted, URI("https://cdn.example.test/enc.m3u8")) { _, _ -> "/x" }
        }

        val drmSessionKey = """
            #EXTM3U
            #EXT-X-SESSION-KEY:METHOD=SAMPLE-AES-CTR,KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed",URI="data:text/plain;base64,AAAA"
            #EXT-X-STREAM-INF:BANDWIDTH=1000000
            v.m3u8
        """.trimIndent()
        assertThrows(UnsupportedHlsEncryptionException::class.java) {
            HlsPlaylistRewriter.rewrite(drmSessionKey, URI("https://cdn.example.test/drm.m3u8")) { _, _ -> "/x" }
        }
    }

    @Test
    fun `controlled proxy defaults off and enforces allowlist header isolation range hls drm concurrency session revocation and diagnostics`() {
        val dir = Files.createTempDirectory("legado-video-stage2-proxy")
        val dbPath = dir.resolve("test.sqlite").toString()
        val fakeMp4 = ByteArray(4096) { i -> (i % 251).toByte() }.also {
            it[4] = 'f'.code.toByte(); it[5] = 't'.code.toByte(); it[6] = 'y'.code.toByte(); it[7] = 'p'.code.toByte()
        }
        val fakeTs = "FAKE-TS-SEGMENT-DATA-0123456789".toByteArray()
        val receivedHeaders = CopyOnWriteArrayList<Map<String, List<String>>>()
        val slowStarted = CountDownLatch(1)
        val slowRelease = CountDownLatch(1)

        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = upstream.address.port
        val baseUrl = "http://127.0.0.1:$port"

        upstream.createContext("/protected.mp4") { ex ->
            receivedHeaders += ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() }
            val ref = ex.requestHeaders.getFirst("Referer")
            if (ref != "https://authorized-referer.test/") {
                val msg = "Forbidden referer".toByteArray()
                ex.sendResponseHeaders(403, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
                return@createContext
            }
            // 故意下发上游 Set-Cookie，验证绝不透传给本站客户端
            ex.responseHeaders.add("Set-Cookie", "upstream_secret=leak; Path=/")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            val range = ex.requestHeaders.getFirst("Range")
            if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                ex.responseHeaders.add("Content-Length", fakeMp4.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            if (range != null && range.startsWith("bytes=")) {
                val parts = range.removePrefix("bytes=").split("-")
                val start = parts[0].toIntOrNull() ?: 0
                val end = parts.getOrNull(1)?.toIntOrNull()?.coerceAtMost(fakeMp4.size - 1) ?: (fakeMp4.size - 1)
                if (start >= fakeMp4.size || start > end) {
                    ex.responseHeaders.add("Content-Range", "bytes */${fakeMp4.size}")
                    ex.sendResponseHeaders(416, -1)
                    ex.close()
                    return@createContext
                }
                val slice = fakeMp4.copyOfRange(start, end + 1)
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${fakeMp4.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.sendResponseHeaders(200, fakeMp4.size.toLong())
                ex.responseBody.use { it.write(fakeMp4) }
            }
        }

        upstream.createContext("/slow.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            val range = ex.requestHeaders.getFirst("Range")
            if (range == "bytes=0-2047") {
                val slice = fakeMp4.copyOfRange(0, 2048)
                ex.responseHeaders.add("Content-Range", "bytes 0-2047/${fakeMp4.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
                return@createContext
            }
            ex.sendResponseHeaders(200, fakeMp4.size.toLong())
            ex.responseBody.use { out ->
                out.write(fakeMp4, 0, 1024)
                out.flush()
                slowStarted.countDown()
                slowRelease.await(5, TimeUnit.SECONDS)
                out.write(fakeMp4, 1024, fakeMp4.size - 1024)
            }
        }

        upstream.createContext("/hls/entry") { ex ->
            // 测试重定向后按最终 URL 解析相对路径
            ex.responseHeaders.add("Location", "$baseUrl/hls/nested/master.m3u8?src=redir")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        upstream.createContext("/hls/nested/master.m3u8") { ex ->
            val body = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=800000
                sub/index.m3u8?tok=child1
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        upstream.createContext("/hls/nested/sub/index.m3u8") { ex ->
            val body = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-MAP:URI="init.mp4?m=1"
                #EXTINF:4.0,
                seg0.ts?p=9
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        upstream.createContext("/hls/nested/sub/init.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, 64)
            ex.responseBody.use { it.write(fakeMp4.copyOfRange(0, 64)) }
        }
        upstream.createContext("/hls/nested/sub/seg0.ts") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp2t")
            ex.sendResponseHeaders(200, fakeTs.size.toLong())
            ex.responseBody.use { it.write(fakeTs) }
        }
        upstream.createContext("/hls/encrypted.m3u8") { ex ->
            val body = """
                #EXTM3U
                #EXT-X-KEY:METHOD=AES-128,URI="$baseUrl/hls/k.key"
                #EXTINF:4.0,
                seg0.ts
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        upstream.executor = java.util.concurrent.Executors.newCachedThreadPool()
        upstream.start()

        try {
            val sourceId = VideoStage0Fixtures.SOURCE_ID
            val sourceJson = VideoStage0Fixtures.buildAggregateSourceJson(sourceId = sourceId, baseUrl = baseUrl, contentMode = "raw")
            val bookUrl = VideoStage0Fixtures.encodePayload(
                mapOf("book_id" to "42", "sources" to "fixture", "tab" to "短剧", "url" to ""),
                "qingtian",
            )
            val epMp4Url = VideoStage0Fixtures.encodePayload(
                mapOf("book_id" to "42", "item_id" to "201", "title" to "第 1 集", "sources" to "fixture", "tab" to "短剧", "url" to ""),
                "qingtian3",
            )
            val epHlsUrl = VideoStage0Fixtures.encodePayload(
                mapOf("book_id" to "42", "item_id" to "202", "title" to "第 2 集", "sources" to "fixture", "tab" to "短剧", "url" to ""),
                "qingtian3",
            )
            val epEncUrl = VideoStage0Fixtures.encodePayload(
                mapOf("book_id" to "42", "item_id" to "203", "title" to "第 3 集", "sources" to "fixture", "tab" to "短剧", "url" to ""),
                "qingtian3",
            )
            val epSlowUrl = VideoStage0Fixtures.encodePayload(
                mapOf("book_id" to "42", "item_id" to "204", "title" to "第 4 集", "sources" to "fixture", "tab" to "短剧", "url" to ""),
                "qingtian3",
            )

            val fakeFetcher: (String) -> String = { url ->
                when {
                    url.contains("/catalog") ->
                        """{"data":[
                            {"title":"第 1 集","item_id":"201","source":"fixture","sources":"fixture","book_id":"42","tab":"短剧"},
                            {"title":"第 2 集","item_id":"202","source":"fixture","sources":"fixture","book_id":"42","tab":"短剧"},
                            {"title":"第 3 集","item_id":"203","source":"fixture","sources":"fixture","book_id":"42","tab":"短剧"},
                            {"title":"第 4 集","item_id":"204","source":"fixture","sources":"fixture","book_id":"42","tab":"短剧"}
                        ]}"""
                    url.contains("/content") && url.contains("item_id=201") ->
                        """{"content":"$baseUrl/protected.mp4,{\"headers\":{\"Referer\":\"https://authorized-referer.test/\"}}"}"""
                    url.contains("/content") && url.contains("item_id=202") ->
                        """{"content":"$baseUrl/hls/entry"}"""
                    url.contains("/content") && url.contains("item_id=203") ->
                        """{"content":"$baseUrl/hls/encrypted.m3u8"}"""
                    url.contains("/content") && url.contains("item_id=204") ->
                        """{"content":"$baseUrl/slow.mp4"}"""
                    else -> """{"data":{}}"""
                }
            }

            testApplication {
                application {
                    legadoApplication(
                        config = ServerConfig(
                            host = "127.0.0.1",
                            port = 0,
                            databasePath = dbPath,
                            coverCacheDirectory = dir.resolve("covers"),
                            webDavDirectory = dir.resolve("webdav"),
                            initialAdminPassword = "pass-stage2",
                            secureCookies = false,
                            videoEnabled = true,
                            videoProxyEnabled = false,
                        ),
                        injectedRunner = RuleRunner(responseFetcher = fakeFetcher),
                        injectedVideoProxyFactory = { db ->
                            VideoMediaProxyService(
                                database = db,
                                defaultProxyEnabled = false,
                                allowLoopbackForTest = true,
                            )
                        },
                        injectedVideoResolverFactory = { db, r ->
                            val proxy = VideoMediaProxyService(
                                database = db,
                                defaultProxyEnabled = false,
                                allowLoopbackForTest = true,
                            )
                            VideoResolverService(
                                database = db,
                                runner = r,
                                prober = HttpVideoMediaProber(allowLoopbackForTest = true),
                                enabled = { true },
                                allowLoopbackWebpageForTest = true,
                                mediaProxy = proxy,
                            )
                        },
                    )
                }

                val clientA = createClient { install(HttpCookies) }
                val clientB = createClient { install(HttpCookies) }
                val loginA = clientA.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"password":"pass-stage2"}""")
                }
                assertEquals(HttpStatusCode.OK, loginA.status)
                val csrfA = json.parseToJsonElement(loginA.bodyAsText()).jsonObject["csrfToken"]!!.jsonPrimitive.content

                val loginB = clientB.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"password":"pass-stage2"}""")
                }
                assertEquals(HttpStatusCode.OK, loginB.status)

                // 导入书源并初始化目录缓存
                val imp = clientA.post("/api/sources/import") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ImportRequest.serializer(), ImportRequest(listOf(sourceJson))))
                }
                assertEquals(HttpStatusCode.OK, imp.status)
                val chsResp = clientA.post("/api/books/chapters") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(BookRequest.serializer(), BookRequest(sourceId, bookUrl)))
                }
                assertEquals(HttpStatusCode.OK, chsResp.status)

                // 1. 默认转发关闭：私有请求头剧集返回 422，不会擅自代理
                val defaultCfg = json.decodeFromString<VideoProxySettings>(clientA.get("/api/video/proxy-settings").bodyAsText())
                assertFalse(defaultCfg.enabled)
                assertFalse(defaultCfg.effectiveEnabled)
                val offResolve = clientA.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, epMp4Url, 0)))
                }
                assertEquals(HttpStatusCode.UnprocessableEntity, offResolve.status)
                assertTrue(offResolve.bodyAsText().contains("unsupported_format"))

                // 2. 开启受控转发并配置该书源白名单（127.0.0.1 + 仅允许测试端口）
                val newSettings = VideoProxySettings(
                    enabled = true,
                    maxActiveStreamsPerSession = 1,
                    maxHlsSegmentConcurrency = 4,
                    sourcePolicies = listOf(
                        VideoProxySourcePolicy(
                            sourceId = sourceId,
                            enabled = true,
                            allowedDomains = listOf("127.0.0.1"),
                            allowedPorts = listOf(port),
                            allowedSchemes = listOf("http"),
                            allowReferer = true,
                        ),
                    ),
                )
                val saveCfg = clientA.put("/api/video/proxy-settings") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoProxySettings.serializer(), newSettings))
                }
                assertEquals(HttpStatusCode.OK, saveCfg.status)

                // 3. MP4 转发：返回 /api/video/media/<handle>，且响应不泄露真实上游地址
                val mp4Res = clientA.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, epMp4Url, 0)))
                }
                assertEquals(HttpStatusCode.OK, mp4Res.status)
                val mp4Body = mp4Res.bodyAsText()
                assertFalse(mp4Body.contains("/protected.mp4"))
                val mp4Dto = json.decodeFromString<VideoMediaResponse>(mp4Body)
                assertEquals("proxy", mp4Dto.transport)
                assertEquals("mp4", mp4Dto.format)
                assertTrue(mp4Dto.playUrl.startsWith("/api/video/media/"))

                // HEAD + Range 206 + 非法多段 Range 416 + 请求头隔离 + 不回传上游 Set-Cookie
                val headResp = clientA.head(mp4Dto.playUrl)
                assertEquals(HttpStatusCode.OK, headResp.status)
                assertEquals("bytes", headResp.headers[HttpHeaders.AcceptRanges])
                assertEquals(fakeMp4.size.toString(), headResp.headers[HttpHeaders.ContentLength])
                assertTrue(headResp.headers[HttpHeaders.CacheControl]?.contains("private") == true)
                assertEquals(null, headResp.headers[HttpHeaders.SetCookie])

                val rangeResp = clientA.get(mp4Dto.playUrl) {
                    header(HttpHeaders.Range, "bytes=0-15")
                    header("Authorization", "Bearer leaked-app-secret")
                    header("X-Custom-Client", "should-not-forward")
                }
                assertEquals(HttpStatusCode.PartialContent, rangeResp.status)
                assertEquals("bytes 0-15/${fakeMp4.size}", rangeResp.headers[HttpHeaders.ContentRange])
                assertEquals(16, rangeResp.bodyAsBytes().size)
                assertEquals(null, rangeResp.headers[HttpHeaders.SetCookie])
                val lastUpstreamHeaders = receivedHeaders.last()
                assertEquals(listOf("https://authorized-referer.test/"), lastUpstreamHeaders["referer"])
                assertFalse("禁止把本站 Cookie 透传给上游", lastUpstreamHeaders.containsKey("cookie"))
                assertFalse("禁止把客户端 Authorization 透传给上游", lastUpstreamHeaders.containsKey("authorization"))
                assertFalse("禁止把任意客户端头透传给上游", lastUpstreamHeaders.containsKey("x-custom-client"))

                val multiRangeResp = clientA.get(mp4Dto.playUrl) {
                    header(HttpHeaders.Range, "bytes=0-5, 10-15")
                }
                assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, multiRangeResp.status)

                // 4. HLS 重定向 + 相对路径 + 子清单 + INIT MAP + TS 分片完整链条转发
                val hlsRes = clientA.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, epHlsUrl, 1)))
                }
                assertEquals(HttpStatusCode.OK, hlsRes.status)
                val hlsDto = json.decodeFromString<VideoMediaResponse>(hlsRes.bodyAsText())
                assertEquals("hls", hlsDto.format)
                assertEquals("proxy", hlsDto.transport)
                val masterText = clientA.get(hlsDto.playUrl).bodyAsText()
                val subPath = masterText.lines().first { it.startsWith("/api/video/media/") }
                val subText = clientA.get(subPath).bodyAsText()
                assertTrue(subText.contains("#EXT-X-MAP:URI=\"/api/video/media/"))
                val segPath = subText.lines().first { it.startsWith("/api/video/media/") }
                val segResp = clientA.get(segPath)
                assertEquals(HttpStatusCode.OK, segResp.status)
                assertEquals(String(fakeTs), String(segResp.bodyAsBytes()))

                // 5. 加密 HLS 停止并报 422 unsupported_format
                val encRes = clientA.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, epEncUrl, 2)))
                }
                assertEquals(HttpStatusCode.OK, encRes.status)
                val encDto = json.decodeFromString<VideoMediaResponse>(encRes.bodyAsText())
                val encFetch = clientA.get(encDto.playUrl)
                assertEquals(HttpStatusCode.UnprocessableEntity, encFetch.status)
                assertTrue(encFetch.bodyAsText().contains("unsupported_format"))

                // 6. 单会话活动流并发上限（maxActiveStreamsPerSession = 1 -> 第二条并发返回 429 video_busy）
                val slowRes = clientA.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrfA)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, epSlowUrl, 3)))
                }
                assertEquals(HttpStatusCode.OK, slowRes.status)
                val slowDto = json.decodeFromString<VideoMediaResponse>(slowRes.bodyAsText())
                coroutineScope {
                    val first = async(Dispatchers.IO) { clientA.get(slowDto.playUrl) }
                    assertTrue(withContext(Dispatchers.IO) { slowStarted.await(5, TimeUnit.SECONDS) })
                    val second = clientA.get(slowDto.playUrl)
                    assertEquals(HttpStatusCode.TooManyRequests, second.status)
                    assertTrue(second.bodyAsText().contains("video_busy"))
                    slowRelease.countDown()
                    val firstResp = first.await()
                    assertEquals(HttpStatusCode.OK, firstResp.status)
                    assertEquals(fakeMp4.size, firstResp.bodyAsBytes().size)
                }

                // 7. 会话隔离：会话 B 访问会话 A 的 handle 被拒（403）
                val crossSession = clientB.get(mp4Dto.playUrl)
                assertEquals(HttpStatusCode.Forbidden, crossSession.status)

                // 8. 脱敏诊断接口：记录转发字节/缓存/失败分类，不含任何上游完整 URL
                val diagResp = clientA.get("/api/video/diagnostics")
                assertEquals(HttpStatusCode.OK, diagResp.status)
                val diagRaw = diagResp.bodyAsText()
                assertFalse(diagRaw.contains("127.0.0.1"))
                assertFalse(diagRaw.contains("protected.mp4"))
                val diag = json.decodeFromString<VideoDiagnosticsResponse>(diagRaw)
                assertTrue(diag.proxyEnabled)
                assertTrue(diag.forwardedBytes >= fakeMp4.size.toLong())
                assertTrue(diag.totalRequests >= 5L)
                assertTrue((diag.failuresByCategory["hls_encrypted"] ?: 0L) >= 1L)
                assertTrue((diag.failuresByCategory["concurrency_limited"] ?: 0L) >= 1L)

                // 9. 退出登录立即撤销该会话全部 handle（401 session_expired）
                val logoutA = clientA.post("/api/auth/logout") { header(AuthService.CSRF_HEADER, csrfA) }
                assertEquals(HttpStatusCode.NoContent, logoutA.status)
                val afterLogout = clientA.get(mp4Dto.playUrl)
                assertEquals(HttpStatusCode.Unauthorized, afterLogout.status)
                assertTrue(afterLogout.bodyAsText().contains("session_expired"))
            }
        } finally {
            upstream.stop(0)
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    @Test
    fun `video watch history tracks per-episode progress detects cross-device revision conflict and blocks post-reset resurrection`() {
        val dir = Files.createTempDirectory("legado-video-stage2-history")
        val dbPath = dir.resolve("test.sqlite").toString()
        val sourceId = "fixture-video-s2"
        val bookUrl = "data:;base64,eyJib29rX2lkIjoiNDIiLCJ0YWIiOiLnn63liacifQ==,{\"type\":\"qingtian\"}"
        val ep2Url = VideoStage0Fixtures.encodePayload(mapOf("book_id" to "42", "item_id" to "102", "tab" to "短剧"), "qingtian3")
        val ep3Url = VideoStage0Fixtures.encodePayload(mapOf("book_id" to "42", "item_id" to "103", "tab" to "短剧"), "qingtian3")

        try {
            testApplication {
                application {
                    legadoApplication(
                        config = ServerConfig(
                            host = "127.0.0.1",
                            port = 0,
                            databasePath = dbPath,
                            coverCacheDirectory = dir.resolve("covers"),
                            webDavDirectory = dir.resolve("webdav"),
                            initialAdminPassword = "pass-hist",
                            secureCookies = false,
                        ),
                    )
                }

                val client = createClient { install(HttpCookies) }
                val login = client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"password":"pass-hist"}""")
                }
                val csrf = json.parseToJsonElement(login.bodyAsText()).jsonObject["csrfToken"]!!.jsonPrimitive.content

                // 1. 设备 A 写入第 2 集 83s -> revision = 1
                val save1 = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = sourceId,
                                bookUrl = bookUrl,
                                chapterUrl = ep2Url,
                                chapterIndex = 1,
                                scrollPosition = 0.69,
                                updatedAt = 10_000L,
                                chapterTitle = "第 2 集",
                                positionMs = 83_000L,
                                durationMs = 120_000L,
                                bookKind = "video",
                                episodeId = "102",
                                completed = false,
                                baseRevision = 0L,
                                resetRevision = 0L,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, save1.status)
                val p1 = json.decodeFromString<ReadingProgress>(save1.bodyAsText())
                assertEquals(1L, p1.revision)
                assertEquals(0L, p1.resetRevision)

                // 2. 设备 A 继续切到第 3 集 15s -> revision = 2
                val save2 = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = sourceId,
                                bookUrl = bookUrl,
                                chapterUrl = ep3Url,
                                chapterIndex = 2,
                                scrollPosition = 0.5,
                                updatedAt = 20_000L,
                                chapterTitle = "第 3 集",
                                positionMs = 15_000L,
                                durationMs = 30_000L,
                                bookKind = "video",
                                episodeId = "103",
                                completed = false,
                                baseRevision = 1L,
                                resetRevision = 0L,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, save2.status)
                val p2 = json.decodeFromString<ReadingProgress>(save2.bodyAsText())
                assertEquals(2L, p2.revision)

                // 3. 逐集历史同时包含第 2 集与第 3 集
                val hist1 = json.decodeFromString<VideoWatchHistoryResponse>(
                    client.get("/api/video/history?sourceId=${java.net.URLEncoder.encode(sourceId, "UTF-8")}&bookUrl=${java.net.URLEncoder.encode(bookUrl, "UTF-8")}").bodyAsText(),
                )
                assertEquals(2L, hist1.currentRevision)
                assertEquals(2, hist1.episodes.size)
                assertNotNull(hist1.episodes.firstOrNull { it.episodeId == "102" && it.positionMs == 83_000L })
                assertNotNull(hist1.episodes.firstOrNull { it.episodeId == "103" && it.positionMs == 15_000L })

                // 4. 设备 B 仍持旧 baseRevision=1 提交第 2 集 95s -> 返回 409 冲突（绝不强行按最大秒数覆盖）
                val conflictResp = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = sourceId,
                                bookUrl = bookUrl,
                                chapterUrl = ep2Url,
                                chapterIndex = 1,
                                scrollPosition = 0.79,
                                updatedAt = 25_000L,
                                chapterTitle = "第 2 集",
                                positionMs = 95_000L,
                                durationMs = 120_000L,
                                bookKind = "video",
                                episodeId = "102",
                                completed = false,
                                baseRevision = 1L,
                                resetRevision = 0L,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.Conflict, conflictResp.status)
                val conflict = json.decodeFromString<VideoProgressConflictResponse>(conflictResp.bodyAsText())
                assertEquals("progress_conflict", conflict.code)
                assertEquals(2L, conflict.serverRevision)
                assertEquals("103", conflict.serverProgress?.episodeId)
                assertEquals(15_000L, conflict.serverProgress?.positionMs)

                // 5. 用户在设备 B 明确选择「保留本机进度覆盖」（forceOverwrite = true）-> 成功并推进至 revision = 3
                val forced = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = sourceId,
                                bookUrl = bookUrl,
                                chapterUrl = ep2Url,
                                chapterIndex = 1,
                                scrollPosition = 0.79,
                                updatedAt = 26_000L,
                                chapterTitle = "第 2 集",
                                positionMs = 95_000L,
                                durationMs = 120_000L,
                                bookKind = "video",
                                episodeId = "102",
                                completed = false,
                                baseRevision = 1L,
                                resetRevision = 0L,
                                forceOverwrite = true,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, forced.status)
                val p3 = json.decodeFromString<ReadingProgress>(forced.bodyAsText())
                assertEquals(3L, p3.revision)
                assertEquals("102", p3.episodeId)
                assertEquals(95_000L, p3.positionMs)

                // 6. 清空观看记录：同时清空逐集历史，resetRevision 递增至 1
                val cleared = client.delete("/api/reading-progress?sourceId=${java.net.URLEncoder.encode(sourceId, "UTF-8")}&bookUrl=${java.net.URLEncoder.encode(bookUrl, "UTF-8")}") {
                    header(AuthService.CSRF_HEADER, csrf)
                }
                assertEquals(HttpStatusCode.NoContent, cleared.status)
                val histAfterClear = json.decodeFromString<VideoWatchHistoryResponse>(
                    client.get("/api/video/history?sourceId=${java.net.URLEncoder.encode(sourceId, "UTF-8")}&bookUrl=${java.net.URLEncoder.encode(bookUrl, "UTF-8")}").bodyAsText(),
                )
                assertEquals(1L, histAfterClear.resetRevision)
                assertTrue(histAfterClear.episodes.isEmpty())
                assertEquals(null, histAfterClear.latestProgress)

                // 7. 离线旧设备持 resetRevision=0 回传旧进度 -> 被拦截，绝不复活
                val staleResurrect = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = sourceId,
                                bookUrl = bookUrl,
                                chapterUrl = ep2Url,
                                chapterIndex = 1,
                                scrollPosition = 0.8,
                                updatedAt = System.currentTimeMillis() + 60_000L,
                                chapterTitle = "第 2 集",
                                positionMs = 96_000L,
                                bookKind = "video",
                                episodeId = "102",
                                completed = false,
                                baseRevision = 3L,
                                resetRevision = 0L,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, staleResurrect.status)
                val histStillEmpty = json.decodeFromString<VideoWatchHistoryResponse>(
                    client.get("/api/video/history?sourceId=${java.net.URLEncoder.encode(sourceId, "UTF-8")}&bookUrl=${java.net.URLEncoder.encode(bookUrl, "UTF-8")}").bodyAsText(),
                )
                assertTrue("清空后的旧设备离线回传不得复活观看记录", histStillEmpty.episodes.isEmpty())
                assertEquals(null, histStillEmpty.latestProgress)
            }

            // 8. 重复启动数据库迁移幂等性验证
            val db2 = Database(dbPath)
            try {
                db2.initialize("pass-hist")
                val hist = db2.getVideoWatchHistory(sourceId, bookUrl)
                assertEquals(1L, hist.resetRevision)
            } finally {
                db2.close()
            }
        } finally {
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    @Test
    fun `polish items - androidCompat config, fallbackPageUrl, embed iframe allowlist, narrow non-tab channel & manual bookKind lock`() {
        // 1. ServerConfig & ConfigFile 解析环境变量与配置文件（env 覆盖 file）
        val cfg = ServerConfig.fromSources(
            fileValues = mapOf(
                "video.android_compat_sources" to "file-src-a,file-src-b",
                "video.verified_channels" to "文件频道",
            ),
            env = mapOf(
                "LEGADO_VIDEO_ANDROID_COMPAT_SOURCES" to "env-src-1, env-src-2",
                "LEGADO_VIDEO_VERIFIED_CHANNELS" to "毒舌影视,NT动漫",
            ),
        )
        assertEquals(setOf("env-src-1", "env-src-2"), cfg.videoAndroidCompatSourceIds)
        assertEquals(setOf("毒舌影视", "NT动漫"), cfg.videoVerifiedChannels)
        val yaml = ConfigFile.defaultContent(ServerConfig.effectiveValues(cfg))
        assertTrue(yaml.contains("android_compat_sources: \"env-src-1,env-src-2\""))
        assertTrue(yaml.contains("verified_channels: \"毒舌影视,NT动漫\""))

        // 2. 无 tab 频道默认绝不误判为视频，仅人工确证白名单命中才归为 video，且永远排除分卷「卷」
        val dusheBookUrl = encodeDataPayload("""{"book_id":"77","sources":"毒舌影视","url":""}""", "qingtian")
        val ntBookUrl = encodeDataPayload("""{"book_id":"88","sources":"NT动漫","url":""}""", "qingtian")
        val volUrl = encodeDataPayload("""{"book_id":"88","sources":"卷","url":""}""", "qingtian3")
        assertEquals(null, BookKind.resolveOrNull(null, dusheBookUrl, null))
        assertEquals(null, BookKind.resolveOrNull(null, ntBookUrl, null))
        assertEquals(BookKind.VIDEO.wire, BookKind.resolveOrNull(null, dusheBookUrl, null, setOf("毒舌影视")))
        assertEquals(null, BookKind.resolveOrNull(null, ntBookUrl, null, setOf("毒舌影视")))
        assertEquals(null, BookKind.resolveOrNull(null, volUrl, null, setOf("卷", "毒舌影视")))

        // 3. 集成验证：动态 androidCompatSourceIds、fallbackPageUrl、embedAllowed 白名单与手选 bookKind 锁定
        val dir = Files.createTempDirectory("legado-video-polish-")
        val fakeMp4 = ByteArray(1024) { i -> (i % 251).toByte() }.apply {
            this[4] = 'f'.code.toByte(); this[5] = 't'.code.toByte(); this[6] = 'y'.code.toByte(); this[7] = 'p'.code.toByte()
        }
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.executor = Executors.newCachedThreadPool()
        upstream.createContext("/ok.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, fakeMp4.size.toLong())
            ex.responseBody.use { it.write(fakeMp4) }
        }
        upstream.start()
        val port = upstream.address.port
        val baseUrl = "http://127.0.0.1:$port"

        try {
            val dbPath = dir.resolve("polish.sqlite").toString()
            val sourceId = "fixture-video-polish"
            val bookUrl = encodeDataPayload("""{"book_id":"99","sources":"fixture","tab":"短剧","url":""}""", "qingtian")
            val epAndroidOnly = encodeDataPayload("""{"book_id":"99","item_id":"301","title":"第 1 集","sources":"fixture","tab":"短剧"}""", "qingtian3")
            val epBoth = encodeDataPayload("""{"book_id":"99","item_id":"302","title":"第 2 集","sources":"fixture","tab":"短剧"}""", "qingtian3")

            val sourceJson = """
                {
                  "bookSourceUrl": "$sourceId",
                  "bookSourceName": "测试细项书源",
                  "bookSourceType": 0,
                  "enabled": true,
                  "ruleToc": {
                    "chapterList": "@js:JSON.parse(java.ajax('https://polish.example.invalid/toc')).data",
                    "chapterName": "${'$'}.title",
                    "chapterUrl": "@js:'data:;base64,' + java.base64Encode(JSON.stringify(result)) + ',{\"type\":\"qingtian3\"}'"
                  },
                  "ruleContent": {
                    "content": "@js:var id = JSON.parse(baseUrl.split(',')[1] ? java.base64Decode(baseUrl.split(',')[1]) : '{}').item_id; if (id === '301') { var dev = 'android'; try { if (java.deviceID()) dev = 'apple'; } catch (e) {} if (dev === 'android') { java.startBrowser('$baseUrl/embed/player?book_id=99&item_id=301', '隔离播放页'); ''; } else { ''; } } else { java.startBrowser('$baseUrl/fallback/web?item_id=302', '来源页'); '$baseUrl/ok.mp4'; }"
                  }
                }
            """.trimIndent()

            val fakeFetcher: (String) -> String = {
                """{"data":[
                    {"title":"第 1 集","item_id":"301","sources":"fixture","book_id":"99","tab":"短剧"},
                    {"title":"第 2 集","item_id":"302","sources":"fixture","book_id":"99","tab":"短剧"}
                ]}"""
            }

            testApplication {
                application {
                    legadoApplication(
                        config = ServerConfig(
                            host = "127.0.0.1",
                            port = 0,
                            databasePath = dbPath,
                            coverCacheDirectory = dir.resolve("covers"),
                            webDavDirectory = dir.resolve("webdav"),
                            initialAdminPassword = "pass-polish",
                            secureCookies = false,
                            videoEnabled = true,
                            videoProxyEnabled = false,
                        ),
                        injectedRunner = RuleRunner(responseFetcher = fakeFetcher),
                        injectedVideoProxyFactory = { db ->
                            VideoMediaProxyService(database = db, defaultProxyEnabled = false, allowLoopbackForTest = true)
                        },
                        injectedVideoResolverFactory = { db, r ->
                            val proxy = VideoMediaProxyService(database = db, defaultProxyEnabled = false, allowLoopbackForTest = true)
                            VideoResolverService(
                                database = db,
                                runner = r,
                                prober = HttpVideoMediaProber(allowLoopbackForTest = true),
                                enabled = { true },
                                androidCompatSourceIds = { proxy.effectiveAndroidCompatSourceIds() },
                                verifiedVideoChannels = { proxy.effectiveVerifiedVideoChannels() },
                                allowLoopbackWebpageForTest = true,
                                mediaProxy = proxy,
                            )
                        },
                    )
                }

                val client = createClient { install(HttpCookies) }
                val login = client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"password":"pass-polish"}""")
                }
                val csrf = json.parseToJsonElement(login.bodyAsText()).jsonObject["csrfToken"]!!.jsonPrimitive.content

                client.post("/api/sources/import") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ImportRequest.serializer(), ImportRequest(listOf(sourceJson))))
                }
                val chResp = client.post("/api/books/chapters") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(BookRequest.serializer(), BookRequest(sourceId, bookUrl)))
                }
                assertEquals(HttpStatusCode.OK, chResp.status)
                val tocChapters = json.decodeFromString<List<Chapter>>(chResp.bodyAsText())
                assertEquals(2, tocChapters.size)
                val tocEpAndroidOnly = tocChapters[0].url
                val tocEpBoth = tocChapters[1].url

                // 3a. 直链 + 网页同在时，返回直链并保留获准 fallbackPageUrl
                val bothResp = client.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, tocEpBoth, 1)))
                }
                assertEquals(HttpStatusCode.OK, bothResp.status)
                val mediaDto = json.decodeFromString<VideoMediaResponse>(bothResp.bodyAsText())
                assertEquals("$baseUrl/ok.mp4", mediaDto.playUrl)
                assertEquals("$baseUrl/fallback/web?item_id=302", mediaDto.fallbackPageUrl)

                // 3b. 安卓专属分支在默认关闭名单时不会触发（返回 422 no_playable_media）
                val beforeCompat = client.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, tocEpAndroidOnly, 0)))
                }
                assertEquals(HttpStatusCode.UnprocessableEntity, beforeCompat.status)

                // 3c. 通过 Web 设置启用单源安卓兼容，但未配置内嵌白名单（含尝试写入通配符 * 被清洗过滤）
                val saveCompatOnly = client.put("/api/video/proxy-settings") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            VideoProxySettings.serializer(),
                            VideoProxySettings(
                                enabled = false,
                                androidCompatSourceIds = listOf(sourceId),
                                embedPolicies = listOf(VideoEmbedSourcePolicy(sourceId = sourceId, enabled = true, allowedDomains = listOf("*"))),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, saveCompatOnly.status)
                val afterCompat = client.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, tocEpAndroidOnly, 0)))
                }
                assertEquals(HttpStatusCode.OK, afterCompat.status)
                val webDtoNoEmbed = json.decodeFromString<VideoWebpageResponse>(afterCompat.bodyAsText())
                assertEquals("episode", webDtoNoEmbed.scope)
                assertFalse("通配符 * 绝不能开启隔离 iframe 内嵌", webDtoNoEmbed.embedAllowed)

                // 3d. 显式配置精确域名白名单后，embedAllowed=true
                val saveEmbed = client.put("/api/video/proxy-settings") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            VideoProxySettings.serializer(),
                            VideoProxySettings(
                                enabled = false,
                                androidCompatSourceIds = listOf(sourceId),
                                embedPolicies = listOf(VideoEmbedSourcePolicy(sourceId = sourceId, enabled = true, allowedDomains = listOf("127.0.0.1"))),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, saveEmbed.status)
                val afterEmbed = client.post("/api/books/video") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(VideoResolveRequest.serializer(), VideoResolveRequest(sourceId, bookUrl, tocEpAndroidOnly, 0, forceRefresh = true)))
                }
                assertEquals(HttpStatusCode.OK, afterEmbed.status)
                val webDtoEmbed = json.decodeFromString<VideoWebpageResponse>(afterEmbed.bodyAsText())
                assertTrue("命中明确域名白名单后应允许隔离 iframe 预览", webDtoEmbed.embedAllowed)

                // 3e. 用户手动在书架锁定 bookKind=novel 后，重启回填与静默修正均不得覆盖
                client.post("/api/bookshelf") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            BookshelfWriteRequest.serializer(),
                            BookshelfWriteRequest(sourceId, bookUrl, "短剧样本", "作者", bookUrl, bookKind = "video"),
                        ),
                    )
                }
                val updatedManual = client.put("/api/bookshelf/info") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            BookshelfInfoUpdateRequest.serializer(),
                            BookshelfInfoUpdateRequest(sourceId = sourceId, bookUrl = bookUrl, name = "短剧样本", bookKind = "novel"),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, updatedManual.status)
                val itemManual = json.decodeFromString<BookshelfItem>(updatedManual.bodyAsText())
                assertEquals("novel", itemManual.bookKind)
                assertTrue(itemManual.bookKindManual)
            }

            // 重启再初始化数据库：backfillBookKind 与 setBookKindSilently 均不得覆盖用户手动锁定的 novel
            val reopened = Database(dbPath)
            try {
                reopened.initialize("pass-polish")
                reopened.setBookKindSilently(sourceId, bookUrl, "video")
                assertEquals("novel", reopened.getBookKind(sourceId, bookUrl))
                assertTrue(reopened.isBookKindManual(sourceId, bookUrl))
            } finally {
                reopened.close()
            }
        } finally {
            upstream.stop(0)
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    @Test
    fun `V1 and V2 backend - blocks unversioned pre-reset video upload and preserves source history across video source switch`() {
        val dir = Files.createTempDirectory("legado-video-v1v2-")
        val dbPath = dir.resolve("v1v2.sqlite").toString()
        val config = ServerConfig(
            host = "127.0.0.1",
            port = 0,
            databasePath = dbPath,
            coverCacheDirectory = dir.resolve("covers"),
            webDavDirectory = dir.resolve("webdav"),
            localBooksDirectory = dir.resolve("local_books"),
            booksRootDirectory = dir.resolve("books"),
            initialAdminPassword = "pass-v1v2",
            secureCookies = false,
            coverSelfHealEnabled = false,
            videoEnabled = true,
        )
        try {
            testApplication {
                application { legadoApplication(config) }
                val client = createClient { install(HttpCookies) }
                val loginResp = client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"password":"pass-v1v2"}""")
                }
                assertEquals(HttpStatusCode.OK, loginResp.status)
                val csrf = json.parseToJsonElement(loginResp.bodyAsText()).jsonObject["csrfToken"]!!.jsonPrimitive.content

                // 验证 /api/auth/session 携带 accountScope 供前端账号归属校验
                val sessResp = client.get("/api/auth/session")
                assertEquals(HttpStatusCode.OK, sessResp.status)
                assertEquals("default", json.parseToJsonElement(sessResp.bodyAsText()).jsonObject["accountScope"]?.jsonPrimitive?.content)

                val bookA = "https://source-a.example/drama/100"
                val epA2 = "https://source-a.example/drama/100/ep/2?item_id=2"
                val bookB = "https://source-b.example/drama/100"
                val epB2 = "https://source-b.example/drama/100/ep/2?item_id=2"

                // 1. A 源加入书架并观看第 2 集到 83 秒，B 源独立存在第 2 集 15 秒历史
                assertEquals(
                    HttpStatusCode.OK,
                    client.post("/api/bookshelf") {
                        header(AuthService.CSRF_HEADER, csrf)
                        contentType(ContentType.Application.Json)
                        setBody(
                            json.encodeToString(
                                BookshelfWriteRequest.serializer(),
                                BookshelfWriteRequest("src-A", bookA, "霸总归来", "作者", bookA, bookKind = "video"),
                            ),
                        )
                    }.status,
                )
                val savedA = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = "src-A",
                                bookUrl = bookA,
                                chapterUrl = epA2,
                                chapterIndex = 1,
                                chapterTitle = "第 2 集",
                                scrollPosition = 0.6917,
                                positionMs = 83_000L,
                                durationMs = 120_000L,
                                bookKind = "video",
                                episodeId = "2",
                                completed = false,
                                updatedAt = System.currentTimeMillis(),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, savedA.status)
                val savedADto = json.decodeFromString<ReadingProgress>(savedA.bodyAsText())
                assertEquals(1L, savedADto.revision)

                val savedB = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = "src-B",
                                bookUrl = bookB,
                                chapterUrl = epB2,
                                chapterIndex = 1,
                                chapterTitle = "第 2 集",
                                scrollPosition = 0.125,
                                positionMs = 15_000L,
                                durationMs = 120_000L,
                                bookKind = "video",
                                episodeId = "2",
                                completed = false,
                                updatedAt = System.currentTimeMillis(),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, savedB.status)

                // 2. V2：A -> B 视频换源：B 保持 video 类型、不混入 A 的 chapterUrl，且保留 A 自己的 reading_progress 与逐集历史
                val switchAB = client.post("/api/bookshelf/switch-source") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            BookshelfSourceSwitchRequest.serializer(),
                            BookshelfSourceSwitchRequest(
                                oldSourceId = "src-A",
                                oldBookUrl = bookA,
                                book = BookshelfWriteRequest(
                                    sourceId = "src-B",
                                    bookUrl = bookB,
                                    name = "霸总归来",
                                    author = "作者",
                                    tocUrl = bookB,
                                    bookKind = null, // 即使调用方漏传，也应沿用旧书架项的 video 类型
                                ),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, switchAB.status)
                val shelfItemB = json.decodeFromString<BookshelfItem>(switchAB.bodyAsText())
                assertEquals("video", shelfItemB.bookKind)

                val histB = json.decodeFromString<VideoWatchHistoryResponse>(
                    client.get("/api/video/history?sourceId=src-B&bookUrl=${java.net.URLEncoder.encode(bookB, "UTF-8")}").bodyAsText(),
                )
                assertEquals(15_000L, histB.latestProgress?.positionMs)
                assertEquals(epB2, histB.latestProgress?.chapterUrl)

                // 切回 B -> A 后，A 的 83 秒位置与历史完整可恢复
                val switchBA = client.post("/api/bookshelf/switch-source") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            BookshelfSourceSwitchRequest.serializer(),
                            BookshelfSourceSwitchRequest(
                                oldSourceId = "src-B",
                                oldBookUrl = bookB,
                                book = BookshelfWriteRequest(
                                    sourceId = "src-A",
                                    bookUrl = bookA,
                                    name = "霸总归来",
                                    author = "作者",
                                    tocUrl = bookA,
                                    bookKind = "video",
                                ),
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, switchBA.status)
                val histAAfter = json.decodeFromString<VideoWatchHistoryResponse>(
                    client.get("/api/video/history?sourceId=src-A&bookUrl=${java.net.URLEncoder.encode(bookA, "UTF-8")}").bodyAsText(),
                )
                assertEquals(83_000L, histAAfter.latestProgress?.positionMs)
                assertEquals(epA2, histAAfter.latestProgress?.chapterUrl)
                assertEquals(1, histAAfter.episodes.size)

                // 3. V1：清空 A 记录后，旧客户端无版本号且时间戳为 0 或清空前的补传必须返回 resetRejected=true 且绝不复活；
                //    清空之后的新时间戳旧客户端写入仍保持兼容
                assertEquals(
                    HttpStatusCode.NoContent,
                    client.delete("/api/reading-progress?sourceId=src-A&bookUrl=${java.net.URLEncoder.encode(bookA, "UTF-8")}") {
                        header(AuthService.CSRF_HEADER, csrf)
                    }.status,
                )
                val staleZeroTs = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = "src-A",
                                bookUrl = bookA,
                                chapterUrl = epA2,
                                chapterIndex = 1,
                                scrollPosition = 0.6917,
                                positionMs = 83_000L,
                                bookKind = "video",
                                episodeId = "2",
                                updatedAt = 0L,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, staleZeroTs.status)
                val staleDto = json.decodeFromString<ReadingProgress>(staleZeroTs.bodyAsText())
                assertEquals(true, staleDto.resetRejected)
                val histAfterStale = json.decodeFromString<VideoWatchHistoryResponse>(
                    client.get("/api/video/history?sourceId=src-A&bookUrl=${java.net.URLEncoder.encode(bookA, "UTF-8")}").bodyAsText(),
                )
                assertEquals(0, histAfterStale.episodes.size)
                assertEquals(null, histAfterStale.latestProgress)

                // 旧客户端在清空之后产生的新进度仍可兼容落库
                val postResetLegacy = client.put("/api/reading-progress") {
                    header(AuthService.CSRF_HEADER, csrf)
                    contentType(ContentType.Application.Json)
                    setBody(
                        json.encodeToString(
                            ReadingProgress.serializer(),
                            ReadingProgress(
                                sourceId = "src-A",
                                bookUrl = bookA,
                                chapterUrl = epA2,
                                chapterIndex = 1,
                                scrollPosition = 0.25,
                                positionMs = 30_000L,
                                bookKind = "video",
                                episodeId = "2",
                                updatedAt = System.currentTimeMillis() + 5_000L,
                            ),
                        ),
                    )
                }
                assertEquals(HttpStatusCode.OK, postResetLegacy.status)
                val postResetDto = json.decodeFromString<ReadingProgress>(postResetLegacy.bodyAsText())
                assertEquals(null, postResetDto.resetRejected)
                assertEquals(30_000L, postResetDto.positionMs)
            }

            // 4. 重启后重新校验书架项仍识别为 video
            val reopened = Database(dbPath)
            try {
                reopened.initialize("pass-v1v2")
                assertEquals("video", reopened.getBookKind("src-A", "https://source-a.example/drama/100"))
            } finally {
                reopened.close()
            }
        } finally {
            runCatching { dir.toFile().deleteRecursively() }
        }
    }
}
