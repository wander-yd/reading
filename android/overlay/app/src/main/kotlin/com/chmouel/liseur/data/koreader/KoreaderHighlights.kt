package com.chmouel.liseur.data.koreader

import android.util.Log
import com.chmouel.liseur.data.db.AnnotationKind
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.BookAnnotation
import com.chmouel.liseur.data.db.BookAnnotationDao
import com.chmouel.liseur.data.library.documentIdentity
import com.chmouel.liseur.domain.displayTitle
import com.chmouel.liseur.reader.ResourceAddress
import com.chmouel.liseur.reader.annotations.HighlightTint
import com.chmouel.liseur.reader.annotations.noteLocator
import com.chmouel.liseur.reader.progress.BookPositions
import java.io.ByteArrayOutputStream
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
import org.readium.r2.shared.util.use

/** A file in a watched folder, as a scan found it. */
data class FolderFile(val uri: String, val modifiedAt: Long?, val sizeBytes: Long?)

/** What KOReader has beside a book on the shelf. */
data class KoreaderFile(
    val bookUrl: String,
    /** KOReader's own file, with its marks. */
    val metadata: FolderFile,
    /** The `.sdr` folder it is in. */
    val folder: String,
    /** The file in that folder that KOReader takes marks over from, and what it is called. */
    val import: FolderFile?,
    val importName: String,
)

/** What went between KOReader and this app for one book. */
data class KoreaderBookReport(
    val title: String,
    /** How many marks came from KOReader. */
    val brought: Int,
    /** How many marks made here KOReader has. */
    val sent: Int,
    /** How many marks made here are waiting for KOReader to open the book. */
    val waiting: Int,
    /** The start of each passage that could not be found in the book on the other side. */
    val skipped: List<String>,
)

/**
 * Keeps the highlights and notes here and those of KOReader alike, through the
 * files beside the books in the watched folders.
 *
 * KOReader's marks are read from its metadata file, which is never written.
 * Marks made here go into the file it imports marks from when it opens a book.
 *
 * A mark goes over once. A change to its note or colour follows, unless both
 * sides changed it: then each keeps its own. A mark deleted on one side stays
 * on the other, because a metadata file that lost its marks looks just the same.
 */
