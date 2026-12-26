package com.chmouel.liseur.data.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.chmouel.liseur.data.db.Book
import com.chmouel.liseur.data.db.ReadingProgress
import com.chmouel.liseur.data.mobi.MobiToEpub
import com.chmouel.liseur.domain.ReadingStatus
import com.chmouel.liseur.domain.displayAuthor
import com.chmouel.liseur.domain.displayTitle
import com.chmouel.liseur.domain.readingStatusFor
import com.chmouel.liseur.reader.ResourceAddress
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Leaves how far each book has been read in the watched folders, as
 * `.reading/progress-<id>.json`, for the Obsidian plugin on the computer
 * the folder is synced with, and for the other devices that read from it
 * ([OtherDevices]).
 *
 * Each install writes a file of its own, so two devices sharing the folder
 * never write the same one. Hidden books are left out, and no text of a
 * book or anything marked in it is written.
 */
class ProgressFile(
    /** In no_backup: an install restored elsewhere is another device. */
    private val stateFile: File,
    private val folders: suspend () -> List<String>,
    private val progress: suspend () -> List<ReadingProgress>,
    private val book: suspend (String) -> Book?,
    /** The file a book was made from: itself, or the MOBI it was converted from. Null when that is not here. */
    private val original: suspend (Book) -> InputStream?,
    private val write: suspend (folder: String, name: String, content: ByteArray) -> Unit,
    /** What to call this device, for people. */
    private val device: String? = null,
) {
    private val lock = Mutex()

    /** What this install calls itself in the names of its files. */
    suspend fun id(): String = lock.withLock {
        withContext(Dispatchers.IO) {
            val known = stateFile.exists()
            readState().also { if (!known) writeState(it) }.getString(ID)
        }
    }

    /** The MD5 of the file [book] was made from, or null when that is not here. */
    suspend fun md5(book: Book): String? = withContext(Dispatchers.IO) {
        // Without the lock: a run that goes through the whole library must not hold up a book.
        hash(book, readState())?.optString(MD5)?.ifEmpty { null }
    }

    /** Writes the file where it is out of date. False when a folder could not be written. */
    suspend fun update(): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            val folders = folders()
            if (folders.isEmpty()) return@withContext true
            val state = readState()
            val hashes = mutableMapOf<String, JSONObject>()
            val books = progress()
                .filter { it.hasSavedPlace }
                .sortedWith(compareByDescending<ReadingProgress> { it.lastRead }.thenBy { it.bookUrl })
                .mapNotNull { row ->
                    currentCoroutineContext().ensureActive()
                    book(row.bookUrl)?.takeUnless { it.hidden }?.let { describe(it, row, state, hashes) }
                }
            val content = JSONObject()
                .put("format", "reading-app-progress")
                .put("version", 1)
                .put("device", device)
                .put("books", JSONArray(books))
                .toString()
            val written = state.optJSONObject(WRITTEN) ?: JSONObject()
            val nowWritten = JSONObject()
            var complete = true
            for (folder in folders) {
                if (written.optString(folder) != content) {
                    try {
                        write(folder, "progress-${state.getString(ID)}.json", content.toByteArray())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A provider can throw anything. The folder is tried again next time.
                        Log.w(TAG, "Could not write the progress file", e)
                        complete = false
                        continue
                    }
                }
                nowWritten.put(folder, content)
            }
            writeState(state.put(WRITTEN, nowWritten).put(HASHES, JSONObject(hashes as Map<*, *>)))
            complete
        }
    }

    private suspend fun describe(
        book: Book,
        row: ReadingProgress,
        state: JSONObject,
        hashes: MutableMap<String, JSONObject>,
    ): JSONObject? {
        val title = book.displayTitle.ifBlank { return null }
        val hash = hash(book, state)
        if (hash != null) hashes[book.url] = hash
        val status = readingStatusFor(row.totalProgression, row.override, row.partialCoverage)
        val described = JSONObject()
            // Null for a MOBI added by hand, whose original is not kept.
            .put("md5", hash?.optString(MD5)?.ifEmpty { null } ?: JSONObject.NULL)
            .put("title", title)
            .put("author", book.displayAuthor?.ifBlank { null } ?: JSONObject.NULL)
            // The percent again, for a book that has no place in a chapter the other device knows.
            .put("fraction", (row.totalProgression ?: 0.0).coerceIn(0.0, 1.0))
            .put("percent", ((row.totalProgression ?: 0.0) * 100).toInt().coerceIn(0, 100))
            .put("lastRead", Instant.ofEpochMilli(row.lastRead).toString())
            .put("finished", status == ReadingStatus.FINISHED)
        placeInChapter(row)?.let { (href, progression) ->
            when (hash?.optBoolean(MOBI)) {
                false -> described.put("href", href).put("progression", progression)
                // The chapters are those of the EPUB made here, which only this app has.
                true -> described.put("converted", JSONObject().put("href", href).put("progression", progression))
                null -> Unit
            }
        }
        return described
    }

    private fun placeInChapter(row: ReadingProgress): Pair<String, Double>? = try {
        val locator = JSONObject(row.locatorJson)
        val href = ResourceAddress.canonicalPath(locator.optString("href"))
        val progression = locator.optJSONObject("locations")?.optDouble("progression")
        if (href == null || progression == null || !progression.isFinite()) null else href to progression.coerceIn(0.0, 1.0)
    } catch (_: JSONException) {
        null
    }

    /** What the book's original file hashes to, worked out once for each version of the file. */
    private suspend fun hash(book: Book, state: JSONObject): JSONObject? {
        val file = "${book.openableUri() ?: return null} ${book.fileModifiedAt}"
        state.optJSONObject(HASHES)?.optJSONObject(book.url)
            ?.takeIf { it.optString(FILE) == file && it.optString(MD5).isNotEmpty() }
            ?.let { return it }
        return try {
            val converted = isConverted(book)
            val found = original(book)?.use(::md5)
            if (found == null && !converted) return null
            JSONObject().put(FILE, file).put(MOBI, converted).put(MD5, found.orEmpty())
        } catch (e: IOException) {
            Log.i(TAG, "Could not hash a book", e)
            null
        } catch (e: SecurityException) {
            Log.i(TAG, "Not allowed to hash a book", e)
            null
        }
    }

    /** Only a file in the app's own storage can be a MOBI that was converted. */
    private fun isConverted(book: Book): Boolean {
        val path = Uri.parse(book.openableUri()).takeIf { it.scheme == "file" }?.path ?: return false
        return File(path).inputStream().use(MobiToEpub::sourcePartialMd5) != null
    }

    private fun readState(): JSONObject {
        val state = try {
            JSONObject(stateFile.readText())
        } catch (_: IOException) {
            JSONObject()
        } catch (_: JSONException) {
            JSONObject()
        }
        return if (state.has(ID)) state else state.put(ID, UUID.randomUUID().toString())
    }

    private fun writeState(state: JSONObject) {
        stateFile.parentFile?.mkdirs()
        val staged = File(stateFile.path + ".tmp")
        staged.writeText(state.toString())
        if (!staged.renameTo(stateFile)) throw IOException("Could not write $stateFile")
    }

    private val ReadingProgress.lastRead: Long get() = readAt ?: updatedAt

    companion object {
        /** The folder the file is in. A scan for books passes over it. */
        const val DIRECTORY = ".reading"

        private const val TAG = "progress-file"
        private const val ID = "id"
        private const val WRITTEN = "written"
        private const val HASHES = "hashes"
        private const val FILE = "file"
        private const val MOBI = "mobi"
        private const val MD5 = "md5"
    }
}

