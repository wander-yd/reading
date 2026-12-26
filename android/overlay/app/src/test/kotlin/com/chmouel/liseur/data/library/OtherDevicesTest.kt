package com.chmouel.liseur.data.library

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.LiseurDatabase
import com.chmouel.liseur.reader.progress.BookPositions
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(sdk = [35], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class OtherDevicesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val files = mutableMapOf<String, MutableMap<String, ByteArray>>()
    private var now = 100_000L
    private lateinit var db: LiseurDatabase
    private lateinit var devices: OtherDevices
    private lateinit var book: Book

    @Before
    fun open() = runTest {
        db = Room.inMemoryDatabaseBuilder(context, LiseurDatabase::class.java).allowMainThreadQueries().build()
        devices = OtherDevices(
            folders = { files.keys.toList() },
            files = { files.getValue(it).ifEmpty { throw IOException("gone") } },
            ownId = { "own" },
            md5 = { MD5 },
            bookDao = db.bookDao(),
            progressDao = db.readingProgressDao(),
            finishedState = FinishedState(db.bookDao(), db.readingProgressDao()),
            stateFile = File(folder.root, "state/other.json"),
            inTransaction = { work -> db.withTransaction { work() } },
            now = { now },
        )
        book = Book(
            url = Uri.fromFile(epub()).toString(), title = "Dune", author = null, coverPath = null, source = null,
            addedAt = 0, lastOpenedAt = null,
        )
        db.bookDao().upsert(book)
    }

    @After
    fun close() = db.close()

    private fun epub(): File {
        val file = File(folder.root, "book.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
            }
            entry("mimetype", "application/epub+zip")
            entry("META-INF/container.xml", """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            entry("OEBPS/book.opf", """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">x</dc:identifier><dc:title>Dune</dc:title><dc:language>en</dc:language></metadata><manifest><item id="a" href="ch%201.xhtml" media-type="application/xhtml+xml"/><item id="b" href="ch%202.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
            for (n in 1..2) {
                entry("OEBPS/ch $n.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>x</title></head><body><p>${(1..9000).joinToString(" ") { "w$it" }}</p></body></html>""")
            }
        }
        return file
    }

    private fun entry(lastRead: Long, percent: Int = 50, md5: String = MD5) = JSONObject()
        .put("md5", md5).put("title", "Dune").put("percent", percent)
        .put("lastRead", Instant.ofEpochMilli(lastRead).toString()).put("finished", false)

    private fun file(name: String, vararg books: JSONObject, tree: String = "a", version: Int = 1) {
        val content = JSONObject().put("format", "reading-app-progress").put("version", version).put("books", JSONArray(books))
        files.getOrPut(tree) { mutableMapOf() }[name] = content.toString().toByteArray()
    }

    private suspend fun readHere(at: Long) = db.readingProgressDao().recordLocal(
        book.url, """{"href":"here"}""", 0.9, null, null, null, null, "Reading", at,
    )

    private suspend fun locate(place: OtherPlace): Locator {
        val httpClient = DefaultHttpClient()
        val assets = AssetRetriever(context.contentResolver, httpClient)
        val opener = PublicationOpener(
            DefaultPublicationParser(context, httpClient = httpClient, assetRetriever = assets, pdfFactory = null),
        )
        val publication = opener.open(assets.retrieve(AbsoluteUrl(book.url)!!).getOrNull()!!, allowUserInteraction = false).getOrNull()!!
        return place.locate(publication, BookPositions.of(publication))!!
    }

    @Test
    fun `the latest reading of the other devices counts, not the furthest`() = runTest {
        file("progress-kindle.json", entry(5_000, percent = 80), entry(9_000, md5 = "f".repeat(32)))
        file("progress-pc.json", entry(6_000, percent = 20), tree = "b")
        file("progress-own.json", entry(8_000))
        file("progress-new.json", entry(9_000), version = 2)
        files.getValue("a")["progress-half.json"] = """{"format":"reading-app-pro""".toByteArray()
        files["c"] = mutableMapOf()

        assertEquals(0.2, devices.newer(book.url)!!.fraction, 0.0)
        readHere(5_999)
        assertEquals(6_000L, devices.newer(book.url)!!.lastRead)
        readHere(6_000)
        assertNull(devices.newer(book.url))
    }

    @Test
    fun `a place taken over keeps its date`() = runTest {
        file("progress-pc.json", entry(6_000).put("href", "OEBPS/ch 2.xhtml").put("progression", 0.5))
        readHere(5_000)
        val place = devices.newer(book.url)!!
        val target = locate(place)
        assertEquals("OEBPS/ch%202.xhtml", target.href.toString())
        assertEquals(0.75, target.locations.totalProgression!!, 0.05)

        assertTrue(devices.take(book.url, place, target))

        val row = db.readingProgressDao().get(book.url)!!
        assertEquals(6_000L, row.readAt)
        assertEquals(0.5, JSONObject(row.locatorJson).getJSONObject("locations").getDouble("progression"), 0.0)
        assertNull("the same place is not newer than itself", devices.newer(book.url))
        assertFalse(devices.take(book.url, place, target))
    }

    @Test
    fun `without a chapter that is in the book, the share of the whole book counts`() = runTest {
        file("progress-kindle.json", entry(6_000, percent = 25).put("href", "gone.xhtml").put("progression", 0.9))
        val target = locate(devices.newer(book.url)!!)
        assertEquals("OEBPS/ch%201.xhtml", target.href.toString())
        assertEquals(0.25, target.locations.totalProgression!!, 0.001)

        file("progress-kindle.json", entry(6_000, percent = 25).put("fraction", 0.256))
        assertEquals(0.256, devices.newer(book.url)!!.fraction, 0.0)
    }

    @Test
    fun `a book marked unread starts over`() = runTest {
        readHere(5_000)
        file("progress-pc.json", entry(6_000))
        val finished = FinishedState(db.bookDao(), db.readingProgressDao())
        finished.setFinished(book.url, false)
        assertNull(devices.newer(book.url))
    }

    @Test
    fun `an open book is only moved for its reader, and not after reading on`() = runTest {
        file("progress-pc.json", entry(6_000))
        val place = devices.newer(book.url)!!
        val target = locate(place)
        db.readingProgressDao().openBooks.enter(book.url)

        assertFalse(devices.take(book.url, place, target))
        assertTrue(devices.take(book.url, place, target, forReader = true))
        readHere(7_000)
        assertFalse(devices.take(book.url, place, target, forReader = true))
    }

    @Test
    fun `a clock that is ahead wins once`() = runTest {
        file("progress-kindle.json", entry(900_000))
        val place = devices.newer(book.url)!!
        assertEquals(now, place.lastRead)
        assertTrue(devices.take(book.url, place, locate(place)))

        now += 1_000
        readHere(now)
        now += 1_000
        assertNull(devices.newer(book.url))

        file("progress-kindle.json", entry(901_000))
        assertNotNull(devices.newer(book.url))
    }

    private companion object {
        val MD5 = "0123456789abcdef0123456789abcdef"
    }
}
