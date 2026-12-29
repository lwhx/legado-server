package io.legado.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalLibraryP0P1HardeningTest {
    @Test
    fun `forced UTF-16 is normalized to an endian aware scanner`() {
        val dir = Files.createTempDirectory("legado-utf16-hardening-")
        val file = dir.resolve("forced.txt")
        val text = "序章 开始\n天地初开\n第一章 旅途\n少年出发\n"
        Files.write(file, byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(StandardCharsets.UTF_16LE))

        val result = LocalLibraryParser.indexTxtFile(file, forcedEncoding = "UTF-16")

        assertEquals("UTF-16LE", result.encoding)
        assertEquals(2, result.chapters.size)
        val chapter = result.chapters[1]
        val content = LocalLibraryParser.readTxtChapter(file, chapter.startOffset, chapter.endOffset, result.encoding)
        assertTrue(content.contains("少年出发"))
    }

    @Test
    fun `on demand epub extraction preserves plus and enforces entry limits`() {
        val dir = Files.createTempDirectory("legado-epub-hardening-")
        val epub = dir.resolve("plus.epub")
        ZipOutputStream(Files.newOutputStream(epub)).use { zip ->
            zip.putNextEntry(ZipEntry("OEBPS/chapter+1.xhtml"))
            zip.write("<html><body><p>literal plus path</p></body></html>".toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
        val cache = dir.resolve("cache")
        val content = LocalLibraryParser.readEpubChapterOnDemand(
            bookId = "book-plus",
            file = epub,
            chapterIndex = 0,
            epubHref = "OEBPS/chapter+1.xhtml",
            epubCacheDir = cache,
            allowCacheWrite = false,
        )
        assertTrue(content.contains("literal plus path"))

        val oversized = dir.resolve("oversized.epub")
        ZipOutputStream(Files.newOutputStream(oversized)).use { zip ->
            zip.putNextEntry(ZipEntry("chapter.xhtml"))
            zip.write(ByteArray((LocalLibraryParser.MAX_EPUB_SINGLE_ENTRY_BYTES + 1).toInt()))
            zip.closeEntry()
        }
        var rejected = false
        try {
            LocalLibraryParser.readEpubChapterOnDemand(
                bookId = "book-too-large",
                file = oversized,
                chapterIndex = 0,
                epubHref = "chapter.xhtml",
                epubCacheDir = dir.resolve("cache-large"),
                allowCacheWrite = false,
            )
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("oversized EPUB entry must be rejected before unbounded allocation", rejected)
    }

    @Test
    fun `custom toc regex rejects oversized and nested backtracking patterns`() {
        assertTrue(LocalLibraryParser.validateTocRegex("(a+)+") != null)
        assertTrue(LocalLibraryParser.validateTocRegex("a".repeat(513)) != null)
        assertEquals(null, LocalLibraryParser.validateTocRegex("^第[0-9]+章"))
    }
}
