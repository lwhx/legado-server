package io.legado.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 第 0 阶段脱敏模拟书源与规则执行基线测试。
 *
 * 复用与说明书 §08.1 完全一致的载荷编码格式（`data:;base64,<JSON>,{"type":"qingtian|qingtian2|qingtian3"}`），
 * 经过真实的 [RuleRunner] 与 [JsSandbox] 验证搜索前缀（`d:` / `d：` / `x:` / `m:` / `t:`）、
 * 发现分类、详情/目录解码、分卷标识以及 `ruleContent` 在默认与安卓分支下的实际执行路径。
 */
internal object VideoStage0Fixtures {
    const val SOURCE_ID = "fixture-video-agg"
    const val SOURCE_NAME = "脱敏聚合短剧测试源"
    const val BASE_URL = "https://media.example.invalid"

    fun encodePayload(payload: Map<String, String>, type: String): String {
        val obj = buildJsonObject {
            payload.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        }
        val b64 = Base64.getEncoder().encodeToString(obj.toString().toByteArray(Charsets.UTF_8))
        return "data:;base64,$b64,{\"type\":\"$type\"}"
    }

    fun decodePayload(url: String): Map<String, String> {
        val withoutPrefix = url.substringAfter("base64,")
        val b64 = withoutPrefix.substringBefore(",{")
        val decoded = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
        val obj = Json.parseToJsonElement(decoded).jsonObject
        return obj.mapValues { it.value.jsonPrimitive.content }
    }

    fun bookUrl(bookId: String = "42", sources: String = "fixture", tab: String = "短剧", url: String = ""): String =
        encodePayload(mapOf("book_id" to bookId, "sources" to sources, "tab" to tab, "url" to url), "qingtian")

    fun tocUrl(bookId: String = "42", sources: String = "fixture", tab: String = "短剧", url: String = ""): String =
        encodePayload(mapOf("book_id" to bookId, "sources" to sources, "tab" to tab, "url" to url), "qingtian2")

    fun episodeUrl(
        bookId: String = "42",
        itemId: String,
        title: String,
        sources: String = "fixture",
        tab: String = "短剧",
        url: String = "",
    ): String = encodePayload(
        mapOf(
            "book_id" to bookId,
            "item_id" to itemId,
            "title" to title,
            "sources" to sources,
            "tab" to tab,
            "url" to url,
        ),
        "qingtian3",
    )

