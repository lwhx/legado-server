package io.legado.server

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

/**
 * 本地书库高性能解析器：
 * - TXT：流式扫描建立**精确字节偏移量索引**（O(1) 内存、零正文写库），支持 UTF-8/BOM/GBK/GB18030/BIG5/UTF-16；
 *   超长单章（超过 [MAX_INDEXED_CHAPTER_BYTES]）自动沿自然换行/字符边界安全分段，读取时流式解码零截断。
 * - EPUB：防 Zip 炸弹限制（总容量与条目数上限），支持保留正文图片与带版本标记的可重建章节缓存。
 */
object LocalLibraryParser {

    const val MAX_EPUB_UNCOMPRESSED_BYTES: Long = 256L * 1024 * 1024
    const val MAX_EPUB_ENTRIES: Int = 5000
    const val MAX_EPUB_SINGLE_ENTRY_BYTES: Long = 32L * 1024 * 1024
    const val MAX_INDEXED_CHAPTER_BYTES: Long = 4L * 1024 * 1024
    const val EPUB_VERSION_FILE: String = ".version"
    const val EPUB_LAST_ACCESS_FILE: String = ".last_access"
    private const val ENCODING_SAMPLE_BYTES: Int = 65536
    private const val MAX_LINE_BUFFER_BYTES: Int = 256 * 1024
    private const val READ_CHUNK_BYTES: Int = 1024 * 1024
    private const val FALLBACK_SPLIT_CHARS: Int = 4000

    private class SafeEpubReadBudget {
        var totalReadBytes: Long = 0L
    }

    /** 默认中文小说章节标题识别正则，覆盖需求所有示例格式。 */
    val DEFAULT_CHAPTER_REGEX = Regex(
        """^(?:(?:第\s*[0-9零一二三四五六七八九十百千万两〇]+\s*[卷部篇集]\s*)?第\s*[0-9零一二三四五六七八九十百千万两〇]+\s*[章回节卷集幕计篇部]|卷\s*[0-9零一二三四五六七八九十百千万两〇]+|Chapter\s+[0-9]+|引子|序言|序章|序幕|楔子|尾声|后记|番外|终章|前言|大结局)(?:[\s:：、.\-—·].{0,50}|[^\r\n]{0,40})$""",
        RegexOption.IGNORE_CASE,
    )

    data class IndexedChapter(
        val index: Int,
        val title: String,
        val startOffset: Long,
        val endOffset: Long,
        val wordCount: Long,
        val epubHref: String? = null,
    )

    data class IndexResult(
        val title: String? = null,
        val author: String? = null,
        val intro: String? = null,
        val encoding: String = "UTF-8",
        val totalWordCount: Long = 0L,
        val coverBytes: ByteArray? = null,
        val coverContentType: String? = null,
        val chapters: List<IndexedChapter>,
    )

    data class DetectedEncoding(
        val charset: Charset,
        val name: String,
        val bomBytes: Int,
    )

    /** 计算文件 SHA-256 哈希（流式 64KB 缓冲，支持大文件）。 */
    fun computeSha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        Files.newInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 自动探测 TXT 文件编码（仅读取前 64KB 样本 + 1 字节 EOF 哨兵，零全文件内存占用）。
     *
     * 使用流式 [java.nio.charset.CharsetDecoder] 配合 `endOfInput = isEof`，
     * 当样本未到文件末尾时，末尾不完整的多字节前缀会停留在 `UNDERFLOW` 而不报畸形错误，
     * 彻底杜绝固定截掉 N 字节导致多字节中文字符在样本边界被截断、进而误判为 GB18030 的问题。
     */
    fun detectEncoding(file: Path, forcedEncoding: String? = null): DetectedEncoding {
        val probe = ByteArray(ENCODING_SAMPLE_BYTES + 1)
        var totalRead = 0
        Files.newInputStream(file).use { input ->
            while (totalRead < probe.size) {
                val n = input.read(probe, totalRead, probe.size - totalRead)
                if (n <= 0) break
                totalRead += n
            }
        }
        val isEof = totalRead <= ENCODING_SAMPLE_BYTES
        val len = totalRead.coerceAtMost(ENCODING_SAMPLE_BYTES)
        val bomBytes = detectBomLength(probe, len)

        if (!forcedEncoding.isNullOrBlank()) {
            val forcedName = forcedEncoding.trim().uppercase()
            // UTF-16 是带端序的扫描格式。根据 BOM 归一化为 LE/BE，避免普通 UTF-8 分支按 0x0A 误切双字节字符。
            val cs = if (forcedName == "UTF16" || forcedName == "UTF-16") {
                when {
                    len >= 2 && probe[0] == 0xFE.toByte() && probe[1] == 0xFF.toByte() -> StandardCharsets.UTF_16BE
                    else -> StandardCharsets.UTF_16LE
                }
            } else resolveCharset(forcedEncoding)
            val skipBom = if (cs == StandardCharsets.UTF_8 && bomBytes == 3) 3
            else if ((cs == StandardCharsets.UTF_16LE || cs == StandardCharsets.UTF_16BE) && bomBytes == 2) 2
            else 0
            return DetectedEncoding(cs, cs.name(), skipBom)
        }

        // 1. BOM 精确判定
        if (len >= 3 && probe[0] == 0xEF.toByte() && probe[1] == 0xBB.toByte() && probe[2] == 0xBF.toByte()) {
            return DetectedEncoding(StandardCharsets.UTF_8, "UTF-8", 3)
        }
        if (len >= 2 && probe[0] == 0xFE.toByte() && probe[1] == 0xFF.toByte()) {
            return DetectedEncoding(StandardCharsets.UTF_16BE, "UTF-16BE", 2)
        }
        if (len >= 2 && probe[0] == 0xFF.toByte() && probe[1] == 0xFE.toByte()) {
            return DetectedEncoding(StandardCharsets.UTF_16LE, "UTF-16LE", 2)
        }

        // 2. 无 BOM UTF-16 启发式检测（仅使用偶数长度，避免跨字节对截断）
        val evenLen = len - (len % 2)
        if (evenLen >= 16) {
            var evenZeros = 0
            var oddZeros = 0
            val pairs = evenLen / 2
            for (i in 0 until pairs) {
                if (probe[i * 2] == 0.toByte()) evenZeros++
                if (probe[i * 2 + 1] == 0.toByte()) oddZeros++
            }
            if (oddZeros > pairs / 4 && evenZeros < pairs / 20) {
                return DetectedEncoding(StandardCharsets.UTF_16LE, "UTF-16LE", 0)
            }
            if (evenZeros > pairs / 4 && oddZeros < pairs / 20) {
                return DetectedEncoding(StandardCharsets.UTF_16BE, "UTF-16BE", 0)
            }
        }

        // 3. 严格流式 UTF-8 校验（边界多字节字符自动对齐，绝不误伤中文）
        if (decodeSampleStrictly(probe, len, StandardCharsets.UTF_8, endOfInput = isEof) != null) {
            return DetectedEncoding(StandardCharsets.UTF_8, "UTF-8", 0)
        }

        // 4. 尝试 GB18030（完全向下兼容 GBK / GB2312）
        val gb18030 = runCatching { Charset.forName("GB18030") }.getOrNull()
        val gbText = gb18030?.let { decodeSampleStrictly(probe, len, it, endOfInput = isEof) }
        if (gb18030 != null && gbText != null) {
            val big5 = runCatching { Charset.forName("Big5") }.getOrNull()
            val b5Text = big5?.let { decodeSampleStrictly(probe, len, it, endOfInput = isEof) }
            if (big5 != null && b5Text != null) {
                if (scoreChineseText(b5Text) > scoreChineseText(gbText) * 1.35) {
                    return DetectedEncoding(big5, "Big5", 0)
                }
            }
            return DetectedEncoding(gb18030, "GB18030", 0)
        }

        // 5. 尝试 Big5
        val big5 = runCatching { Charset.forName("Big5") }.getOrNull()
        if (big5 != null && decodeSampleStrictly(probe, len, big5, endOfInput = isEof) != null) {
            return DetectedEncoding(big5, "Big5", 0)
        }

        // 6. 容错回退 GB18030 -> UTF-8
        return if (gb18030 != null) {
            DetectedEncoding(gb18030, "GB18030", 0)
        } else {
            DetectedEncoding(StandardCharsets.UTF_8, "UTF-8", 0)
        }
    }

