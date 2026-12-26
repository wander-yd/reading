package com.chmouel.liseur.data.mobi

import com.chmouel.liseur.domain.BookFingerprints
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Random
import java.util.TimeZone
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The books come from `android/tools/make_mobi_fixtures.py`: 225 numbered paragraphs in six chapters. */
class MobiToEpubTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the old format becomes one file per chapter with all of its text`() = assertBook("mobi6.mobi", "測試書", "測試作者", "第1章")

    @Test
    fun `the newer format keeps its own files`() = assertBook("kf8.azw3", "測試書", "測試作者", "第1章")

    @Test
    fun `a file with both formats gives the text once`() = assertBook("both.mobi", "測試書", "測試作者", "第1章")

    @Test
    fun `Chinese in GBK is read although the header says Windows-1252`() = assertBook("gbk.mobi", "测试书", "测试作者", "第1章")

    @Test
    fun `every file is well-formed and every link leads somewhere`() {
        for (name in READABLE) {
            val files = unzip(convert(name))
            val pages = files.filterKeys { it.endsWith(".xhtml") }.mapKeys { it.key.substringAfterLast('/') }
            val ids = pages.mapValues { (_, page) -> ID.findAll(page.decodeToString()).map { it.groupValues[1] }.toSet() }
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            files.filterKeys { it.endsWith(".xhtml") || it.endsWith(".opf") }.values.forEach { factory.newDocumentBuilder().parse(it.inputStream()) }

            var links = 0
            for ((page, content) in pages) {
                for (match in LINK.findAll(content.decodeToString())) {
                    val (file, id) = match.destructured
                    links++
                    assertTrue("$name: $page links to ${match.value}", id in ids[file.ifEmpty { page }].orEmpty())
                }
                for (match in IMAGE.findAll(content.decodeToString())) {
                    assertTrue("$name: ${match.value}", "OEBPS/${match.groupValues[1]}" in files)
                }
            }
            assertTrue("$name has links", links >= 6 + 225 / 20)
        }
    }

    @Test
    fun `the EPUB remembers what KOReader calls the MOBI`() {
        for (name in READABLE) {
            assertEquals(BookFingerprints.partialMd5(fixture(name)), convert(name).inputStream().use(MobiToEpub::sourcePartialMd5))
        }
        assertNull(fixture("mobi6.mobi").inputStream().use(MobiToEpub::sourcePartialMd5))
        assertNull(ByteArray(0).inputStream().use(MobiToEpub::sourcePartialMd5))
    }

    @Test
    fun `the same MOBI always gives the same bytes`() {
        val zone = TimeZone.getDefault()
        try {
            val books = listOf("UTC", "Asia/Taipei", "America/New_York").map {
                TimeZone.setDefault(TimeZone.getTimeZone(it))
                convert("both.mobi")
            }
            assertArrayEquals(books[0], books[1])
            assertArrayEquals(books[0], books[2])
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun `a protected book is turned away as one`() {
        try {
            convert("protected.mobi")
            fail("it was converted")
        } catch (e: MobiException) {
            assertTrue(e.isProtected)
        }
    }

    @Test
    fun `only a MOBI is taken for one`() {
        assertTrue(fixture("mobi6.mobi").inputStream().use(MobiToEpub::isMobi))
        assertTrue(fixture("kf8.azw3").inputStream().use(MobiToEpub::isMobi))
        assertFalse(convert("mobi6.mobi").inputStream().use(MobiToEpub::isMobi))
        assertFalse("short".byteInputStream().use(MobiToEpub::isMobi))
    }

    @Test
    fun `a damaged file is refused or converted, never a crash`() {
        val random = Random(1)
        val books = READABLE.map { fixture(it).readBytes() }
        val damaged = folder.newFile()
        repeat(200) { round ->
            val book = books[round % books.size].copyOf()
            repeat(4) { book[random.nextInt(if (random.nextBoolean()) 2000 else book.size)] = random.nextInt(256).toByte() }
            damaged.writeBytes(if (round % 10 == 0) book.copyOf(random.nextInt(book.size)) else book)
            try {
                MobiToEpub.convert(damaged, ByteArrayOutputStream())
            } catch (_: MobiException) {
                // Refused.
            }
        }
    }

    private fun assertBook(name: String, title: String, author: String, chapter: String) {
        val files = unzip(convert(name))
        val opf = files.getValue("OEBPS/content.opf").decodeToString()
        assertTrue(opf, "<dc:title>$title</dc:title>" in opf)
        assertTrue(opf, "<dc:creator>$author</dc:creator>" in opf)
        assertTrue(opf, "<dc:language>zh</dc:language>" in opf)
        assertTrue(opf, "properties=\"cover-image\"" in opf)

        val nav = files.getValue("OEBPS/nav.xhtml").decodeToString()
        assertEquals(6, nav.split("<li>").size - 1)
        assertTrue(nav, ">$chapter</a>" in nav)

        val parts = files.filterKeys { it.startsWith("OEBPS/part") }.toSortedMap().values.map { it.decodeToString() }
        assertTrue("${parts.size} parts", parts.size in 6..8)
        val numbers = parts.flatMap { part -> NUMBER.findAll(part).map { it.groupValues[1].toInt() } }
        assertEquals((1..225).toList(), numbers)
        assertFalse(parts.any { '\uFFFD' in it })
    }

    private fun fixture(name: String): File = File(folder.root, name).also { file ->
        if (!file.exists()) {
            val source: InputStream = requireNotNull(javaClass.getResourceAsStream("/mobi/$name")) { "no $name" }
            source.use { input -> file.outputStream().use { input.copyTo(it) } }
        }
    }

    private fun convert(name: String): ByteArray =
        ByteArrayOutputStream().also { MobiToEpub.convert(fixture(name), it) }.toByteArray()

    private fun unzip(epub: ByteArray): Map<String, ByteArray> = ZipInputStream(epub.inputStream()).use { zip ->
        generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
    }

    private companion object {
        val READABLE = listOf("mobi6.mobi", "kf8.azw3", "both.mobi", "gbk.mobi")
        val NUMBER = Regex("【(\\d{4})】")
        val ID = Regex("\\sid=\"([^\"]+)\"")
        val LINK = Regex("<a [^>]*href=\"([^\":#]*)#([^\"]+)\"")
        val IMAGE = Regex("<img [^>]*src=\"([^\"]+)\"")
    }
}
