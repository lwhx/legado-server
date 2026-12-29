package io.legado.server

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * 本地小说只读完整性检测器（P2-15）：
 * - 识别缺失章节（跳号）、重复章节、空章节与疑似乱码；
 * - 严格只读诊断，仅输出提示报告，绝不修改任何原始小说文件或书籍元数据。
 */
object LocalLibraryIntegrityChecker {

    private const val MAX_REPORTED_ISSUES = 80
    private const val MAX_SAMPLE_CHAPTERS = 12
    private const val MAX_SAMPLE_BYTES_PER_CHAPTER = 4096L

    private val VOLUME_CHAPTER_RE = Regex(
        """第\s*([0-9零一二三四五六七八九十百千万两〇]+)\s*[卷部篇集].*?第\s*([0-9零一二三四五六七八九十百千万两〇]+)\s*[章回节]""",
        RegexOption.IGNORE_CASE,
    )
    private val CHAPTER_NUM_RE = Regex(
        """(?:第\s*([0-9零一二三四五六七八九十百千万两〇]+)\s*[章回节]|Chapter\s+([0-9]+))""",
        RegexOption.IGNORE_CASE,
    )
    private val SEGMENT_SUFFIX_RE = Regex("""\s*\(\d+/\d+\)\s*$""")
    private val MOJIBAKE_SIGNATURES = listOf("锟斤拷", "烫烫烫", "锘", "Ã©", "Ã¨", "â€œ", "â€", "æˆ‘", "çš„")

    private sealed class SampleReadResult {
        data class Ok(val text: String) : SampleReadResult()
        data class Unreadable(val reason: String) : SampleReadResult()
    }