    private fun detectBomLength(sample: ByteArray, len: Int): Int {
        if (len >= 3 && sample[0] == 0xEF.toByte() && sample[1] == 0xBB.toByte() && sample[2] == 0xBF.toByte()) return 3
        if (len >= 2 && sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) return 2
        if (len >= 2 && sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) return 2
        return 0
    }

    /** 校验自定义分章正则，限制长度并拦截常见嵌套量词，避免大文件扫描出现灾难性回溯。 */
    internal fun validateTocRegex(raw: String): String? {
        val value = raw.trim()
        if (value.length > 512) return "自定义分章正则不能超过 512 个字符"
        if (value.contains("(?R)") || value.contains("(?0)")) return "不支持递归正则"
        val nestedQuantifier = Regex("\\([^\\)]{0,180}[+*][^\\)]*\\)[+*{]").containsMatchIn(value)
        val repeatedWildcard = Regex("(?:\\.\\*|\\.\\+|\\[[^\\]]+\\][+*])\\s*[+*]").containsMatchIn(value)
        if (nestedQuantifier || repeatedWildcard) return "检测到可能造成高 CPU 回溯的嵌套量词"
        return runCatching { Regex(value, RegexOption.IGNORE_CASE) }
            .exceptionOrNull()?.message?.let { "自定义分章正则语法错误：$it" }
    }

    private fun compileSafeTocRegex(raw: String): Regex? {
        if (validateTocRegex(raw) != null) return null
        return runCatching { Regex(raw.trim(), RegexOption.IGNORE_CASE) }.getOrNull()
    }

    private fun resolveCharset(name: String): Charset {
        val normalized = name.trim().uppercase()
        return when (normalized) {
            "UTF8", "UTF-8", "UTF-8-BOM" -> StandardCharsets.UTF_8
            "GBK", "GB2312", "GB18030" -> Charset.forName("GB18030")
            "BIG5", "BIG-5" -> Charset.forName("Big5")
            "UTF16", "UTF-16" -> StandardCharsets.UTF_16
            "UTF16LE", "UTF-16LE" -> StandardCharsets.UTF_16LE
            "UTF16BE", "UTF-16BE" -> StandardCharsets.UTF_16BE
            else -> runCatching { Charset.forName(name.trim()) }.getOrDefault(StandardCharsets.UTF_8)
        }
    }

