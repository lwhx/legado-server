package io.legado.server

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 视频/短剧单集稳定身份与启发式判定工具。
 */
internal object VideoEpisodeIdentity {
    private val LOGIN_URL_HINTS = listOf(
        "/login", "/signin", "/sign-in", "/auth", "/passport", "/register", "/oauth",
        "/captcha", "/verify", "login_api", "source_login",
    )
    private val LOGIN_TITLE_HINTS = listOf("登录", "登陆", "验证", "注册", "login", "sign in")
    private val LOGIN_TEXT_HINTS = listOf(
        "请登录", "请先登录", "未登录", "登录后", "免登录访问次数已达上限",
        "登录已过期", "登录状态已失效", "请重新登录", "账号未登录", "需要登录", "授权已过期",
    )
    private val EXPIRES_QUERY_KEYS = setOf("expires", "exp", "x-expires", "expire", "e", "valid_until")

    fun extractEpisodeId(chapterUrl: String): String {
        val payload = ShelfKind.decodePayloadObject(chapterUrl)
        val itemId = payload?.get("item_id")?.let { (it as? JsonPrimitive)?.contentOrNull }?.trim()
        if (!itemId.isNullOrEmpty()) return itemId
        val episodeId = payload?.get("episode_id")?.let { (it as? JsonPrimitive)?.contentOrNull }?.trim()
        if (!episodeId.isNullOrEmpty()) return episodeId
        return "url:" + sha256Hex(chapterUrl.trim()).take(16)
    }

    fun isVolumeChapter(chapter: Chapter): Boolean {
        if (chapter.isVolume == true) return true
        val url = chapter.url.trim()
        if (url.isEmpty()) return true
        if (url.startsWith("volume:", ignoreCase = true)) return true
        val payload = ShelfKind.decodePayloadObject(url)
        val src = payload?.get("sources")?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: payload?.get("source")?.let { (it as? JsonPrimitive)?.contentOrNull }
        return src?.trim() == "卷"
    }

    fun isSafeHttpUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    fun isLoginOrAuthUrl(url: String, title: String = ""): Boolean {
        val lowerUrl = url.lowercase()
        val lowerTitle = title.lowercase()
        if (LOGIN_URL_HINTS.any { lowerUrl.contains(it) }) return true
        if (LOGIN_TITLE_HINTS.any { lowerTitle.contains(it) }) return true
        return false
    }

