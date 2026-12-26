package com.chmouel.liseur.data.library

import android.net.Uri
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.ReadingProgress
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(sdk = [35], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class ProgressFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val folders = mutableListOf("content://docs/tree/a")
    private val books = mutableMapOf<String, Book>()
    private val progress = mutableListOf<ReadingProgress>()
    private val originals = mutableMapOf<String, ByteArray>()
    private val hashed = mutableListOf<String>()
    private val written = mutableListOf<Triple<String, String, JSONObject>>()
    private var refused: String? = null

    private fun progressFile(state: String = "state.json") = ProgressFile(
        stateFile = File(folder.root, state),
        folders = { folders },
        progress = { progress },
        book = books::get,
        original = { book ->
            hashed += book.title
            originals[book.url]?.inputStream()
        },
        write = { folder, name, content ->
            if (folder == refused) throw IOException("read only")
            written += Triple(folder, name, JSONObject(String(content)))
        },
        device = "Pixel",
    )

    private fun read(title: String, at: Double, on: Long, converted: Boolean = false, hiddenAt: Long? = null): Book {
        val file = File(folder.root, "$title.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("mimetype"))
            zip.write("application/epub+zip".toByteArray())
            if (converted) {
                zip.putNextEntry(ZipEntry("META-INF/mobi-partial-md5"))
                zip.write("0123456789abcdef0123456789abcdef".toByteArray())
            }
        }
        val book = Book(
            url = Uri.fromFile(file).toString(), title = title, author = null, coverPath = null, source = null,
            addedAt = 0, lastOpenedAt = null, hiddenAt = hiddenAt,
        )
        books[book.url] = book
        progress.removeAll { it.bookUrl == book.url }
        progress += ReadingProgress(
            bookUrl = book.url,
            locatorJson = """{"href":"OEBPS/ch%203.xhtml","locations":{"progression":0.25}}""",
            totalProgression = at,
            updatedAt = on,
        )
        return book
    }

    private fun lastBooks() = written.last().third.getJSONArray("books").let { all ->
        (0 until all.length()).map(all::getJSONObject)
    }

    @Test
    fun `a book is described by its file, place and date`() = runTest {
        originals[read("Dune", 0.42, on = 1_000).url] = "abc".toByteArray()

        assertTrue(progressFile().update())

        val (tree, name, content) = written.single()
        assertEquals("content://docs/tree/a", tree)
        assertTrue(name, name.matches(Regex("progress-[0-9a-f-]{36}\\.json")))
        assertEquals("reading-app-progress", content.getString("format"))
        assertEquals(1, content.getInt("version"))
        assertEquals("Pixel", content.getString("device"))
        val book = lastBooks().single()
        assertEquals("900150983cd24fb0d6963f7d28e17f72", book.getString("md5"))
        assertEquals("Dune", book.getString("title"))
        assertEquals(42, book.getInt("percent"))
        assertEquals(0.42, book.getDouble("fraction"), 0.0)
        assertFalse(book.has("converted"))
        assertEquals("1970-01-01T00:00:01Z", book.getString("lastRead"))
        assertFalse(book.getBoolean("finished"))
        assertEquals("OEBPS/ch 3.xhtml", book.getString("href"))
        assertEquals(0.25, book.getDouble("progression"), 0.0)
    }

    @Test
    fun `a MOBI goes by its original file, and has no place in a chapter`() = runTest {
        originals[read("Watched", 0.5, on = 2_000, converted = true).url] = "abc".toByteArray()
        read("By hand", 0.5, on = 1_000, converted = true)

        progressFile().update()

        val (watched, byHand) = lastBooks()
        assertEquals("900150983cd24fb0d6963f7d28e17f72", watched.getString("md5"))
        assertFalse(watched.has("href"))
        assertEquals("OEBPS/ch 3.xhtml", watched.getJSONObject("converted").getString("href"))
        assertTrue(byHand.isNull("md5"))
        assertFalse(byHand.has("href"))
    }

    @Test
    fun `hidden books are left out`() = runTest {
        originals[read("Hidden", 0.5, on = 1_000, hiddenAt = 5).url] = "abc".toByteArray()
        progressFile().update()
        assertTrue(lastBooks().isEmpty())
        assertTrue(hashed.isEmpty())
    }

    @Test
    fun `nothing is written or hashed again until something changes`() = runTest {
        originals[read("Dune", 0.42, on = 1_000).url] = "abc".toByteArray()
        progressFile().update()
        progressFile().update()
        assertEquals(1, written.size)

        read("Dune", 0.6, on = 2_000)
        progressFile().update()
        assertEquals(60, lastBooks().single().getInt("percent"))
        assertEquals(listOf("Dune"), hashed)
        assertEquals("the same install keeps its file", written[0].second, written[1].second)

        progressFile("another-device.json").update()
        assertNotEquals(written[0].second, written.last().second)
    }

    @Test
    fun `a folder that cannot be written does not hold up the others, and is tried again`() = runTest {
        originals[read("Dune", 0.42, on = 1_000).url] = "abc".toByteArray()
        folders += "content://docs/tree/b"
        refused = "content://docs/tree/a"
        assertFalse(progressFile().update())
        assertEquals(listOf("content://docs/tree/b"), written.map { it.first })

        refused = null
        assertTrue(progressFile().update())
        assertEquals(listOf("content://docs/tree/b", "content://docs/tree/a"), written.map { it.first })
    }

    @Test
    fun `the id is the one in the name, also when it is asked for first`() = runTest {
        val book = read("Dune", 0.42, on = 1_000)
        originals[book.url] = "abc".toByteArray()
        val id = progressFile().id()
        assertEquals("900150983cd24fb0d6963f7d28e17f72", progressFile().md5(book))

        progressFile().update()

        assertEquals("progress-$id.json", written.single().second)
        assertEquals(id, progressFile().id())
    }
}