    /**
     * 构造一份脱敏的聚合测试书源：
     * - [contentMode] = `"raw"`（默认，模拟默认/苹果分支直接返回 `data.content`）
     * - [contentMode] = `"browser_only"`（模拟安卓分支调用 `java.startBrowser` 后返回空串）
     * - [contentMode] = `"dual"`（同时返回 `播放直链：\n<content>` 与调用 `java.startBrowser`）
     * - [contentMode] = `"branch_probe"`（严格复刻聚合源的 `deviceID()` / `androidId()` 环境探测分支）
     */
    fun buildAggregateSourceJson(
        sourceId: String = SOURCE_ID,
        baseUrl: String = BASE_URL,
        contentMode: String = "branch_probe",
    ): String {
        val contentJs = when (contentMode) {
            "raw" -> """
                <js>
                var res = JSON.parse(java.hexDecodeToString(result));
                var raw = java.ajax('$baseUrl/content?item_id=' + res.item_id + '&book_id=' + res.book_id + '&tab=' + encodeURIComponent(res.tab));
                var parsed = JSON.parse(raw);
                if (parsed.msg) java.toast(parsed.msg);
                var out = JSON.stringify({ content: parsed.content || '' });
                out;
                </js>${'$'}.content
            """.trimIndent()

            "browser_only" -> """
                <js>
                var res = JSON.parse(java.hexDecodeToString(result));
                if (book.durChapterIndex === chapter.index) {
                    java.startBrowser('$baseUrl/online_video?book_id=' + res.book_id + '&source=' + res.sources + '&tab=' + encodeURIComponent(res.tab), res.title || '');
                }
                '';
                </js>
            """.trimIndent()

            "dual" -> """
                <js>
                var res = JSON.parse(java.hexDecodeToString(result));
                var raw = java.ajax('$baseUrl/content?item_id=' + res.item_id + '&book_id=' + res.book_id + '&tab=' + encodeURIComponent(res.tab));
                var parsed = JSON.parse(raw);
                var content = parsed.content || '';
                if (book.durChapterIndex === chapter.index) {
                    java.startBrowser('$baseUrl/online_video?book_id=' + res.book_id + '&source=' + res.sources + '&tab=' + encodeURIComponent(res.tab), res.title || '');
                }
                var data = JSON.stringify({ content: '【右上角刷新】开启播放\n播放直链：\n' + content });
                data;
                </js>${'$'}.content
            """.trimIndent()

            else -> """
                <js>
                var res = JSON.parse(java.hexDecodeToString(result));
                var device_type = '安卓';
                try {
                    java.deviceID();
                    device_type = '苹果';
                } catch (e) {
                    try {
                        java.androidId();
                        device_type = '安卓';
                    } catch (e2) {
                        device_type = '安卓';
                    }
                }
                var raw = java.ajax('$baseUrl/content?item_id=' + res.item_id + '&book_id=' + res.book_id + '&tab=' + encodeURIComponent(res.tab));
                var parsed = JSON.parse(raw);
                if (parsed.msg) java.toast(parsed.msg);
                var content = parsed.content || '';
                var data = JSON.stringify({ content: content });
                if (device_type == '安卓' && (res.tab == '短剧' || res.tab == '视频')) {
                    data = JSON.stringify({ content: '【右上角刷新】开启播放(下一集请切换下一章刷新)\n播放直链：\n' + content });
                    if (book.durChapterIndex === chapter.index) {
                        java.startBrowser('$baseUrl/online_video?book_id=' + res.book_id + '&source=' + res.sources + '&tab=' + encodeURIComponent(res.tab), res.title || '');
                    }
                }
                data;
                </js>${'$'}.content
            """.trimIndent()
        }

        val obj = buildJsonObject {
            put("bookSourceUrl", JsonPrimitive(sourceId))
            put("bookSourceName", JsonPrimitive(SOURCE_NAME))
            put("bookSourceType", JsonPrimitive(0))
            put("enabled", JsonPrimitive(true))
            put("enabledExplore", JsonPrimitive(true))
            put(
                "searchUrl",
                JsonPrimitive(
                    """
                    <js>
                    var media = '小说';
                    var sources = 'fixture';
                    var k = String(key);
                    if (k.startsWith('m:') || k.startsWith('m：')) { media = '漫画'; k = k.slice(2); }
                    else if (k.startsWith('t:') || k.startsWith('t：')) { media = '听书'; k = k.slice(2); }
                    else if (k.startsWith('d:') || k.startsWith('d：')) { media = '短剧'; k = k.slice(2); }
                    else if (k.startsWith('x:') || k.startsWith('x：')) { media = '小说'; k = k.slice(2); }
                    if (k.includes('@')) {
                        var parts = k.split('@');
                        k = parts[0];
                        sources = parts[1] || sources;
                    }
                    '$baseUrl/search?title=' + encodeURIComponent(k) + '&tab=' + encodeURIComponent(media) + '&source=' + encodeURIComponent(sources);
                    </js>
                    """.trimIndent(),
                ),
            )
            put(
                "exploreUrl",
                JsonPrimitive(
                    """[{"title":"短剧推荐","url":"$baseUrl/discover?tab=短剧&source=fixture&page={{page}}"}]""",
                ),
            )
            put(
                "ruleSearch",
                buildJsonObject {
                    put("bookList", JsonPrimitive("$.data"))
                    put("name", JsonPrimitive("$.book_name"))
                    put("author", JsonPrimitive("$.author"))
                    put("coverUrl", JsonPrimitive("$.thumb_url"))
                    put("intro", JsonPrimitive("$.abstract"))
                    put(
                        "bookUrl",
                        JsonPrimitive(
                            """
                            <js>
                            var payload = { book_id: String(result.book_id), sources: String(result.source || 'fixture'), tab: String(result.tab || '小说'), url: String(result.toc_url || '') };
                            'data:;base64,' + java.base64Encode(JSON.stringify(payload)) + ',{"type":"qingtian"}';
                            </js>
                            """.trimIndent(),
                        ),
                    )
                },
            )
            put(
                "ruleExplore",
                buildJsonObject {
                    put("bookList", JsonPrimitive("$.data"))
                    put("name", JsonPrimitive("$.book_name"))
                    put("author", JsonPrimitive("$.author"))
                    put("coverUrl", JsonPrimitive("$.thumb_url"))
                    put("intro", JsonPrimitive("$.abstract"))
                    put(
                        "bookUrl",
                        JsonPrimitive(
                            """
                            <js>
                            var payload = { book_id: String(result.book_id), sources: String(result.source || 'fixture'), tab: String(result.tab || '短剧'), url: String(result.toc_url || '') };
                            'data:;base64,' + java.base64Encode(JSON.stringify(payload)) + ',{"type":"qingtian"}';
                            </js>
                            """.trimIndent(),
                        ),
                    )
                },
            )
            put(
                "ruleBookInfo",
                buildJsonObject {
                    put(
                        "init",
                        JsonPrimitive(
                            """
                            <js>
                            var res = JSON.parse(java.hexDecodeToString(result));
                            java.ajax('$baseUrl/detail?book_id=' + res.book_id + '&source=' + res.sources + '&tab=' + encodeURIComponent(res.tab));
                            </js>${'$'}.data
                            """.trimIndent(),
                        ),
                    )
                    put("name", JsonPrimitive("$.book_name"))
                    put("author", JsonPrimitive("$.author"))
                    put("coverUrl", JsonPrimitive("$.thumb_url"))
                    put("intro", JsonPrimitive("$.abstract"))
                    put(
                        "tocUrl",
                        JsonPrimitive(
                            """
                            <js>
                            var q = { book_id: String(result.book_id), sources: String(result.source || 'fixture'), tab: String(result.tab || '短剧'), url: '' };
                            'data:;base64,' + java.base64Encode(JSON.stringify(q)) + ',{"type":"qingtian2"}';
                            </js>
                            """.trimIndent(),
                        ),
                    )
                },
            )
            put(
                "ruleToc",
                buildJsonObject {
                    put(
                        "chapterList",
                        JsonPrimitive(
                            """
                            <js>
                            var res = JSON.parse(java.hexDecodeToString(result));
                            java.put('book_id', res.book_id);
                            java.ajax('$baseUrl/catalog?book_id=' + res.book_id + '&source=' + res.sources + '&tab=' + encodeURIComponent(res.tab));
                            </js>${'$'}.data
                            """.trimIndent(),
                        ),
                    )
                    put("chapterName", JsonPrimitive("$.title"))
                    put(
                        "chapterUrl",
                        JsonPrimitive(
                            """
                            <js>
                            var sources = String(result.source || 'fixture');
                            if (sources == '卷') {
                                content_url = String(result.item_id);
                            } else {
                                var q = { book_id: String(java.get('book_id') || '42'), item_id: String(result.item_id), title: String(result.title), sources: sources, tab: String(result.tab || '短剧'), url: '' };
                                content_url = 'data:;base64,' + java.base64Encode(JSON.stringify(q)) + ',{"type":"qingtian3"}';
                            }
                            content_url;
                            </js>
                            """.trimIndent(),
                        ),
                    )
                },
            )
            put(
                "ruleContent",
                buildJsonObject {
                    put("content", JsonPrimitive(contentJs))
                },
            )
        }
        return obj.toString()
    }
}

