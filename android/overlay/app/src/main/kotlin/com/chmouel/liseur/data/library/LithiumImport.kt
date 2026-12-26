package com.chmouel.liseur.data.library

import android.content.Context
import android.net.Uri
import android.util.Log
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.BookDao
import com.chmouel.liseur.data.db.ReadingProgressDao
import com.chmouel.liseur.domain.displayTitle
import com.chmouel.liseur.domain.readingStatusFor
import com.chmouel.liseur.reader.ResourceAddress
import com.chmouel.liseur.reader.progress.BookPositions
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication

sealed interface LithiumImportState {
    data object Idle : LithiumImportState
    data object Running : LithiumImportState

    /** The file could not be read as a Lithium backup. */
    data object Unreadable : LithiumImportState

    data class Done(
        /** Titles that are now where Lithium left them. */
        val moved: List<String>,
        /** Titles this app has read as late as Lithium, or later. */
        val kept: List<String>,
        /** Titles whose place could not be found or written. */
        val failed: List<String>,
        /** Books in the backup with no matching file here; it does not name them. */
        val missing: Int,
    ) : LithiumImportState
}

/**
 * Brings reading places over from a Lithium backup.
 *
 * Lithium names a book by the MD5 of its file, so only a book whose very
 * file is in the library can be matched. A place read later in this app is
 * never replaced, which also makes importing twice harmless.
 */
class LithiumImport(
    private val context: Context,
    private val bookDao: BookDao,
    private val progressDao: ReadingProgressDao,
    private val finishedState: FinishedState,
    /** The book opened, or null when it cannot be. Closed here. */
    private val open: suspend (Book) -> Publication?,
    private val inTransaction: suspend (suspend () -> Unit) -> Unit = { it() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutableState = MutableStateFlow<LithiumImportState>(LithiumImportState.Idle)
    val state: StateFlow<LithiumImportState> = mutableState.asStateFlow()

    fun dismiss() {
        if (mutableState.value != LithiumImportState.Running) mutableState.value = LithiumImportState.Idle
    }

    suspend fun import(backup: Uri) {
        if (mutableState.value == LithiumImportState.Running) return
        mutableState.value = LithiumImportState.Running
        mutableState.value = try {
            val places = withContext(Dispatchers.IO) {
                val input = context.contentResolver.openInputStream(backup) ?: throw IOException("Cannot open the backup")
                input.use(LithiumBackup::read)
            }
            move(places.associateBy { it.md5 })
        } catch (e: CancellationException) {
            mutableState.value = LithiumImportState.Idle
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not import from Lithium", e)
            LithiumImportState.Unreadable
        }
    }

    private suspend fun move(places: Map<String, LithiumPlace>): LithiumImportState.Done {
        val moved = mutableListOf<String>()
        val kept = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val found = mutableSetOf<String>()
        if (places.isNotEmpty()) {
            for (book in bookDao.allOpenable()) {
                currentCoroutineContext().ensureActive()
                val place = md5(book)?.let(places::get) ?: continue
                found += place.md5
                val outcome = when (apply(book, place)) {
                    true -> moved
                    false -> kept
                    null -> failed
                }
                outcome += book.displayTitle
            }
        }
        return LithiumImportState.Done(moved, kept, failed, missing = places.size - found.size)
    }

    /** True when the book is now at [place], false when it has later reading, null when neither worked. */
    private suspend fun apply(book: Book, place: LithiumPlace): Boolean? {
        if (readSince(book, place)) return false
        val locator = try {
            locate(book, place)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not find a place from Lithium", e)
            null
        } ?: return null
        // Asked again inside, because opening the book took a while.
        return progressDao.openBooks.unlessOpen(book.url) {
            var applied = false
            inTransaction {
                if (!readSince(book, place)) {
                    val progression = locator.locations.totalProgression
                    val override = progressDao.get(book.url)?.override
                        ?: com.chmouel.liseur.domain.FinishedOverride.NONE
                    val at = place.lastOpened.coerceAtMost(now())
                    progressDao.recordLocal(
                        bookUrl = book.url,
                        locatorJson = locator.toJSON().toString(),
                        progression = progression,
                        readingSecondsPerPosition = null,
                        readingPaceSamples = null,
                        readingPaceElapsedMs = null,
                        readingPaceEvidence = null,
                        status = readingStatusFor(progression, override).wireName,
                        updatedAt = at,
                    )
                    finishedState.refreshFromProgress(book.url)
                    applied = true
                }
            }
            applied
        }
    }

    private suspend fun readSince(book: Book, place: LithiumPlace): Boolean {
        val row = progressDao.get(book.url)?.takeIf { it.hasSavedPlace } ?: return false
        return (row.readAt ?: row.updatedAt) >= place.lastOpened
    }

    private suspend fun locate(book: Book, place: LithiumPlace): Locator? {
        val publication = open(book) ?: return null
        try {
            val chapter = ResourceAddress.canonicalPath(place.chapter) ?: return null
            val link = publication.readingOrder
                .firstOrNull { ResourceAddress.canonicalPath(it.url().toString()) == chapter }
                ?: return null
            val start = publication.locatorFromLink(link) ?: return null
            val inChapter = start.copy(locations = Locator.Locations(progression = place.progression))
            val progress = BookPositions.of(publication).resolve(inChapter) ?: return null
            return inChapter.copy(
                locations = inChapter.locations.copy(
                    position = progress.position,
                    totalProgression = progress.progression,
                ),
            )
        } finally {
            publication.close()
        }
    }

    private suspend fun md5(book: Book): String? = withContext(Dispatchers.IO) {
        val uri = book.openableUri() ?: return@withContext null
        try {
            context.contentResolver.openInputStream(Uri.parse(uri))?.use { input ->
                val digest = MessageDigest.getInstance("MD5")
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private companion object {
        const val TAG = "lithium-import"
    }
}
