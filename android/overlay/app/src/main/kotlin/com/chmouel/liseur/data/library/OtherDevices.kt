package com.chmouel.liseur.data.library

import android.util.Log
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.BookDao
import com.chmouel.liseur.data.db.ReadingProgress
import com.chmouel.liseur.data.db.ReadingProgressDao
import com.chmouel.liseur.domain.FinishedOverride
import com.chmouel.liseur.domain.readingStatusFor
import com.chmouel.liseur.reader.ResourceAddress
import com.chmouel.liseur.reader.progress.BookPositions
import java.io.File
import java.io.IOException
import java.time.DateTimeException
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication

/** Where another device left a book, as its progress file has it. */
data class OtherPlace(
    val lastRead: Long,
    /** How far through the whole book, 0 to 1. Each app counts it in its own way. */
    val fraction: Double,
    /** The chapter files it can be in, best first, each with the place in it, 0 to 1. */
    val chapters: List<Pair<String, Double>>,
    /** The date as the file has it, and whether that is still to come. */
    val written: String = "",
    val ahead: Boolean = false,
) {
    /** This place in the book opened here, or null when the book has no places. */
    fun locate(publication: Publication, positions: BookPositions): Locator? =
        chapters.firstNotNullOfOrNull { (chapter, progression) -> publication.placeIn(positions, chapter, progression) }
            ?: positions.locatorAtOrBeforeProgression(fraction)
}

/**
 * Finds out from the progress files of the other devices, which a sync
 * program brings into the watched folders, whether a book was read later on
 * one of them.
 *
 * The latest reading counts, not the furthest. A place taken over keeps the
 * date it was read on, or two devices would go on overtaking each other.
 */
class OtherDevices(
    private val folders: suspend () -> List<String>,
    /** The progress files in a watched folder, by name. */
    private val files: suspend (folder: String) -> Map<String, ByteArray>,
    /** The id in the name of the file this install writes. */
    private val ownId: suspend () -> String,
    /** The MD5 of the file a book was made from. */
    private val md5: suspend (Book) -> String?,
    private val bookDao: BookDao,
    private val progressDao: ReadingProgressDao,
    private val finishedState: FinishedState,
    /** In no_backup. Which places with a date still to come were taken over, by book. */
    private val stateFile: File,
    private val inTransaction: suspend (suspend () -> Unit) -> Unit = { it() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Where [bookUrl] was read later than here, or null when it was not. */
    suspend fun newer(bookUrl: String): OtherPlace? = withContext(Dispatchers.IO) {
        val book = bookDao.getByUrl(bookUrl) ?: return@withContext null
        val own = "progress-${ownId()}"
        val found = folders().flatMap { folder ->
            try {
                files(folder).filterKeys { !it.startsWith(own) }.values
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A provider can throw anything. The other folders still count.
                Log.w(TAG, "Could not read the progress files", e)
                emptyList()
            }
        }
        if (found.isEmpty()) return@withContext null
        val hash = md5(book) ?: return@withContext null
        val latest = found.flatMap { parse(it, hash) }.maxByOrNull { it.lastRead } ?: return@withContext null
        latest.takeIf { it.lastRead > readHere(progressDao.get(bookUrl)) && !(it.ahead && taken().optString(bookUrl) == it.written) }
    }

    /**
     * Saves [locator], found for [place], as where [bookUrl] was left. False
     * when that is no longer right: the book was read on here meanwhile, or it
     * is open and this is not [forReader], the one that has it open.
     */
    suspend fun take(bookUrl: String, place: OtherPlace, locator: Locator, forReader: Boolean = false): Boolean {
        var taken = false
        val write: suspend () -> Unit = {
            inTransaction {
                val row = progressDao.get(bookUrl)
                if (place.lastRead > readHere(row)) {
                    val progression = locator.locations.totalProgression
                    progressDao.recordLocal(
                        bookUrl = bookUrl,
                        locatorJson = locator.toJSON().toString(),
                        progression = progression,
                        readingSecondsPerPosition = null,
                        readingPaceSamples = null,
                        readingPaceElapsedMs = null,
                        readingPaceEvidence = null,
                        status = readingStatusFor(progression, row?.override ?: FinishedOverride.NONE).wireName,
                        updatedAt = now(),
                        readAt = place.lastRead,
                    )
                    finishedState.refreshFromProgress(bookUrl)
                    taken = true
                }
            }
        }
        // Its date stays later than any reading here for as long as that clock is ahead.
        if (place.ahead) withContext(Dispatchers.IO) {
            stateFile.parentFile?.mkdirs()
            stateFile.writeText(taken().put(bookUrl, place.written).toString())
        }
        if (forReader) progressDao.openBooks.whileHeld(bookUrl, write) else progressDao.openBooks.unlessOpen(bookUrl, write)
        return taken
    }

    private fun taken(): JSONObject = try {
        JSONObject(stateFile.readText())
    } catch (_: IOException) {
        JSONObject()
    } catch (_: JSONException) {
        JSONObject()
    }

    /** For a book marked unread, when that was done: it starts over. */
    private fun readHere(row: ReadingProgress?): Long =
        when {
            row == null -> 0
            row.override == FinishedOverride.UNREAD || !row.hasSavedPlace -> row.updatedAt
            else -> row.readAt ?: row.updatedAt
        }

    /** What [file] says about the book with the MD5 [hash]. Nothing, when it is only half there or something else. */
    private fun parse(file: ByteArray, hash: String): List<OtherPlace> {
        val books = try {
            JSONObject(String(file)).takeIf { it.optString("format") == "reading-app-progress" && it.optInt("version") == 1 }
                ?.optJSONArray("books")
        } catch (_: JSONException) {
            null
        } ?: return emptyList()
        return (0 until books.length()).mapNotNull { index ->
            books.optJSONObject(index)?.takeIf { it.optString("md5").equals(hash, ignoreCase = true) }?.let(::place)
        }
    }

    private fun place(book: JSONObject): OtherPlace? {
        val lastRead = try {
            OffsetDateTime.parse(book.optString("lastRead")).toInstant().toEpochMilli()
        } catch (_: DateTimeException) {
            return null
        }
        val fraction = book.optDouble("fraction").takeIf { it.isFinite() }
            ?: (book.optDouble("percent") / 100).takeIf { it.isFinite() }
            ?: return null
        val now = now()
        return OtherPlace(
            lastRead = lastRead.coerceAtMost(now),
            fraction = fraction.coerceIn(0.0, 1.0),
            chapters = listOfNotNull(book.optJSONObject("converted"), book).mapNotNull { at ->
                val chapter = at.optString("href").ifEmpty { return@mapNotNull null }
                val progression = at.optDouble("progression").takeIf { it.isFinite() } ?: return@mapNotNull null
                chapter to progression.coerceIn(0.0, 1.0)
            },
            written = book.optString("lastRead"),
            ahead = lastRead > now,
        )
    }

    private companion object {
        const val TAG = "other-devices"
    }
}

/** The place at [progression] in the chapter file [path], or null when the book has no such chapter. */
internal fun Publication.placeIn(positions: BookPositions, path: String, progression: Double): Locator? {
    val chapter = ResourceAddress.canonicalPath(path) ?: return null
    val link = readingOrder.firstOrNull { ResourceAddress.canonicalPath(it.url().toString()) == chapter } ?: return null
    val start = locatorFromLink(link) ?: return null
    val inChapter = start.copy(locations = Locator.Locations(progression = progression))
    val progress = positions.resolve(inChapter) ?: return null
    return inChapter.copy(
        locations = inChapter.locations.copy(position = progress.position, totalProgression = progress.progression),
    )
}