    /**
     * 使用流式 [CharsetDecoder] 严格校验字节样本。
     * 当 `endOfInput = false` 时，末尾尚未收齐的多字节字符前缀会停留在 `inBuf` 中返回 `UNDERFLOW` 而非报错；
     * 当 `endOfInput = true` 时，任何截断字节均视为无效输入。
     */
    private fun decodeSampleStrictly(bytes: ByteArray, len: Int, charset: Charset, endOfInput: Boolean): String? {
        if (len <= 0) return ""
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val inBuf = ByteBuffer.wrap(bytes, 0, len)
            val outBuf = CharBuffer.allocate(8192)
            val sb = StringBuilder(len)
            while (true) {
                val res = decoder.decode(inBuf, outBuf, endOfInput)
                if (res.isError) return null
                outBuf.flip()
                sb.append(outBuf)
                outBuf.clear()
                if (res.isUnderflow) break
            }
            if (endOfInput) {
                val flushRes = decoder.flush(outBuf)
                if (flushRes.isError) return null
                outBuf.flip()
                sb.append(outBuf)
            } else if (inBuf.remaining() > 4) {
                // 正常多字节编码（UTF-8/GB18030/Big5）未完结前缀最多 3 字节
                return null
            }
            sb.toString()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 找到字节数组末尾**完整字符边界**的长度，避免在无换行超大行强制切块时截断多字节字符。
     */
    private fun safeBoundaryLength(bytes: ByteArray, len: Int, charset: Charset): Int {
        if (len <= 4) return len
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val inBuf = ByteBuffer.wrap(bytes, 0, len)
        val outBuf = CharBuffer.allocate(4096)
        while (true) {
            val res = decoder.decode(inBuf, outBuf, false)
            outBuf.clear()
            if (res.isUnderflow) break
        }
        val consumed = inBuf.position()
        return if (consumed > 0) consumed else len
    }

    private val COMMON_ZH_CHARS = "的一是不了人我在有他这为之大来以个中上们到说国和地也子时道出而要于就下得可你年生自会那后能对着事其里所去行过家十用发天如然作方成者多日都三小军二无同么经法当起与好看学进种将还分此心前面又定见只主没公从"
        .toSet()

    private fun scoreChineseText(text: String): Double {
        var score = 0.0
        for (ch in text) {
            when {
                ch in COMMON_ZH_CHARS -> score += 3.0
                ch in '\u4E00'..'\u9FFF' -> score += 1.0
                ch == '\uFFFD' -> score -= 10.0
            }
        }
        return score
    }

    /**
     * 流式扫描 TXT 文件并建立**精确字节偏移量章节索引**。
     * - 不将完整正文写入内存或数据库，支持数十上百 MB 的大 TXT 文件。
     * - 单章字节数超过 [maxChapterBytes]（默认 4MB）时，自动按自然换行（无换行时按字符边界）
     *   安全切分为 `章节名 (1/N)`、`章节名 (2/N)`…，确保阅读完整且不出现内存峰值或截断。
     */
    fun indexTxtFile(
        file: Path,
        forcedEncoding: String? = null,
        customTocRegex: String? = null,
        maxChapterBytes: Long = MAX_INDEXED_CHAPTER_BYTES,
        cancelCheck: () -> Unit = {},
    ): IndexResult {
        cancelCheck()
        val fileSize = Files.size(file)
        val detected = detectEncoding(file, forcedEncoding)
        cancelCheck()
        val chapterRegex = customTocRegex?.takeIf { it.isNotBlank() }?.let {
            compileSafeTocRegex(it)
        } ?: DEFAULT_CHAPTER_REGEX

        val effectiveMaxBytes = maxChapterBytes.coerceAtLeast(64L * 1024L)
        val isUtf16Le = detected.charset == StandardCharsets.UTF_16LE
        val isUtf16Be = detected.charset == StandardCharsets.UTF_16BE

        val chapters = mutableListOf<IndexedChapter>()
        data class PendingSegment(val startOffset: Long, val endOffset: Long, val wordCount: Long)

        var currentTitle: String? = null
        var currentSegStart: Long = detected.bomBytes.toLong()
        var currentSegWordCount: Long = 0L
        val currentChapterSegments = mutableListOf<PendingSegment>()
        var totalWordCount: Long = 0L
        val headSample = StringBuilder()

        fun flushChapter(title: String, chapterEndOffset: Long) {
            if (chapterEndOffset > currentSegStart || currentChapterSegments.isEmpty()) {
                currentChapterSegments.add(PendingSegment(currentSegStart, chapterEndOffset, currentSegWordCount))
            }
            val totalParts = currentChapterSegments.size
            for ((partIdx, seg) in currentChapterSegments.withIndex()) {
                val segTitle = if (totalParts > 1) "$title (${partIdx + 1}/$totalParts)" else title
                chapters.add(
                    IndexedChapter(
                        index = chapters.size,
                        title = segTitle,
                        startOffset = seg.startOffset,
                        endOffset = seg.endOffset,
                        wordCount = seg.wordCount,
                    )
                )
            }
            currentChapterSegments.clear()
            currentSegWordCount = 0L
        }

        // 逐行（或超长无换行块）扫描回调：lineStart 为首字节偏移，lineEnd 为末尾偏移
        fun handleChunk(lineBytes: ByteArray, lineOffset: Int, lineLen: Int, lineStart: Long, lineEnd: Long, isWholeLine: Boolean) {
            val rawLine = String(lineBytes, lineOffset, lineLen, detected.charset)
            val cleanedLine = rawLine.trimEnd('\r', '\n')
            val trimmed = cleanedLine.trim()

            if (headSample.length < 2048) {
                headSample.append(cleanedLine).append('\n')
            }

            val chars = countVisibleChars(trimmed)
            val isTitleLine = isWholeLine && trimmed.isNotEmpty() && trimmed.length <= 80 && chapterRegex.matches(trimmed)

            if (isTitleLine) {
                val prevTitle = currentTitle
                if (prevTitle != null) {
                    flushChapter(prevTitle, lineStart)
                } else if ((currentSegWordCount > 0 || currentChapterSegments.isNotEmpty()) && lineStart > currentSegStart) {
                    flushChapter("前言", lineStart)
                }
                currentTitle = trimmed
                currentSegStart = lineEnd
                currentSegWordCount = 0L
                currentChapterSegments.clear()
            } else {
                // 若当前段累计字节数加上本行会超过单段上限，先在 lineStart 处安全分段
                if (lineStart > currentSegStart && (lineEnd - currentSegStart) > effectiveMaxBytes) {
                    currentChapterSegments.add(PendingSegment(currentSegStart, lineStart, currentSegWordCount))
                    currentSegStart = lineStart
                    currentSegWordCount = 0L
                }
                currentSegWordCount += chars
                totalWordCount += chars
            }
        }

        BufferedInputStream(Files.newInputStream(file), 65536).use { input ->
            if (detected.bomBytes > 0) {
                var skipped = 0
                while (skipped < detected.bomBytes) {
                    val r = input.read()
                    if (r == -1) break
                    skipped++
                }
            }

            var carryBuf = ByteArray(1024)
            var carryLen = 0
            var offset: Long = detected.bomBytes.toLong()
            var lineStart: Long = offset

            fun appendCarry(src: ByteArray, srcOff: Int, len: Int) {
                if (len <= 0) return
                val needed = carryLen + len
                if (needed > carryBuf.size) {
                    var nextCap = carryBuf.size
                    while (nextCap < needed) nextCap = (nextCap * 2).coerceAtLeast(needed)
                    carryBuf = carryBuf.copyOf(nextCap)
                }
                System.arraycopy(src, srcOff, carryBuf, carryLen, len)
                carryLen = needed
            }

            fun flushOversizedCarryBuffer() {
                val safeLen = safeBoundaryLength(carryBuf, carryLen, detected.charset)
                val chunkEnd = lineStart + safeLen
                handleChunk(carryBuf, 0, safeLen, lineStart, chunkEnd, isWholeLine = false)
                val rem = carryLen - safeLen
                if (rem > 0) {
                    System.arraycopy(carryBuf, safeLen, carryBuf, 0, rem)
                }
                carryLen = rem
                lineStart = chunkEnd
            }

            if (isUtf16Le || isUtf16Be) {
                val pair = ByteArray(2)
                var utf16Counter = 0
                while (true) {
                    if ((utf16Counter++ and 0x7FFF) == 0) cancelCheck()
                    val b0 = input.read()
                    if (b0 == -1) break
                    val b1 = input.read()
                    if (b1 == -1) {
                        pair[0] = b0.toByte()
                        appendCarry(pair, 0, 1)
                        offset += 1
                        break
                    }
                    pair[0] = b0.toByte()
                    pair[1] = b1.toByte()
                    appendCarry(pair, 0, 2)
                    offset += 2
                    val isLf = if (isUtf16Le) (b0 == 0x0A && b1 == 0x00) else (b0 == 0x00 && b1 == 0x0A)
                    if (isLf) {
                        handleChunk(carryBuf, 0, carryLen, lineStart, offset, isWholeLine = true)
                        carryLen = 0
                        lineStart = offset
                    } else if (carryLen >= MAX_LINE_BUFFER_BYTES) {
                        flushOversizedCarryBuffer()
                    }
                }
                if (carryLen > 0) {
                    handleChunk(carryBuf, 0, carryLen, lineStart, offset, isWholeLine = true)
                }
            } else {
                val chunk = ByteArray(65536)
                while (true) {
                    cancelCheck()
                    val n = input.read(chunk)
                    if (n <= 0) break
                    var segStart = 0
                    var i = 0
                    while (i < n) {
                        if (chunk[i] == 0x0A.toByte()) {
                            val segLen = i - segStart + 1
                            val lineEnd = offset + segLen
                            if (carryLen == 0) {
                                handleChunk(chunk, segStart, segLen, lineStart, lineEnd, isWholeLine = true)
                            } else {
                                appendCarry(chunk, segStart, segLen)
                                handleChunk(carryBuf, 0, carryLen, lineStart, lineEnd, isWholeLine = true)
                                carryLen = 0
                            }
                            offset = lineEnd
                            lineStart = lineEnd
                            segStart = i + 1
                        } else if (carryLen + (i - segStart + 1) >= MAX_LINE_BUFFER_BYTES) {
                            val segLen = i - segStart + 1
                            appendCarry(chunk, segStart, segLen)
                            offset += segLen
                            flushOversizedCarryBuffer()
                            segStart = i + 1
                        }
                        i++
                    }
                    if (segStart < n) {
                        val rem = n - segStart
                        appendCarry(chunk, segStart, rem)
                        offset += rem
                    }
                }
                if (carryLen > 0) {
                    handleChunk(carryBuf, 0, carryLen, lineStart, offset, isWholeLine = true)
                }
            }
        }
        cancelCheck()

        // 收尾最后一章
        val finalTitle = currentTitle
        if (finalTitle != null) {
            flushChapter(finalTitle, fileSize)
        } else if (chapters.isEmpty()) {
            // 无章节标题：流式按合理长度切分字节偏移
            currentChapterSegments.clear()
            chapters.addAll(splitTxtByLength(file, detected, fileSize, effectiveMaxBytes))
            if (totalWordCount == 0L) {
                totalWordCount = chapters.sumOf { it.wordCount }
            }
        }

        if (chapters.isEmpty()) {
            chapters.add(
                IndexedChapter(
                    index = 0,
                    title = "正文",
                    startOffset = detected.bomBytes.toLong().coerceAtMost(fileSize),
                    endOffset = fileSize,
                    wordCount = totalWordCount,
                )
            )
        }

        val (headerTitle, headerAuthor, headerIntro) = LocalLibraryMetadata.extractFromTxtHeader(headSample.toString())

        return IndexResult(
            title = headerTitle,
            author = headerAuthor,
            intro = headerIntro,
            encoding = detected.name,
            totalWordCount = totalWordCount,
            chapters = chapters,
        )
    }

    /** 无章节标题的 TXT，流式按约 4000 字（或单段字节上限）在自然换行/字符边界切分为多节，记录精确字节偏移。 */
    private fun splitTxtByLength(
        file: Path,
        detected: DetectedEncoding,
        fileSize: Long,
        maxSegmentBytes: Long = MAX_INDEXED_CHAPTER_BYTES,
    ): List<IndexedChapter> {
        val result = mutableListOf<IndexedChapter>()
        val isUtf16Le = detected.charset == StandardCharsets.UTF_16LE
        val isUtf16Be = detected.charset == StandardCharsets.UTF_16BE
        var secStart = detected.bomBytes.toLong()
        var secChars = 0L
        var offset = detected.bomBytes.toLong()

        BufferedInputStream(Files.newInputStream(file), 65536).use { input ->
            if (detected.bomBytes > 0) {
                var s = 0
                while (s < detected.bomBytes && input.read() != -1) s++
            }
            val lineBuf = ByteArrayOutputStream(256)
            fun maybeCut(atOffset: Long) {
                if (atOffset > secStart && (secChars >= FALLBACK_SPLIT_CHARS || (atOffset - secStart) >= maxSegmentBytes)) {
                    result.add(IndexedChapter(result.size, "第 ${result.size + 1} 节", secStart, atOffset, secChars))
                    secStart = atOffset
                    secChars = 0L
                }
            }
            if (isUtf16Le || isUtf16Be) {
                while (true) {
                    val b0 = input.read()
                    if (b0 == -1) break
                    val b1 = input.read()
                    if (b1 == -1) {
                        offset += 1
                        break
                    }
                    lineBuf.write(b0)
                    lineBuf.write(b1)
                    offset += 2
                    val isLf = if (isUtf16Le) (b0 == 0x0A && b1 == 0x00) else (b0 == 0x00 && b1 == 0x0A)
                    if (isLf) {
                        val line = String(lineBuf.toByteArray(), detected.charset)
                        secChars += countVisibleChars(line)
                        lineBuf.reset()
                        maybeCut(offset)
                    } else if (lineBuf.size() >= MAX_LINE_BUFFER_BYTES) {
                        val bytes = lineBuf.toByteArray()
                        val safeLen = safeBoundaryLength(bytes, bytes.size, detected.charset)
                        secChars += countVisibleChars(String(bytes, 0, safeLen, detected.charset))
                        val cutOffset = offset - (bytes.size - safeLen)
                        lineBuf.reset()
                        if (safeLen < bytes.size) lineBuf.write(bytes, safeLen, bytes.size - safeLen)
                        maybeCut(cutOffset)
                    }
                }
            } else {
                val chunk = ByteArray(65536)
                while (true) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    for (i in 0 until n) {
                        val b = chunk[i]
                        lineBuf.write(b.toInt())
                        offset++
                        if (b == 0x0A.toByte()) {
                            val line = String(lineBuf.toByteArray(), detected.charset)
                            secChars += countVisibleChars(line)
                            lineBuf.reset()
                            maybeCut(offset)
                        } else if (lineBuf.size() >= MAX_LINE_BUFFER_BYTES) {
                            val bytes = lineBuf.toByteArray()
                            val safeLen = safeBoundaryLength(bytes, bytes.size, detected.charset)
                            secChars += countVisibleChars(String(bytes, 0, safeLen, detected.charset))
                            val cutOffset = offset - (bytes.size - safeLen)
                            lineBuf.reset()
                            if (safeLen < bytes.size) lineBuf.write(bytes, safeLen, bytes.size - safeLen)
                            maybeCut(cutOffset)
                        }
                    }
                }
            }
            if (lineBuf.size() > 0) {
                secChars += countVisibleChars(String(lineBuf.toByteArray(), detected.charset))
            }
        }
        if (secStart < fileSize) {
            val title = if (result.isEmpty()) "正文" else "第 ${result.size + 1} 节"
            result.add(IndexedChapter(result.size, title, secStart, fileSize, secChars))
        }
        return result
    }