    fun inspectBook(
        book: LocalLibraryBookItem,
        chapters: List<LocalLibraryStore.StoredChapter>,
        sourceFile: Path?,
        epubCacheDir: Path?,
        now: Long = System.currentTimeMillis(),
    ): LocalLibraryIntegrityReport {
        val issues = mutableListOf<LocalLibraryIntegrityIssue>()

        if (chapters.isEmpty()) {
            val detail = when (book.parseStatus) {
                "failed" -> "书籍解析失败且无章节目录，无法确认完整性"
                "missing" -> "原始文件缺失且无章节目录，无法确认完整性"
                else -> "书籍尚未解析或目录为空，无法确认完整性"
            }
            issues.add(
                LocalLibraryIntegrityIssue(
                    type = "unparsed",
                    severity = "warning",
                    detail = detail,
                )
            )
            return LocalLibraryIntegrityReport(
                bookId = book.id,
                title = book.title,
                encoding = book.encoding,
                totalChapters = 0,
                checkedSampleChapters = 0,
                attemptedSampleChapters = 0,
                unreadableSampleChapters = 0,
                status = "unparsed",
                statusMessage = detail,
                healthy = false,
                issues = issues,
                checkedAt = now,
            )
        }

        var missingCount = 0
        var duplicateCount = 0
        var emptyCount = 0
        var garbledCount = 0

        // 1. 缺失章节（按卷/章序号连续性检测）与重复章节检测
        val seenNormTitles = HashMap<String, Int>()
        val seenVolChapNums = HashMap<Pair<Long, Long>, Int>()
        var prevVolume: Long = -1L
        var prevChapNum: Long = -1L

        for (ch in chapters) {
            val isSegmentedPart = SEGMENT_SUFFIX_RE.containsMatchIn(ch.title)
            val normTitle = ch.title.trim().replace(Regex("\\s+"), " ").lowercase()

            // 空章节检测（基于已解析目录字数，绝不与样本读不到混淆）
            if (ch.wordCount <= 0L) {
                emptyCount++
                if (issues.size < MAX_REPORTED_ISSUES) {
                    issues.add(
                        LocalLibraryIntegrityIssue(
                            type = "empty_chapter",
                            severity = "warning",
                            chapterIndex = ch.chapterIndex,
                            chapterTitle = ch.title,
                            detail = "第 ${ch.chapterIndex + 1} 项「${ch.title}」正文为空（0 字）",
                        )
                    )
                }
            }

            // 重复标题检测（分段超长章带 (1/N)/(2/N) 后缀本身互不相同，不会被误判）
            val prevIdxByTitle = seenNormTitles.putIfAbsent(normTitle, ch.chapterIndex)
            if (prevIdxByTitle != null && normTitle.length >= 2 && normTitle != "正文" && normTitle != "章节") {
                duplicateCount++
                if (issues.size < MAX_REPORTED_ISSUES) {
                    issues.add(
                        LocalLibraryIntegrityIssue(
                            type = "duplicate_chapter",
                            severity = "warning",
                            chapterIndex = ch.chapterIndex,
                            chapterTitle = ch.title,
                            detail = "与第 ${prevIdxByTitle + 1} 项标题重复：「${ch.title}」",
                        )
                    )
                }
            }

            // 解析卷号/章号（仅针对非分段后续分片）
            val (volNum, chapNum) = parseVolumeAndChapterNumber(ch.title)
            if (chapNum != null && chapNum > 0L && !isSegmentedPart) {
                val effectiveVol = volNum ?: prevVolume.takeIf { it >= 0L } ?: 0L
                val key = effectiveVol to chapNum
                val prevNumIdx = seenVolChapNums.putIfAbsent(key, ch.chapterIndex)
                if (prevNumIdx != null && prevIdxByTitle == null) {
                    duplicateCount++
                    if (issues.size < MAX_REPORTED_ISSUES) {
                        issues.add(
                            LocalLibraryIntegrityIssue(
                                type = "duplicate_chapter",
                                severity = "warning",
                                chapterIndex = ch.chapterIndex,
                                chapterTitle = ch.title,
                                detail = "重复章号（第 $chapNum 章），先前出现在第 ${prevNumIdx + 1} 项",
                            )
                        )
                    }
                }

                if (prevChapNum > 0L && effectiveVol == prevVolume) {
                    val gap = chapNum - prevChapNum - 1L
                    if (gap in 1L..200L) {
                        missingCount += gap.toInt()
                        if (issues.size < MAX_REPORTED_ISSUES) {
                            val desc = if (gap == 1L) {
                                "疑似缺失第 ${prevChapNum + 1} 章（在「${ch.title}」之前）"
                            } else {
                                "疑似缺失第 ${prevChapNum + 1}～${chapNum - 1} 章（共 $gap 章，在「${ch.title}」之前）"
                            }
                            issues.add(
                                LocalLibraryIntegrityIssue(
                                    type = "missing_chapter",
                                    severity = "warning",
                                    chapterIndex = ch.chapterIndex,
                                    chapterTitle = ch.title,
                                    detail = desc,
                                )
                            )
                        }
                    }
                }
                prevVolume = effectiveVol
                prevChapNum = chapNum
            } else if (volNum != null && volNum != prevVolume) {
                prevVolume = volNum
                prevChapNum = -1L
            }
        }

        // 2. 疑似乱码检测（抽样只读检查，区分「读不到」与「空章」，绝不修改原始文件）
        val sampleIndices = pickSampleIndices(chapters.size, MAX_SAMPLE_CHAPTERS)
        val attemptedSamples = sampleIndices.size
        var checkedSamples = 0
        var unreadableSamples = 0
        val isEpub = book.format.equals("epub", ignoreCase = true)
        for (idx in sampleIndices) {
            val ch = chapters[idx]
            when (val sample = readChapterSampleReadOnly(book, ch, sourceFile, epubCacheDir, isEpub)) {
                is SampleReadResult.Unreadable -> {
                    unreadableSamples++
                    if (issues.size < MAX_REPORTED_ISSUES) {
                        issues.add(
                            LocalLibraryIntegrityIssue(
                                type = "unreadable_sample",
                                severity = "warning",
                                chapterIndex = ch.chapterIndex,
                                chapterTitle = ch.title,
                                detail = "「${ch.title}」无法读取样本（${sample.reason}）",
                            )
                        )
                    }
                }
                is SampleReadResult.Ok -> {
                    checkedSamples++
                    if (sample.text.isBlank()) continue
                    val reason = detectGarbledReason(sample.text)
                    if (reason != null) {
                        garbledCount++
                        if (issues.size < MAX_REPORTED_ISSUES) {
                            issues.add(
                                LocalLibraryIntegrityIssue(
                                    type = "garbled_text",
                                    severity = "error",
                                    chapterIndex = ch.chapterIndex,
                                    chapterTitle = ch.title,
                                    detail = "「${ch.title}」疑似乱码（$reason），可尝试切换编码或重新识别编码后重析",
                                )
                            )
                        }
                    }
                }
            }
        }

        val hasContentOrStructureIssues = missingCount > 0 || duplicateCount > 0 || emptyCount > 0 || garbledCount > 0
        val (status, healthy, statusMessage) = when {
            attemptedSamples > 0 && checkedSamples == 0 -> Triple(
                "uncheckable",
                false,
                "抽检的 $attemptedSamples 章均无法读取，无法确认正文完整性",
            )
            unreadableSamples > 0 -> Triple(
                "partial",
                false,
                "仅完成部分抽检（成功 $checkedSamples/$attemptedSamples 章，$unreadableSamples 章无法读取）",
            )
            hasContentOrStructureIssues -> Triple(
                "issues",
                false,
                "发现 ${issues.size} 条完整性异常提示",
            )
            else -> Triple(
                "healthy",
                true,
                "完整性正常（已抽检 $checkedSamples/$attemptedSamples 章）",
            )
        }

        return LocalLibraryIntegrityReport(
            bookId = book.id,
            title = book.title,
            encoding = book.encoding,
            totalChapters = chapters.size,
            checkedSampleChapters = checkedSamples,
            attemptedSampleChapters = attemptedSamples,
            unreadableSampleChapters = unreadableSamples,
            status = status,
            statusMessage = statusMessage,
            healthy = healthy,
            missingChapterCount = missingCount,
            duplicateChapterCount = duplicateCount,
            emptyChapterCount = emptyCount,
            garbledChapterCount = garbledCount,
            issues = issues,
            checkedAt = now,
        )
    }

