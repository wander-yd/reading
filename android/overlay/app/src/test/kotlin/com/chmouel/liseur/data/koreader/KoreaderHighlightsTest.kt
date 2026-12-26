package com.chmouel.liseur.data.koreader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.chmouel.liseur.data.db.AnnotationKind
import com.chmouel.liseur.data.db.BookAnnotation
import com.chmouel.liseur.data.db.LibraryFolder
import com.chmouel.liseur.data.db.LiseurDatabase
import com.chmouel.liseur.data.library.BookFingerprintStore
import com.chmouel.liseur.data.library.BookRemoval
import com.chmouel.liseur.data.library.BookRemovalTest.FakeDocs
import com.chmouel.liseur.data.library.LocalLibraryRepository
import com.chmouel.liseur.data.library.openableUri
import com.chmouel.liseur.data.mobi.MobiToEpub
import com.chmouel.liseur.reader.annotations.HighlightTint
import com.chmouel.liseur.reader.annotations.locator
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** From KOReader's files in a watched folder to the marks of the books there. */
@Config(sdk = [35], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class KoreaderHighlightsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: LiseurDatabase
    private lateinit var highlights: KoreaderHighlights
    private lateinit var library: LocalLibraryRepository
    private val files = mutableMapOf<String, Pair<File, Long>>()

    private data class Mark(
        val node: Int,
        val from: Int,
        val to: Int,
        val note: String? = null,
        val color: String = "gray",
        val time: String = "2026-12-26 10:0${node / 10}:0${node % 10}",
        val text: String? = null,
    )

    @Before
    fun open() {
        Robolectric.buildContentProvider(FakeDocs::class.java).create(AUTHORITY)
        File(context.noBackupFilesDir, "watched-mobis.json").delete()
        db = Room.inMemoryDatabaseBuilder(context, LiseurDatabase::class.java).allowMainThreadQueries().build()
        start()
    }

    /** What an app start sets up. */
    private fun start() {
        val httpClient = DefaultHttpClient()
        val assets = AssetRetriever(context.contentResolver, httpClient)
        val opener = PublicationOpener(
            DefaultPublicationParser(context, httpClient = httpClient, assetRetriever = assets, pdfFactory = null),
        )
        highlights = KoreaderHighlights(
            stateFile = File(folder.root, "state/koreader.json"),
            workDir = File(folder.root, "work"),
            annotationDao = db.annotationDao(),
            book = db.bookDao()::getByUrl,
            read = { context.contentResolver.openInputStream(Uri.parse(it)) },
            original = { library.original(it) },
            open = { book ->
                assets.retrieve(AbsoluteUrl(book.openableUri()!!)!!).getOrNull()
                    ?.let { opener.open(it, allowUserInteraction = false).getOrNull() }
            },
            zone = { ZoneOffset.ofHours(8) },
        )
        library = LocalLibraryRepository(
            context = context,
            assetRetriever = assets,
            publicationOpener = opener,
            bookDao = db.bookDao(),
            folderDao = db.libraryFolderDao(),
            bookRemoval = BookRemoval(
                bookDao = db.bookDao(),
                sessionDao = db.readingSessionDao(),
                peerStateDao = db.syncPeerStateDao(),
                identityDao = db.workIdentityDao(),
                progressDao = db.readingProgressDao(),
                annotationDao = db.annotationDao(),
                annotationSyncDao = db.annotationSyncDao(),
                inTransaction = { work -> db.withTransaction { work() } },
                metadataDao = db.bookMetadataDao(),
            ),
            fingerprints = BookFingerprintStore(context, db.workIdentityDao()),
            onKoreaderFiles = { highlights.update(it) },
        )
    }

    @After
    fun close() {
        FakeDocs.children = emptyMap()
        FakeDocs.files = emptyMap()
        db.close()
        File(context.filesDir, "books").deleteRecursively()
    }

    @Test
    fun `marks in a MOBI come over once, in the place and the colour they had`() = runTest {
        val mobi = fixture("mobi6.mobi")
        put("b/書.mobi", mobi)
        put("b/書.sdr/metadata.mobi.lua", sidecar(mobi, Mark(4, 6, 20), Mark(60, 1, 9, note = "想法", color = "red")))

        scan()

        val nodes = KoreaderBook.nodes(mobi)
        val (first, second) = marks()
        assertEquals(nodes[4].text.substring(6, 20), first.text)
        assertEquals(first.text, first.locator()?.text?.highlight)
        assertTrue(first.locator()?.text?.before.orEmpty().endsWith(nodes[4].text.substring(0, 6)))
        assertEquals(AnnotationKind.HIGHLIGHT.name, first.kind)
        assertEquals(HighlightTint.YELLOW.name, first.tint)
        assertEquals(Instant.parse("2026-12-26T02:00:04Z").toEpochMilli(), first.createdAt)
        assertEquals(AnnotationKind.NOTE.name, second.kind)
        assertEquals("想法", second.note)
        assertEquals(HighlightTint.PINK.name, second.tint)
        assertTrue(first.totalProgression!! < second.totalProgression!!)
        assertEquals(listOf(2), highlights.report.value.map { it.brought })

        start()
        scan()
        assertEquals(listOf(first, second), marks())
        highlights.load()
        assertEquals(listOf(2), highlights.report.value.map { it.brought })
    }

    @Test
    fun `marks in an EPUB and in the newer format come over`() = runTest {
        val epub = File(folder.root, "plain.epub")
        epub.outputStream().use { MobiToEpub.convert(fixture("both.mobi"), it) }
        val azw3 = fixture("kf8.azw3")
        put("b/sub/a.epub", epub)
        put("b/sub/a.sdr/metadata.epub.lua", sidecar(epub, Mark(9, 2, 12)))
        put("b/n.azw3", azw3)
        put("b/n.sdr/metadata.azw3.lua", sidecar(azw3, Mark(80, 2, 12)))

        scan()

        assertEquals(
            setOf(KoreaderBook.nodes(epub)[9].text.substring(2, 12), KoreaderBook.nodes(azw3)[80].text.substring(2, 12)),
            db.annotationDao().all().map { it.locator()?.text?.highlight }.toSet(),
        )
    }

    @Test
    fun `a mark that cannot be found is reported and tried again with the next change`() = runTest {
        val mobi = fixture("mobi6.mobi")
        put("b/a.mobi", mobi)
        put("b/a.sdr/metadata.mobi.lua", sidecar(mobi, Mark(4, 6, 20), Mark(5, 6, 9, text = "書裡沒有的話")))

        scan()

        assertEquals(1, marks().size)
        assertEquals(listOf("書裡沒有的話"), highlights.report.value.single().skipped)
        put("b/a.sdr/metadata.mobi.lua", sidecar(mobi, Mark(4, 6, 20), Mark(5, 6, 9)), time = 2)
        scan()
        assertEquals(2, marks().size)
        assertTrue(highlights.report.value.single().skipped.isEmpty())
    }

    @Test
    fun `changes in KOReader are followed, but not over a change made here`() = runTest {
        val mobi = fixture("mobi6.mobi")
        put("b/a.mobi", mobi)
        put("b/a.sdr/metadata.mobi.lua", sidecar(mobi, Mark(4, 6, 20), Mark(5, 6, 20), Mark(6, 6, 20), Mark(7, 6, 20)))
        scan()
        val (first, second, third, fourth) = marks()
        db.annotationDao().update(second.id) { it.copy(note = "手機寫的", kind = AnnotationKind.NOTE.name) }
        db.annotationDao().deleteById(third.id)

        put(
            "b/a.sdr/metadata.mobi.lua",
            sidecar(mobi, Mark(4, 6, 25, note = "Kindle 寫的"), Mark(5, 6, 20, note = "Kindle 寫的"), Mark(6, 6, 20, note = "x")),
            time = 2,
        )
        scan()

        val now = marks().associateBy { it.id }
        assertEquals(setOf(first.id, second.id, fourth.id), now.keys)
        assertEquals("Kindle 寫的", now.getValue(first.id).note)
        assertEquals(19, now.getValue(first.id).text?.length)
        assertEquals("手機寫的", now.getValue(second.id).note)
        assertEquals(fourth, now[fourth.id])
    }

    @Test
    fun `a book taken off the shelf gets its marks again when it is back`() = runTest {
        val mobi = fixture("mobi6.mobi")
        put("b/a.mobi", mobi)
        put("b/a.sdr/metadata.mobi.lua", sidecar(mobi, Mark(4, 6, 20)))
        scan()
        library.removeFolder(LibraryFolder(TREE, 1))
        assertTrue(marks().isEmpty())

        scan()

        assertEquals(1, marks().size)
    }

    @Test
    fun `a broken file, or one of another book, changes nothing`() = runTest {
        val mobi = fixture("mobi6.mobi")
        put("b/a.mobi", mobi)
        put("b/a.sdr/metadata.mobi.lua", sidecar(mobi, Mark(4, 6, 20)))
        put("b/a.sdr/metadata.epub.lua", sidecar(mobi, Mark(5, 6, 20)))
        put("b/other.sdr/metadata.mobi.lua", sidecar(mobi, Mark(6, 6, 20)))
        scan()
        val before = marks()
        assertEquals(1, before.size)

        put("b/a.sdr/metadata.mobi.lua", file("return { [\"annotations\"] = {"), time = 2)
        scan()

        assertEquals(before, marks())
        assertNotNull(highlights.report.value.singleOrNull())
    }

    private suspend fun scan() {
        db.libraryFolderDao().upsert(LibraryFolder(TREE, 1))
        library.rescanAll()
    }

    private suspend fun marks(): List<BookAnnotation> = db.annotationDao().all().sortedBy { it.createdAt }

    private fun sidecar(book: File, vararg marks: Mark): File {
        val nodes = KoreaderBook.nodes(book)
        val items = marks.withIndex().joinToString("") { (index, mark) ->
            val node = nodes[mark.node]
            val note = mark.note?.let { "[\"note\"] = \"$it\"," }.orEmpty()
            """
            [${index + 1}] = {
                ["color"] = "${mark.color}", ["datetime"] = "${mark.time}", ["drawer"] = "lighten", $note
                ["page"] = "${node.pointer}.${mark.from}",
                ["pos0"] = "${node.pointer}.${mark.from}",
                ["pos1"] = "${node.pointer}.${mark.to}",
                ["text"] = "${mark.text ?: node.text.substring(mark.from, mark.to)}",
            },
            """
        }
        return file("-- a comment\nreturn {\n[\"annotations\"] = {$items},\n[\"doc_pages\"] = 40,\n}\n")
    }

    private fun file(text: String): File = File.createTempFile("sidecar", ".lua", folder.root).apply { writeText(text) }

    private fun put(id: String, file: File, time: Long = 1) {
        files[id] = file to time
        val children = mutableMapOf<String, MutableMap<String, List<Any?>>>("b" to mutableMapOf())
        for ((path, at) in files) {
            var child = path
            var row = listOf<Any?>(path, path.substringAfterLast('/'), "application/octet-stream", at.second)
            while ('/' in child) {
                val parent = child.substringBeforeLast('/')
                children.getOrPut(parent) { mutableMapOf() }[child] = row
                row = listOf(parent, parent.substringAfterLast('/'), DocumentsContract.Document.MIME_TYPE_DIR, 1L)
                child = parent
            }
        }
        FakeDocs.children = children.mapValues { it.value.values.toList() }
        FakeDocs.files = files.mapValues { it.value.first }
    }

    private fun fixture(name: String): File = File(folder.root, name).also { file ->
        requireNotNull(javaClass.getResourceAsStream("/mobi/$name")) { "no $name" }
            .use { input -> file.outputStream().use { input.copyTo(it) } }
    }

    private companion object {
        const val AUTHORITY = "com.chmouel.liseur.test.documents"
        const val TREE = "content://$AUTHORITY/tree/b"
    }
}
