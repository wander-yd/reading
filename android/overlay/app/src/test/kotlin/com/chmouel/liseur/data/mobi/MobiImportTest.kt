package com.chmouel.liseur.data.mobi

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.chmouel.liseur.data.db.LiseurDatabase
import com.chmouel.liseur.data.kosync.KosyncProgressPointer
import com.chmouel.liseur.data.library.BookFingerprintStore
import com.chmouel.liseur.data.library.BookRemoval
import com.chmouel.liseur.data.library.ImportResult
import com.chmouel.liseur.data.library.LocalLibraryRepository
import com.chmouel.liseur.domain.BookFingerprints
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** From picking a MOBI to what a push to a KOReader sync server says about it. */
@Config(sdk = [35], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class MobiImportTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var books: File
    private lateinit var db: LiseurDatabase
    private lateinit var fingerprints: BookFingerprintStore
    private lateinit var library: LocalLibraryRepository

    @Before
    fun open() {
        val context: Context = ApplicationProvider.getApplicationContext()
        books = File(context.filesDir, "books").apply { deleteRecursively() }
        db = Room.inMemoryDatabaseBuilder(context, LiseurDatabase::class.java).allowMainThreadQueries().build()
        fingerprints = BookFingerprintStore(context, db.workIdentityDao())
        val httpClient = DefaultHttpClient()
        val assetRetriever = AssetRetriever(context.contentResolver, httpClient)
        library = LocalLibraryRepository(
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
            fingerprints = fingerprints,
        )
    }

    @After
    fun close() {
        db.close()
        books.deleteRecursively()
    }

    @Test
    fun `a picked MOBI is shelved, and synced under the name KOReader gives the MOBI`() = runTest {
        for (name in listOf("mobi6.mobi", "kf8.azw3", "gbk.mobi")) {
            val mobi = fixture(name)

            val book = (library.importBook(Uri.fromFile(mobi)) as ImportResult.Added).book

            assertTrue(book.title, book.title in setOf("測試書", "测试书"))
            val document = BookFingerprints.partialMd5(mobi)
            val fingerprint = requireNotNull(fingerprints.of(book))
            assertEquals(document, fingerprint.partialMd5)
            val converted = File(requireNotNull(Uri.parse(book.url).path))
            assertEquals("${fingerprint.sha256}.epub", converted.name)
            assertNotEquals(document, BookFingerprints.partialMd5(converted))
            // No path in the EPUB leads anywhere in the MOBI.
            assertNull(KosyncProgressPointer(db.bookDao()).pointer(book, document, null))
        }
    }

    @Test
    fun `picking or opening the same MOBI again finds the book`() = runTest {
        val mobi = Uri.fromFile(fixture("both.mobi"))
        val book = (library.importBook(mobi) as ImportResult.Added).book

        assertEquals(book.url, (library.importBook(mobi) as ImportResult.AlreadyShelved).book.url)
        assertEquals(book.url, library.importExternalBook(mobi)?.url)
        assertEquals(1, db.bookDao().allOnce().size)
        assertEquals(1, books.listFiles().orEmpty().size)
    }

    @Test
    fun `a protected MOBI is refused and leaves nothing behind`() = runTest {
        val result = library.importBook(Uri.fromFile(fixture("protected.mobi")))

        assertEquals(ImportResult.UnreadableMobi(isProtected = true), result)
        assertTrue(db.bookDao().allOnce().isEmpty())
        assertTrue(books.listFiles().orEmpty().isEmpty())
    }

    private fun fixture(name: String): File = File(folder.root, name).also { file ->
        requireNotNull(javaClass.getResourceAsStream("/mobi/$name")) { "no $name" }
            .use { input -> file.outputStream().use { input.copyTo(it) } }
    }
}
