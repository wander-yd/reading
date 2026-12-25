package com.chmouel.liseur.data.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.LibraryFolder
import com.chmouel.liseur.data.db.LiseurDatabase
import com.chmouel.liseur.data.db.ReadingSession
import com.chmouel.liseur.data.library.BookRemovalTest.FakeDocs
import com.chmouel.liseur.data.mobi.MobiToEpub
import com.chmouel.liseur.domain.BookFingerprints
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** MOBIs in a watched folder, and books whose file goes, comes back or moves. */
@Config(sdk = [35], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class WatchedFolderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var converted: File
    private lateinit var db: LiseurDatabase
    private lateinit var library: LocalLibraryRepository

    /** The files of the watched folder by document id, with the time each was changed. */
    private val files = mutableMapOf<String, Pair<File, Long>>()

    @Before
    fun open() {
        context = ApplicationProvider.getApplicationContext()
        Robolectric.buildContentProvider(FakeDocs::class.java).create(AUTHORITY)
        converted = File(context.filesDir, "books").apply { deleteRecursively() }
        File(context.noBackupFilesDir, "watched-mobis.json").delete()
        db = Room.inMemoryDatabaseBuilder(context, LiseurDatabase::class.java).allowMainThreadQueries().build()
        library = library()
    }

    @After
    fun close() {
        FakeDocs.children = emptyMap()
        FakeDocs.files = emptyMap()
        FakeDocs.loading = emptySet()
        db.close()
        converted.deleteRecursively()
    }

    @Test
    fun `MOBIs of every kind are found, and Syncthing's old versions are not`() = runTest {
        put("b/old.mobi", "mobi6.mobi")
        put("b/sub/new.azw3", "kf8.azw3")
        put("b/.stversions/gone.mobi", "both.mobi")

        scan()

        val books = shelf()
        assertEquals(2, books.size)
        assertTrue(books.all { it.source == TREE && it.title == "測試書" })
        val fingerprints = BookFingerprintStore(context, db.workIdentityDao())
        assertEquals(
            setOf("mobi6.mobi", "kf8.azw3").map { BookFingerprints.partialMd5(fixture(it)) }.toSet(),
            books.map { fingerprints.of(it)?.partialMd5 }.toSet(),
        )
    }

    @Test
    fun `an unchanged MOBI is not converted again, even after a restart`() = runTest {
        put("b/book.mobi", "mobi6.mobi")
        scan()
        val book = shelf().single()
        // Converting it now would give another book.
        FakeDocs.files = mapOf("b/book.mobi" to fixture("kf8.azw3"))

        library.rescanAll()
        library = library()
        library.rescanAll()

        assertEquals(book, shelf().single())
        assertEquals(1, converted.listFiles()!!.size)
    }

    @Test
    fun `a MOBI that was also added by hand is one book`() = runTest {
        put("b/book.mobi", "mobi6.mobi")
        library.importBook(Uri.fromFile(fixture("mobi6.mobi")))

        scan()

        assertNull(shelf().single().source)
        delete("b/book.mobi")
        scan()
        assertEquals(1, shelf().size)

        put("b/other.mobi", "kf8.azw3")
        scan()
        assertTrue(library.importBook(Uri.fromFile(fixture("kf8.azw3"))) is ImportResult.AlreadyShelved)
        assertEquals(2, shelf().size)
    }

    @Test
    fun `a protected MOBI is left out`() = runTest {
        put("b/protected.mobi", "protected.mobi")

        scan()
        scan()

        assertTrue(db.bookDao().allOnce().isEmpty())
        assertTrue(converted.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a new version of a MOBI takes over its entry, and so does the old one again`() = runTest {
        put("b/book.mobi", "mobi6.mobi")
        scan()
        val url = shelf().single().url
        read(url)

        for ((time, version) in listOf(2L to "kf8.azw3", 3L to "mobi6.mobi")) {
            put("b/book.mobi", version, time)
            scan()

            val book = shelf().single()
            assertEquals(url, book.url)
            assertEquals(TREE, book.source)
            assertRead(url)
            assertEquals(listOf(File(Uri.parse(book.openableUrl!!).path!!)), converted.listFiles()!!.toList())
            assertEquals(
                BookFingerprints.partialMd5(fixture(version)),
                BookFingerprintStore(context, db.workIdentityDao()).of(book)?.partialMd5,
            )
        }
    }

    @Test
    fun `a version that will not convert leaves the book as it was`() = runTest {
        put("b/book.mobi", "mobi6.mobi")
        scan()
        val book = shelf().single()

        put("b/book.mobi", "protected.mobi", time = 2)
        scan()
        scan()

        assertEquals(book.url, shelf().single().url)
        assertEquals(1, converted.listFiles()!!.size)
    }

    @Test
    fun `a MOBI that goes and comes back keeps its reading`() = runTest {
        put("b/book.mobi", "mobi6.mobi")
        put("b/unread.mobi", "kf8.azw3")
        scan()
        val url = db.bookDao().allOnce().single { it.url.endsWith(convertedName("mobi6.mobi")) }.url
        read(url)

        delete("b/book.mobi")
        delete("b/unread.mobi")
        scan()

        assertTrue(shelf().isEmpty())
        assertTrue(db.bookDao().allOnce().single().fileMissing)
        assertTrue(converted.listFiles()!!.isEmpty())

        put("b/moved/book.mobi", "mobi6.mobi", time = 5)
        scan()

        assertEquals(url, shelf().single().url)
        assertNotNull(shelf().single().openableUri())
        assertRead(url)
    }

    @Test
    fun `an EPUB that goes and comes back keeps its reading`() = runTest {
        putEpub("b/book.epub")
        scan()
        val url = shelf().single().url
        read(url)

        delete("b/book.epub")
        scan()
        assertTrue(shelf().isEmpty())
        assertTrue(db.bookDao().getByUrl(url)!!.fileMissing)

        putEpub("b/book.epub")
        scan()
        assertEquals(url, shelf().single().url)
        assertEquals(TREE, shelf().single().source)
        assertRead(url)
    }

    @Test
    fun `an EPUB that moves within the folder keeps its reading`() = runTest {
        putEpub("b/book.epub")
        scan()
        val url = shelf().single().url
        read(url)

        delete("b/book.epub")
        putEpub("b/sub/renamed.epub", time = 7)
        scan()
        scan()

        val book = shelf().single()
        assertEquals(url, book.url)
        assertEquals("b/sub/renamed.epub", documentId(book.openableUri()!!))
        assertRead(url)

        library.removeFolder(LibraryFolder(TREE, 1))
        assertTrue(db.bookDao().allOnce().isEmpty())
    }

    @Test
    fun `an unread EPUB goes with its file, and a hidden one stays hidden`() = runTest {
        putEpub("b/book.epub")
        put("b/book.mobi", "mobi6.mobi")
        scan()
        val hidden = shelf().single { it.convertedFromFolder }
        library.removeFromLibrary(hidden)

        delete("b/book.epub")
        delete("b/book.mobi")
        scan()
        put("b/book.mobi", "mobi6.mobi")
        scan()

        assertTrue(db.bookDao().allOnce().single().hidden)
    }

    @Test
    fun `a listing that is still arriving takes no MOBI away`() = runTest {
        put("b/book.mobi", "mobi6.mobi")
        put("b/other.mobi", "kf8.azw3")
        scan()

        delete("b/other.mobi")
        FakeDocs.loading = setOf("b")
        library.rescanAll()

        assertEquals(2, shelf().size)
    }

    @Test
    fun `removing the folder takes its MOBIs, but not one another folder holds`() = runTest {
        val inner = "content://$AUTHORITY/tree/b%2Fsub"
        put("b/book.mobi", "mobi6.mobi")
        put("b/sub/book.azw3", "kf8.azw3")
        scan()
        db.libraryFolderDao().upsert(LibraryFolder(inner, 2))

        library.removeFolder(LibraryFolder(TREE, 1))

        assertEquals(inner, shelf().single().source)
        assertEquals(1, converted.listFiles()!!.size)
        library.removeFolder(LibraryFolder(inner, 2))
        assertTrue(db.bookDao().allOnce().isEmpty())
        assertTrue(converted.listFiles()!!.isEmpty())
    }

    private suspend fun scan() {
        db.libraryFolderDao().upsert(LibraryFolder(TREE, 1))
        library.rescanAll()
    }

    private suspend fun shelf(): List<Book> = db.bookDao().allOnce().filterNot { it.hidden }

    private suspend fun read(url: String) {
        db.readingSessionDao().insert(
            ReadingSession(bookUrl = url, startedAt = 0, endedAt = 60_000, lastCheckpointAt = 60_000, durationMs = 60_000),
        )
    }

    private suspend fun assertRead(url: String) = assertEquals(1, db.readingSessionDao().countForBook(url))

    private fun put(id: String, fixture: String, time: Long = 1) = place(id, fixture(fixture), time)

    private fun putEpub(id: String, time: Long = 1) {
        val epub = File(folder.root, "plain.epub")
        // Any EPUB will do. As a file of the folder it is not a converted one.
        epub.outputStream().use { MobiToEpub.convert(fixture("both.mobi"), it) }
        place(id, epub, time)
    }

    private fun place(id: String, file: File, time: Long) {
        files[id] = file to time
        list()
    }

    private fun delete(id: String) {
        files -= id
        list()
    }

    /** Shows [files] through the documents provider. */
    private fun list() {
        val children = mutableMapOf<String, MutableMap<String, List<Any?>>>("b" to mutableMapOf(), "b/sub" to mutableMapOf())
        for ((id, file) in files) {
            var child = id
            var row = listOf<Any?>(id, id.substringAfterLast('/'), "application/octet-stream", file.second)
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

    private fun convertedName(fixture: String): String {
        val epub = File(folder.root, "$fixture.epub")
        epub.outputStream().use { MobiToEpub.convert(fixture(fixture), it) }
        return epub.inputStream().use { "${BookFingerprints.of(it).sha256}.epub" }
    }

    private fun fixture(name: String): File = File(folder.root, name).also { file ->
        requireNotNull(javaClass.getResourceAsStream("/mobi/$name")) { "no $name" }
            .use { input -> file.outputStream().use { input.copyTo(it) } }
    }

    private fun library(): LocalLibraryRepository {
        val httpClient = DefaultHttpClient()
        val assetRetriever = AssetRetriever(context.contentResolver, httpClient)
        return LocalLibraryRepository(
            context = context,
            assetRetriever = assetRetriever,
            publicationOpener = PublicationOpener(
                DefaultPublicationParser(context, httpClient = httpClient, assetRetriever = assetRetriever, pdfFactory = null),
            ),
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
        )
    }

    private companion object {
        const val AUTHORITY = "com.chmouel.liseur.test.documents"
        const val TREE = "content://$AUTHORITY/tree/b"
    }
}
