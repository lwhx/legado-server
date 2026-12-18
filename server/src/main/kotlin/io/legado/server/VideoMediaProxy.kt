package io.legado.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * HLS 清单含加密或 DRM 保护时抛出，由转发服务明确返回 `422 unsupported_format` 并停止播放。
 */
internal class UnsupportedHlsEncryptionException(message: String) : IllegalStateException(message)

/**
 * RFC 8216 标准 HLS 清单解析与地址重写器（第 2 阶段 §07）：
 *
 * - 按行与属性列表解析（严禁简单全局正则替换）；
 * - 完整覆盖主清单（`#EXT-X-STREAM-INF`）、变体清单、相对地址、`#EXT-X-MEDIA`（音轨/字幕）、
 *   `#EXT-X-MAP`（初始化段）、`#EXT-X-I-FRAME-STREAM-INF` 与 `#EXT-X-BYTERANGE`；
 * - 保留完整查询参数，并基于当前清单重定向后的**最终 URL**解析相对路径；
 * - 遇到非 `METHOD=NONE` 的 `#EXT-X-KEY` / `#EXT-X-SESSION-KEY`（AES/SAMPLE-AES/DRM）立即停止并报错。
 */
internal object HlsPlaylistRewriter {
    private val URI_ATTR_TAGS = setOf(
        "#EXT-X-MEDIA",
        "#EXT-X-MAP",
        "#EXT-X-I-FRAME-STREAM-INF",
    )

    enum class ChildKind {
        PLAYLIST,
        SEGMENT,
    }

    fun rewrite(
        playlistText: String,
        finalPlaylistUri: URI,
        mintChildUrl: (resolvedTarget: URI, kind: ChildKind) -> String,
    ): String {
        val rawLines = playlistText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<String>(rawLines.size)
        var nextUriIsVariantPlaylist = false

        for (rawLine in rawLines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                out += rawLine
                continue
            }

            if (trimmed.startsWith("#")) {
                val colonIdx = trimmed.indexOf(':')
                val tag = (if (colonIdx >= 0) trimmed.substring(0, colonIdx) else trimmed).uppercase()
                val attrsRaw = if (colonIdx >= 0) trimmed.substring(colonIdx + 1) else ""

                if (tag == "#EXT-X-KEY" || tag == "#EXT-X-SESSION-KEY") {
                    val attrs = parseAttributes(attrsRaw)
                    val method = attrs["METHOD"]?.trim()?.uppercase() ?: "NONE"
                    if (method != "NONE") {
                        throw UnsupportedHlsEncryptionException("该 HLS 视频流受加密或 DRM 保护（METHOD=$method），暂不支持转发播放")
                    }
                    out += rawLine
                    continue
                }

                if (tag == "#EXT-X-STREAM-INF") {
                    nextUriIsVariantPlaylist = true
                    out += rawLine
                    continue
                }

                if (tag in URI_ATTR_TAGS && colonIdx >= 0) {
                    val childKind = if (tag == "#EXT-X-MAP") ChildKind.SEGMENT else ChildKind.PLAYLIST
                    val rewritten = rewriteUriAttribute(trimmed, colonIdx, finalPlaylistUri) { resolved ->
                        mintChildUrl(resolved, childKind)
                    }
                    out += rewritten
                    continue
                }

                // 保留 #EXT-X-BYTERANGE、#EXTINF 等其他标准标签原样不变
                out += rawLine
                continue
            }

            // 非注释行即为媒体/子清单 URI
            val resolved = resolveUriStrict(finalPlaylistUri, trimmed)
            val kind = if (nextUriIsVariantPlaylist || looksLikePlaylistPath(resolved)) {
                ChildKind.PLAYLIST
            } else {
                ChildKind.SEGMENT
            }
            nextUriIsVariantPlaylist = false
            out += mintChildUrl(resolved, kind)
        }