    fun isLoginPromptText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return LOGIN_TEXT_HINTS.any { trimmed.contains(it, ignoreCase = true) }
    }

    fun parseExpiresAt(url: String, structuredExpiresAt: Long? = null): Long? {
        if (structuredExpiresAt != null && structuredExpiresAt > 0L) {
            return if (structuredExpiresAt < 10_000_000_000L) structuredExpiresAt * 1000L else structuredExpiresAt
        }
        val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq).lowercase()
            if (key !in EXPIRES_QUERY_KEYS) continue
            val rawValue = runCatching { URLDecoder.decode(pair.substring(eq + 1), Charsets.UTF_8) }
                .getOrDefault(pair.substring(eq + 1)).trim()
            val num = rawValue.toLongOrNull() ?: continue
            if (num <= 0L) continue
            return if (num < 10_000_000_000L) num * 1000L else num
        }
        return null
    }

    /**
     * 判定外部网页入口的作用域：
     * 仅当地址明确包含单集标识（如 `item_id` / `episode_id` / 单集路径）时返回 `episode`，
     * 否则一律返回 `series`（例如 `/online_video?book_id=...&source=...&tab=...` 未携带 `item_id`）。
     */
    fun classifyWebpageScope(pageUrl: String, episodeId: String): String {
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return "series"
        val query = uri.rawQuery.orEmpty()
        if (query.isNotEmpty()) {
            val params = query.split('&').mapNotNull { pair ->
                val eq = pair.indexOf('=')
                if (eq <= 0) null
                else pair.substring(0, eq).lowercase() to runCatching {
                    URLDecoder.decode(pair.substring(eq + 1), Charsets.UTF_8)
                }.getOrDefault(pair.substring(eq + 1))
            }.toMap()
            val explicitEp = params["item_id"] ?: params["episode_id"] ?: params["ep_id"] ?: params["episode"]
            if (!explicitEp.isNullOrBlank()) return "episode"
        }
        val path = uri.path.orEmpty().lowercase()
        if (path.contains("/online_video")) return "series"
        if (!episodeId.startsWith("url:") && episodeId.length >= 2 &&
            (path.endsWith("/$episodeId") || path.contains("/episode/$episodeId") || path.contains("/ep/$episodeId"))
        ) {
            return "episode"
        }
        return "series"
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

internal data class VideoMediaCandidate(
    val url: String,
    val formatHint: String? = null,
    val expiresAt: Long? = null,
    val requiresPrivateHeaders: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
)

internal data class VideoWebpageCandidate(
    val url: String,
    val title: String = "",
    val isAuthPage: Boolean = false,
)

internal data class ExtractedVideoCandidates(
    val mediaCandidates: List<VideoMediaCandidate>,
    val webpageCandidates: List<VideoWebpageCandidate>,
    val authRequired: Boolean,
    val authMessage: String? = null,
)

/**
 * 从原始规则输出与本次请求捕获的 `openedUrls` 中提取有序候选。
 *
 * 严格遵守 §04.2：
 * - 支持结构化 JSON、`播放直链：` 标签行、`<video>/<source>`、纯独立 URL（含 Legado 尾部选项）；
 * - 绝不把普通正文/广告/封面里的任意链接当作视频；
 * - 对登录提示文案或登录页链接明确标记 `authRequired`。
 */
internal object VideoCandidateExtractor {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val DIRECT_LABEL_REGEX = Regex("""播放直链\s*[:：]\s*(.*)""")

    fun extract(
        raw: RuleRunner.RawVideoRuleResult,
        runner: RuleRunner,
        chapterUrl: String,
    ): ExtractedVideoCandidates {
        val media = mutableListOf<VideoMediaCandidate>()
        val webpages = mutableListOf<VideoWebpageCandidate>()
        var authRequired = false
        var authMessage: String? = null

        val base = when {
            VideoEpisodeIdentity.isSafeHttpUrl(chapterUrl) -> chapterUrl
            VideoEpisodeIdentity.isSafeHttpUrl(raw.sourceBaseUrl) -> raw.sourceBaseUrl
            else -> ""
        }

        fun addUrlCandidate(
            rawToken: String,
            formatHint: String? = null,
            expiresAt: Long? = null,
            explicitHeaders: Map<String, String> = emptyMap(),
            asWebpage: Boolean = false,
            title: String = "",
        ) {
            val cleaned = rawToken.trim().trim('"', '\'')
            if (cleaned.isEmpty()) return
            val (bareUrl, options) = runner.splitUrlOptions(cleaned)
            val resolved = if (base.isNotEmpty()) runner.resolveAbsoluteUrl(bareUrl.trim(), base) else bareUrl.trim()
            if (!VideoEpisodeIdentity.isSafeHttpUrl(resolved)) return
            val mergedHeaders = buildMap {
                options?.headers?.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) put(k.trim(), v.trim()) }
                explicitHeaders.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) put(k.trim(), v.trim()) }
            }
            val hasPrivateHeaders = mergedHeaders.isNotEmpty()
            if (VideoEpisodeIdentity.isLoginOrAuthUrl(resolved, title)) {
                authRequired = true
                if (authMessage == null) authMessage = "来源要求先完成登录后才能播放"
                return
            }
            if (asWebpage) {
                if (webpages.none { it.url == resolved }) {
                    webpages += VideoWebpageCandidate(url = resolved, title = title)
                }
                return
            }
            if (media.none { it.url == resolved }) {
                media += VideoMediaCandidate(
                    url = resolved,
                    formatHint = formatHint?.trim()?.lowercase()?.takeIf { it == "mp4" || it == "hls" },
                    expiresAt = VideoEpisodeIdentity.parseExpiresAt(resolved, expiresAt),
                    requiresPrivateHeaders = hasPrivateHeaders,
                    headers = mergedHeaders,
                )
            }
        }

        // 1. 解析 rawOutput
        val text = raw.rawOutput.trim()
        if (text.isNotEmpty()) {
            var structuredMatched = false

            // 1a. JSON 结构化输出
            if ((text.startsWith("{") && text.endsWith("}")) || (text.startsWith("[") && text.endsWith("]"))) {
                val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()
                when (parsed) {
                    is JsonObject -> {
                        val objHeaders = (parsed["headers"] as? JsonObject)?.entries
                            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
                            ?.toMap()
                            .orEmpty()
                        val fmt = (parsed["format"] as? JsonPrimitive)?.contentOrNull
                            ?: (parsed["type"] as? JsonPrimitive)?.contentOrNull
                        val exp = (parsed["expiresAt"] as? JsonPrimitive)?.longOrNull
                        val playUrl = (parsed["playUrl"] as? JsonPrimitive)?.contentOrNull
                            ?: (parsed["mediaUrl"] as? JsonPrimitive)?.contentOrNull
                            ?: (parsed["videoUrl"] as? JsonPrimitive)?.contentOrNull
                            ?: (parsed["url"] as? JsonPrimitive)?.contentOrNull
                            ?: (parsed["content"] as? JsonPrimitive)?.contentOrNull
                        val pageUrl = (parsed["pageUrl"] as? JsonPrimitive)?.contentOrNull
                        val msg = (parsed["msg"] as? JsonPrimitive)?.contentOrNull
                            ?: (parsed["message"] as? JsonPrimitive)?.contentOrNull
                        if (!msg.isNullOrBlank() && VideoEpisodeIdentity.isLoginPromptText(msg)) {
                            authRequired = true
                            authMessage = msg
                        }
                        if (!playUrl.isNullOrBlank()) {
                            addUrlCandidate(playUrl, formatHint = fmt, expiresAt = exp, explicitHeaders = objHeaders)
                            structuredMatched = true
                        }
                        if (!pageUrl.isNullOrBlank()) {
                            addUrlCandidate(pageUrl, asWebpage = true)
                            structuredMatched = true
                        }
                    }
                    is JsonArray -> {
                        parsed.forEach { elem ->
                            when (elem) {
                                is JsonPrimitive -> elem.contentOrNull?.let { addUrlCandidate(it) }
                                is JsonObject -> {
                                    val u = (elem["playUrl"] as? JsonPrimitive)?.contentOrNull
                                        ?: (elem["url"] as? JsonPrimitive)?.contentOrNull
                                    val fmt = (elem["format"] as? JsonPrimitive)?.contentOrNull
                                    val exp = (elem["expiresAt"] as? JsonPrimitive)?.longOrNull
                                    val hdr = (elem["headers"] as? JsonObject)?.entries
                                        ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
                                        ?.toMap()
                                        .orEmpty()
                                    if (!u.isNullOrBlank()) addUrlCandidate(u, formatHint = fmt, expiresAt = exp, explicitHeaders = hdr)
                                }
                                else -> Unit
                            }
                        }
                        if (media.isNotEmpty()) structuredMatched = true
                    }
                    else -> Unit
                }
            }

            // 1b. "播放直链：" 标签后紧跟的独立 URL 行
            if (!structuredMatched) {
                val lines = text.lines().map { it.trim() }
                for (i in lines.indices) {
                    val m = DIRECT_LABEL_REGEX.find(lines[i]) ?: continue
                    val sameLine = m.groupValues[1].trim()
                    if (sameLine.isNotEmpty()) {
                        addUrlCandidate(sameLine)
                        structuredMatched = true
                    } else {
                        val nextNonBlank = lines.drop(i + 1).firstOrNull { it.isNotEmpty() }
                        if (!nextNonBlank.isNullOrEmpty()) {
                            addUrlCandidate(nextNonBlank)
                            structuredMatched = true
                        }
                    }
                }
            }

            // 1c. <video src> / <source src>
            if (!structuredMatched && (text.contains("<video", ignoreCase = true) || text.contains("<source", ignoreCase = true))) {
                val doc = Jsoup.parse(text)
                val nodes = doc.select("video[src], source[src]")
                if (nodes.isNotEmpty()) {
                    nodes.forEach { el ->
                        val src = el.attr("src").trim()
                        val type = el.attr("type").lowercase()
                        val hint = when {
                            type.contains("mpegurl") -> "hls"
                            type.contains("mp4") -> "mp4"
                            else -> null
                        }
                        addUrlCandidate(src, formatHint = hint)
                    }
                    structuredMatched = true
                }
            }

            // 1d. 整个输出就是一条独立 URL（可能带 Legado 尾部选项 ,{"headers":...}）
            if (!structuredMatched && !text.contains('\n') && !text.contains('\r')) {
                val (bare, _) = runner.splitUrlOptions(text)
                val looksLikeSingleUrl = bare.startsWith("http://", ignoreCase = true) ||
                    bare.startsWith("https://", ignoreCase = true) ||
                    (bare.startsWith("/") && !bare.contains(' ') && base.isNotEmpty())
                if (looksLikeSingleUrl) {
                    addUrlCandidate(text)
                    structuredMatched = true
                }
            }

            // 1e. 检查登录提示文案（仅在无有效媒体候选时升级为鉴权提示）
            if (media.isEmpty() && VideoEpisodeIdentity.isLoginPromptText(text)) {
                authRequired = true
                if (authMessage == null) authMessage = text.lines().firstOrNull { it.isNotBlank() }?.take(120)
            }
        }

        // 2. 本次请求中 java.startBrowser 捕获的候选地址
        for (opened in raw.openedUrls) {
            val resolved = if (base.isNotEmpty()) runner.resolveAbsoluteUrl(opened.url.trim(), base) else opened.url.trim()
            if (!VideoEpisodeIdentity.isSafeHttpUrl(resolved)) continue
            if (VideoEpisodeIdentity.isLoginOrAuthUrl(resolved, opened.title)) {
                authRequired = true
                if (authMessage == null) authMessage = "来源要求先完成登录后才能播放"
                continue
            }
            if (webpages.none { it.url == resolved }) {
                webpages += VideoWebpageCandidate(url = resolved, title = opened.title)
            }
        }

        // 3. toast 里的登录提示兜底
        if (media.isEmpty() && webpages.isEmpty()) {
            val loginToast = raw.toastMessages.firstOrNull { VideoEpisodeIdentity.isLoginPromptText(it) }
            if (loginToast != null) {
                authRequired = true
                if (authMessage == null) authMessage = loginToast.take(120)
            }
        }

        return ExtractedVideoCandidates(
            mediaCandidates = media,
            webpageCandidates = webpages,
            authRequired = authRequired,
            authMessage = authMessage,
        )
    }
}

