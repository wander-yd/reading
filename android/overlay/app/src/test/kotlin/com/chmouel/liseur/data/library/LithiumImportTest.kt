package com.chmouel.liseur.data.library

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.LiseurDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.readium.r2.shared.util.AbsoluteUrl
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(sdk = [35], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class LithiumImportTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: LiseurDatabase
    private lateinit var importer: LithiumImport

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, LiseurDatabase::class.java).allowMainThreadQueries().build()
        val httpClient = DefaultHttpClient()
        val assets = AssetRetriever(context.contentResolver, httpClient)
        val opener = PublicationOpener(
            DefaultPublicationParser(context, httpClient = httpClient, assetRetriever = assets, pdfFactory = null),
        )
        importer = LithiumImport(
            context = context,
            bookDao = db.bookDao(),
            progressDao = db.readingProgressDao(),
            finishedState = FinishedState(db.bookDao(), db.readingProgressDao()),
            open = { book ->
                assets.retrieve(AbsoluteUrl(book.url)!!).getOrNull()
                    ?.let { opener.open(it, allowUserInteraction = false).getOrNull() }
            },
            inTransaction = { work -> db.withTransaction { work() } },
        )
    }

    @After
    fun close() = db.close()

    private data class Entry(val md5: String, val chapter: String, val position: Double, val lastOpened: Long)

    private fun message(vararg fields: Pair<Int, Any>) = ByteArrayOutputStream().apply {
        fun varint(value: Long) {
            var left = value
            while (left >= 0x80) {
                write((left and 0x7f or 0x80).toInt())
                left = left ushr 7
            }
            write(left.toInt())
        }
        for ((number, value) in fields) {
            when (value) {
                is Long -> {
                    varint(number * 8L)
                    varint(value)
                }
                is ByteArray -> {
                    varint(number * 8L + 2)
                    varint(value.size.toLong())
                    write(value)
                }
            }
        }
    }.toByteArray()

    private fun zip(file: File, entries: List<Pair<String, ByteArray>>): File {
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                // Stored, so that a chapter's length is what the positions count.
                zip.putNextEntry(
                    ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    },
                )
                zip.write(bytes)
            }
        }
        return file
    }

    private fun backup(vararg entries: Entry): Uri {
        val books = entries.map {
            val position = JSONObject().put("position", it.position).put("url", it.chapter).toString()
            3 to message(1 to it.md5.toByteArray(), 2 to position.toByteArray(), 4 to 7L, 5 to it.lastOpened)
        }
        val data = message(1 to 26L, *books.toTypedArray())
        return Uri.fromFile(zip(File(folder.root, "Lithium.libak"), listOf("data" to data)))
    }

    /** A book of four chapters of the same length, on the shelf. Its MD5 comes with it. */
    private suspend fun shelve(name: String): Pair<Book, String> {
        val chapters = (1..4).map { "ch $it.xhtml" }
        val items = chapters.indices.joinToString("") {
            """<item id="c$it" href="ch%20${it + 1}.xhtml" media-type="application/xhtml+xml"/>"""
        }
        val spine = chapters.indices.joinToString("") { """<itemref idref="c$it"/>""" }
        val file = zip(
            File(folder.root, "$name.epub"),
            listOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
                "OEBPS/book.opf" to """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">$name</dc:identifier><dc:title>$name</dc:title><dc:language>en</dc:language></metadata><manifest>$items</manifest><spine>$spine</spine></package>""",
            ).map { (path, text) -> path to text.toByteArray() } + chapters.map {
                "OEBPS/$it" to """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>x</title></head><body><p>${"word ".repeat(8000)}</p></body></html>""".toByteArray()
            },
        )
        val book = Book(
            url = Uri.fromFile(file).toString(), title = name, author = null, coverPath = null, source = null,
            addedAt = 0, lastOpenedAt = null,
        )
        db.bookDao().upsert(book)
        val md5 = MessageDigest.getInstance("MD5").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        return book to md5
    }

    @Test
    fun `a book goes to the place Lithium left it, dated as it was read`() = runTest {
        val (book, md5) = shelve("Dune")

        importer.import(
            backup(
                Entry(md5.uppercase(), "OEBPS/ch 1.xhtml", 0.1, lastOpened = 1_000),
                Entry(md5, "OEBPS/ch 3.xhtml", 0.5, lastOpened = 5_000),
                Entry("e".repeat(32), "x.xhtml", 0.5, lastOpened = 5_000),
                Entry("f".repeat(32), "x.xhtml", 0.0, lastOpened = 0),
            ),
        )

        assertEquals(LithiumImportState.Done(listOf("Dune"), emptyList(), emptyList(), missing = 1), importer.state.value)
        val row = db.readingProgressDao().get(book.url)!!
        val locator = JSONObject(row.locatorJson)
        assertEquals("OEBPS/ch%203.xhtml", locator.getString("href"))
        assertEquals(0.5, locator.getJSONObject("locations").getDouble("progression"), 0.0)
        assertEquals(0.625, row.totalProgression!!, 0.02)
        assertEquals(5_000L, row.readAt ?: row.updatedAt)
        assertEquals("Reading", row.status)
    }

    @Test
    fun `later reading here is kept, and earlier reading is not`() = runTest {
        val (book, md5) = shelve("Dune")
        val dao = db.readingProgressDao()
        suspend fun readHere(at: Long) =
            dao.recordLocal(book.url, """{"href":"here"}""", 0.1, null, null, null, null, "Reading", at)

        readHere(at = 6_000)
        importer.import(backup(Entry(md5, "OEBPS/ch 4.xhtml", 0.5, lastOpened = 5_000)))
        assertEquals(LithiumImportState.Done(emptyList(), listOf("Dune"), emptyList(), missing = 0), importer.state.value)
        assertEquals(0.1, dao.get(book.url)!!.totalProgression!!, 0.0)

        importer.import(backup(Entry(md5, "OEBPS/ch 4.xhtml", 0.5, lastOpened = 7_000)))
        assertEquals(LithiumImportState.Done(listOf("Dune"), emptyList(), emptyList(), missing = 0), importer.state.value)
        val moved = dao.get(book.url)!!
        assertEquals(0.875, moved.totalProgression!!, 0.02)

        // Importing the same backup again changes nothing.
        importer.import(backup(Entry(md5, "OEBPS/ch 4.xhtml", 0.5, lastOpened = 7_000)))
        assertEquals(LithiumImportState.Done(emptyList(), listOf("Dune"), emptyList(), missing = 0), importer.state.value)
        assertEquals(moved, dao.get(book.url))
    }

    @Test
    fun `a book read to its end is finished`() = runTest {
        val (book, md5) = shelve("Dune")
        importer.import(backup(Entry(md5, "OEBPS/ch 4.xhtml", 1.0, lastOpened = 5_000)))
        assertEquals("Finished", db.readingProgressDao().get(book.url)!!.status)
        assertEquals(5_000L, db.bookDao().getByUrl(book.url)!!.finishedAt)
    }

    @Test
    fun `an unknown chapter leaves the book alone`() = runTest {
        val (book, md5) = shelve("Dune")
        importer.import(backup(Entry(md5, "OEBPS/gone.xhtml", 0.5, lastOpened = 5_000)))
        assertEquals(LithiumImportState.Done(emptyList(), emptyList(), listOf("Dune"), missing = 0), importer.state.value)
        assertNull(db.readingProgressDao().get(book.url))
    }

    @Test
    fun `other files are refused`() = runTest {
        val other = File(folder.root, "other.libak").apply { writeText("not a backup") }
        importer.import(Uri.fromFile(other))
        assertEquals(LithiumImportState.Unreadable, importer.state.value)

        importer.dismiss()
        assertEquals(LithiumImportState.Idle, importer.state.value)
        val damaged = zip(File(folder.root, "bad.libak"), listOf("data" to byteArrayOf(0x1a, 0x7f, 1)))
        assertThrows(IOException::class.java) { damaged.inputStream().use(LithiumBackup::read) }
    }
}
