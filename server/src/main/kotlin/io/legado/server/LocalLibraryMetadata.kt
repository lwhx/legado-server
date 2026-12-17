package io.legado.server

/**
 * 智能书名、作者、分类、版本识别器。
 *
 * 支持常见中文小说命名：
 * - `《遮天》作者：辰东.txt`
 * - `遮天 - 辰东.txt`
 * - `遮天_辰东.txt`
 * - `[玄幻]遮天（全本）.txt`
 * - `《遮天》辰东著.epub`
 * - `遮天（精校版）.txt`
 * - `遮天.txt`
 *
 * 识别优先级（由调用方按顺序合成）：
 * 1. 用户手动修改的信息（`manual_edited = 1` 永不被扫描覆盖）
 * 2. EPUB 内置元数据
 * 3. 文件名识别
 * 4. TXT 文件开头信息
 * 5. 所属文件夹名称
 */
object LocalLibraryMetadata {

    data class ExtractedMeta(
        val title: String,
        val author: String = "",
        val category: String = "",
        val versionTag: String = "",
    )

    private val VERSION_TAGS = listOf(
        "精校全本", "精校无错版", "精校版", "精校", "无错版", "无错", "校对版",
        "高清版", "完整版", "未删减版", "未删减", "典藏版", "珍藏版", "出版版",
        "实体版", "番外全", "含番外", "全本", "完结", "完本", "大结局",
    )

    private val NOISE_PATTERNS = listOf(
        Regex("""(?i)\btxt\s*下载\b"""),
        Regex("""(?i)\bepub\s*下载\b"""),
        Regex("""(?i)电子书下载|免费下载|全集下载|小说下载|txt全集|txt全本"""),
        Regex("""(?i)\b\d+(?:\.\d+)?\s*(?:kb|mb|gb|m|k)\b"""),
        Regex("""[\(\[（【]\s*(?:完结|全本|完本|精校版?|无错版?|高清版?|校对版?|完整版?|未删减版?|典藏版?|珍藏版?|含番外|番外全|txt下载|免费下载|\d+(?:\.\d+)?\s*[kmg]b?)\s*[\)\]）】]""", RegexOption.IGNORE_CASE),
    )

    private val CATEGORY_PREFIX_RE = Regex("""^[\[\(【（]([^\]\)】）]{1,12})[\]\)】）]\s*(.+)$""")
    private val BOOK_BRACKET_AUTHOR_RE = Regex("""^[《【](.+?)[》】]\s*(?:作者[:：\s]*|by\s+)?([^\s_\(\)\[\]《》【】（）\-—]+?)(?:著|作品)?$""", RegexOption.IGNORE_CASE)
    private val EXPLICIT_AUTHOR_RE = Regex("""(?:作者|著|by)[:：\s]+([^\s_\(\)\[\]《》【】（）\-—/\\]+?)(?:著)?$""", RegexOption.IGNORE_CASE)
    private val DASH_SPLIT_RE = Regex("""^(.+?)\s*[-—–_]\s*([^\s_\(\)\[\]《》【】（）\-—]+?)(?:著)?$""")
    private val PAREN_AUTHOR_RE = Regex("""^(.+?)\s*[\(（](?:作者[:：\s]*)?([^\(\)（）]{1,20})[\)）]$""")

    /** 从文件名解析书名、作者、分类、版本标签。 */
    fun parseFilename(filename: String, folderCategory: String = ""): ExtractedMeta {
        var stem = filename.substringBeforeLast('.').trim()
        var category = ""
        var versionTag = ""
        var author = ""

        // 1. 提取版本标签（如 精校版 / 全本 / 无错版）
        for (tag in VERSION_TAGS) {
            if (stem.contains(tag, ignoreCase = true)) {
                if (versionTag.isEmpty()) versionTag = tag
            }
        }

        // 2. 提取开头中括号分类，如 `[玄幻]遮天（全本）`
        CATEGORY_PREFIX_RE.find(stem)?.let { m ->
            val candidate = m.groupValues[1].trim()
            val rest = m.groupValues[2].trim()
            if (rest.isNotBlank() && !VERSION_TAGS.any { it.equals(candidate, ignoreCase = true) }) {
                category = candidate
                stem = rest
            }
        }

        // 3. 清理干扰词（完结/全本/精校版/TXT下载/大小标记）
        for (re in NOISE_PATTERNS) {
            stem = re.replace(stem, " ")
        }
        stem = stem.replace(Regex("""\s+"""), " ").trim()

        // 4. 识别书名与作者
        val title: String = when {
            BOOK_BRACKET_AUTHOR_RE.matches(stem) -> {
                val m = BOOK_BRACKET_AUTHOR_RE.find(stem)!!
                author = cleanAuthor(m.groupValues[2])
                cleanTitle(m.groupValues[1])
            }
            EXPLICIT_AUTHOR_RE.containsMatchIn(stem) -> {
                val m = EXPLICIT_AUTHOR_RE.find(stem)!!
                author = cleanAuthor(m.groupValues[1])
                cleanTitle(stem.removeRange(m.range))
            }
            DASH_SPLIT_RE.matches(stem) -> {
                val m = DASH_SPLIT_RE.find(stem)!!
                val left = cleanTitle(m.groupValues[1])
                val right = cleanAuthor(m.groupValues[2])
                if (left.isNotBlank() && right.isNotBlank() && !isNoiseToken(right)) {
                    author = right
                    left
                } else {
                    cleanTitle(stem)
                }
            }
            PAREN_AUTHOR_RE.matches(stem) -> {
                val m = PAREN_AUTHOR_RE.find(stem)!!
                val left = cleanTitle(m.groupValues[1])
                val right = cleanAuthor(m.groupValues[2])
                if (left.isNotBlank() && right.isNotBlank() && !isNoiseToken(right)) {
                    author = right
                    left
                } else {
                    cleanTitle(stem)
                }
            }
            else -> cleanTitle(stem)
        }

        val resolvedCategory = category.ifBlank { folderCategory.trim() }
        val finalTitle = title.ifBlank { cleanTitle(filename.substringBeforeLast('.')) }.ifBlank { "未命名书籍" }

        return ExtractedMeta(
            title = finalTitle,
            author = author,
            category = resolvedCategory,
            versionTag = versionTag,
        )
    }