        return out.joinToString("\n")
    }

    private fun looksLikePlaylistPath(uri: URI): Boolean {
        val path = uri.path.orEmpty().lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".m3u")
    }

    private fun resolveUriStrict(base: URI, rawRef: String): URI {
        val resolved = runCatching { base.resolve(rawRef.trim()) }.getOrNull()
            ?: throw IllegalArgumentException("HLS 清单包含无效资源地址")
        val scheme = resolved.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || resolved.host.isNullOrBlank()) {
            throw IllegalArgumentException("HLS 清单包含不允许的协议地址")
        }
        return resolved
    }

    /**
     * 解析 HLS 属性列表（支持引号内逗号与转义），返回大写键名到原始值（去掉外层引号）。
     */
    internal fun parseAttributes(attrsRaw: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var i = 0
        val n = attrsRaw.length
        while (i < n) {
            while (i < n && (attrsRaw[i] == ',' || attrsRaw[i] == ' ' || attrsRaw[i] == '\t')) i++
            if (i >= n) break
            val keyStart = i
            while (i < n && attrsRaw[i] != '=' && attrsRaw[i] != ',') i++
            val key = attrsRaw.substring(keyStart, i).trim().uppercase()
            if (i >= n || attrsRaw[i] != '=') {
                while (i < n && attrsRaw[i] != ',') i++
                continue
            }
            i++ // skip '='
            val value = if (i < n && attrsRaw[i] == '"') {
                i++ // skip opening quote
                val sb = StringBuilder()
                while (i < n && attrsRaw[i] != '"') {
                    sb.append(attrsRaw[i])
                    i++
                }
                if (i < n && attrsRaw[i] == '"') i++
                sb.toString()
            } else {
                val valStart = i
                while (i < n && attrsRaw[i] != ',') i++
                attrsRaw.substring(valStart, i).trim()
            }
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    /**
     * 仅精确替换属性列表中的 `URI="..."` 值，保留其余属性、顺序与 `#EXT-X-BYTERANGE` 等上下文。
     */
    private fun rewriteUriAttribute(
        line: String,
        colonIdx: Int,
        baseUri: URI,
        rewriter: (URI) -> String,
    ): String {
        val prefix = line.substring(0, colonIdx + 1)
        val rest = line.substring(colonIdx + 1)
        val sb = StringBuilder(prefix)
        var i = 0
        val n = rest.length
        while (i < n) {
            val tokenStart = i
            while (i < n && (rest[i] == ' ' || rest[i] == '\t' || rest[i] == ',')) i++
            sb.append(rest, tokenStart, i)
            if (i >= n) break
            val keyStart = i
            while (i < n && rest[i] != '=' && rest[i] != ',') i++
            val key = rest.substring(keyStart, i)
            if (i >= n || rest[i] != '=') {
                sb.append(key)
                continue
            }
            i++ // '='
            if (i < n && rest[i] == '"') {
                val valStart = i + 1
                var endQuote = valStart
                while (endQuote < n && rest[endQuote] != '"') endQuote++
                val rawVal = rest.substring(valStart, endQuote)
                if (key.trim().equals("URI", ignoreCase = true) && rawVal.isNotBlank()) {
                    val resolved = resolveUriStrict(baseUri, rawVal)
                    val rewritten = rewriter(resolved)
                    sb.append(key).append("=\"").append(rewritten).append('"')
                } else {
                    sb.append(key).append("=\"").append(rawVal).append('"')
                }
                i = if (endQuote < n) endQuote + 1 else n
            } else {
                val valStart = i
                while (i < n && rest[i] != ',') i++
                sb.append(key).append('=').append(rest.substring(valStart, i))
            }
        }
        return sb.toString()
    }
}

/**
 * 第 2 阶段受控视频媒体转发服务（§07）：
 *
 * - **默认关闭**：仅在全局转发开启且对应书源显式配置域名/端口/协议白名单时才签发 `handle`；
 * - **禁止开放代理**：`GET/HEAD /api/video/media/{handle}` 只能访问服务端签发的短期句柄，绝不接受客户端传入 URL；
 * - **会话与域强绑定**：句柄绑定 `sessionId`、来源、作品与单集；退出登录或改源立即撤销；
 * - **出站与重定向安全**：首次及每一跳重定向均重检协议、端口、白名单域名与 DNS 解析 IP（阻断本机/私网/链路本地/IPv6 ULA/云元数据）；
 * - **请求头隔离**：仅注入书源获准的 `User-Agent`/`Referer`/限定域上游 Cookie，绝不透传本站 Cookie/Authorization，绝不回传上游 Set-Cookie；
 * - **零落盘、零转码、并发可控**：MP4 流式透传 `HEAD`/`Range`（`200`/`206`/`416`），客户端断开立即中止上游下载；
 * - **脱敏诊断**：仅统计字节数、首帧耗时、活动流数、缓存命中与失败类别，绝不记录正文、密钥或完整 URL。
 */
class VideoMediaProxyService internal constructor(
    private val database: Database,
    private val defaultProxyEnabled: Boolean = false,
    private val envOverrideEnabled: Boolean? = null,
    private val envAndroidCompatSourceIds: Set<String> = emptySet(),
    private val envVerifiedVideoChannels: Set<String> = emptySet(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val timeoutMs: Long = 10_000L,
    /** 仅测试进程内连接本地模拟媒体服务时允许放行回环；生产环境固定为 false。 */
    private val allowLoopbackForTest: Boolean = false,
) {
    enum class ResourceKind {
        MP4,
        HLS_PLAYLIST,
        HLS_SEGMENT,
    }

    internal data class ProxyHandle(
        val token: String,
        val sessionId: String,
        val sourceId: String,
        val bookUrl: String,
        val episodeId: String,
        val kind: ResourceKind,
        val targetUrl: String,
        val upstreamHeaders: Map<String, String>,
        val policy: VideoProxySourcePolicy,
        val expiresAtMs: Long,
    )

    private val random = SecureRandom()
    private val handles = ConcurrentHashMap<String, ProxyHandle>()
    private val sessionMainStreams = ConcurrentHashMap<String, AtomicInteger>()
    private val sessionHlsSemaphores = ConcurrentHashMap<String, Pair<Int, Semaphore>>()

    // 脱敏诊断计数器（不记录任何 URL、密钥或正文）
    private val activeStreams = AtomicInteger(0)
    private val totalRequests = AtomicLong(0)
    private val forwardedBytes = AtomicLong(0)
    private val cacheHits = AtomicLong(0)
    private val cacheMisses = AtomicLong(0)
    private val firstByteSumMs = AtomicLong(0)
    private val firstByteCount = AtomicLong(0)
    private val failuresByCategory = ConcurrentHashMap<String, AtomicLong>()

    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun currentSettings(): VideoProxySettings =
        database.getVideoProxySettings(
            defaultEnabled = defaultProxyEnabled,
            envOverride = envOverrideEnabled,
            envAndroidCompatSourceIds = envAndroidCompatSourceIds,
            envVerifiedVideoChannels = envVerifiedVideoChannels,
        )

    fun updateSettings(settings: VideoProxySettings): VideoProxySettings {
        val saved = database.saveVideoProxySettings(
            settings = settings,
            envOverride = envOverrideEnabled,
            envAndroidCompatSourceIds = envAndroidCompatSourceIds,
            envVerifiedVideoChannels = envVerifiedVideoChannels,
        )
        invalidateAll()
        return saved
    }

    fun isEnabled(): Boolean = currentSettings().effectiveEnabled

    fun effectiveAndroidCompatSourceIds(): Set<String> {
        val s = currentSettings()
        return buildSet {
            addAll(s.envAndroidCompatSourceIds)
            addAll(s.androidCompatSourceIds)
        }
    }

    fun effectiveVerifiedVideoChannels(): Set<String> {
        val s = currentSettings()
        return buildSet {
            addAll(s.envVerifiedVideoChannels)
            addAll(s.verifiedVideoChannels)
        }
    }

    /**
     * §04.1：仅对后台显式启用且命中域名白名单的来源放行隔离 iframe 预览（默认关闭）。
     * 生产环境仅允许 https 网页地址且通过出站安全校验，杜绝混合内容、通配符与内网穿透。
     */
    fun isWebpageEmbedAllowed(sourceId: String, pageUrl: String): Boolean {
        val policy = currentSettings().embedPolicies.firstOrNull {
            it.sourceId == sourceId && it.enabled && it.allowedDomains.isNotEmpty()
        } ?: return false
        val uri = runCatching { URI(pageUrl.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val schemeAllowed = scheme == "https" || (allowLoopbackForTest && scheme == "http" && host in setOf("127.0.0.1", "localhost", "::1"))
        if (!schemeAllowed) return false
        if (!isHostAllowed(host, policy.allowedDomains)) return false
        return runCatching { validateSafeOutboundIp(uri) }.isSuccess
    }

    fun policyForSource(sourceId: String): VideoProxySourcePolicy? {
        val settings = currentSettings()
        if (!settings.effectiveEnabled) return null
        return settings.sourcePolicies.firstOrNull { it.sourceId == sourceId && it.enabled && it.allowedDomains.isNotEmpty() }
    }

    fun recordResolverCacheHit() {
        cacheHits.incrementAndGet()
    }

    fun recordResolverCacheMiss() {
        cacheMisses.incrementAndGet()
    }

    fun recordFailureCategory(category: String) {
        if (category.isBlank()) return
        failuresByCategory.computeIfAbsent(category) { AtomicLong(0) }.incrementAndGet()
    }

    fun diagnostics(): VideoDiagnosticsResponse {
        val count = firstByteCount.get()
        val avgFirstByte = if (count > 0L) firstByteSumMs.get() / count else 0L
        return VideoDiagnosticsResponse(
            proxyEnabled = isEnabled(),
            activeStreams = activeStreams.get().coerceAtLeast(0),
            activeHandles = handles.size,
            totalRequests = totalRequests.get(),
            forwardedBytes = forwardedBytes.get(),
            cacheHits = cacheHits.get(),
            cacheMisses = cacheMisses.get(),
            averageFirstByteMs = avgFirstByte,
            failuresByCategory = failuresByCategory.entries.associate { it.key to it.value.get() },
        )
    }

    fun invalidateSession(sessionId: String) {
        handles.entries.removeIf { it.value.sessionId == sessionId }
        sessionMainStreams.remove(sessionId)
        sessionHlsSemaphores.remove(sessionId)
    }

    fun invalidateSource(sourceId: String) {
        handles.entries.removeIf { it.value.sourceId == sourceId }
    }

    fun invalidateAll() {
        handles.clear()
        sessionMainStreams.clear()
        sessionHlsSemaphores.clear()
    }

    /**
     * 校验 URL 是否满足来源白名单策略与出站安全要求（协议、端口、域名、非内网 IP）。
     */
    fun validateAgainstPolicy(uri: URI, policy: VideoProxySourcePolicy) {
        val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("缺少协议")
        if (scheme !in policy.allowedSchemes.map { it.lowercase() }) {
            throw IllegalArgumentException("目标协议不在来源许可范围")
        }
        val host = uri.host?.lowercase() ?: throw IllegalArgumentException("缺少主机名")
        val port = effectivePort(uri, scheme)
        if (port !in policy.allowedPorts) {
            throw IllegalArgumentException("目标端口不在来源许可范围")
        }
        if (!isHostAllowed(host, policy.allowedDomains)) {
            throw IllegalArgumentException("目标域名不在来源许可白名单")
        }
        validateSafeOutboundIp(uri)
    }

    /**
     * 仅在全局转发开启且目标满足来源策略时签发短期会话绑定句柄。
     */
    fun mintHandle(
        sessionId: String,
        sourceId: String,
        bookUrl: String,
        episodeId: String,
        kind: ResourceKind,
        targetUrl: String,
        candidateHeaders: Map<String, String>,
        sourceBaseUrl: String,
        sourceCookieHeader: String?,
        mediaExpiresAtMs: Long?,
    ): String? {
        val policy = policyForSource(sourceId) ?: return null
        val uri = runCatching { URI(targetUrl) }.getOrNull() ?: return null
        runCatching { validateAgainstPolicy(uri, policy) }.getOrElse {
            recordFailureCategory("proxy_policy_denied")
            return null
        }

        val sanitizedHeaders = buildSanitizedUpstreamHeaders(
            candidateHeaders = candidateHeaders,
            policy = policy,
            sourceBaseUrl = sourceBaseUrl,
            targetUri = uri,
            sourceCookieHeader = sourceCookieHeader,
        )
        val now = clock()
        val ttlCap = now + HANDLE_TTL_MS
        val expiresAt = if (mediaExpiresAtMs != null && mediaExpiresAtMs > now) {
            minOf(ttlCap, mediaExpiresAtMs)
        } else {
            ttlCap
        }

        val token = generateToken()
        handles[token] = ProxyHandle(
            token = token,
            sessionId = sessionId,
            sourceId = sourceId,
            bookUrl = bookUrl,
            episodeId = episodeId,
            kind = kind,
            targetUrl = targetUrl,
            upstreamHeaders = sanitizedHeaders,
            policy = policy,
            expiresAtMs = expiresAt,
        )
        pruneExpiredHandles(now)
        return token
    }

    /**
     * 使用来源获准的受控请求头探测媒体类型（用于直连被防盗链拦截、但来源已启用受控转发的剧集）。
     */
    internal fun probeWithPolicy(
        sourceId: String,
        url: String,
        formatHint: String?,
        candidateHeaders: Map<String, String>,
        sourceBaseUrl: String,
        sourceCookieHeader: String?,
    ): VideoProbeResult? {
        val policy = policyForSource(sourceId) ?: return null
        var currentUri = runCatching { URI(url) }.getOrNull()
            ?: return VideoProbeResult.Unsupported("媒体地址格式无效")
        try {
            for (hop in 0..MAX_REDIRECTS) {
                validateAgainstPolicy(currentUri, policy)
                val headers = buildSanitizedUpstreamHeaders(
                    candidateHeaders = candidateHeaders,
                    policy = policy,
                    sourceBaseUrl = sourceBaseUrl,
                    targetUri = currentUri,
                    sourceCookieHeader = sourceCookieHeader,
                )
                val reqBuilder = HttpRequest.newBuilder(currentUri)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Range", "bytes=0-2047")
                    .GET()
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                val resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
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
                    return VideoProbeResult.AuthRequired("来源拒绝访问（上游 HTTP $status），请检查书源授权或请求头配置")
                }
                if (status == 408 || status == 504) {
                    runCatching { resp.body().close() }
                    return VideoProbeResult.Timeout("来源媒体响应超时")
                }
                val contentType = resp.headers().firstValue("content-type").orElse("").lowercase()
                val sample = resp.body().use { readBounded(it, 2048) }
                if (status !in 200..299 && status != 206) {
                    return VideoProbeResult.UpstreamError(status, "来源返回异常状态（上游 HTTP $status）")
                }
                if (sample.isEmpty()) return VideoProbeResult.Unsupported("来源返回空媒体内容")
                val textPrefix = String(sample, 0, minOf(sample.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                val lower = textPrefix.lowercase()
                if (contentType.contains("text/html") || lower.startsWith("<!doctype html") || lower.startsWith("<html")) {
                    val isLogin = lower.contains("type=\"password\"") ||
                        lower.contains("type='password'") ||
                        VideoEpisodeIdentity.isLoginPromptText(textPrefix)
                    return VideoProbeResult.HtmlPage(currentUri.toString(), isLogin)
                }
                if (textPrefix.startsWith("#EXTM3U") ||
                    contentType.contains("application/vnd.apple.mpegurl") ||
                    contentType.contains("application/x-mpegurl")
                ) {
                    if (!textPrefix.startsWith("#EXTM3U")) return VideoProbeResult.Unsupported("HLS 清单内容无效")
                    return VideoProbeResult.Playable("hls", currentUri.toString())
                }
                val hasFtyp = sample.size >= 8 &&
                    sample[4] == 'f'.code.toByte() && sample[5] == 't'.code.toByte() &&
                    sample[6] == 'y'.code.toByte() && sample[7] == 'p'.code.toByte()
                if (hasFtyp || contentType.contains("video/mp4")) {
                    return VideoProbeResult.Playable("mp4", currentUri.toString())
                }
                if (formatHint == "mp4" || currentUri.path.orEmpty().lowercase().endsWith(".mp4")) {
                    return VideoProbeResult.Playable("mp4", currentUri.toString())
                }
                return VideoProbeResult.Unsupported("暂不支持该视频格式")
            }
            return VideoProbeResult.UpstreamError(null, "媒体地址重定向次数超过限制")
        } catch (e: HttpTimeoutException) {
            return VideoProbeResult.Timeout("来源媒体探测超时")
        } catch (e: SocketTimeoutException) {
            return VideoProbeResult.Timeout("来源媒体探测超时")
        } catch (e: IllegalArgumentException) {
            return VideoProbeResult.Unsupported(e.message ?: "目标地址不符合转发策略")
        } catch (_: Exception) {
            return VideoProbeResult.UpstreamError(null, "无法连接来源媒体服务")
        }
    }

    /**
     * 处理 `GET / HEAD /api/video/media/{handle}`。
     */
    suspend fun serve(call: ApplicationCall, sessionId: String, token: String, headOnly: Boolean) {
        totalRequests.incrementAndGet()
        call.response.headers.append(HttpHeaders.CacheControl, "private, no-store, no-cache, must-revalidate")
        call.response.headers.append(HttpHeaders.Pragma, "no-cache")

        val settings = currentSettings()
        if (!settings.effectiveEnabled) {
            recordFailureCategory("proxy_disabled")
            call.respond(HttpStatusCode.ServiceUnavailable, ApiError("video_proxy_disabled", "视频受控转发当前未启用", retryable = false))
            return
        }

        val handle = handles[token]
        val now = clock()
        if (handle == null) {
            recordFailureCategory("handle_not_found")
            call.respond(HttpStatusCode.Gone, ApiError("media_expired", "临时播放地址已失效，请重新加载该剧集", retryable = true))
            return
        }
        if (handle.sessionId != sessionId) {
            recordFailureCategory("session_mismatch")
            call.respond(HttpStatusCode.Forbidden, ApiError("source_auth_required", "无权访问其他会话的临时媒体地址", retryable = false))
            return
        }
        if (handle.expiresAtMs <= now) {
            handles.remove(token, handle)
            recordFailureCategory("handle_expired")
            call.respond(HttpStatusCode.Gone, ApiError("media_expired", "播放地址已过期，正在刷新剧集地址", retryable = true))
            return
        }

        // 校验 Range 头格式（仅允许单段 bytes Range，防止非法/多段 Range 滥用）
        val rawRange = call.request.headers[HttpHeaders.Range]?.trim()
        val safeRange = if (!rawRange.isNullOrEmpty()) {
            if (!SINGLE_BYTE_RANGE_RE.matches(rawRange)) {
                recordFailureCategory("invalid_range")
                call.respond(HttpStatusCode.RequestedRangeNotSatisfiable, ApiError("invalid_range", "仅支持单段字节范围定位", retryable = false))
                return
            }
            rawRange
        } else null

        // 并发限流：MP4 主流按会话限制活动链路数；HLS 分片允许有限并发
        val permit = acquireStreamPermit(sessionId, handle.kind, settings)
        if (permit == null) {
            recordFailureCategory("concurrency_limited")
            call.response.header(HttpHeaders.RetryAfter, "2")
            call.respond(HttpStatusCode.TooManyRequests, ApiError("video_busy", "当前播放连接数达到上限，请稍后重试", retryable = true))
            return
        }

        activeStreams.incrementAndGet()
        val released = AtomicBoolean(false)
        val releaseAll = {
            if (released.compareAndSet(false, true)) {
                activeStreams.decrementAndGet()
                permit.release()
            }
        }
        var ownershipTransferred = false
        try {
            when (handle.kind) {
                ResourceKind.HLS_PLAYLIST -> serveHlsPlaylist(call, handle, headOnly)
                ResourceKind.MP4, ResourceKind.HLS_SEGMENT -> {
                    ownershipTransferred = serveBinaryStream(call, handle, safeRange, headOnly, releaseAll)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsupportedHlsEncryptionException) {
            recordFailureCategory("hls_encrypted")
            call.respond(HttpStatusCode.UnprocessableEntity, ApiError("unsupported_format", e.message ?: "该视频流包含加密保护，暂不支持播放", retryable = false))
        } catch (e: IllegalArgumentException) {
            recordFailureCategory("policy_violation")
            call.respond(HttpStatusCode.Forbidden, ApiError("proxy_blocked", e.message ?: "上游目标不符合转发白名单", retryable = false))
        } catch (e: HttpTimeoutException) {
            recordFailureCategory("upstream_timeout")
            call.respond(HttpStatusCode.GatewayTimeout, ApiError("source_timeout", "上游媒体响应超时", retryable = true))
        } catch (e: SocketTimeoutException) {
            recordFailureCategory("upstream_timeout")
            call.respond(HttpStatusCode.GatewayTimeout, ApiError("source_timeout", "上游媒体响应超时", retryable = true))
        } catch (_: Throwable) {
            recordFailureCategory("upstream_failed")
            call.respond(HttpStatusCode.BadGateway, ApiError("source_failed", "媒体流转发中断，请重试", retryable = true))
        } finally {
            if (!ownershipTransferred) {
                releaseAll()
            }
        }
    }

    private suspend fun serveHlsPlaylist(call: ApplicationCall, handle: ProxyHandle, headOnly: Boolean) {
        val startedAt = clock()
        val fetched = withContext(Dispatchers.IO) {
            openUpstream(handle, rangeHeader = null, headOnly = false)
        }
        val (resp, finalUri) = fetched
        val status = resp.statusCode()
        firstByteSumMs.addAndGet((clock() - startedAt).coerceAtLeast(0L))
        firstByteCount.incrementAndGet()

        if (status == 401 || status == 403 || status == 410) {
            runCatching { resp.body().close() }
            recordFailureCategory("upstream_auth_or_expired")
            val code = if (status == 410) HttpStatusCode.Gone else HttpStatusCode.Forbidden
            val errCode = if (status == 410) "media_expired" else "source_auth_required"
            call.respond(code, ApiError(errCode, "上游媒体地址已失效或拒绝访问（HTTP $status）", retryable = status == 410))
            return
        }
        if (status !in 200..299) {
            runCatching { resp.body().close() }
            recordFailureCategory("upstream_http_$status")
            call.respond(HttpStatusCode.BadGateway, ApiError("source_failed", "上游清单响应异常（HTTP $status）", retryable = true))
            return
        }

        val bytes = withContext(Dispatchers.IO) {
            resp.body().use { readBounded(it, MAX_PLAYLIST_BYTES + 1) }
        }
        if (bytes.size > MAX_PLAYLIST_BYTES) {
            recordFailureCategory("playlist_too_large")
            call.respond(HttpStatusCode.BadGateway, ApiError("unsupported_format", "HLS 清单体积超出安全上限", retryable = false))
            return
        }
        val text = String(bytes, Charsets.UTF_8)
        if (!text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) {
            recordFailureCategory("invalid_playlist")
            call.respond(HttpStatusCode.UnprocessableEntity, ApiError("unsupported_format", "上游返回的不是有效的 HLS 清单", retryable = false))
            return
        }

        val rewritten = HlsPlaylistRewriter.rewrite(text, finalUri) { resolvedUri, childKind ->
            validateAgainstPolicy(resolvedUri, handle.policy)
            val childResKind = if (childKind == HlsPlaylistRewriter.ChildKind.PLAYLIST) {
                ResourceKind.HLS_PLAYLIST
            } else {
                ResourceKind.HLS_SEGMENT
            }
            val childToken = mintChildHandle(handle, resolvedUri, childResKind)
            "/api/video/media/$childToken"
        }
        val outBytes = rewritten.toByteArray(Charsets.UTF_8)
        forwardedBytes.addAndGet(outBytes.size.toLong())
        val contentType = ContentType.parse("application/vnd.apple.mpegurl; charset=utf-8")
        if (headOnly) {
            call.respond(
                object : OutgoingContent.NoContent() {
                    override val contentType: ContentType = contentType
                    override val contentLength: Long = outBytes.size.toLong()
                    override val status: HttpStatusCode = HttpStatusCode.OK
                },
            )
        } else {
            call.respondBytes(outBytes, contentType, HttpStatusCode.OK)
        }
    }

    private suspend fun serveBinaryStream(
        call: ApplicationCall,
        handle: ProxyHandle,
        safeRange: String?,
        headOnly: Boolean,
        releaseAll: () -> Unit,
    ): Boolean {
        val startedAt = clock()
        val (resp, _) = withContext(Dispatchers.IO) {
            openUpstream(handle, rangeHeader = safeRange, headOnly = headOnly)
        }
        val status = resp.statusCode()
        firstByteSumMs.addAndGet((clock() - startedAt).coerceAtLeast(0L))
        firstByteCount.incrementAndGet()

        if (status == 401 || status == 403 || status == 410) {
            runCatching { resp.body().close() }
            recordFailureCategory("upstream_auth_or_expired")
            val outStatus = if (status == 410) HttpStatusCode.Gone else HttpStatusCode.Forbidden
            val errCode = if (status == 410) "media_expired" else "source_auth_required"
            call.respond(outStatus, ApiError(errCode, "上游媒体地址已失效或拒绝访问（HTTP $status）", retryable = status == 410))
            return false
        }
        if (status == 416) {
            val cr = resp.headers().firstValue("content-range").orElse(null)
            runCatching { resp.body().close() }
            if (!cr.isNullOrBlank()) call.response.header(HttpHeaders.ContentRange, cr)
            call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
            return false
        }
        if (status != 200 && status != 206) {
            runCatching { resp.body().close() }
            recordFailureCategory("upstream_http_$status")
            call.respond(HttpStatusCode.BadGateway, ApiError("source_failed", "上游媒体响应异常（HTTP $status）", retryable = true))
            return false
        }

        val contentLength = resp.headers().firstValueAsLong("content-length").let { if (it.isPresent) it.asLong else null }
        if (contentLength != null && contentLength > MAX_STREAM_BYTES) {
            runCatching { resp.body().close() }
            recordFailureCategory("stream_too_large")
            call.respond(HttpStatusCode.BadGateway, ApiError("unsupported_format", "上游媒体体积超出安全上限", retryable = false))
            return false
        }

        val rawCt = resp.headers().firstValue("content-type").orElse(null)
        val contentType = rawCt?.let { runCatching { ContentType.parse(it) }.getOrNull() }
            ?: if (handle.kind == ResourceKind.MP4) ContentType.Video.MP4 else ContentType.Application.OctetStream

        val acceptRanges = resp.headers().firstValue("accept-ranges").orElse(null)
        call.response.header(
            HttpHeaders.AcceptRanges,
            when {
                !acceptRanges.isNullOrBlank() -> acceptRanges
                status == 206 -> "bytes"
                else -> "none"
            },
        )
        resp.headers().firstValue("content-range").orElse(null)?.let { cr ->
            call.response.header(HttpHeaders.ContentRange, cr)
        }

        val ktorStatus = if (status == 206) HttpStatusCode.PartialContent else HttpStatusCode.OK
        if (headOnly) {
            runCatching { resp.body().close() }
            call.respond(
                object : OutgoingContent.NoContent() {
                    override val contentType: ContentType = contentType
                    override val contentLength: Long? = contentLength?.takeIf { it >= 0L }
                    override val status: HttpStatusCode = ktorStatus
                },
            )
            return false
        }

        val upstreamStream = resp.body()
        try {
            call.respondBytesWriter(
                contentType = contentType,
                status = ktorStatus,
                contentLength = contentLength?.takeIf { it >= 0L },
            ) {
                try {
                    val buf = ByteArray(STREAM_BUFFER_BYTES)
                    var copied = 0L
                    upstreamStream.use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = withContext(Dispatchers.IO) { input.read(buf) }
                            if (read <= 0) break
                            copied += read
                            if (copied > MAX_STREAM_BYTES) {
                                throw IllegalStateException("媒体流超出最大传输字节限制")
                            }
                            writeFully(buf, 0, read)
                            forwardedBytes.addAndGet(read.toLong())
                        }
                    }
                    flush()
                } finally {
                    runCatching { upstreamStream.close() }
                    releaseAll()
                }
            }
            return true
        } catch (t: Throwable) {
            runCatching { upstreamStream.close() }
            releaseAll()
            throw t
        }
    }

    private fun openUpstream(
        handle: ProxyHandle,
        rangeHeader: String?,
        headOnly: Boolean,
    ): Pair<HttpResponse<java.io.InputStream>, URI> {
        var currentUri = URI(handle.targetUrl)
        for (hop in 0..MAX_REDIRECTS) {
            validateAgainstPolicy(currentUri, handle.policy)
            val reqBuilder = HttpRequest.newBuilder(currentUri)
                .timeout(Duration.ofMillis(timeoutMs))
            handle.upstreamHeaders.forEach { (k, v) ->
                // 跨域重定向时绝不把源站 Cookie 带给无关域名
                if (k.equals("Cookie", ignoreCase = true) && !sameHost(currentUri, URI(handle.targetUrl))) {
                    return@forEach
                }
                reqBuilder.header(k, v)
            }
            if (!rangeHeader.isNullOrBlank()) {
                reqBuilder.header("Range", rangeHeader)
            }
            if (headOnly) {
                reqBuilder.method("HEAD", HttpRequest.BodyPublishers.noBody())
            } else {
                reqBuilder.GET()
            }
            val resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
            val status = resp.statusCode()
            if (status in 300..399) {
                runCatching { resp.body().close() }
                val location = resp.headers().firstValue("location").orElse(null)
                    ?: throw IllegalStateException("上游重定向缺少目标地址")
                currentUri = currentUri.resolve(location)
                continue
            }
            return resp to currentUri
        }
        throw IllegalStateException("上游媒体重定向次数超过限制")
    }

    private fun mintChildHandle(parent: ProxyHandle, targetUri: URI, kind: ResourceKind): String {
        val token = generateToken()
        handles[token] = parent.copy(
            token = token,
            kind = kind,
            targetUrl = targetUri.toString(),
        )
        pruneExpiredHandles(clock())
        return token
    }

    private fun buildSanitizedUpstreamHeaders(
        candidateHeaders: Map<String, String>,
        policy: VideoProxySourcePolicy,
        sourceBaseUrl: String,
        targetUri: URI,
        sourceCookieHeader: String?,
    ): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val candUa = candidateHeaders.entries.firstOrNull { it.key.equals("user-agent", ignoreCase = true) }?.value?.trim()
        val ua = policy.customUserAgent
            ?: candUa?.takeIf { it.isNotEmpty() }
            ?: HeaderMerger.DEFAULT_HEADERS["User-Agent"]
            ?: "LegadoServer/0.1"
        out["User-Agent"] = ua

        if (policy.allowReferer) {
            val candRef = candidateHeaders.entries.firstOrNull { it.key.equals("referer", ignoreCase = true) }?.value?.trim()
            val ref = policy.customReferer
                ?: candRef?.takeIf { VideoEpisodeIdentity.isSafeHttpUrl(it) }
                ?: sourceBaseUrl.takeIf { VideoEpisodeIdentity.isSafeHttpUrl(it) }
            if (!ref.isNullOrBlank()) {
                out["Referer"] = ref
            }
        }

        if (policy.allowUpstreamCookies && !sourceCookieHeader.isNullOrBlank()) {
            val sourceHost = runCatching { URI(sourceBaseUrl).host?.lowercase() }.getOrNull()
            val targetHost = targetUri.host?.lowercase()
            if (sourceHost != null && targetHost != null && (targetHost == sourceHost || targetHost.endsWith(".$sourceHost"))) {
                out["Cookie"] = sourceCookieHeader
            }
        }
        return out
    }

    private fun validateSafeOutboundIp(uri: URI) {
        val host = uri.host?.lowercase() ?: throw IllegalArgumentException("缺少主机名")
        if (allowLoopbackForTest && uri.scheme in setOf("http", "https") && host in setOf("127.0.0.1", "localhost", "::1")) {
            return
        }
        NetworkSecurity.resolveAndValidateSafeHttpTarget(uri, "视频转发")
        // 额外拦截 IPv6 ULA (fc00::/7)、多播、CGNAT (100.64.0.0/10) 与 IPv4-mapped 私有地址
        val addresses = InetAddress.getAllByName(host)
        for (addr in addresses) {
            if (isDisallowedIp(addr)) {
                throw IllegalArgumentException("拒绝访问内网、私有网段或云元数据地址")
            }
        }
    }

    private fun isDisallowedIp(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // 0.0.0.0/8, 100.64.0.0/10 (CGNAT), 169.254.0.0/16 (link-local/metadata), 198.18.0.0/15
            if (b0 == 0) return true
            if (b0 == 100 && b1 in 64..127) return true
            if (b0 == 169 && b1 == 254) return true
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
        } else if (addr is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            // fc00::/7 (Unique Local Address)
            if ((b0 and 0xFE) == 0xFC) return true
        }
        return false
    }

    private fun interface StreamPermit {
        fun release()
    }

    private fun acquireStreamPermit(
        sessionId: String,
        kind: ResourceKind,
        settings: VideoProxySettings,
    ): StreamPermit? {
        if (kind == ResourceKind.MP4) {
            val counter = sessionMainStreams.computeIfAbsent(sessionId) { AtomicInteger(0) }
            val limit = settings.maxActiveStreamsPerSession.coerceIn(1, 4)
            while (true) {
                val current = counter.get()
                if (current >= limit) return null
                if (counter.compareAndSet(current, current + 1)) {
                    return StreamPermit { counter.decrementAndGet() }
                }
            }
        }
        val limit = settings.maxHlsSegmentConcurrency.coerceIn(1, 8)
        val pair = sessionHlsSemaphores.compute(sessionId) { _, existing ->
            if (existing != null && existing.first == limit) existing else limit to Semaphore(limit)
        }!!
        if (!pair.second.tryAcquire()) return null
        return StreamPermit { pair.second.release() }
    }

    private fun isHostAllowed(host: String, allowedDomains: List<String>): Boolean =
        allowedDomains.any { pattern ->
            val clean = pattern.trim().lowercase()
            clean.isNotEmpty() && (host == clean || host.endsWith(".$clean"))
        }

    private fun effectivePort(uri: URI, scheme: String): Int =
        if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80

    private fun sameHost(a: URI, b: URI): Boolean =
        a.host.equals(b.host, ignoreCase = true) && effectivePort(a, a.scheme.lowercase()) == effectivePort(b, b.scheme.lowercase())

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun pruneExpiredHandles(nowMs: Long) {
        if (handles.size <= MAX_HANDLES) return
        handles.entries.removeIf { it.value.expiresAtMs <= nowMs }
        if (handles.size > MAX_HANDLES) {
            val drop = handles.entries.sortedBy { it.value.expiresAtMs }.take(handles.size - MAX_HANDLES)
            drop.forEach { handles.remove(it.key, it.value) }
        }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < maxBytes) {
            val read = input.read(buf, 0, minOf(buf.size, maxBytes - out.size()))
            if (read <= 0) break
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        private const val MAX_REDIRECTS = 3
        private const val HANDLE_TTL_MS = 10 * 60 * 1000L
        private const val MAX_HANDLES = 4096
        private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024 // 2 MiB
        private const val MAX_STREAM_BYTES = 2L * 1024 * 1024 * 1024 // 2 GiB safety guard
        private const val STREAM_BUFFER_BYTES = 32 * 1024
        private val SINGLE_BYTE_RANGE_RE = Regex("""^bytes=(\d+-\d*|-\d+)$""")
    }
}
