package io.legado.server

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 本地书库高性能解析器：
 * - TXT：流式扫描建立**字节偏移量索引**（O(1) 内存、零正文写库），支持 UTF-8/BOM/GBK/GB18030/BIG5/UTF-16。
 * - EPUB：防 Zip 炸弹限制（总容量与条目数上限），支持保留正文图片与可重建章节缓存。
 */
object LocalLibraryParser {

    const val MAX_EPUB_UNCOMPRESSED_BYTES: Long = 256L * 1024 * 1024
    const val MAX_EPUB_ENTRIES: Int = 5000
    const val MAX_EPUB_SINGLE_ENTRY_BYTES: Long = 32L * 1024 * 1024
    private const val FALLBACK_SPLIT_CHARS: Int = 4000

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

    /** 自动探测 TXT 文件编码（仅读取前 64KB 样本，零全文件内存占用）。 */
    fun detectEncoding(file: Path, forcedEncoding: String? = null): DetectedEncoding {
        val sample = ByteArray(65536)
        val len = Files.newInputStream(file).use { it.read(sample) }.coerceAtLeast(0)
        val bomBytes = detectBomLength(sample, len)

        if (!forcedEncoding.isNullOrBlank()) {
            val cs = resolveCharset(forcedEncoding)
            val skipBom = if (cs == StandardCharsets.UTF_8 && bomBytes == 3) 3
            else if ((cs == StandardCharsets.UTF_16LE || cs == StandardCharsets.UTF_16BE) && bomBytes == 2) 2
            else 0
            return DetectedEncoding(cs, cs.name(), skipBom)
        }

        // 1. BOM 精确判定
        if (len >= 3 && sample[0] == 0xEF.toByte() && sample[1] == 0xBB.toByte() && sample[2] == 0xBF.toByte()) {
            return DetectedEncoding(StandardCharsets.UTF_8, "UTF-8", 3)
        }
        if (len >= 2 && sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) {
            return DetectedEncoding(StandardCharsets.UTF_16BE, "UTF-16BE", 2)
        }
        if (len >= 2 && sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) {
            return DetectedEncoding(StandardCharsets.UTF_16LE, "UTF-16LE", 2)
        }

        // 截掉末尾可能被截断的多字节尾巴（最多 4 字节）
        val checkLen = if (len == sample.size) (len - 4).coerceAtLeast(0) else len

        // 2. 无 BOM UTF-16 启发式检测（大量 0x00 字节集中在偶数或奇数位）
        if (checkLen >= 16) {
            var evenZeros = 0
            var oddZeros = 0
            val pairs = checkLen / 2
            for (i in 0 until pairs) {
                if (sample[i * 2] == 0.toByte()) evenZeros++
                if (sample[i * 2 + 1] == 0.toByte()) oddZeros++
            }
            if (oddZeros > pairs / 4 && evenZeros < pairs / 20) {
                return DetectedEncoding(StandardCharsets.UTF_16LE, "UTF-16LE", 0)
            }
            if (evenZeros > pairs / 4 && oddZeros < pairs / 20) {
                return DetectedEncoding(StandardCharsets.UTF_16BE, "UTF-16BE", 0)
            }
        }

        // 3. 严格 UTF-8 校验
        if (canDecodeStrictly(sample, checkLen, StandardCharsets.UTF_8)) {
            return DetectedEncoding(StandardCharsets.UTF_8, "UTF-8", 0)
        }

        // 4. 尝试 GB18030（完全向下兼容 GBK / GB2312）
        val gb18030 = runCatching { Charset.forName("GB18030") }.getOrNull()
        if (gb18030 != null && canDecodeStrictly(sample, checkLen, gb18030)) {
            // 进一步区分 Big5 与 GB18030：GB18030 覆盖几乎所有字节对，统计常见简体/繁体字符得分
            val big5 = runCatching { Charset.forName("Big5") }.getOrNull()
            if (big5 != null && canDecodeStrictly(sample, checkLen, big5)) {
                val gbText = String(sample, 0, checkLen, gb18030)
                val b5Text = String(sample, 0, checkLen, big5)
                if (scoreChineseText(b5Text) > scoreChineseText(gbText) * 1.35) {
                    return DetectedEncoding(big5, "Big5", 0)
                }
            }
            return DetectedEncoding(gb18030, "GB18030", 0)
        }

        // 5. 尝试 Big5
        val big5 = runCatching { Charset.forName("Big5") }.getOrNull()
        if (big5 != null && canDecodeStrictly(sample, checkLen, big5)) {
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

    private fun canDecodeStrictly(bytes: ByteArray, len: Int, charset: Charset): Boolean {
        if (len <= 0) return true
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes, 0, len))
            true
        } catch (_: Throwable) {
            false
        }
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
     * 不将完整正文写入内存或数据库，支持数十上百 MB 的大 TXT 文件。
     */
    fun indexTxtFile(
        file: Path,
        forcedEncoding: String? = null,
        customTocRegex: String? = null,
    ): IndexResult {
        val fileSize = Files.size(file)
        val detected = detectEncoding(file, forcedEncoding)
        val chapterRegex = customTocRegex?.takeIf { it.isNotBlank() }?.let {
            runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull()
        } ?: DEFAULT_CHAPTER_REGEX

        val isUtf16Le = detected.charset == StandardCharsets.UTF_16LE
        val isUtf16Be = detected.charset == StandardCharsets.UTF_16BE

        val chapters = mutableListOf<IndexedChapter>()
        var currentTitle: String? = null
        var currentStartOffset: Long = detected.bomBytes.toLong()
        var currentWordCount: Long = 0L
        var totalWordCount: Long = 0L

        val headSample = StringBuilder()

        // 逐行扫描回调：lineStart 为本行首字节偏移，lineEnd 为本行末尾（含换行符）偏移
        fun handleLine(lineBytes: ByteArray, lineLen: Int, lineStart: Long, lineEnd: Long) {
            val rawLine = String(lineBytes, 0, lineLen, detected.charset)
            val cleanedLine = rawLine.trimEnd('\r', '\n')
            val trimmed = cleanedLine.trim()

            if (headSample.length < 2048) {
                headSample.append(cleanedLine).append('\n')
            }

            val chars = countVisibleChars(trimmed)

            if (trimmed.isNotEmpty() && trimmed.length <= 80 && chapterRegex.matches(trimmed)) {
                if (currentTitle != null) {
                    chapters.add(
                        IndexedChapter(
                            index = chapters.size,
                            title = currentTitle!!,
                            startOffset = currentStartOffset,
                            endOffset = lineStart,
                            wordCount = currentWordCount,
                        )
                    )
                } else if (currentWordCount > 0 && lineStart > currentStartOffset) {
                    chapters.add(
                        IndexedChapter(
                            index = chapters.size,
                            title = "前言",
                            startOffset = currentStartOffset,
                            endOffset = lineStart,
                            wordCount = currentWordCount,
                        )
                    )
                }
                currentTitle = trimmed
                currentStartOffset = lineEnd
                currentWordCount = 0L
            } else {
                currentWordCount += chars
                totalWordCount += chars
            }
        }

        // 流式按行读取精确字节位置
        BufferedInputStream(Files.newInputStream(file), 65536).use { input ->
            if (detected.bomBytes > 0) {
                var skipped = 0
                while (skipped < detected.bomBytes) {
                    val r = input.read()
                    if (r == -1) break
                    skipped++
                }
            }

            val lineBuf = ByteArrayOutputStream(256)
            var offset: Long = detected.bomBytes.toLong()
            var lineStart: Long = offset

            if (isUtf16Le || isUtf16Be) {
                val pair = ByteArray(2)
                while (true) {
                    val b0 = input.read()
                    if (b0 == -1) break
                    val b1 = input.read()
                    if (b1 == -1) {
                        lineBuf.write(b0)
                        offset += 1
                        break
                    }
                    pair[0] = b0.toByte()
                    pair[1] = b1.toByte()
                    lineBuf.write(pair, 0, 2)
                    offset += 2
                    val isLf = if (isUtf16Le) (b0 == 0x0A && b1 == 0x00) else (b0 == 0x00 && b1 == 0x0A)
                    if (isLf) {
                        val bytes = lineBuf.toByteArray()
                        handleLine(bytes, bytes.size, lineStart, offset)
                        lineBuf.reset()
                        lineStart = offset
                    }
                }
                if (lineBuf.size() > 0) {
                    val bytes = lineBuf.toByteArray()
                    handleLine(bytes, bytes.size, lineStart, offset)
                }
            } else {
                val chunk = ByteArray(65536)
                while (true) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    var i = 0
                    while (i < n) {
                        val b = chunk[i]
                        lineBuf.write(b.toInt())
                        offset++
                        if (b == 0x0A.toByte()) {
                            val bytes = lineBuf.toByteArray()
                            handleLine(bytes, bytes.size, lineStart, offset)
                            lineBuf.reset()
                            lineStart = offset
                        }
                        i++
                    }
                }
                if (lineBuf.size() > 0) {
                    val bytes = lineBuf.toByteArray()
                    handleLine(bytes, bytes.size, lineStart, offset)
                }
            }
        }