/** The MD5 of everything left in [input], in lower case. */
internal fun md5(input: InputStream): String {
    val digest = MessageDigest.getInstance("MD5")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** The progress files in the `.reading` directory of the watched folder [tree], by name. */
internal fun progressFilesIn(context: Context, tree: String): Map<String, ByteArray> {
    val resolver = context.contentResolver
    val treeUri = Uri.parse(tree)

    fun children(parent: String): List<Pair<String, String>> {
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parent)
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException("The folder did not answer")
        return cursor.use { generateSequence { if (it.moveToNext()) it.getString(0) to it.getString(1).orEmpty() else null }.toList() }
    }

    val directory = children(DocumentsContract.getTreeDocumentId(treeUri))
        .firstOrNull { (_, name) -> name == ProgressFile.DIRECTORY } ?: return emptyMap()
    val files = mutableMapOf<String, ByteArray>()
    for ((id, name) in children(directory.first)) {
        if (!name.startsWith("progress-") || !name.endsWith(".json")) continue
        try {
            resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(treeUri, id))?.use { files[name] = it.readBytes() }
        } catch (e: IOException) {
            // Being replaced by the sync program just now. It is read again next time.
            Log.i("progress-file", "Could not read $name", e)
        }
    }
    return files
}

/** Writes [content] as [name] in the `.reading` directory of the watched folder [tree], over what was there. */
internal fun writeIntoWatchedFolder(context: Context, tree: String, name: String, content: ByteArray) {
    val resolver = context.contentResolver
    val treeUri = Uri.parse(tree)

    fun child(parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(parent))
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val cursor = resolver.query(children, columns, null, null, null) ?: throw IOException("The folder did not answer")
        return cursor.use {
            generateSequence { if (it.moveToNext()) it else null }
                .firstOrNull { row -> row.getString(1) == name }
                ?.let { row -> DocumentsContract.buildDocumentUriUsingTree(treeUri, row.getString(0)) }
        }
    }

    fun create(parent: Uri, type: String, name: String): Uri =
        DocumentsContract.createDocument(resolver, parent, type, name) ?: throw IOException("Could not create $name")

    val root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
    val directory = child(root, ProgressFile.DIRECTORY)
        ?: create(root, DocumentsContract.Document.MIME_TYPE_DIR, ProgressFile.DIRECTORY)
    val file = child(directory, name) ?: create(directory, "application/json", name)
    val output = resolver.openOutputStream(file, "wt") ?: throw IOException("Could not open $name")
    output.use { it.write(content) }
}