    data class BookContentSearchMatch(
        val chapterIndex: Int,
        val chapterTitle: String,
        val snippet: String,
    )

    /**
     * 根据字节偏移量从原始 TXT 文件流式分块读取完整章节正文。
     * 绝不做 16MB 静默截断，使用流式 [CharsetDecoder] 处理任意跨块多字节字符边界，保证正文 100% 完整。
     */
    fun readTxtChapter(file: Path, startOffset: Long, endOffset: Long, encoding: String): String {
        val fileSize = Files.size(file)
        val charset = resolveCharset(encoding.ifBlank { "UTF-8" })
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            return readTxtChapterFromChannel(channel, fileSize, startOffset, endOffset, charset)
        }
    }

    private fun readTxtChapterFromChannel(
        channel: FileChannel,
        fileSize: Long,
        startOffset: Long,
        endOffset: Long,
        charset: Charset,
    ): String {
        val safeStart = startOffset.coerceIn(0L, fileSize)
        val safeEnd = endOffset.coerceIn(safeStart, fileSize)
        val totalBytes = safeEnd - safeStart
        if (totalBytes <= 0L) return ""

        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)

        val bufSize = totalBytes.coerceAtMost(READ_CHUNK_BYTES.toLong()).toInt().coerceAtLeast(4096)
        val byteBuf = ByteBuffer.allocate(bufSize + 16)
        val charBuf = CharBuffer.allocate(bufSize.coerceAtMost(262144))
        val sb = StringBuilder(totalBytes.coerceAtMost(64L * 1024 * 1024).toInt())

        channel.position(safeStart)
        var remaining = totalBytes
        while (remaining > 0L) {
            val maxRead = remaining.coerceAtMost(byteBuf.remaining().toLong()).toInt()
            val oldLimit = byteBuf.limit()
            byteBuf.limit(byteBuf.position() + maxRead)
            val read = channel.read(byteBuf)
            byteBuf.limit(oldLimit)
            if (read <= 0) break
            remaining -= read

            byteBuf.flip()
            val isLast = remaining == 0L
            while (true) {
                val res = decoder.decode(byteBuf, charBuf, isLast)
                charBuf.flip()
                sb.append(charBuf)
                charBuf.clear()
                if (res.isUnderflow) break
            }
            byteBuf.compact()
        }
        // Flush decoder tail
        byteBuf.flip()
        if (byteBuf.hasRemaining()) {
            decoder.decode(byteBuf, charBuf, true)
            charBuf.flip()
            sb.append(charBuf)
            charBuf.clear()
        }
        while (true) {
            val res = decoder.flush(charBuf)
            charBuf.flip()
            sb.append(charBuf)
            charBuf.clear()
            if (res.isUnderflow) break
        }
        return sb.toString().replace("\r\n", "\n").replace("\r", "\n").trim()
    }

    /**
     * 只读流式搜索 TXT 书籍全文（单次打开 FileChannel 按章节偏移顺序扫描，命满 [maxHits] 即早停）。
     */
    fun searchTxtBookChapters(
        file: Path,
        encoding: String,
        chapters: List<LocalLibraryStore.StoredChapter>,
        query: String,
        maxHits: Int,
    ): List<BookContentSearchMatch> {
        val needle = query.trim()
        if (needle.isEmpty() || chapters.isEmpty() || maxHits <= 0) return emptyList()
        val fileSize = Files.size(file)
        val defaultEncoding = encoding.ifBlank { "UTF-8" }
        val defaultCharset = resolveCharset(defaultEncoding)
        val hits = mutableListOf<BookContentSearchMatch>()
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            for (ch in chapters) {
                if (hits.size >= maxHits) break
                val chCharset = if (ch.encoding.isNullOrBlank() || ch.encoding.equals(defaultEncoding, ignoreCase = true)) {
                    defaultCharset
                } else {
                    resolveCharset(ch.encoding)
                }
                val text = readTxtChapterFromChannel(channel, fileSize, ch.startOffset, ch.endOffset, chCharset)
                if (text.contains(needle, ignoreCase = true)) {
                    hits.add(BookContentSearchMatch(ch.chapterIndex, ch.title, buildSearchSnippet(text, needle)))
                }
            }
        }
        return hits
    }

    /**
     * 只读搜索 EPUB 书籍全文：优先命中有效章节文本缓存，未缓存章节单次打开 ZipFile 在内存中提取纯文本（绝不写盘）。
     */
    fun searchEpubBookChapters(
        file: Path,
        epubCacheDir: Path,
        expectedVersion: Int,
        chapters: List<LocalLibraryStore.StoredChapter>,
        query: String,
        maxHits: Int,
    ): List<BookContentSearchMatch> {
        val needle = query.trim()
        if (needle.isEmpty() || chapters.isEmpty() || maxHits <= 0) return emptyList()
        val cacheValid = isEpubCacheValid(epubCacheDir, expectedVersion)
        val chaptersCacheDir = epubCacheDir.resolve("chapters")
        val hits = mutableListOf<BookContentSearchMatch>()
        var openZip: ZipFile? = null
        var entryMap: Map<String, java.util.zip.ZipEntry>? = null
        val budget = SafeEpubReadBudget()

        fun readZipChapterPlainText(href: String): String {
            val zip = openZip ?: ZipFile(file.toFile(), StandardCharsets.UTF_8).also { opened ->
                openZip = opened
                entryMap = buildSafeEpubEntryMap(opened)
            }
            val map = entryMap ?: return ""
            val norm = normalizeZipPath(href)
            val entry = map[norm] ?: map.entries.firstOrNull { it.key.equals(norm, ignoreCase = true) }?.value ?: return ""
            val bytes = readSafeEpubEntry(zip, entry, budget) ?: return ""
            return Jsoup.parse(String(bytes, StandardCharsets.UTF_8)).text()
        }

        try {
            for (ch in chapters) {
                if (hits.size >= maxHits) break
                val cachedFile = if (cacheValid) chaptersCacheDir.resolve("${ch.chapterIndex}.txt") else null
                val text = if (cachedFile != null && Files.isRegularFile(cachedFile)) {
                    Files.readString(cachedFile, StandardCharsets.UTF_8)
                } else {
                    val href = ch.epubHref?.takeIf { it.isNotBlank() } ?: continue
                    runCatching { readZipChapterPlainText(href) }.getOrDefault("")
                }
                if (text.contains(needle, ignoreCase = true)) {
                    hits.add(BookContentSearchMatch(ch.chapterIndex, ch.title, buildSearchSnippet(text, needle)))
                }
            }
        } finally {
            runCatching { openZip?.close() }
        }
        return hits
    }

    /** 检查 EPUB 缓存目录的版本标记是否与当前书籍 `content_version` 一致。 */
    fun isEpubCacheValid(epubCacheDir: Path, expectedVersion: Int): Boolean {
        val vf = epubCacheDir.resolve(EPUB_VERSION_FILE)
        if (!Files.isRegularFile(vf)) return false
        return runCatching { Files.readString(vf, StandardCharsets.UTF_8).trim().toIntOrNull() == expectedVersion }
            .getOrDefault(false)
    }

    /** 刷新 EPUB 缓存目录的最近访问时间标记（用于 LRU 淘汰，节流避免频繁写盘）。 */
    fun touchEpubCacheAccess(epubCacheDir: Path, now: Long = System.currentTimeMillis()) {
        runCatching {
            if (!Files.isDirectory(epubCacheDir)) return
            val marker = epubCacheDir.resolve(EPUB_LAST_ACCESS_FILE)
            if (Files.isRegularFile(marker)) {
                val prevMtime = Files.getLastModifiedTime(marker).toMillis()
                if (now - prevMtime < 60_000L) return
            }
            Files.writeString(marker, now.toString(), StandardCharsets.UTF_8)
        }
    }

    /**
     * 安全解析 EPUB（防 Zip 炸弹：总容量上限 256MB、条目数上限 5000、单条上限 32MB）。
     * - 调用方传入独立临时构建目录 [epubCacheDir]（由 [LocalLibraryCacheManager] 创建并负责原子切换），
     *   本方法不自行删除已有缓存目录，彻底消除并发写读污染与误删风险。
     * - 支持协作式取消检查 [cancelCheck]。
     */
    fun indexEpubFile(
        bookId: String,
        file: Path,
        epubCacheDir: Path?,
        extractCover: Boolean = true,
        contentVersion: Int = 1,
        writeChapterCacheToDisk: Boolean = true,
        cancelCheck: () -> Unit = {},
    ): IndexResult {
        cancelCheck()
        ZipFile(file.toFile(), StandardCharsets.UTF_8).use { zip ->
            val entryMap = LinkedHashMap<String, java.util.zip.ZipEntry>()
            var entryCount = 0
            var totalDeclaredSize = 0L
            val entriesEnum = zip.entries()
            while (entriesEnum.hasMoreElements()) {
                cancelCheck()
                val entry = entriesEnum.nextElement()
                entryCount++
                if (entryCount > MAX_EPUB_ENTRIES) {
                    throw IllegalArgumentException("EPUB 条目数超过安全上限（$MAX_EPUB_ENTRIES）")
                }
                if (!entry.isDirectory) {
                    if (entry.size > MAX_EPUB_SINGLE_ENTRY_BYTES) {
                        throw IllegalArgumentException("EPUB 单文件超过安全上限（32MB）：${entry.name}")
                    }
                    if (entry.size > 0) {
                        totalDeclaredSize += entry.size
                        if (totalDeclaredSize > MAX_EPUB_UNCOMPRESSED_BYTES) {
                            throw IllegalArgumentException("EPUB 解压总容量超过安全上限（256MB）")
                        }
                    }
                    val norm = normalizeZipPath(entry.name)
                    if (norm.isNotEmpty()) {
                        entryMap[norm] = entry
                    }
                }
            }

            var totalReadBytes = 0L
            fun readEntryBytes(path: String): ByteArray? {
                cancelCheck()
                val norm = normalizeZipPath(path)
                val entry = entryMap[norm]
                    ?: entryMap.entries.firstOrNull { it.key.equals(norm, ignoreCase = true) }?.value
                    ?: return null
                zip.getInputStream(entry).use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    var entryBytes = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        entryBytes += n
                        totalReadBytes += n
                        if (entryBytes > MAX_EPUB_SINGLE_ENTRY_BYTES) {
                            throw IllegalArgumentException("EPUB 单文件解压超过 32MB 上限：$norm")
                        }
                        if (totalReadBytes > MAX_EPUB_UNCOMPRESSED_BYTES) {
                            throw IllegalArgumentException("EPUB 总解压字节超过 256MB 上限")
                        }
                        out.write(buf, 0, n)
                    }
                    return out.toByteArray()
                }
            }

            val containerBytes = readEntryBytes("META-INF/container.xml")
                ?: throw IllegalArgumentException("无效的 EPUB 文件：缺少 META-INF/container.xml")
            val containerDoc = Jsoup.parse(String(containerBytes, StandardCharsets.UTF_8), "", Parser.xmlParser())
            val rootfile = containerDoc.select("rootfiles > rootfile").firstOrNull()
                ?: containerDoc.select("rootfile").firstOrNull()
                ?: throw IllegalArgumentException("无效的 EPUB 文件：缺少 rootfile")
            val opfPath = normalizeZipPath(rootfile.attr("full-path"))
            val opfBytes = readEntryBytes(opfPath)
                ?: throw IllegalArgumentException("未找到 OPF 描述文件：$opfPath")
            val opfBaseDir = if (opfPath.contains('/')) opfPath.substringBeforeLast('/') + "/" else ""
            val opfDoc = Jsoup.parse(String(opfBytes, StandardCharsets.UTF_8), "", Parser.xmlParser())

            val title = opfDoc.select("metadata > dc|title, metadata > title").firstOrNull()?.text()?.trim()?.ifBlank { null }
            val author = opfDoc.select("metadata > dc|creator, metadata > creator").firstOrNull()?.text()?.trim()?.ifBlank { null }
            val intro = opfDoc.select("metadata > dc|description, metadata > description").firstOrNull()?.text()?.trim()?.ifBlank { null }

            data class ManifestItem(val id: String, val href: String, val mediaType: String, val properties: String)
            val manifest = LinkedHashMap<String, ManifestItem>()
            for (item in opfDoc.select("manifest > item")) {
                val id = item.attr("id")
                val rawHref = item.attr("href")
                val href = runCatching { decodeEpubHref(rawHref) }.getOrDefault(rawHref)
                val fullHref = normalizeZipPath(opfBaseDir + href)
                manifest[id] = ManifestItem(id, fullHref, item.attr("media-type"), item.attr("properties"))
            }

            var coverBytes: ByteArray? = null
            var coverContentType: String? = null
            if (extractCover) {
                val coverMetaId = opfDoc.select("metadata > meta[name=cover]").attr("content").ifBlank { null }
                val coverItem = coverMetaId?.let { manifest[it] }
                    ?: manifest.values.firstOrNull { it.properties.contains("cover-image") }
                    ?: manifest.values.firstOrNull { it.id.equals("cover", ignoreCase = true) && it.mediaType.startsWith("image/") }
                    ?: manifest.values.firstOrNull { it.href.contains("cover", ignoreCase = true) && it.mediaType.startsWith("image/") }
                if (coverItem != null) {
                    val data = readEntryBytes(coverItem.href)
                    if (data != null && data.isNotEmpty()) {
                        coverBytes = data
                        coverContentType = coverItem.mediaType.ifBlank { "image/jpeg" }
                    }
                }
            }

            // 解析目录条目 (label, zipPath)
            val tocEntries = mutableListOf<Pair<String, String>>()
            val spineTocId = opfDoc.select("spine").attr("toc").ifBlank { null }
            val ncxItem = spineTocId?.let { manifest[it] }
                ?: manifest.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" || it.href.endsWith(".ncx", ignoreCase = true) }

            if (ncxItem != null) {
                readEntryBytes(ncxItem.href)?.let { ncxBytes ->
                    val ncxBase = if (ncxItem.href.contains('/')) ncxItem.href.substringBeforeLast('/') + "/" else ""
                    val ncxDoc = Jsoup.parse(String(ncxBytes, StandardCharsets.UTF_8), "", Parser.xmlParser())
                    for (np in ncxDoc.select("navPoint")) {
                        val label = np.selectFirst("navLabel > text")?.text()?.trim().orEmpty().ifBlank { "章节" }
                        val rawSrc = np.selectFirst("content")?.attr("src").orEmpty().substringBefore('#')
                        val decodedSrc = runCatching { decodeEpubHref(rawSrc) }.getOrDefault(rawSrc)
                        if (decodedSrc.isNotBlank()) {
                            tocEntries.add(label to normalizeZipPath(ncxBase + decodedSrc))
                        }
                    }
                }
            }
            if (tocEntries.isEmpty()) {
                val navItem = manifest.values.firstOrNull { it.properties.contains("nav") }
                if (navItem != null) {
                    readEntryBytes(navItem.href)?.let { navBytes ->
                        val navBase = if (navItem.href.contains('/')) navItem.href.substringBeforeLast('/') + "/" else ""
                        val navDoc = Jsoup.parse(String(navBytes, StandardCharsets.UTF_8))
                        for (a in navDoc.select("nav[epub|type=toc] a, nav a")) {
                            val label = a.text().trim().ifBlank { "章节" }
                            val rawHref = a.attr("href").substringBefore('#')
                            val decoded = runCatching { decodeEpubHref(rawHref) }.getOrDefault(rawHref)
                            if (decoded.isNotBlank()) {
                                tocEntries.add(label to normalizeZipPath(navBase + decoded))
                            }
                        }
                    }
                }
            }
            if (tocEntries.isEmpty()) {
                var idx = 1
                for (itemref in opfDoc.select("spine > itemref")) {
                    val item = manifest[itemref.attr("idref")] ?: continue
                    tocEntries.add("第 $idx 章" to item.href)
                    idx++
                }
            }

            val cacheDir = if (writeChapterCacheToDisk) epubCacheDir else null
            val persistCache = cacheDir != null
            val chaptersDir = cacheDir?.resolve("chapters")
            val assetsDir = cacheDir?.resolve("assets")
            if (cacheDir != null && chaptersDir != null) {
                Files.createDirectories(cacheDir)
                Files.createDirectories(chaptersDir)
            }

            val extractedAssets = mutableMapOf<String, String>() // zipPath -> assetFileName
            val indexedChapters = mutableListOf<IndexedChapter>()
            var totalWordCount = 0L

            val seenPaths = mutableSetOf<String>()
            for ((rawLabel, zipPath) in tocEntries) {
                cancelCheck()
                if (!seenPaths.add(zipPath)) continue
                val htmlBytes = readEntryBytes(zipPath) ?: continue
                val chapterBase = if (zipPath.contains('/')) zipPath.substringBeforeLast('/') + "/" else ""
                val (resolvedTitle, content) = extractEpubHtmlWithImages(
                    htmlBytes = htmlBytes,
                    fallbackTitle = rawLabel,
                    chapterBaseDir = chapterBase,
                    bookId = bookId,
                    assetsDir = assetsDir,
                    extractedAssets = extractedAssets,
                    readZipEntry = ::readEntryBytes,
                    allowAssetWrite = persistCache,
                )
                if (content.isBlank()) continue

                val chIndex = indexedChapters.size
                val words = countVisibleChars(content)
                totalWordCount += words
                if (chaptersDir != null) {
                    val cacheFile = chaptersDir.resolve("$chIndex.txt")
                    Files.writeString(cacheFile, content, StandardCharsets.UTF_8)
                }
                indexedChapters.add(
                    IndexedChapter(
                        index = chIndex,
                        title = resolvedTitle,
                        startOffset = 0L,
                        endOffset = content.toByteArray(StandardCharsets.UTF_8).size.toLong(),
                        wordCount = words,
                        epubHref = zipPath,
                    )
                )
            }

            cancelCheck()
            if (indexedChapters.isEmpty()) {
                val emptyText = "本书正文内容解析为空或为纯图片。"
                if (chaptersDir != null) {
                    Files.writeString(chaptersDir.resolve("0.txt"), emptyText, StandardCharsets.UTF_8)
                }
                indexedChapters.add(IndexedChapter(0, "正文", 0L, emptyText.length.toLong(), emptyText.length.toLong(), null))
            }

            if (cacheDir != null) {
                Files.writeString(cacheDir.resolve(EPUB_VERSION_FILE), contentVersion.toString(), StandardCharsets.UTF_8)
                Files.writeString(cacheDir.resolve(EPUB_LAST_ACCESS_FILE), System.currentTimeMillis().toString(), StandardCharsets.UTF_8)
            }

            return IndexResult(
                title = title,
                author = author,
                intro = intro,
                encoding = "UTF-8",
                totalWordCount = totalWordCount,
                coverBytes = coverBytes,
                coverContentType = coverContentType,
                chapters = indexedChapters,
            )
        }
    }

    /**
     * 按需从原始 EPUB 文件读取单章内容：
     * - 若 [allowCacheWrite] 为 false（如磁盘剩余空间不足），直接在内存解出正文返回，不写新缓存，保障正常阅读！
     */
    fun readEpubChapterOnDemand(
        bookId: String,
        file: Path,
        chapterIndex: Int,
        epubHref: String,
        epubCacheDir: Path,
        expectedVersion: Int = 1,
        allowCacheWrite: Boolean = true,
        onBytesWritten: (Long) -> Unit = {},
    ): String {
        val cacheValid = isEpubCacheValid(epubCacheDir, expectedVersion)
        val cacheFile = epubCacheDir.resolve("chapters").resolve("$chapterIndex.txt")
        if (cacheValid && Files.isRegularFile(cacheFile)) {
            touchEpubCacheAccess(epubCacheDir)
            return Files.readString(cacheFile, StandardCharsets.UTF_8)
        }
        val assetsDir = if (allowCacheWrite) epubCacheDir.resolve("assets") else null
        val extractedAssets = mutableMapOf<String, String>()
        var writtenBytes = 0L
        ZipFile(file.toFile(), StandardCharsets.UTF_8).use { zip ->
            val entryMap = buildSafeEpubEntryMap(zip)
            val budget = SafeEpubReadBudget()
            fun readEntry(path: String): ByteArray? {
                val norm = normalizeZipPath(path)
                val e = entryMap[norm] ?: entryMap.entries.firstOrNull { it.key.equals(norm, ignoreCase = true) }?.value ?: return null
                return readSafeEpubEntry(zip, e, budget)
            }
            val htmlBytes = readEntry(epubHref) ?: return ""
            val baseDir = if (epubHref.contains('/')) epubHref.substringBeforeLast('/') + "/" else ""
            val (_, content) = extractEpubHtmlWithImages(
                htmlBytes = htmlBytes,
                fallbackTitle = "",
                chapterBaseDir = baseDir,
                bookId = bookId,
                assetsDir = assetsDir,
                extractedAssets = extractedAssets,
                readZipEntry = ::readEntry,
                allowAssetWrite = allowCacheWrite,
                onAssetWritten = { bytes -> writtenBytes += bytes },
            )
            if (allowCacheWrite) {
                Files.createDirectories(cacheFile.parent)
                val contentBytes = content.toByteArray(StandardCharsets.UTF_8)
                writeAtomic(cacheFile, contentBytes)
                writtenBytes += contentBytes.size.toLong()
                writeAtomic(epubCacheDir.resolve(EPUB_VERSION_FILE), expectedVersion.toString().toByteArray(StandardCharsets.UTF_8))
                touchEpubCacheAccess(epubCacheDir)
                if (writtenBytes > 0L) onBytesWritten(writtenBytes)
            }
            return content
        }
    }

    private fun extractEpubHtmlWithImages(
        htmlBytes: ByteArray,
        fallbackTitle: String,
        chapterBaseDir: String,
        bookId: String,
        assetsDir: Path?,
        extractedAssets: MutableMap<String, String>,
        readZipEntry: (String) -> ByteArray?,
        allowAssetWrite: Boolean = true,
        onAssetWritten: (Long) -> Unit = {},
    ): Pair<String, String> {
        val doc: Document = Jsoup.parse(String(htmlBytes, StandardCharsets.UTF_8))
        val title = fallbackTitle.ifBlank {
            doc.select("h1, h2, title").firstOrNull()?.text()?.trim()?.takeIf { it.isNotBlank() && it.length <= 50 }
                ?: "章节"
        }

        // 将正文图片提取至独立缓存目录，并用占位符保活过 Jsoup.text()
        val imgPlaceholders = mutableMapOf<String, String>()
        val imgElements = doc.select("img[src], image[xlink:href], image[href]")
        if (allowAssetWrite && assetsDir != null) {
            for (el in imgElements) {
                val rawSrc = el.attr("src").ifBlank { el.attr("xlink:href") }.ifBlank { el.attr("href") }.trim()
                if (rawSrc.isBlank() || rawSrc.startsWith("http://", true) || rawSrc.startsWith("https://", true) || rawSrc.startsWith("data:", true)) {
                    continue
                }
                val decoded = runCatching { decodeEpubHref(rawSrc.substringBefore('#').substringBefore('?')) }
                    .getOrDefault(rawSrc)
                val fullZipPath = normalizeZipPath(chapterBaseDir + decoded)
                val assetName = extractedAssets.getOrPut(fullZipPath) {
                    val imgBytes = readEntryBytesSafe(readZipEntry, fullZipPath) ?: return@getOrPut ""
                    if (imgBytes.isEmpty()) return@getOrPut ""
                    val ext = fullZipPath.substringAfterLast('.', "jpg").lowercase()
                        .takeIf { it in setOf("jpg", "jpeg", "png", "gif", "webp", "svg") } ?: "jpg"
                    val hash = MessageDigest.getInstance("SHA-256").digest(fullZipPath.toByteArray(StandardCharsets.UTF_8))
                        .take(8).joinToString("") { "%02x".format(it) }
                    val fileName = "$hash.$ext"
                    Files.createDirectories(assetsDir)
                    val target = assetsDir.resolve(fileName)
                    if (!Files.exists(target)) {
                        Files.write(target, imgBytes)
                        onAssetWritten(imgBytes.size.toLong())
                    }
                    fileName
                }
                if (assetName.isNotEmpty()) {
                    val token = "[[LEGADO_EPUB_IMG_${imgPlaceholders.size}]]"
                    imgPlaceholders[token] = "<img src=\"/api/local-library/epub-asset/$bookId/$assetName\">"
                    el.after("\\n$token\\n")
                }
            }
        }

        doc.select("script, style, link, meta, head, title").remove()
        doc.select("br").append("\\n")
        doc.select("p, div, h1, h2, h3, h4, h5, h6, tr, li, blockquote, section, article").prepend("\\n")
        val raw = doc.body().text()
        var text = raw.replace("\\n", "\n")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
        for ((token, tag) in imgPlaceholders) {
            text = text.replace(token, tag)
        }
        return title to text
    }

    private fun writeAtomic(target: Path, bytes: ByteArray) {
        val temp = target.resolveSibling(".${target.fileName}.tmp-${UUID.randomUUID()}")
        try {
            Files.write(temp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun buildSafeEpubEntryMap(zip: ZipFile): LinkedHashMap<String, java.util.zip.ZipEntry> {
        val result = LinkedHashMap<String, java.util.zip.ZipEntry>()
        var count = 0
        var declaredTotal = 0L
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            count++
            if (count > MAX_EPUB_ENTRIES) {
                throw IllegalArgumentException("EPUB 条目数超过安全上限（$MAX_EPUB_ENTRIES）")
            }
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val declared = entry.size
            if (declared > MAX_EPUB_SINGLE_ENTRY_BYTES) {
                throw IllegalArgumentException("EPUB 单文件超过安全上限（32MB）：${entry.name}")
            }
            if (declared > 0L) {
                declaredTotal += declared
                if (declaredTotal > MAX_EPUB_UNCOMPRESSED_BYTES) {
                    throw IllegalArgumentException("EPUB 声明解压总容量超过安全上限（256MB）")
                }
            }
            val normalized = normalizeZipPath(entry.name)
            if (normalized.isNotEmpty()) result[normalized] = entry
        }
        return result
    }

    private fun readSafeEpubEntry(
        zip: ZipFile,
        entry: java.util.zip.ZipEntry,
        budget: SafeEpubReadBudget,
    ): ByteArray? {
        if (entry.size > MAX_EPUB_SINGLE_ENTRY_BYTES) return null
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var entryBytes = 0L
        zip.getInputStream(entry).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                entryBytes += read
                budget.totalReadBytes += read
                if (entryBytes > MAX_EPUB_SINGLE_ENTRY_BYTES || budget.totalReadBytes > MAX_EPUB_UNCOMPRESSED_BYTES) {
                    throw IllegalArgumentException("EPUB 实际解压数据超过安全上限")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun readEntryBytesSafe(reader: (String) -> ByteArray?, path: String): ByteArray? =
        runCatching { reader(path) }.getOrNull()

    private fun countVisibleChars(text: String): Long {
        var count = 0L
        for (ch in text) {
            if (!ch.isWhitespace()) count++
        }
        return count
    }

    /** URL 解码 EPUB href 时保留合法文件名中的字面量加号。 */
    private fun decodeEpubHref(raw: String): String =
        runCatching { URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8) }.getOrDefault(raw)

    private fun normalizeZipPath(path: String): String {
        val parts = path.replace('\\', '/').split('/')
        val stack = mutableListOf<String>()
        for (part in parts) {
            if (part == "." || part.isEmpty()) continue
            if (part == "..") {
                if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
            } else {
                stack.add(part)
            }
        }
        return stack.joinToString("/")
    }
}