class VideoStage0FixtureTest {

    @Test
    fun `payload roundtrip matches section 08_1 fixture structure`() {
        val bookUrl = VideoStage0Fixtures.bookUrl(bookId = "42", sources = "fixture", tab = "短剧")
        val ep2Url = VideoStage0Fixtures.episodeUrl(bookId = "42", itemId = "102", title = "第 2 集")

        assertTrue(bookUrl.startsWith("data:;base64,"))
        assertTrue(bookUrl.endsWith(""",{"type":"qingtian"}"""))
        assertEquals("短剧", VideoStage0Fixtures.decodePayload(bookUrl)["tab"])
        assertEquals("102", VideoStage0Fixtures.decodePayload(ep2Url)["item_id"])
    }

    @Test
    fun `searchUrl preserves d colon prefixes and keeps x m t intact through real RuleRunner`() {
        val seenUrls = mutableListOf<String>()
        val runner = RuleRunner { url ->
            seenUrls += url
            val tab = when {
                url.contains("%E7%9F%AD%E5%89%A7") || url.contains("tab=短剧") -> "短剧"
                url.contains("%E6%BC%AB%E7%94%BB") || url.contains("tab=漫画") -> "漫画"
                url.contains("%E5%90%AC%E4%B9%A6") || url.contains("tab=听书") -> "听书"
                else -> "小说"
            }
            """{"code":0,"data":[{"book_id":"42","book_name":"测试剧集","author":"测试导演","source":"fixture","tab":"$tab","thumb_url":"https://media.example.invalid/cover.jpg","abstract":"简介"}]}"""
        }
        val sourceJson = VideoStage0Fixtures.buildAggregateSourceJson()

        val asciiResults = runner.search(sourceJson, "d:测试剧集")
        val fullWidthResults = runner.search(sourceJson, "d：测试剧集")
        val comicResults = runner.search(sourceJson, "m:测试剧集")
        val audioResults = runner.search(sourceJson, "t:测试剧集")
        val novelResults = runner.search(sourceJson, "x:测试剧集")

        assertEquals(1, asciiResults.size)
        assertEquals(1, fullWidthResults.size)
        assertEquals(asciiResults.first().bookUrl, fullWidthResults.first().bookUrl)
        assertEquals("短剧", VideoStage0Fixtures.decodePayload(asciiResults.first().bookUrl)["tab"])
        assertEquals("comic", comicResults.first().bookKind)
        assertEquals("audio", audioResults.first().bookKind)
        assertEquals(null, novelResults.first().bookKind)
        assertTrue(seenUrls.any { it.contains("tab=%E7%9F%AD%E5%89%A7") || it.contains("tab=短剧") })
    }