        // 收尾最后一章
        if (currentTitle != null) {
            chapters.add(
                IndexedChapter(
                    index = chapters.size,
                    title = currentTitle!!,
                    startOffset = currentStartOffset,
                    endOffset = fileSize,
                    wordCount = currentWordCount,
                )
            )
        } else if (chapters.isEmpty()) {
            // 无章节标题：流式按合理长度在换行处切分字节偏移
            chapters.addAll(splitTxtByLength(file, detected, fileSize))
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

    /** 无章节标题的 TXT，流式按约 4000 字在自然换行边界切分为多节，记录精确字节偏移。 */
    private fun splitTxtByLength(file: Path, detected: DetectedEncoding, fileSize: Long): List<IndexedChapter> {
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
                        if (secChars >= FALLBACK_SPLIT_CHARS) {
                            result.add(IndexedChapter(result.size, "第 ${result.size + 1} 节", secStart, offset, secChars))
                            secStart = offset
                            secChars = 0L
                        }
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
                            if (secChars >= FALLBACK_SPLIT_CHARS) {
                                result.add(IndexedChapter(result.size, "第 ${result.size + 1} 节", secStart, offset, secChars))
                                secStart = offset
                                secChars = 0L
                            }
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

    /** 根据字节偏移量从原始 TXT 文件 O(1) 读取单章正文。 */
    fun readTxtChapter(file: Path, startOffset: Long, endOffset: Long, encoding: String): String {
        val fileSize = Files.size(file)
        val safeStart = startOffset.coerceIn(0L, fileSize)
        val safeEnd = endOffset.coerceIn(safeStart, fileSize)
        val length = (safeEnd - safeStart).coerceAtMost(16L * 1024 * 1024).toInt()
        if (length <= 0) return ""

        val buffer = ByteBuffer.allocate(length)
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            channel.position(safeStart)
            while (buffer.hasRemaining()) {
                val r = channel.read(buffer)
                if (r <= 0) break
            }
        }
        val bytes = buffer.array()
        val actualLen = buffer.position()
        val charset = resolveCharset(encoding.ifBlank { "UTF-8" })
        val raw = String(bytes, 0, actualLen, charset)
        return raw.replace("\r\n", "\n").replace("\r", "\n").trim()
    }

    /**
     * 安全解析 EPUB（防 Zip 炸弹：总容量上限 256MB、条目数上限 5000、单条上限 32MB）。
     * - 章节缓存落盘至 `epubCacheDir/chapters/<index>.txt`（可随时清理并重建）。
     * - 正文图片提取至 `epubCacheDir/assets/<name>`，并在正文中保留 `<img src="...">`。
     */
    fun indexEpubFile(
        bookId: String,
        file: Path,
        epubCacheDir: Path,
        extractCover: Boolean = true,
    ): IndexResult {
        ZipFile(file.toFile(), StandardCharsets.UTF_8).use { zip ->
            val entryMap = LinkedHashMap<String, java.util.zip.ZipEntry>()
            var entryCount = 0
            var totalDeclaredSize = 0L
            val entriesEnum = zip.entries()
            while (entriesEnum.hasMoreElements()) {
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
                val href = runCatching { URLDecoder.decode(rawHref, "UTF-8") }.getOrDefault(rawHref)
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
                        val decodedSrc = runCatching { URLDecoder.decode(rawSrc, "UTF-8") }.getOrDefault(rawSrc)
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
                            val decoded = runCatching { URLDecoder.decode(rawHref, "UTF-8") }.getOrDefault(rawHref)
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

            // 去重连续指向同一文件的目录条目（保持章节顺序且不丢失）
            val chaptersDir = epubCacheDir.resolve("chapters")
            val assetsDir = epubCacheDir.resolve("assets")
            Files.createDirectories(chaptersDir)

            val extractedAssets = mutableMapOf<String, String>() // zipPath -> assetFileName
            val indexedChapters = mutableListOf<IndexedChapter>()
            var totalWordCount = 0L

            val seenPaths = mutableSetOf<String>()
            for ((rawLabel, zipPath) in tocEntries) {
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
                )
                if (content.isBlank()) continue

                val chIndex = indexedChapters.size
                val words = countVisibleChars(content)
                totalWordCount += words
                val cacheFile = chaptersDir.resolve("$chIndex.txt")
                Files.writeString(cacheFile, content, StandardCharsets.UTF_8)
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

            if (indexedChapters.isEmpty()) {
                val emptyText = "本书正文内容解析为空或为纯图片。"
                Files.writeString(chaptersDir.resolve("0.txt"), emptyText, StandardCharsets.UTF_8)
                indexedChapters.add(IndexedChapter(0, "正文", 0L, emptyText.length.toLong(), emptyText.length.toLong(), null))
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

    /** 按需从原始 EPUB 文件重建单章内容（当章节缓存被清理时调用）。 */
    fun readEpubChapterOnDemand(
        bookId: String,
        file: Path,
        chapterIndex: Int,
        epubHref: String,
        epubCacheDir: Path,
    ): String {
        val cacheFile = epubCacheDir.resolve("chapters").resolve("$chapterIndex.txt")
        if (Files.isRegularFile(cacheFile)) {
            return Files.readString(cacheFile, StandardCharsets.UTF_8)
        }
        val assetsDir = epubCacheDir.resolve("assets")
        val extractedAssets = mutableMapOf<String, String>()
        ZipFile(file.toFile(), StandardCharsets.UTF_8).use { zip ->
            val entryMap = LinkedHashMap<String, java.util.zip.ZipEntry>()
            val entriesEnum = zip.entries()
            while (entriesEnum.hasMoreElements()) {
                val e = entriesEnum.nextElement()
                if (!e.isDirectory) {
                    entryMap[normalizeZipPath(e.name)] = e
                }
            }
            fun readEntry(path: String): ByteArray? {
                val norm = normalizeZipPath(path)
                val e = entryMap[norm] ?: entryMap.entries.firstOrNull { it.key.equals(norm, ignoreCase = true) }?.value ?: return null
                if (e.size > MAX_EPUB_SINGLE_ENTRY_BYTES) return null
                return zip.getInputStream(e).use { it.readAllBytes() }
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
            )
            Files.createDirectories(cacheFile.parent)
            Files.writeString(cacheFile, content, StandardCharsets.UTF_8)
            return content
        }
    }

    private fun extractEpubHtmlWithImages(
        htmlBytes: ByteArray,
        fallbackTitle: String,
        chapterBaseDir: String,
        bookId: String,
        assetsDir: Path,
        extractedAssets: MutableMap<String, String>,
        readZipEntry: (String) -> ByteArray?,
    ): Pair<String, String> {
        val doc: Document = Jsoup.parse(String(htmlBytes, StandardCharsets.UTF_8))
        val title = fallbackTitle.ifBlank {
            doc.select("h1, h2, title").firstOrNull()?.text()?.trim()?.takeIf { it.isNotBlank() && it.length <= 50 }
                ?: "章节"
        }

        // 将正文图片提取至独立缓存目录，并用占位符保活过 Jsoup.text()
        val imgPlaceholders = mutableMapOf<String, String>()
        val imgElements = doc.select("img[src], image[xlink:href], image[href]")
        for (el in imgElements) {
            val rawSrc = el.attr("src").ifBlank { el.attr("xlink:href") }.ifBlank { el.attr("href") }.trim()
            if (rawSrc.isBlank() || rawSrc.startsWith("http://", true) || rawSrc.startsWith("https://", true) || rawSrc.startsWith("data:", true)) {
                continue
            }
            val decoded = runCatching { URLDecoder.decode(rawSrc.substringBefore('#').substringBefore('?'), "UTF-8") }
                .getOrDefault(rawSrc)
            val fullZipPath = normalizeZipPath(chapterBaseDir + decoded)
            val assetName = extractedAssets.getOrPut(fullZipPath) {
                val imgBytes = readZipEntry(fullZipPath) ?: return@getOrPut ""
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
                }
                fileName
            }
            if (assetName.isNotEmpty()) {
                val token = "[[LEGADO_EPUB_IMG_${imgPlaceholders.size}]]"
                imgPlaceholders[token] = "<img src=\"/api/local-library/epub-asset/$bookId/$assetName\">"
                el.after("\\n$token\\n")
            }
        }

        doc.select("script, style, link, meta, head, title").remove()
        doc.select("br").append("\\n")
        doc.select("p, div, h1, h2, h3, h4, h5, h6, tr, li, blockquote, section, article").prepend("\\n")
        val raw = doc.body()?.text() ?: doc.text()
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

    private fun countVisibleChars(text: String): Long {
        var count = 0L
        for (ch in text) {
            if (!ch.isWhitespace()) count++
        }
        return count
    }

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
