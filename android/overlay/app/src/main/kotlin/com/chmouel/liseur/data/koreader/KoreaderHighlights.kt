package com.chmouel.liseur.data.koreader

import android.util.Log
import com.chmouel.liseur.data.db.AnnotationKind
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.BookAnnotation
import com.chmouel.liseur.data.db.BookAnnotationDao
import com.chmouel.liseur.domain.displayTitle
import com.chmouel.liseur.reader.annotations.HighlightTint
import com.chmouel.liseur.reader.progress.BookPositions
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication

/** KOReader's metadata file for a book on the shelf. */
data class KoreaderFile(val bookUrl: String, val uri: String, val modifiedAt: Long?, val sizeBytes: Long?)

/** What came over for one book. */
data class KoreaderBookReport(
    val title: String,
    val brought: Int,
    /** The start of each passage that could not be found in the book. */
    val skipped: List<String>,
)

/**
 * Brings highlights and notes over from the files KOReader keeps beside the
 * books in the watched folders. Those files are never written.
 *
 * A mark is added once. Deleted here, it stays deleted; a change made in
 * KOReader is followed unless the mark was also changed here. One deleted in
 * KOReader stays here, because a metadata file that lost its marks looks just
 * the same.
 */
class KoreaderHighlights(
    /** In no_backup, like the record of which files were converted. */
    private val stateFile: File,
    private val workDir: File,
    private val annotationDao: BookAnnotationDao,
    private val book: suspend (String) -> Book?,
    private val read: suspend (String) -> InputStream?,
    /** The file a book was made from: itself, or the MOBI it was converted from. */
    private val original: suspend (Book) -> InputStream?,
    /** The book opened, or null when it cannot be. Closed here. */
    private val open: suspend (Book) -> Publication?,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val lock = Mutex()
    private var state: JSONObject? = null
    private val mutableReport = MutableStateFlow<List<KoreaderBookReport>>(emptyList())

    /** The books with marks from KOReader, once [load] or [update] has run. */
    val report: StateFlow<List<KoreaderBookReport>> = mutableReport.asStateFlow()

    suspend fun load() = lock.withLock { withContext(Dispatchers.IO) { publish(state()) } }

    /** Goes through [files] and takes over what changed in them. */
    suspend fun update(files: List<KoreaderFile>) = lock.withLock {
        withContext(Dispatchers.IO) {
            val state = state()
            for (file in files) {
                currentCoroutineContext().ensureActive()
                try {
                    if (update(file, state)) writeState(state)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Tried again at the next scan.
                    Log.w(TAG, "Could not read the highlights in ${file.uri}", e)
                } catch (e: StackOverflowError) {
                    Log.w(TAG, "Could not read the highlights in ${file.uri}", e)
                } catch (e: OutOfMemoryError) {
                    Log.w(TAG, "Could not read the highlights in ${file.uri}", e)
                }
            }
            publish(state)
        }
    }

    /** Whether [state] changed. */
    private suspend fun update(file: KoreaderFile, state: JSONObject): Boolean {
        val book = book(file.bookUrl) ?: return false
        val stamp = listOf(
            VERSION, file.modifiedAt, file.sizeBytes, book.addedAt, book.fileModifiedAt, book.openableUrl,
        ).joinToString(" ")
        var known = state.optJSONObject(file.uri)
        if (known != null && file.modifiedAt != null && known.optString(STAMP) == stamp) return false
        // The marks went with the book when it was taken off the shelf.
        if (known?.optLong(ADDED) != book.addedAt || known.optString(BOOK) != book.url) known = null

        val bytes = read(file.uri)?.use { it.readBytesUpTo(MAX_BYTES) } ?: return false
        val marks = try {
            KoreaderSidecar.marks(bytes)
        } catch (e: LuaDataException) {
            Log.w(TAG, "Not a metadata file of KOReader: ${file.uri}", e)
            return false
        }
        val times = marks.groupingBy { it.datetime }.eachCount()
        val byKey = marks.associateBy { if (times.getValue(it.datetime) == 1) it.datetime else "${it.datetime} ${it.pos0}" }
        val before = known?.optJSONObject(MARKS) ?: JSONObject()
        val after = JSONObject(before.toString())
        val skipped = mutableListOf<String>()
        val changed = byKey.filter { (key, mark) -> before.optJSONObject(key)?.optString(CONTENT) != digest(mark) }
        if (changed.isNotEmpty()) {
            val rows = rows(book, changed) ?: return false
            for ((key, mark) in changed) {
                val row = rows[key]
                if (row == null) {
                    skipped += mark.text.trim().take(SNIPPET)
                    continue
                }
                val previous = before.optJSONObject(key)
                if (previous == null) {
                    annotationDao.insertMissing(listOf(row))
                } else {
                    annotationDao.update(row.id) { if (look(it) == previous.optString(LOOK)) row else it }
                }
                after.put(key, JSONObject().put(CONTENT, digest(mark)).put(LOOK, look(row)))
            }
        }
        state.put(
            file.uri,
            JSONObject().put(STAMP, stamp).put(BOOK, book.url).put(ADDED, book.addedAt).put(TITLE, book.displayTitle)
                .put(MARKS, after).put(SKIPPED, JSONArray(skipped)),
        )
        return true
    }

    /** The [marks] that can be found in [book] as this app keeps them, or null when the book cannot be read. */
    private suspend fun rows(book: Book, marks: Map<String, KoreaderMark>): Map<String, BookAnnotation>? {
        val publication = open(book) ?: return null
        try {
            val parts = publication.readingOrder.map { link ->
                publication.get(link)?.use { it.read().getOrNull() }?.decodeToString()?.let(KoreaderBook::shownText).orEmpty()
            }
            val copy = File.createTempFile("koreader", null, workDir.apply { mkdirs() })
            val nodes = try {
                (original(book) ?: return null).use { from -> copy.outputStream().use(from::copyTo) }
                KoreaderBook.nodes(copy)
            } finally {
                copy.delete()
            }
            val placer = MarkPlacer(nodes, parts)
            val positions = BookPositions.of(publication)
            val rows = mutableMapOf<String, BookAnnotation>()
            for ((key, mark) in marks) {
                val place = placer.place(mark) ?: continue
                val text = parts[place.part]
                val start = publication.locatorFromLink(publication.readingOrder[place.part]) ?: continue
                val inChapter = start.copy(
                    locations = Locator.Locations(progression = place.start.toDouble() / text.length),
                    text = Locator.Text(
                        before = text.substring(maxOf(0, place.start - AROUND), place.start),
                        highlight = text.substring(place.start, place.end),
                        after = text.substring(place.end, minOf(text.length, place.end + AROUND)),
                    ),
                )
                val progress = positions.resolve(inChapter)
                val locator = inChapter.copy(
                    locations = inChapter.locations.copy(
                        position = progress?.position,
                        totalProgression = progress?.progression,
                    ),
                )
                rows[key] = row(book, key, mark, locator)
            }
            return rows
        } finally {
            publication.close()
        }
    }

    private fun row(book: Book, key: String, mark: KoreaderMark, locator: Locator): BookAnnotation {
        val createdAt = mark.createdAt(zone()) ?: 0
        return BookAnnotation(
            id = UUID.nameUUIDFromBytes("koreader:${book.url}:$key".toByteArray()).toString(),
            bookId = book.url,
            kind = (if (mark.note == null) AnnotationKind.HIGHLIGHT else AnnotationKind.NOTE).name,
            locatorJson = locator.toJSON().toString(),
            text = mark.text,
            note = mark.note,
            tint = tintOf(mark.color).name,
            chapter = mark.chapter ?: locator.title,
            position = locator.locations.position,
            totalProgression = locator.locations.totalProgression,
            createdAt = createdAt,
            noteCreatedAt = mark.note?.let { createdAt },
            updatedAt = createdAt * 1000,
        )
    }

    /** What the reader can change about a mark here. */
    private fun look(row: BookAnnotation): String = digest("${row.tint}\n${row.note.orEmpty()}")

    private fun digest(mark: KoreaderMark): String = digest(
        listOf(mark.pos0, mark.pos1, mark.color, mark.text, mark.note).joinToString("\u0000") { it.orEmpty() },
    )

    private fun digest(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun publish(state: JSONObject) {
        mutableReport.value = state.keys().asSequence().map(state::getJSONObject)
            .map { known ->
                val skipped = known.getJSONArray(SKIPPED)
                KoreaderBookReport(
                    title = known.getString(TITLE),
                    brought = known.getJSONObject(MARKS).length(),
                    skipped = List(skipped.length(), skipped::getString),
                )
            }
            .filter { it.brought > 0 || it.skipped.isNotEmpty() }
            .sortedBy { it.title }
            .toList()
    }

    private fun state(): JSONObject = state ?: try {
        JSONObject(stateFile.readText())
    } catch (_: IOException) {
        JSONObject()
    } catch (_: JSONException) {
        JSONObject()
    }.also { state = it }

    private fun writeState(state: JSONObject) {
        stateFile.parentFile?.mkdirs()
        val staged = File(stateFile.path + ".tmp")
        staged.writeText(state.toString())
        if (!staged.renameTo(stateFile)) throw IOException("Could not write $stateFile")
    }

    private fun InputStream.readBytesUpTo(limit: Int): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = read(buffer)
            if (read < 0) return bytes.toByteArray()
            bytes.write(buffer, 0, read)
            if (bytes.size() > limit) throw IOException("The file is too large")
        }
    }

    internal companion object {
        /** Raise it when more marks can be found than before, so that skipped ones are looked for again. */
        private const val VERSION = 1
        private const val TAG = "koreader-highlights"
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val AROUND = 64
        private const val SNIPPET = 40
        private const val STAMP = "stamp"
        private const val BOOK = "book"
        private const val ADDED = "added"
        private const val TITLE = "title"
        private const val MARKS = "marks"
        private const val SKIPPED = "skipped"
        private const val CONTENT = "content"
        private const val LOOK = "look"

        /** KOReader's colours that this app has not are shown in the nearest one. Gray is its default. */
        fun tintOf(color: String?): HighlightTint = when (color) {
            "red" -> HighlightTint.PINK
            "orange" -> HighlightTint.ORANGE
            "green", "olive" -> HighlightTint.GREEN
            "cyan", "blue" -> HighlightTint.BLUE
            "purple" -> HighlightTint.PURPLE
            else -> HighlightTint.YELLOW
        }
    }
}
