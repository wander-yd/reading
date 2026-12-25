package com.chmouel.liseur.data.library

import android.util.Log
import java.io.File
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

/**
 * What a scan made of a MOBI in a watched folder. The time and size are the
 * file's. [bookUrl] is the book it became, or null when it could not be
 * converted.
 */
internal data class WatchedMobi(val bookUrl: String?, val modifiedAt: Long?, val sizeBytes: Long?)

/**
 * The MOBIs of the watched folders by [documentIdentity], so that a scan does
 * not convert a file again that has not changed. Losing [file] costs no more
 * than converting them all once more.
 */
internal class WatchedMobis(private val file: File) {

    private val mobis: MutableMap<String, WatchedMobi> = read()

    @Synchronized
    operator fun get(document: String): WatchedMobi? = mobis[document]

    @Synchronized
    operator fun set(document: String, mobi: WatchedMobi) {
        if (mobis.put(document, mobi) != mobi) write()
    }

    /** The files that became the book at [bookUrl]. */
    @Synchronized
    fun documentsOf(bookUrl: String): List<String> = mobis.filterValues { it.bookUrl == bookUrl }.keys.toList()

    private fun read(): MutableMap<String, WatchedMobi> {
        val read = mutableMapOf<String, WatchedMobi>()
        if (!file.exists()) return read
        try {
            val json = JSONObject(file.readText())
            for (document in json.keys()) {
                val mobi = json.getJSONObject(document)
                read[document] = WatchedMobi(
                    bookUrl = if (mobi.has(BOOK)) mobi.getString(BOOK) else null,
                    modifiedAt = if (mobi.has(MODIFIED)) mobi.getLong(MODIFIED) else null,
                    sizeBytes = if (mobi.has(SIZE)) mobi.getLong(SIZE) else null,
                )
            }
        } catch (e: IOException) {
            Log.w(TAG, "Could not read $file", e)
        } catch (e: JSONException) {
            Log.w(TAG, "Could not read $file", e)
        }
        return read
    }

    private fun write() {
        val json = JSONObject()
        for ((document, mobi) in mobis) {
            // A null value leaves the key out.
            json.put(
                document,
                JSONObject().putOpt(BOOK, mobi.bookUrl).putOpt(MODIFIED, mobi.modifiedAt).putOpt(SIZE, mobi.sizeBytes),
            )
        }
        val staged = File(file.path + ".tmp")
        try {
            staged.writeText(json.toString())
            if (!staged.renameTo(file)) Log.w(TAG, "Could not write $file")
        } catch (e: IOException) {
            Log.w(TAG, "Could not write $file", e)
        }
    }

    private companion object {
        const val TAG = "local-library"
        const val BOOK = "book"
        const val MODIFIED = "modified"
        const val SIZE = "size"
    }
}