internal sealed interface VideoProbeResult {
    data class Playable(val format: String, val finalUrl: String) : VideoProbeResult
    data class HtmlPage(val finalUrl: String, val isLoginPage: Boolean) : VideoProbeResult
    data class AuthRequired(val reason: String) : VideoProbeResult
    data class Timeout(val reason: String) : VideoProbeResult
    data class UpstreamError(val statusCode: Int?, val reason: String) : VideoProbeResult
    data class Unsupported(val reason: String) : VideoProbeResult
}

internal fun interface VideoMediaProber {
    fun probe(url: String, formatHint: String?): VideoProbeResult
}

/**
 * 受控的有限响应探测（§04.2）：
 * - 验证协议与目标 IP（生产严格拒绝内网/本机/链路本地/云元数据；每次重定向重新校验）；
 * - 仅拉取前 2 KiB（Range: bytes=0-2047），区分 MP4（ftyp/video/mp4）、HLS（#EXTM3U/mpegurl）、
 *   HTML 登录页、普通网页与损坏/不支持内容；
 * - 严禁把 HTML 登录页当 MP4，也不把上游 401/403 混成站点会话过期。
 */
internal class HttpVideoMediaProber(
    /** 仅测试进程内连接本地模拟媒体服务时允许放行回环；生产环境固定为 false。 */
    private val allowLoopbackForTest: Boolean = false,
    private val timeoutMs: Long = 6_000L,
) : VideoMediaProber {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun probe(url: String, formatHint: String?): VideoProbeResult {
        var currentUri = runCatching { URI(url) }.getOrNull()
            ?: return VideoProbeResult.Unsupported("媒体地址格式无效")
        try {
            for (hop in 0..MAX_REDIRECTS) {
                validateTarget(currentUri)
                val req = HttpRequest.newBuilder(currentUri)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", HeaderMerger.DEFAULT_HEADERS["User-Agent"] ?: "LegadoServer/0.1")
                    .header("Range", "bytes=0-2047")
                    .GET()
                    .build()
                val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
                val status = resp.statusCode()
                if (status in 300..399) {
                    runCatching { resp.body().close() }
                    val location = resp.headers().firstValue("location").orElse(null)
                        ?: return VideoProbeResult.UpstreamError(status, "上游重定向缺少目标地址")
                    currentUri = currentUri.resolve(location)
                    continue
                }
                if (status == 401 || status == 403) {
                    runCatching { resp.body().close() }
                    return VideoProbeResult.AuthRequired("来源拒绝访问（上游 HTTP $status），可能需要登录或授权")
                }
                if (status == 408 || status == 504) {
                    runCatching { resp.body().close() }
                    return VideoProbeResult.Timeout("来源媒体响应超时")
                }
                if (status == 405 || status == 416) {
                    runCatching { resp.body().close() }
                    val plainReq = HttpRequest.newBuilder(currentUri)
                        .timeout(Duration.ofMillis(timeoutMs))
                        .header("User-Agent", HeaderMerger.DEFAULT_HEADERS["User-Agent"] ?: "LegadoServer/0.1")
                        .GET()
                        .build()
                    val plainResp = client.send(plainReq, HttpResponse.BodyHandlers.ofInputStream())
                    return inspectResponse(plainResp, currentUri, formatHint)
                }
                return inspectResponse(resp, currentUri, formatHint)
            }
            return VideoProbeResult.UpstreamError(null, "媒体地址重定向次数超过限制")
        } catch (e: HttpTimeoutException) {
            return VideoProbeResult.Timeout("来源媒体探测超时")
        } catch (e: SocketTimeoutException) {
            return VideoProbeResult.Timeout("来源媒体探测超时")
        } catch (e: IllegalArgumentException) {
            return VideoProbeResult.Unsupported(e.message ?: "目标地址不被允许")
        } catch (e: Exception) {
            return VideoProbeResult.UpstreamError(null, "无法连接来源媒体服务")
        }
    }

    private fun inspectResponse(
        resp: HttpResponse<java.io.InputStream>,
        uri: URI,
        formatHint: String?,
    ): VideoProbeResult {
        val status = resp.statusCode()
        val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
        val sample = resp.body().use { readSample(it, MAX_PROBE_BYTES) }
        if (status == 401 || status == 403) {
            return VideoProbeResult.AuthRequired("来源拒绝访问（上游 HTTP $status），可能需要登录或授权")
        }
        if (status !in 200..299 && status != 206) {
            return VideoProbeResult.UpstreamError(status, "来源返回异常状态（上游 HTTP $status）")
        }
        if (sample.isEmpty()) {
            return VideoProbeResult.Unsupported("来源返回空媒体内容")
        }
        val textPrefix = String(sample, 0, minOf(sample.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val lowerPrefix = textPrefix.lowercase()

        // 1. HTML 检查优先：严禁把 HTML 登录页 / 错误页当成 MP4
        if (contentType.contains("text/html") ||
            contentType.contains("application/xhtml+xml") ||
            lowerPrefix.startsWith("<!doctype html") ||
            lowerPrefix.startsWith("<html") ||
            lowerPrefix.contains("<head>") ||
            lowerPrefix.contains("<body")
        ) {
            val isLogin = lowerPrefix.contains("type=\"password\"") ||
                lowerPrefix.contains("type='password'") ||
                VideoEpisodeIdentity.isLoginPromptText(textPrefix) ||
                VideoEpisodeIdentity.isLoginOrAuthUrl(uri.toString())
            return VideoProbeResult.HtmlPage(uri.toString(), isLogin)
        }

        // 2. HLS 清单判定（魔数 #EXTM3U 或标准 Content-Type）
        if (textPrefix.startsWith("#EXTM3U") ||
            contentType.contains("application/vnd.apple.mpegurl") ||
            contentType.contains("application/x-mpegurl") ||
            contentType.contains("audio/mpegurl")
        ) {
            if (!textPrefix.startsWith("#EXTM3U")) {
                return VideoProbeResult.Unsupported("HLS 清单内容无效")
            }
            return VideoProbeResult.Playable("hls", uri.toString())
        }

        // 3. MP4 判定（ISOBMFF ftyp box 或明确 video/mp4）
        val hasFtyp = sample.size >= 8 &&
            sample[4] == 'f'.code.toByte() &&
            sample[5] == 't'.code.toByte() &&
            sample[6] == 'y'.code.toByte() &&
            sample[7] == 'p'.code.toByte()
        if (hasFtyp || contentType.contains("video/mp4")) {
            return VideoProbeResult.Playable("mp4", uri.toString())
        }

        // 4. 明确非视频类型拒绝（图片 / JSON / 普通纯文本）
        if (contentType.startsWith("image/") ||
            contentType.contains("application/json") ||
            contentType.startsWith("text/") ||
            textPrefix.startsWith("{") ||
            textPrefix.startsWith("[")
        ) {
            if (VideoEpisodeIdentity.isLoginPromptText(textPrefix)) {
                return VideoProbeResult.AuthRequired("来源提示需登录后播放")
            }
            return VideoProbeResult.Unsupported("返回内容不是可播放视频")
        }

        // 5. 二进制流（application/octet-stream 等）：仅在有明确 MP4/HLS 路径或 hint 时谨慎接受
        val path = uri.path.orEmpty().lowercase()
        if (formatHint == "mp4" || path.endsWith(".mp4") || path.endsWith(".m4v")) {
            return VideoProbeResult.Playable("mp4", uri.toString())
        }
        return VideoProbeResult.Unsupported("暂不支持该视频格式")
    }

    private fun validateTarget(uri: URI) {
        if (allowLoopbackForTest && uri.scheme in setOf("http", "https") && uri.host in setOf("127.0.0.1", "localhost", "::1")) {
            return
        }
        NetworkSecurity.resolveAndValidateSafeHttpTarget(uri, "视频")
    }

    private fun readSample(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (out.size() < maxBytes) {
            val read = input.read(buf, 0, minOf(buf.size, maxBytes - out.size()))
            if (read <= 0) break
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        private const val MAX_REDIRECTS = 3
        private const val MAX_PROBE_BYTES = 2048
    }
}

sealed interface VideoResolveOutcome {
    data class Media(val response: VideoMediaResponse) : VideoResolveOutcome
    data class Webpage(val response: VideoWebpageResponse) : VideoResolveOutcome
    data class Failure(val status: HttpStatusCode, val error: ApiError, val retryAfterSeconds: Int? = null) : VideoResolveOutcome
}

/**
 * 视频/短剧解析服务（第 1 阶段核心后端收口）：
 *
 * - 校验来源、作品与单集归属（服务端 TOC 为准，拒绝客户端任意 URL）；
 * - 复用 [RuleRunner.resolveVideoRaw] 与独立请求级 [JsExecutionContext]；
 * - 同会话 + 同来源版本 + 同作品 + 同单集并发合并（Single-Flight）；
 * - 仅内存短时缓存（最长 60 秒，已知过期时间提前 15 秒失效；退出/改源/改登录态/强刷时失效且旧结果禁止回写）；
 * - 会话级并发与频率保护（`429 video_busy`）；
 * - 严格剥离请求头、Cookie、凭据与原始异常，绝不泄露敏感地址到日志或持久存储。
 */
class VideoResolverService internal constructor(
    private val database: Database,
    private val runner: RuleRunner,
    private val prober: VideoMediaProber = HttpVideoMediaProber(),
    private val enabled: () -> Boolean = { true },
    /** 可测试、可关闭的单源安卓分支兼容名单（默认空，不全局篡改任何书源设备桥）。 */
    private val androidCompatSourceIds: () -> Set<String> = { emptySet() },
    /** §03：经真实样本人工确证后启用的无 tab 视频频道白名单（默认空）。 */
    private val verifiedVideoChannels: () -> Set<String> = { emptySet() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ruleTimeoutMs: Long = DEFAULT_RULE_TIMEOUT_MS,
    private val allowLoopbackWebpageForTest: Boolean = false,
    /** 第 2 阶段：可选受控媒体转发服务（默认关闭，仅在启用且命中来源白名单时签发句柄）。 */
    val mediaProxy: VideoMediaProxyService? = null,
) {
    private data class CacheKey(
        val sessionId: String,
        val sourceId: String,
        val sourceVersion: Long,
        val loginUpdatedAt: Long,
        val bookUrl: String,
        val episodeId: String,
    )

    private data class CacheEntry(
        val outcome: VideoResolveOutcome,
        val expiresAtMs: Long,
        val generation: Long,
    )

    private val cache = ConcurrentHashMap<CacheKey, CacheEntry>()
    private val inFlight = ConcurrentHashMap<CacheKey, CompletableDeferred<VideoResolveOutcome>>()
    private val generation = AtomicLong(1L)
    private val sessionWindow = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun invalidateSession(sessionId: String) {
        generation.incrementAndGet()
        cache.keys.removeIf { it.sessionId == sessionId }
        inFlight.keys.removeIf { it.sessionId == sessionId }
        sessionWindow.remove(sessionId)
        mediaProxy?.invalidateSession(sessionId)
    }

    fun invalidateSource(sourceId: String) {
        generation.incrementAndGet()
        cache.keys.removeIf { it.sourceId == sourceId }
        mediaProxy?.invalidateSource(sourceId)
    }

    fun invalidateAll() {
        generation.incrementAndGet()
        cache.clear()
        inFlight.clear()
        sessionWindow.clear()
        mediaProxy?.invalidateAll()
    }

    internal fun cacheSize(): Int = cache.size

    suspend fun resolve(sessionId: String, request: VideoResolveRequest): VideoResolveOutcome {
        val requestId = "vid-" + UUID.randomUUID().toString().replace("-", "").take(12)
        if (!enabled()) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.ServiceUnavailable,
                ApiError("video_disabled", "视频播放功能已关闭，原有书目与观看进度已保留", retryable = false, requestId = requestId),
            )
        }
        val sourceId = request.sourceId.trim()
        val bookUrl = request.bookUrl.trim()
        val chapterUrl = request.chapterUrl.trim()
        if (sourceId.isEmpty() || bookUrl.isEmpty() || chapterUrl.isEmpty() || request.chapterIndex < 0) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.BadRequest,
                ApiError("invalid_episode", "剧集参数无效，请返回选集重试", retryable = false, requestId = requestId),
            )
        }

        val source = database.getSource(sourceId)
            ?: return VideoResolveOutcome.Failure(
                HttpStatusCode.NotFound,
                ApiError("episode_not_found", "对应书源不存在或已被移除", retryable = false, requestId = requestId),
            )
        if (!database.isSourceEnabled(sourceId)) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.Forbidden,
                ApiError("source_disabled", "该书源当前已停用，请先启用或切换其他来源", retryable = false, requestId = requestId),
            )
        }

        // 1. 服务端校验作品与剧集归属（绝不把客户端提交的 chapterUrl 直接当媒体地址请求）
        val verified = verifyEpisodeOwnership(sourceId, bookUrl, chapterUrl, request.chapterIndex, request.forceRefresh, source.json, requestId)
        val episode = when (verified) {
            is OwnershipCheck.Matched -> verified.chapter
            is OwnershipCheck.Failed -> return verified.failure
        }
        val episodeId = VideoEpisodeIdentity.extractEpisodeId(episode.url)

        // 若该书已有明确 video 信号，顺手幂等补齐书架类型（不覆盖手选非 novel 或用户手动锁定的类型）
        BookKind.resolveOrNull(null, bookUrl, source.json, verifiedVideoChannels())?.takeIf { it == BookKind.VIDEO.wire }?.let { kind ->
            val currentKind = database.rawBookKind(sourceId, bookUrl)
            if ((currentKind == null || currentKind == BookKind.NOVEL.wire) && !database.isBookKindManual(sourceId, bookUrl)) {
                database.setBookKindSilently(sourceId, bookUrl, kind)
            }
        }

        val loginUpdatedAt = database.getSourceLoginState(sourceId)?.updatedAt ?: 0L
        val key = CacheKey(
            sessionId = sessionId,
            sourceId = sourceId,
            sourceVersion = source.version,
            loginUpdatedAt = loginUpdatedAt,
            bookUrl = bookUrl,
            episodeId = episodeId,
        )

        val now = clock()
        if (request.forceRefresh) {
            generation.incrementAndGet()
            cache.remove(key)
        } else {
            val hit = cache[key]
            if (hit != null) {
                if (hit.expiresAtMs > now) {
                    mediaProxy?.recordResolverCacheHit()
                    return withFreshRequestId(hit.outcome, requestId)
                }
                cache.remove(key, hit)
            }
        }
        mediaProxy?.recordResolverCacheMiss()

        // 2. 会话级防滥用限流
        if (!acquireRateSlot(sessionId, now, request.forceRefresh)) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.TooManyRequests,
                ApiError("video_busy", "视频解析请求过于频繁，请稍候再试", retryable = true, requestId = requestId),
                retryAfterSeconds = RATE_LIMIT_RETRY_SECONDS,
            )
        }

        // 3. 并发合并（Single-Flight）：同用户、同来源、同版本、同作品、同单集共享一次解析
        if (!request.forceRefresh) {
            val existingFlight = inFlight[key]
            if (existingFlight != null) {
                return withFreshRequestId(existingFlight.await(), requestId)
            }
        }
        val deferred = CompletableDeferred<VideoResolveOutcome>()
        val winner = if (request.forceRefresh) {
            inFlight[key] = deferred
            null
        } else {
            inFlight.putIfAbsent(key, deferred)
        }
        if (winner != null) {
            return withFreshRequestId(winner.await(), requestId)
        }

        val startGen = generation.get()
        try {
            val outcome = executeResolve(
                sessionId = sessionId,
                sourceId = sourceId,
                sourceJson = source.json,
                bookUrl = bookUrl,
                episode = episode,
                episodeId = episodeId,
                requestId = requestId,
            )
            if (outcome is VideoResolveOutcome.Failure) {
                mediaProxy?.recordFailureCategory(outcome.error.code)
            }
            // 仅在未被失效且属于可缓存成功结果时写回内存缓存
            if (generation.get() == startGen && outcome is VideoResolveOutcome.Media) {
                val expiry = computeCacheExpiry(clock(), outcome.response.expiresAt)
                if (expiry != null) {
                    cache[key] = CacheEntry(outcome = outcome, expiresAtMs = expiry, generation = startGen)
                    pruneExpiredCache(clock())
                }
            } else if (generation.get() == startGen && outcome is VideoResolveOutcome.Webpage) {
                cache[key] = CacheEntry(outcome = outcome, expiresAtMs = clock() + MAX_CACHE_TTL_MS, generation = startGen)
                pruneExpiredCache(clock())
            }
            deferred.complete(outcome)
            return outcome
        } catch (t: Throwable) {
            val failure = mapException(t, requestId)
            deferred.complete(failure)
            return failure
        } finally {
            inFlight.remove(key, deferred)
        }
    }

    private sealed interface OwnershipCheck {
        data class Matched(val chapter: Chapter) : OwnershipCheck
        data class Failed(val failure: VideoResolveOutcome.Failure) : OwnershipCheck
    }

    private suspend fun verifyEpisodeOwnership(
        sourceId: String,
        bookUrl: String,
        chapterUrl: String,
        chapterIndex: Int,
        forceRefresh: Boolean,
        sourceJson: String,
        requestId: String,
    ): OwnershipCheck {
        val shelf = database.getShelfBookByUrl(bookUrl)?.takeIf { it.sourceId == sourceId }
        val requestedEpisodeId = VideoEpisodeIdentity.extractEpisodeId(chapterUrl)

        fun locateIn(toc: List<Chapter>): OwnershipCheck? {
            if (toc.isEmpty()) return null
            val byExactUrl = toc.firstOrNull { it.url == chapterUrl }
            if (byExactUrl != null) {
                if (VideoEpisodeIdentity.isVolumeChapter(byExactUrl)) {
                    return OwnershipCheck.Failed(
                        VideoResolveOutcome.Failure(
                            HttpStatusCode.BadRequest,
                            ApiError("invalid_episode", "分卷标题不可播放，请选择具体剧集", retryable = false, requestId = requestId),
                        ),
                    )
                }
                if (byExactUrl.index != chapterIndex) {
                    return OwnershipCheck.Failed(
                        VideoResolveOutcome.Failure(
                            HttpStatusCode.Conflict,
                            ApiError("episode_changed", "剧集目录已更新，请刷新目录后重新选择", retryable = true, requestId = requestId),
                        ),
                    )
                }
                return OwnershipCheck.Matched(byExactUrl)
            }
            // 同稳定 episodeId 仍存在但 URL/顺序发生变化 → 返回可恢复的 409
            val byStableId = toc.firstOrNull {
                !VideoEpisodeIdentity.isVolumeChapter(it) && VideoEpisodeIdentity.extractEpisodeId(it.url) == requestedEpisodeId
            }
            if (byStableId != null) {
                return OwnershipCheck.Failed(
                    VideoResolveOutcome.Failure(
                        HttpStatusCode.Conflict,
                        ApiError("episode_changed", "剧集地址或目录顺序已变更，请刷新目录后重新播放", retryable = true, requestId = requestId),
                    ),
                )
            }
            return null
        }

        // 1. 优先校验最近一次服务端缓存目录（forceRefresh 时跳过旧目录直接重取最新目录；优先检查 shelf.tocUrl）
        val cachedKeys = listOfNotNull(
            shelf?.tocUrl?.takeIf { it.isNotBlank() && it != bookUrl },
            bookUrl,
            bookUrl.removeSuffix("/toc") + "/toc",
        ).distinct()
        var cachedToc: List<Chapter>? = null
        if (!forceRefresh) {
            for (k in cachedKeys) {
                val toc = database.getTocCache(sourceId, k)
                if (!toc.isNullOrEmpty()) {
                    cachedToc = toc
                    locateIn(toc)?.let { return it }
                }
            }
        }

        // 2. 缓存缺失或未命中时重取最新目录
        val freshToc = try {
            withTimeout(ruleTimeoutMs) {
                withContext(Dispatchers.IO) {
                    val book = database.bookContext(sourceId, bookUrl)
                    val fetched = fetchFreshChapters(sourceId, bookUrl, shelf?.tocUrl, sourceJson, book)
                    database.persistBookVariables(book)
                    fetched
                }
            }
        } catch (_: TimeoutCancellationException) {
            return OwnershipCheck.Failed(
                VideoResolveOutcome.Failure(
                    HttpStatusCode.GatewayTimeout,
                    ApiError("source_timeout", "获取剧集目录超时，请稍后重试", retryable = true, requestId = requestId),
                ),
            )
        } catch (_: Throwable) {
            if (cachedToc != null) {
                return OwnershipCheck.Failed(
                    VideoResolveOutcome.Failure(
                        HttpStatusCode.NotFound,
                        ApiError("episode_not_found", "未找到该剧集，可能已失效，请返回选集", retryable = false, requestId = requestId),
                    ),
                )
            }
            return OwnershipCheck.Failed(
                VideoResolveOutcome.Failure(
                    HttpStatusCode.BadGateway,
                    ApiError("source_failed", "刷新剧集目录失败，请重试或换源", retryable = true, requestId = requestId),
                ),
            )
        }

        locateIn(freshToc)?.let { return it }
        return OwnershipCheck.Failed(
            VideoResolveOutcome.Failure(
                HttpStatusCode.NotFound,
                ApiError("episode_not_found", "该剧集已下架或不存在，请刷新选集", retryable = false, requestId = requestId),
            ),
        )
    }

    private fun fetchFreshChapters(
        sourceId: String,
        bookUrl: String,
        tocUrlHint: String?,
        sourceJson: String,
        bookContext: BookContext,
    ): List<Chapter> {
        val candidates = listOfNotNull(
            tocUrlHint?.takeIf { it.isNotBlank() && it != bookUrl },
            bookUrl,
        ).distinct()
        for (url in candidates) {
            val chapters = runCatching { runner.chapters(sourceJson, url, bookContext) }.getOrNull().orEmpty()
            if (chapters.isNotEmpty()) {
                database.saveTocCache(sourceId, url, chapters)
                if (url != bookUrl) database.saveTocCache(sourceId, bookUrl, chapters)
                return chapters
            }
        }
        val details = runner.details(sourceJson, bookUrl, bookContext)
        val toc = runner.chapters(sourceJson, details.tocUrl, bookContext)
        if (toc.isNotEmpty()) {
            database.saveTocCache(sourceId, details.tocUrl, toc)
            database.saveTocCache(sourceId, bookUrl, toc)
        }
        return toc
    }

    private suspend fun executeResolve(
        sessionId: String,
        sourceId: String,
        sourceJson: String,
        bookUrl: String,
        episode: Chapter,
        episodeId: String,
        requestId: String,
    ): VideoResolveOutcome {
        val rawDefault = runRule(sourceId, sourceJson, bookUrl, episode, simulateAndroid = false)
        var extracted = VideoCandidateExtractor.extract(rawDefault, runner, episode.url)

        // 若默认分支无有效媒体也无网页候选，且该源开启单源安卓兼容，再于隔离上下文重试一次
        if (extracted.mediaCandidates.isEmpty() &&
            extracted.webpageCandidates.isEmpty() &&
            !extracted.authRequired &&
            sourceId in androidCompatSourceIds()
        ) {
            val rawAndroid = runRule(sourceId, sourceJson, bookUrl, episode, simulateAndroid = true)
            extracted = VideoCandidateExtractor.extract(rawAndroid, runner, episode.url)
        }

        val approvedWebpage = extracted.webpageCandidates.firstOrNull { isApprovedWebpageUrl(it.url) }
        val proxy = mediaProxy
        val activeProxyPolicy = proxy?.policyForSource(sourceId)
        val sourceCookieHeader = if (activeProxyPolicy?.allowUpstreamCookies == true) {
            database.getSourceLoginState(sourceId)?.cookieJar
                ?.entries
                ?.filter { it.key.isNotBlank() && it.value.isNotBlank() }
                ?.joinToString("; ") { "${it.key}=${it.value}" }
                ?.takeIf { it.isNotEmpty() }
        } else null

        // 优先验证单集媒体直链（直链与网页同在时，直链优先；直链失败可保留获准网页入口）
        var lastProbeFailure: VideoResolveOutcome.Failure? = null
        var sawPrivateHeaderCandidate = false
        for (candidate in extracted.mediaCandidates) {
            // 若该源显式开启受控转发且目标在许可白名单内，优先通过受控转发探测并签发会话绑定句柄
            if (activeProxyPolicy != null && proxy != null) {
                val candUri = runCatching { URI(candidate.url) }.getOrNull()
                val allowedByPolicy = candUri != null && runCatching {
                    proxy.validateAgainstPolicy(candUri, activeProxyPolicy)
                }.isSuccess
                if (allowedByPolicy) {
                    val proxyProbe = withContext(Dispatchers.IO) {
                        proxy.probeWithPolicy(
                            sourceId = sourceId,
                            url = candidate.url,
                            formatHint = candidate.formatHint,
                            candidateHeaders = candidate.headers,
                            sourceBaseUrl = rawDefault.sourceBaseUrl,
                            sourceCookieHeader = sourceCookieHeader,
                        )
                    }
                    when (proxyProbe) {
                        is VideoProbeResult.Playable -> {
                            val kind = if (proxyProbe.format == "hls") {
                                VideoMediaProxyService.ResourceKind.HLS_PLAYLIST
                            } else {
                                VideoMediaProxyService.ResourceKind.MP4
                            }
                            val expAt = candidate.expiresAt ?: VideoEpisodeIdentity.parseExpiresAt(proxyProbe.finalUrl)
                            val token = proxy.mintHandle(
                                sessionId = sessionId,
                                sourceId = sourceId,
                                bookUrl = bookUrl,
                                episodeId = episodeId,
                                kind = kind,
                                targetUrl = proxyProbe.finalUrl,
                                candidateHeaders = candidate.headers,
                                sourceBaseUrl = rawDefault.sourceBaseUrl,
                                sourceCookieHeader = sourceCookieHeader,
                                mediaExpiresAtMs = expAt,
                            )
                            if (token != null) {
                                return VideoResolveOutcome.Media(
                                    VideoMediaResponse(
                                        kind = "media",
                                        episodeId = episodeId,
                                        chapterIndex = episode.index,
                                        title = episode.title,
                                        format = proxyProbe.format,
                                        transport = "proxy",
                                        playUrl = "/api/video/media/$token",
                                        expiresAt = expAt,
                                        requestId = requestId,
                                        fallbackPageUrl = approvedWebpage?.url,
                                    ),
                                )
                            }
                        }
                        is VideoProbeResult.AuthRequired -> {
                            return VideoResolveOutcome.Failure(
                                HttpStatusCode.Forbidden,
                                ApiError("source_auth_required", proxyProbe.reason, retryable = false, requestId = requestId),
                            )
                        }
                        is VideoProbeResult.Timeout -> {
                            lastProbeFailure = VideoResolveOutcome.Failure(
                                HttpStatusCode.GatewayTimeout,
                                ApiError("source_timeout", proxyProbe.reason, retryable = true, requestId = requestId),
                            )
                            continue
                        }
                        is VideoProbeResult.UpstreamError -> {
                            lastProbeFailure = VideoResolveOutcome.Failure(
                                HttpStatusCode.BadGateway,
                                ApiError("source_failed", proxyProbe.reason, retryable = true, requestId = requestId),
                            )
                            continue
                        }
                        is VideoProbeResult.HtmlPage -> {
                            if (proxyProbe.isLoginPage) {
                                return VideoResolveOutcome.Failure(
                                    HttpStatusCode.Forbidden,
                                    ApiError("source_auth_required", "来源要求先登录或授权后才能观看", retryable = false, requestId = requestId),
                                )
                            }
                        }
                        is VideoProbeResult.Unsupported -> {
                            lastProbeFailure = VideoResolveOutcome.Failure(
                                HttpStatusCode.UnprocessableEntity,
                                ApiError("unsupported_format", proxyProbe.reason, retryable = false, requestId = requestId),
                            )
                            continue
                        }
                        null -> Unit
                    }
                }
            }

            if (candidate.requiresPrivateHeaders) {
                sawPrivateHeaderCandidate = true
                continue
            }
            val probe = withContext(Dispatchers.IO) { prober.probe(candidate.url, candidate.formatHint) }
            when (probe) {
                is VideoProbeResult.Playable -> {
                    return VideoResolveOutcome.Media(
                        VideoMediaResponse(
                            kind = "media",
                            episodeId = episodeId,
                            chapterIndex = episode.index,
                            title = episode.title,
                            format = probe.format,
                            transport = "direct",
                            playUrl = probe.finalUrl,
                            expiresAt = candidate.expiresAt ?: VideoEpisodeIdentity.parseExpiresAt(probe.finalUrl),
                            requestId = requestId,
                            fallbackPageUrl = approvedWebpage?.url,
                        ),
                    )
                }
                is VideoProbeResult.HtmlPage -> {
                    if (probe.isLoginPage) {
                        return VideoResolveOutcome.Failure(
                            HttpStatusCode.Forbidden,
                            ApiError("source_auth_required", "来源要求先登录或授权后才能观看", retryable = false, requestId = requestId),
                        )
                    }
                    if (approvedWebpage == null && isApprovedWebpageUrl(probe.finalUrl)) {
                        return VideoResolveOutcome.Webpage(
                            buildWebpageResponse(
                                sourceId = sourceId,
                                pageUrl = probe.finalUrl,
                                title = episode.title.ifBlank { "来源播放页" },
                                episodeId = episodeId,
                                requestId = requestId,
                            ),
                        )
                    }
                }
                is VideoProbeResult.AuthRequired -> {
                    return VideoResolveOutcome.Failure(
                        HttpStatusCode.Forbidden,
                        ApiError("source_auth_required", probe.reason, retryable = false, requestId = requestId),
                    )
                }
                is VideoProbeResult.Timeout -> {
                    lastProbeFailure = VideoResolveOutcome.Failure(
                        HttpStatusCode.GatewayTimeout,
                        ApiError("source_timeout", probe.reason, retryable = true, requestId = requestId),
                    )
                }
                is VideoProbeResult.UpstreamError -> {
                    lastProbeFailure = VideoResolveOutcome.Failure(
                        HttpStatusCode.BadGateway,
                        ApiError("source_failed", probe.reason, retryable = true, requestId = requestId),
                    )
                }
                is VideoProbeResult.Unsupported -> {
                    lastProbeFailure = VideoResolveOutcome.Failure(
                        HttpStatusCode.UnprocessableEntity,
                        ApiError("unsupported_format", probe.reason, retryable = false, requestId = requestId),
                    )
                }
            }
        }

        // 直链缺失或不可播放时，若存在获准的网页入口，返回 webpage
        if (approvedWebpage != null) {
            return VideoResolveOutcome.Webpage(
                buildWebpageResponse(
                    sourceId = sourceId,
                    pageUrl = approvedWebpage.url,
                    title = approvedWebpage.title.ifBlank { episode.title.ifBlank { "来源播放页" } },
                    episodeId = episodeId,
                    requestId = requestId,
                ),
            )
        }

        // 若默认分支仅有不可播放直链且无获准网页，对开启单源安卓兼容的书源再尝试隔离安卓分支获取网页入口
        if (sourceId in androidCompatSourceIds() && extracted.mediaCandidates.isNotEmpty()) {
            val rawAndroid = runRule(sourceId, sourceJson, bookUrl, episode, simulateAndroid = true)
            val androidExtracted = VideoCandidateExtractor.extract(rawAndroid, runner, episode.url)
            val androidWebpage = androidExtracted.webpageCandidates.firstOrNull { isApprovedWebpageUrl(it.url) }
            if (androidWebpage != null) {
                return VideoResolveOutcome.Webpage(
                    buildWebpageResponse(
                        sourceId = sourceId,
                        pageUrl = androidWebpage.url,
                        title = androidWebpage.title.ifBlank { episode.title.ifBlank { "来源播放页" } },
                        episodeId = episodeId,
                        requestId = requestId,
                    ),
                )
            }
        }

        if (extracted.authRequired) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.Forbidden,
                ApiError(
                    "source_auth_required",
                    extracted.authMessage ?: "来源需要登录或授权，请先完成书源登录",
                    retryable = false,
                    requestId = requestId,
                ),
            )
        }

        if (sawPrivateHeaderCandidate) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.UnprocessableEntity,
                ApiError("unsupported_format", "该剧集需要专用来源请求头，首版直连暂不支持，请换源或使用来源页", retryable = false, requestId = requestId),
            )
        }

        if (lastProbeFailure != null) return lastProbeFailure

        return VideoResolveOutcome.Failure(
            HttpStatusCode.UnprocessableEntity,
            ApiError("no_playable_media", "当前剧集未解析到可播放的视频或播放页，请尝试换源", retryable = false, requestId = requestId),
        )
    }

    private suspend fun runRule(
        sourceId: String,
        sourceJson: String,
        bookUrl: String,
        episode: Chapter,
        simulateAndroid: Boolean,
    ): RuleRunner.RawVideoRuleResult = withTimeout(ruleTimeoutMs) {
        withContext(Dispatchers.IO) {
            val book = database.bookContext(sourceId, bookUrl)
            try {
                runner.resolveVideoRaw(
                    sourceJson = sourceJson,
                    chapterUrl = episode.url,
                    chapterIndex = episode.index,
                    chapterTitle = episode.title,
                    book = book,
                    simulateAndroidDevice = simulateAndroid,
                )
            } finally {
                database.persistBookVariables(book)
            }
        }
    }

    private fun buildWebpageResponse(
        sourceId: String,
        pageUrl: String,
        title: String,
        episodeId: String,
        requestId: String,
    ): VideoWebpageResponse = VideoWebpageResponse(
        kind = "webpage",
        scope = VideoEpisodeIdentity.classifyWebpageScope(pageUrl, episodeId),
        title = title,
        pageUrl = pageUrl,
        requestId = requestId,
        embedAllowed = mediaProxy?.isWebpageEmbedAllowed(sourceId, pageUrl) == true,
    )

    private fun isApprovedWebpageUrl(url: String): Boolean {
        if (!VideoEpisodeIdentity.isSafeHttpUrl(url)) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (allowLoopbackWebpageForTest && uri.host in setOf("127.0.0.1", "localhost", "::1")) {
            return true
        }
        return runCatching { NetworkSecurity.resolveAndValidateSafeHttpTarget(uri, "网页") }.isSuccess
    }

    private fun mapException(t: Throwable, requestId: String): VideoResolveOutcome.Failure {
        if (t is TimeoutCancellationException || t is HttpTimeoutException || t is SocketTimeoutException) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.GatewayTimeout,
                ApiError("source_timeout", "书源解析超时，请稍后重试", retryable = true, requestId = requestId),
            )
        }
        val msg = t.message.orEmpty()
        if (msg.contains("HTTP 401") || msg.contains("HTTP 403")) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.Forbidden,
                ApiError("source_auth_required", "来源要求登录或授权后访问", retryable = false, requestId = requestId),
            )
        }
        if (msg.contains("timed out", ignoreCase = true) || msg.contains("timeout", ignoreCase = true)) {
            return VideoResolveOutcome.Failure(
                HttpStatusCode.GatewayTimeout,
                ApiError("source_timeout", "来源请求超时，请稍后重试", retryable = true, requestId = requestId),
            )
        }
        return VideoResolveOutcome.Failure(
            HttpStatusCode.BadGateway,
            ApiError("source_failed", "书源解析失败，请稍后重试或换源", retryable = true, requestId = requestId),
        )
    }

    private fun computeCacheExpiry(nowMs: Long, mediaExpiresAtMs: Long?): Long? {
        val cap = nowMs + MAX_CACHE_TTL_MS
        if (mediaExpiresAtMs == null) return cap
        val early = mediaExpiresAtMs - EXPIRY_SAFETY_MARGIN_MS
        if (early <= nowMs) return null
        return minOf(cap, early)
    }

    private fun pruneExpiredCache(nowMs: Long) {
        if (cache.size <= MAX_CACHE_ENTRIES) return
        cache.entries.removeIf { it.value.expiresAtMs <= nowMs }
        if (cache.size > MAX_CACHE_ENTRIES) {
            val drop = cache.entries.sortedBy { it.value.expiresAtMs }.take(cache.size - MAX_CACHE_ENTRIES)
            drop.forEach { cache.remove(it.key, it.value) }
        }
    }

    private fun acquireRateSlot(sessionId: String, nowMs: Long, forceRefresh: Boolean): Boolean {
        val window = sessionWindow.computeIfAbsent(sessionId) { ArrayDeque() }
        synchronized(window) {
            val cutoff = nowMs - RATE_WINDOW_MS
            while (window.isNotEmpty() && window.first() < cutoff) {
                window.removeFirst()
            }
            val limit = if (forceRefresh) MAX_FORCE_REFRESH_PER_WINDOW else MAX_RESOLVES_PER_WINDOW
            if (window.size >= limit) return false
            window.addLast(nowMs)
            return true
        }
    }

    private fun withFreshRequestId(outcome: VideoResolveOutcome, requestId: String): VideoResolveOutcome = when (outcome) {
        is VideoResolveOutcome.Media -> VideoResolveOutcome.Media(outcome.response.copy(requestId = requestId))
        is VideoResolveOutcome.Webpage -> VideoResolveOutcome.Webpage(outcome.response.copy(requestId = requestId))
        is VideoResolveOutcome.Failure -> VideoResolveOutcome.Failure(
            outcome.status,
            outcome.error.copy(requestId = requestId),
            outcome.retryAfterSeconds,
        )
    }

    companion object {
        const val MAX_CACHE_TTL_MS = 60_000L
        const val EXPIRY_SAFETY_MARGIN_MS = 15_000L
        private const val MAX_CACHE_ENTRIES = 512
        private const val DEFAULT_RULE_TIMEOUT_MS = 12_000L
        private const val RATE_WINDOW_MS = 10_000L
        private const val MAX_RESOLVES_PER_WINDOW = 30
        private const val MAX_FORCE_REFRESH_PER_WINDOW = 10
        private const val RATE_LIMIT_RETRY_SECONDS = 3
    }
}