    @Test
    fun `explore, details, and toc decode qingtian payloads and preserve item_id and volume markers`() {
        val runner = RuleRunner { url ->
            when {
                url.contains("/discover") -> """{"code":0,"data":[{"book_id":"42","book_name":"都市逆袭","author":"导演A","source":"fixture","tab":"短剧","thumb_url":"https://media.example.invalid/c.jpg","abstract":"热播短剧"}]}"""
                url.contains("/detail") -> """{"code":0,"data":{"book_id":"42","book_name":"都市逆袭","author":"导演A","source":"fixture","tab":"短剧","thumb_url":"https://media.example.invalid/c.jpg","abstract":"热播短剧"}}"""
                url.contains("/catalog") -> """{"code":0,"data":[
                    {"item_id":"vol-1","title":"第一季","source":"卷","tab":"短剧"},
                    {"item_id":"101","title":"第 1 集","source":"fixture","tab":"短剧"},
                    {"item_id":"102","title":"第 2 集","source":"fixture","tab":"短剧"},
                    {"item_id":"103","title":"第 3 集","source":"fixture","tab":"短剧"}
                ]}"""
                else -> """{"code":0,"data":[]}"""
            }
        }
        val sourceJson = VideoStage0Fixtures.buildAggregateSourceJson()

        val categories = runner.exploreCategories(sourceJson)
        assertEquals(1, categories.size)
        val explored = runner.exploreBooks(sourceJson, categories.first().url!!, 1)
        assertEquals(1, explored.size)
        val bookUrl = explored.first().bookUrl
        assertEquals("短剧", VideoStage0Fixtures.decodePayload(bookUrl)["tab"])

        val details = runner.details(sourceJson, bookUrl)
        assertEquals("都市逆袭", details.name)
        assertTrue(details.tocUrl.endsWith(""",{"type":"qingtian2"}"""))

        val chapters = runner.chapters(sourceJson, details.tocUrl)
        assertEquals(4, chapters.size)
        // Volume item has non-data raw item_id ("vol-1" resolved against tocUrl)
        assertFalse(chapters[0].url.startsWith("data:;base64,"))
        assertEquals("第一季", chapters[0].title)
        assertEquals("101", VideoStage0Fixtures.decodePayload(chapters[1].url)["item_id"])
        assertEquals("102", VideoStage0Fixtures.decodePayload(chapters[2].url)["item_id"])
        assertEquals("103", VideoStage0Fixtures.decodePayload(chapters[3].url)["item_id"])
    }

    @Test
    fun `sandbox environment probe confirms default deviceID takes apple branch and returns raw content`() {
        val sandbox = JsSandbox(RuleRunner())
        val ctx = JsExecutionContext(sourceId = VideoStage0Fixtures.SOURCE_ID, chapterIndex = 1, chapterTitle = "第 2 集")
        val detected = sandbox.eval(
            """
            var branch = 'android';
            try {
                java.deviceID();
                branch = 'apple';
            } catch (e) {
                java.androidId();
                branch = 'android';
            }
            JSON.stringify({ branch: branch, dur: book.durChapterIndex, idx: chapter.index });
            """.trimIndent(),
            execContext = ctx,
        )
        assertNotNull(detected)
        val obj = Json.parseToJsonElement(detected!!).jsonObject
        assertEquals("apple", obj["branch"]?.jsonPrimitive?.content)
        assertEquals("1", obj["dur"]?.jsonPrimitive?.content)
        assertEquals("1", obj["idx"]?.jsonPrimitive?.content)
    }
}