    private fun readChapterSampleReadOnly(
        book: LocalLibraryBookItem,
        ch: LocalLibraryStore.StoredChapter,
        sourceFile: Path?,
        epubCacheDir: Path?,
        isEpub: Boolean,
    ): SampleReadResult {
        return try {
            if (isEpub) {
                val cached = epubCacheDir?.resolve("chapters")?.resolve("${ch.chapterIndex}.txt")
                if (cached != null && Files.isRegularFile(cached)) {
                    SampleReadResult.Ok(Files.readString(cached, StandardCharsets.UTF_8).take(2000))
                } else if (sourceFile != null && Files.isRegularFile(sourceFile) && !ch.epubHref.isNullOrBlank()) {
                    // 缓存可能被 LRU 清理，完整性检查必须回退到原 EPUB 的只读按需提取。
                    val text = LocalLibraryParser.readEpubChapterOnDemand(
                        bookId = book.id,
                        file = sourceFile,
                        chapterIndex = ch.chapterIndex,
                        epubHref = ch.epubHref,
                        epubCacheDir = epubCacheDir ?: sourceFile.parent.resolve(".epub-cache-${book.id}"),
                        expectedVersion = ch.fileVersion,
                        allowCacheWrite = false,
                    )
                    SampleReadResult.Ok(text.take(2000))
                } else {
                    SampleReadResult.Unreadable("EPUB 原始文件或章节路径不存在")
                }
            } else {
                if (sourceFile == null || !Files.isRegularFile(sourceFile)) {
                    return SampleReadResult.Unreadable("原始小说文件缺失或暂不可访问")
                }
                val end = minOf(ch.endOffset, ch.startOffset + MAX_SAMPLE_BYTES_PER_CHAPTER)
                if (end <= ch.startOffset) return SampleReadResult.Ok("")
                val text = LocalLibraryParser.readTxtChapter(
                    file = sourceFile,
                    startOffset = ch.startOffset,
                    endOffset = end,
                    encoding = ch.encoding ?: book.encoding.ifBlank { "UTF-8" },
                )
                SampleReadResult.Ok(text)
            }
        } catch (e: Throwable) {
            SampleReadResult.Unreadable(e.message ?: e.javaClass.simpleName)
        }
    }