class KoreaderHighlights(
    /** In no_backup, like the record of which files were converted. */
    private val stateFile: File,
    private val workDir: File,
    private val annotationDao: BookAnnotationDao,
    private val book: suspend (String) -> Book?,
    private val read: suspend (String) -> InputStream?,
    /** Writes the import file of a book, or deletes it when there is nothing in it. */
    private val write: suspend (KoreaderFile, ByteArray?) -> Unit,
    /** The file a book was made from: itself, or the MOBI it was converted from. */
    private val original: suspend (Book) -> InputStream?,
    /** The book opened, or null when it cannot be. Closed here. */
    private val open: suspend (Book) -> Publication?,
    /** What this install calls itself, so that two of them do not take each other's import files for their own. */
    private val device: suspend () -> String,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()
    private var state: JSONObject? = null
    private val mutableReport = MutableStateFlow<List<KoreaderBookReport>>(emptyList())

    /** The books with marks that went over, once [load] or [update] has run. */
    val report: StateFlow<List<KoreaderBookReport>> = mutableReport.asStateFlow()

    suspend fun load() = lock.withLock { withContext(Dispatchers.IO) { publish(state()) } }

    /** Goes through [files] and brings both sides up to date where something changed. */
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
                    Log.w(TAG, "Could not go through ${file.metadata.uri}", e)
                } catch (e: StackOverflowError) {
                    Log.w(TAG, "Could not go through ${file.metadata.uri}", e)
                } catch (e: OutOfMemoryError) {
                    Log.w(TAG, "Could not go through ${file.metadata.uri}", e)
                }
            }
            publish(state)
        }
    }

    /** Whether [state] changed. */
    private suspend fun update(file: KoreaderFile, state: JSONObject): Boolean {
        val book = book(file.bookUrl) ?: return false
        // The same file for a folder and for one inside it.
        val document = documentIdentity(file.metadata.uri) ?: file.metadata.uri
        var known = state.optJSONObject(document)
        if (known != null && file.metadata.modifiedAt != null && known.optString(STAMP) == stamp(file, book, passages(book))) {
            return false
        }
        if (known?.optString(BOOK) != book.url) known = null

        val metadata = try {
            KoreaderSidecar.read(bytes(file.metadata) ?: return false)
        } catch (e: LuaDataException) {
            Log.w(TAG, "Not a metadata file of KOReader: ${file.metadata.uri}", e)
            return false
        }
        val marks = metadata.marks
        val times = marks.groupingBy { it.datetime }.eachCount()
        val byKey = marks.associateBy { if (times.getValue(it.datetime) == 1) it.datetime else "${it.datetime} ${it.pos0}" }
        val links = JSONObject((known?.optJSONObject(MARKS) ?: JSONObject()).toString())
        val skipped = mutableListOf<String>()

        val changed = byKey.filter { (key, mark) -> links.optJSONObject(key)?.optString(CONTENT) != digest(mark) }
        val unlinked = unlinked(book, links)
        var pointed = emptyMap<String, PointedMark>()
        if (changed.isNotEmpty() || unlinked.isNotEmpty()) {
            val text = open(book)?.let { bookText(book, it) } ?: return false
            try {
                // Another version would take the names for other places.
                if (metadata.domVersion == CreDom.VERSION) {
                    pointed = unlinked.mapNotNull { row -> text.point(row)?.let { row.id to it } }.toMap()
                }
                val twins = unlinked.filter { it.id in pointed }.associateBy { pointed.getValue(it.id) }
                for ((key, mark) in changed) {
                    if (!take(book, key, mark, links, text, twins)) skipped += snippet(mark.text)
                }
            } finally {
                text.close()
            }
        }

        val waiting = unlinked(book, links)
        skipped += waiting.filter { it.id !in pointed }.map { snippet(it.text.orEmpty()) }
        val items = waiting.mapNotNull { row -> pointed[row.id]?.let { item(row, it) } }
        val edits = byKey.mapNotNull { (key, mark) -> links.optJSONObject(key)?.let { edit(mark, it) } }
        leave(file, items + edits)

        state.put(
            document,
            JSONObject().put(STAMP, stamp(file, book, passages(book))).put(BOOK, book.url)
                .put(TITLE, book.displayTitle).put(MARKS, links).put(WAITING, items.size).put(SKIPPED, JSONArray(skipped)),
        )
        return true
    }

    /** What [update] goes by. When this is the same again there is nothing to do. */
    private fun stamp(file: KoreaderFile, book: Book, passages: List<BookAnnotation>): String = digest(
        listOf(
            VERSION, file.metadata, file.import, book.url, book.fileModifiedAt, book.openableUrl,
            passages.map { it.id to look(it) },
        ).joinToString("\n"),
    )

    /** What is marked in the text of [book] here. */
    private suspend fun passages(book: Book): List<BookAnnotation> = annotationDao.forBook(book.url)
        .filter { it.kind == AnnotationKind.HIGHLIGHT.name || it.kind == AnnotationKind.NOTE.name }

    private suspend fun unlinked(book: Book, links: JSONObject): List<BookAnnotation> {
        val linked = links.keys().asSequence().map { links.getJSONObject(it).getString(ID) }.toSet()
        return passages(book).filter { it.id !in linked }
    }

    /**
     * Follows a new or changed [mark] of KOReader. False when it is new and not
     * found in the book. [twins] are the marks here that KOReader was not known
     * to have, by their place.
     */
    private suspend fun take(
        book: Book,
        key: String,
        mark: KoreaderMark,
        links: JSONObject,
        text: BookText,
        twins: Map<PointedMark, BookAnnotation>,
    ): Boolean {
        val link = links.optJSONObject(key)
        val twin = if (link == null) twins[PointedMark(mark.pos0, mark.pos1.orEmpty())] else null
        val id = link?.getString(ID) ?: twin?.id ?: idOf(book, key)
        val there = look(mark)
        var conflict = false
        if (link == null && twin == null) {
            annotationDao.insertMissing(listOf(row(book, id, mark, text.place(mark) ?: return false)))
        } else {
            val place = if (link == null) null else text.place(mark)
            annotationDao.update(id) { row ->
                val here = look(row)
                val untouched = if (link == null) row.note.isNullOrBlank() else here == link.optString(LOOK)
                when {
                    here == there && place == null -> row
                    here == there || untouched ->
                        row(book, id, mark, place ?: row.noteLocator() ?: return@update row).copy(createdAt = row.createdAt)
                    // Written here and not there: it goes over with the next import file.
                    link == null && mark.note == null -> row
                    else -> row.also { conflict = true }
                }
            }
        }
        links.put(
            key,
            JSONObject().put(ID, id).put(CONTENT, digest(mark)).put(LOOK, there)
                .put(CONFLICT, conflict).put(SENT, link?.optBoolean(SENT) ?: (twin != null && id != idOf(book, key))),
        )
        return true
    }

    /** A mark made here, for KOReader. */
    private fun item(row: BookAnnotation, place: PointedMark): Map<String, Any> = buildMap {
        put("datetime", KoreaderMark.datetime(row.createdAt, zone()))
        put("drawer", "lighten")
        put("color", colorOf(HighlightTint.fromName(row.tint)))
        put("text", row.text.orEmpty().trim())
        row.note?.takeIf { it.isNotBlank() }?.let { put("note", it) }
        row.chapter?.let { put("chapter", it) }
        put("page", place.start)
        put("pos0", place.start)
        put("pos1", place.end)
    }

    /** [mark] with what was changed about it here since KOReader and this app agreed, or null when nothing was. */
    private suspend fun edit(mark: KoreaderMark, link: JSONObject): Map<Any?, Any?>? {
        val row = annotationDao.byId(link.getString(ID)) ?: return null
        val here = look(row)
        if (here == link.getString(LOOK) || link.optBoolean(CONFLICT)) return null
        // The time stays the same when the file is made again.
        if (link.optString(EDIT) != here) link.put(EDIT, here).put(EDITED_AT, now())
        val item = LinkedHashMap<Any?, Any?>(mark.item)
        item["datetime_updated"] = KoreaderMark.datetime(link.getLong(EDITED_AT), zone())
        val tint = HighlightTint.fromName(row.tint)
        if (tint != tintOf(mark.color)) item["color"] = colorOf(tint)
        val note = row.note?.takeIf { it.isNotBlank() }
        if (note == null) item.remove("note") else item["note"] = note
        return item
    }

    /**
     * Makes the import file hold [items] and nothing else, unless it is
     * KOReader's own export or from this app on another device. Those marks go
     * first: once KOReader has taken them in, the file is gone and it is our turn.
     */
    private suspend fun leave(file: KoreaderFile, items: List<Map<*, *>>) {
        val content = if (items.isEmpty()) null else KoreaderSidecar.importFile(items, device())
        val present = file.import?.let { bytes(it) }
        if (present != null && !KoreaderSidecar.isOurs(present, device(), items)) {
            if (content != null) Log.i(TAG, "Another device's marks are waiting in ${file.import.uri}")
            return
        }
        if (content == null && file.import == null) return
        if (content == null || !content.contentEquals(present)) write(file, content)
    }

    /** A book open to look for passages in. */
    private class BookText(
        private val publication: Publication,
        private val parts: List<String>,
        private val placer: MarkPlacer,
        private val positions: BookPositions,
    ) {
        fun close() = publication.close()

        /** Where [mark] is, for the reader to draw it. */
        fun place(mark: KoreaderMark): Locator? {
            val place = placer.place(mark) ?: return null
            val text = parts[place.part]
            val start = publication.locatorFromLink(publication.readingOrder[place.part]) ?: return null
            val inChapter = start.copy(
                locations = Locator.Locations(progression = place.start.toDouble() / text.length),
                text = Locator.Text(
                    before = text.substring(maxOf(0, place.start - AROUND), place.start),
                    highlight = text.substring(place.start, place.end),
                    after = text.substring(place.end, minOf(text.length, place.end + AROUND)),
                ),
            )
            val progress = positions.resolve(inChapter)
            return inChapter.copy(
                locations = inChapter.locations.copy(
                    position = progress?.position,
                    totalProgression = progress?.progression,
                ),
            )
        }

        /** What KOReader would call the place of [row]. */
        fun point(row: BookAnnotation): PointedMark? {
            val locator = row.noteLocator() ?: return null
            val chapter = ResourceAddress.canonicalPath(locator.href.toString())
            val part = publication.readingOrder
                .indexOfFirst { ResourceAddress.canonicalPath(it.url().toString()) == chapter }
            if (part < 0) return null
            val text = locator.text
            return placer.point(
                part, text.highlight ?: return null, text.before.orEmpty(), text.after.orEmpty(), locator.locations.progression,
            )
        }
    }

    /** Null when the file [book] was made from is not there. Closes [publication] then. */
    private suspend fun bookText(book: Book, publication: Publication): BookText? {
        var kept = false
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
            return BookText(publication, parts, MarkPlacer(nodes, parts), BookPositions.of(publication)).also { kept = true }
        } finally {
            if (!kept) publication.close()
        }
    }

    private fun idOf(book: Book, key: String) = UUID.nameUUIDFromBytes("koreader:${book.url}:$key".toByteArray()).toString()

    private fun row(book: Book, id: String, mark: KoreaderMark, locator: Locator): BookAnnotation {
        val createdAt = mark.createdAt(zone()) ?: 0
        return BookAnnotation(
            id = id,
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

    /** What can be changed about a mark: its colour and its note. */
    private fun look(row: BookAnnotation): String = look(HighlightTint.fromName(row.tint), row.note)

    private fun look(mark: KoreaderMark): String = look(tintOf(mark.color), mark.note)

    private fun look(tint: HighlightTint, note: String?): String = digest("$tint\n${note.orEmpty().trim()}")

    private fun digest(mark: KoreaderMark): String = digest(
        listOf(mark.pos0, mark.pos1, mark.color, mark.text, mark.note).joinToString("\u0000") { it.orEmpty() },
    )

    private fun digest(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun snippet(text: String): String = text.trim().take(SNIPPET)

    private fun publish(state: JSONObject) {
        mutableReport.value = state.keys().asSequence().map(state::getJSONObject)
            .map { known ->
                val links = known.getJSONObject(MARKS)
                val sent = links.keys().asSequence().count { links.getJSONObject(it).getBoolean(SENT) }
                val skipped = known.getJSONArray(SKIPPED)
                KoreaderBookReport(
                    title = known.getString(TITLE),
                    brought = links.length() - sent,
                    sent = sent,
                    waiting = known.getInt(WAITING),
                    skipped = List(skipped.length(), skipped::getString),
                )
            }
            .filter { it.brought + it.sent + it.waiting > 0 || it.skipped.isNotEmpty() }
            .sortedBy { it.title }
            .toList()
    }

    private suspend fun bytes(file: FolderFile): ByteArray? = read(file.uri)?.use { input ->
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            bytes.write(buffer, 0, read)
            if (bytes.size() > MAX_BYTES) throw IOException("The file is too large")
        }
        bytes.toByteArray()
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

    internal companion object {
        /** Raise it when more marks can be found than before, so that skipped ones are looked for again. */
        private const val VERSION = 1
        private const val TAG = "koreader-highlights"
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val AROUND = 64
        private const val SNIPPET = 40

        // Of a book.
        private const val STAMP = "stamp"
        private const val BOOK = "book"
        private const val TITLE = "title"
        private const val MARKS = "marks"
        private const val WAITING = "waiting"
        private const val SKIPPED = "skipped"

        // Of a mark both sides have. The content and the look are KOReader's.
        private const val ID = "id"
        private const val CONTENT = "content"
        private const val LOOK = "look"
        private const val CONFLICT = "conflict"
        private const val SENT = "sent"
        private const val EDIT = "edit"
        private const val EDITED_AT = "editedAt"

        /** KOReader's colours that this app has not are shown in the nearest one. */
        fun tintOf(color: String?): HighlightTint = when (color) {
            "red" -> HighlightTint.PINK
            "orange" -> HighlightTint.ORANGE
            "green", "olive" -> HighlightTint.GREEN
            "cyan", "blue" -> HighlightTint.BLUE
            "purple" -> HighlightTint.PURPLE
            else -> HighlightTint.YELLOW
        }

        /** Yellow is the usual colour here, as gray is on a screen without colours, where yellow is hard to see. */
        fun colorOf(tint: HighlightTint): String = when (tint) {
            HighlightTint.YELLOW -> "gray"
            HighlightTint.GREEN -> "green"
            HighlightTint.BLUE -> "blue"
            HighlightTint.PINK -> "red"
            HighlightTint.PURPLE -> "purple"
            HighlightTint.ORANGE -> "orange"
        }
    }
}