    private val HEADER_TITLE_RE = Regex("""^(?:书名|小说名|作品名|名称)[:：\s]+(.{1,60})$""")
    private val HEADER_AUTHOR_RE = Regex("""^(?:作者|著|原作者|文)[:：\s]+(.{1,30})$""")
    private val HEADER_INTRO_RE = Regex("""^(?:简介|内容简介|作品简介|文案)[:：\s]*(.*)$""")

    /** 从 TXT 开头前若干行中提取书名、作者、简介（低优先级兜底）。 */
    fun extractFromTxtHeader(headText: String): Triple<String?, String?, String?> {
        if (headText.isBlank()) return Triple(null, null, null)
        val lines = headText.lineSequence().take(40).map { it.trim() }.filter { it.isNotEmpty() }.toList()
        var title: String? = null
        var author: String? = null
        var intro: String? = null
        var inIntro = false
        val introBuf = StringBuilder()

        for (line in lines) {
            if (line.length > 120 && !inIntro) continue
            HEADER_TITLE_RE.find(line)?.let { m ->
                val v = cleanTitle(m.groupValues[1])
                if (v.isNotBlank() && title == null) title = v
                inIntro = false
                continue
            }
            HEADER_AUTHOR_RE.find(line)?.let { m ->
                val v = cleanAuthor(m.groupValues[1])
                if (v.isNotBlank() && author == null) author = v
                inIntro = false
                continue
            }
            HEADER_INTRO_RE.find(line)?.let { m ->
                inIntro = true
                val first = m.groupValues[1].trim()
                if (first.isNotEmpty()) introBuf.append(first)
                continue
            }
            if (inIntro) {
                if (line.startsWith("第") && (line.contains("章") || line.contains("回") || line.contains("节"))) {
                    break
                }
                if (introBuf.length < 400) {
                    if (introBuf.isNotEmpty()) introBuf.append("\n")
                    introBuf.append(line)
                } else {
                    break
                }
            }
        }
        if (introBuf.isNotEmpty()) {
            intro = introBuf.toString().trim().take(500)
        }
        return Triple(title, author, intro)
    }

    /** 根据相对路径推导所属文件夹分类名（一级目录名或层级路径）。 */
    fun categoryFromRelativePath(relativePath: String): String {
        val norm = relativePath.replace('\\', '/').trim('/')
        if (!norm.contains('/')) return ""
        return norm.substringBeforeLast('/').trim('/')
    }

    /** 标准化用于疑似重复比对的书名。 */
    fun normalizeForMatch(raw: String): String {
        return raw.lowercase()
            .replace(Regex("""[\s《》【】\[\]\(\)（）\-—_·,，.。!！?？:：;；'"]+"""), "")
    }

    private fun cleanTitle(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("""^[《【\[(（]+"""), "")
        s = s.replace(Regex("""[》】\])）]+$"""), "")
        for (tag in VERSION_TAGS) {
            s = s.replace(Regex("""[\s\-_]*$tag$""", RegexOption.IGNORE_CASE), "")
        }
        return s.replace(Regex("""\s+"""), " ").trim(' ', '-', '_', '—')
    }

    private fun cleanAuthor(raw: String): String {
        val s = raw.trim()
            .removePrefix("作者").removePrefix("著").removePrefix("：").removePrefix(":")
            .removeSuffix("著").removeSuffix("作品")
            .trim(' ', '-', '_', '—', '《', '》', '【', '】', '[', ']', '(', ')', '（', '）')
        if (s.length > 30 || isNoiseToken(s)) return ""
        return s
    }

    private fun isNoiseToken(token: String): Boolean {
        val t = token.trim()
        if (t.isEmpty()) return true
        if (VERSION_TAGS.any { it.equals(t, ignoreCase = true) }) return true
        if (Regex("""(?i)^(?:\d+(?:\.\d+)?\s*[kmg]b?|txt|epub|down|download)$""").matches(t)) return true
        return false
    }
}