    internal fun detectGarbledReason(text: String): String? {
        if (text.isBlank()) return null
        val sig = MOJIBAKE_SIGNATURES.firstOrNull { text.contains(it) }
        if (sig != null) return "包含典型编码错乱特征「$sig」"

        var totalNonWs = 0
        var replacementChars = 0
        var controlChars = 0
        var suspiciousChars = 0

        for (ch in text) {
            if (ch.isWhitespace()) continue
            totalNonWs++
            val code = ch.code
            when {
                ch == '\uFFFD' -> replacementChars++
                (code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') || code == 0x7F -> controlChars++
                code in 0x0080..0x00FF || code in 0xFF61..0xFF9F || code in 0xE000..0xF8FF -> suspiciousChars++
            }
        }
        if (totalNonWs == 0) return null
        if (replacementChars >= 2 || (replacementChars > 0 && replacementChars.toDouble() / totalNonWs >= 0.005)) {
            return "检测到 $replacementChars 个替换字符（）"
        }
        if (controlChars >= 3) {
            return "检测到 $controlChars 个异常控制字符"
        }
        if (totalNonWs >= 20 && suspiciousChars.toDouble() / totalNonWs >= 0.12) {
            return "异常扩展/私有区字符占比过高（${(suspiciousChars * 100 / totalNonWs)}%）"
        }
        return null
    }

    private fun pickSampleIndices(total: Int, maxSamples: Int): List<Int> {
        if (total <= 0) return emptyList()
        if (total <= maxSamples) return (0 until total).toList()
        val result = LinkedHashSet<Int>()
        for (i in 0 until maxSamples) {
            val idx = ((i.toLong() * (total - 1)) / (maxSamples - 1)).toInt().coerceIn(0, total - 1)
            result.add(idx)
        }
        return result.toList()
    }

    internal fun parseVolumeAndChapterNumber(title: String): Pair<Long?, Long?> {
        val clean = SEGMENT_SUFFIX_RE.replace(title.trim(), "")
        VOLUME_CHAPTER_RE.find(clean)?.let { m ->
            val vol = parseChineseOrArabicNumber(m.groupValues[1])
            val ch = parseChineseOrArabicNumber(m.groupValues[2])
            if (ch != null) return vol to ch
        }
        CHAPTER_NUM_RE.find(clean)?.let { m ->
            val raw = m.groupValues[1].ifBlank { m.groupValues[2] }
            val ch = parseChineseOrArabicNumber(raw)
            if (ch != null) return null to ch
        }
        return null to null
    }

    internal fun parseChineseOrArabicNumber(raw: String): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        s.toLongOrNull()?.let { return it }

        var total = 0L
        var section = 0L
        var number = 0L
        var matchedAny = false

        for (ch in s) {
            val digit = when (ch) {
                '零', '〇' -> 0L
                '一' -> 1L
                '二', '两' -> 2L
                '三' -> 3L
                '四' -> 4L
                '五' -> 5L
                '六' -> 6L
                '七' -> 7L
                '八' -> 8L
                '九' -> 9L
                else -> -1L
            }
            if (digit >= 0L) {
                number = digit
                matchedAny = true
                continue
            }
            when (ch) {
                '十' -> {
                    matchedAny = true
                    section += (if (number == 0L) 1L else number) * 10L
                    number = 0L
                }
                '百' -> {
                    matchedAny = true
                    section += (if (number == 0L) 1L else number) * 100L
                    number = 0L
                }
                '千' -> {
                    matchedAny = true
                    section += (if (number == 0L) 1L else number) * 1000L
                    number = 0L
                }
                '万' -> {
                    matchedAny = true
                    section = (section + number).let { if (it == 0L) 1L else it } * 10000L
                    total += section
                    section = 0L
                    number = 0L
                }
                else -> return null
            }
        }
        return if (matchedAny) total + section + number else null
    }
}
