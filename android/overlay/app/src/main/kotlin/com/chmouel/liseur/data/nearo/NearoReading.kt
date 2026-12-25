package com.chmouel.liseur.data.nearo

import android.net.Uri
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.ReadingProgress
import com.chmouel.liseur.domain.ReadingStatus
import com.chmouel.liseur.domain.displayAuthor
import com.chmouel.liseur.domain.displayTitle
import com.chmouel.liseur.domain.readingStatusFor
import com.chmouel.liseur.tts.ApiKeyStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** How sending to Nearo is going, for the settings row. */
data class NearoStatus(
    val connected: Boolean = false,
    val keyRefused: Boolean = false,
    /** Something was read and Nearo has not taken it yet. */
    val waiting: Boolean = false,
    val lastSentAt: Long? = null,
)

/**
 * Tells Nearo how far each book has been read.
 *
 * There is no queue. What Nearo last accepted for each book is kept, and a
 * run sends every book whose reading has moved on since, so reading done
 * offline goes out with the next run that gets through.
 *
 * Only reading done after the key was pasted is sent: connecting must not
 * publish everything the library was ever used for. Hidden books are never
 * sent.
 */
class NearoReading(
    private val keys: ApiKeyStore,
    /** In no_backup, beside the key: neither means anything on another phone. */
    private val ledgerFile: File,
    private val progress: suspend () -> List<ReadingProgress>,
    private val book: suspend (String) -> Book?,
    private val fileHash: suspend (Book) -> String?,
    private val client: NearoClient = NearoClient(),
    private val defaultUrl: String = NearoTarget.DEFAULT_URL,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()
    private val mutableStatus = MutableStateFlow(readLedger().status(keys.configured.value))
    val status: StateFlow<NearoStatus> = mutableStatus.asStateFlow()

    /** Whether [pasted] is a key this app could use. */
    fun accepts(pasted: String): Boolean = NearoTarget.parse(pasted, defaultUrl) != null

    /** Starts sending with the key in [pasted], from what is read next. */
    suspend fun connect(pasted: String) = lock.withLock {
        val target = requireNotNull(NearoTarget.parse(pasted, defaultUrl)) { "Not a reading key" }
        keys.set(pasted)
        val ledger = Ledger(since = now())
        write(ledger)
        // An empty list only asks whether the key is any good.
        if (client.send(target, emptyList()) == NearoAnswer.KEY_REFUSED) write(ledger.copy(keyRefused = true))
    }

    suspend fun disconnect() = lock.withLock {
        keys.clear()
        withContext(Dispatchers.IO) { ledgerFile.delete() }
        mutableStatus.value = NearoStatus()
    }

    /** Sends what Nearo has not heard yet. True when trying again later could send more. */
    suspend fun sendPending(): Boolean = lock.withLock {
        val pasted = keys.get()
        if (pasted == null) {
            mutableStatus.value = NearoStatus()
            return false
        }
        val target = NearoTarget.parse(pasted, defaultUrl) ?: return false
        var ledger = withContext(Dispatchers.IO) { readLedger() }
        var refused = false
        for (row in progress().sortedBy { it.lastRead }) {
            if (row.lastRead < ledger.since || !row.hasSavedPlace) continue
            val entry = describe(row) ?: continue
            val content = entry.toJson().toString()
            if (ledger.sent[row.bookUrl] == content) continue
            when (client.send(target, listOf(entry))) {
                NearoAnswer.ACCEPTED -> {
                    ledger = ledger.copy(
                        keyRefused = false,
                        lastSentAt = now(),
                        sent = ledger.sent + (row.bookUrl to content),
                    )
                    write(ledger)
                }
                NearoAnswer.BOOK_REFUSED -> refused = true
                NearoAnswer.KEY_REFUSED -> {
                    write(ledger.copy(keyRefused = true, waiting = true))
                    return false
                }
                NearoAnswer.TRY_LATER -> {
                    write(ledger.copy(waiting = true))
                    return true
                }
            }
        }
        if (ledger.waiting != refused) write(ledger.copy(waiting = refused))
        false
    }

    private suspend fun describe(row: ReadingProgress): NearoBook? {
        val book = book(row.bookUrl)?.takeUnless { it.hidden } ?: return null
        val title = book.displayTitle.ifBlank { Uri.decode(row.bookUrl).substringAfterLast('/') }.ifBlank { return null }
        val id = fileHash(book) ?: return null
        val status = readingStatusFor(row.totalProgression, row.override, row.partialCoverage)
        return NearoBook(
            id = id,
            title = title.take(MAX_TEXT),
            author = book.displayAuthor?.ifBlank { null }?.take(MAX_TEXT),
            percent = ((row.totalProgression ?: 0.0) * 100).toInt().coerceIn(0, 100),
            lastRead = row.lastRead,
            finished = status == ReadingStatus.FINISHED,
        )
    }

    private val ReadingProgress.lastRead: Long get() = readAt ?: updatedAt

    private data class Ledger(
        val since: Long = 0,
        val keyRefused: Boolean = false,
        val waiting: Boolean = false,
        val lastSentAt: Long? = null,
        /** What Nearo last accepted, by the book's address on this phone. */
        val sent: Map<String, String> = emptyMap(),
    ) {
        fun status(connected: Boolean) =
            if (connected) NearoStatus(true, keyRefused, waiting, lastSentAt) else NearoStatus()
    }

    /** An unreadable ledger starts over from now rather than sending the whole library. */
    private fun readLedger(): Ledger = try {
        val json = JSONObject(ledgerFile.readText())
        val sent = json.getJSONObject("sent")
        Ledger(
            since = json.getLong("since"),
            keyRefused = json.getBoolean("keyRefused"),
            waiting = json.getBoolean("waiting"),
            lastSentAt = json.optLong("lastSentAt").takeIf { it > 0 },
            sent = sent.keys().asSequence().associateWith(sent::getString),
        )
    } catch (_: IOException) {
        Ledger(since = now())
    } catch (_: JSONException) {
        Ledger(since = now())
    }

    private suspend fun write(ledger: Ledger) {
        withContext(Dispatchers.IO) {
            val json = JSONObject()
                .put("since", ledger.since)
                .put("keyRefused", ledger.keyRefused)
                .put("waiting", ledger.waiting)
                .put("lastSentAt", ledger.lastSentAt ?: 0)
                .put("sent", JSONObject(ledger.sent))
            ledgerFile.parentFile?.mkdirs()
            val temp = File(ledgerFile.parentFile, "${ledgerFile.name}.tmp")
            temp.writeText(json.toString())
            if (!temp.renameTo(ledgerFile)) throw IOException("Could not save what Nearo has")
        }
        mutableStatus.value = ledger.status(connected = true)
    }

    private companion object {
        /** The longest title Nearo keeps. */
        const val MAX_TEXT = 300
    }
}
