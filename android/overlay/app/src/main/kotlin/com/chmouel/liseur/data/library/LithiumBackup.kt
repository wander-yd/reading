package com.chmouel.liseur.data.library

import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import org.json.JSONException
import org.json.JSONObject

/** Where Lithium was in one book. */
data class LithiumPlace(
    /** MD5 of the EPUB file, lower case. */
    val md5: String,
    /** The chapter file inside the EPUB. */
    val chapter: String,
    /** How far into that chapter, 0 to 1. */
    val progression: Double,
    val lastOpened: Long,
)

/**
 * Reads the backups the Lithium reader makes: a `.libak` file is a ZIP
 * holding one protobuf message, `data`. Only what says where a book was
 * left is looked at; highlights and bookmarks stay unread.
 */
object LithiumBackup {
    private const val MAX_BYTES = 64 * 1024 * 1024

    private const val BOOK = 3
    private const val HASH = 1
    private const val CURRENT_POSITION = 2
    private const val LAST_OPENED = 5

    /** The latest place in every book that was ever opened. The same file can be listed more than once. */
    @Throws(IOException::class)
    fun read(input: InputStream): List<LithiumPlace> =
        fields(data(input))
            .mapNotNull { (number, value) -> (value as? ByteArray)?.takeIf { number == BOOK }?.let(::place) }
            .groupBy { it.md5 }
            .map { (_, places) -> places.maxBy { it.lastOpened } }

    private fun data(input: InputStream): ByteArray = try {
        ZipInputStream(input).use { zip ->
            generateSequence { zip.nextEntry }.firstOrNull { it.name == "data" }
                ?: throw IOException("Not a Lithium backup")
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = zip.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_BYTES) throw IOException("The backup is too large")
            }
            out.toByteArray()
        }
    } catch (e: ZipException) {
        throw IOException("Not a Lithium backup", e)
    }

    private fun place(message: ByteArray): LithiumPlace? {
        val fields = fields(message).toMap()
        val md5 = (fields[HASH] as? ByteArray)?.decodeToString()?.lowercase()
        val position = (fields[CURRENT_POSITION] as? ByteArray)?.decodeToString()
        val lastOpened = fields[LAST_OPENED] as? Long
        if (md5.isNullOrEmpty() || position.isNullOrEmpty() || lastOpened == null || lastOpened <= 0) return null
        return try {
            val json = JSONObject(position)
            val progression = json.getDouble("position")
            LithiumPlace(md5, json.getString("url"), progression.coerceIn(0.0, 1.0), lastOpened)
                .takeIf { progression.isFinite() && it.chapter.isNotEmpty() }
        } catch (_: JSONException) {
            null
        }
    }

    /** The fields of a protobuf message: numbers as [Long], everything else as its bytes. */
    private fun fields(message: ByteArray): List<Pair<Int, Any>> {
        var at = 0
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (at >= message.size || shift > 63) throw IOException("The backup is damaged")
                val byte = message[at++].toInt()
                result = result or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
            }
        }
        fun bytes(length: Long): ByteArray {
            if (length < 0 || length > message.size - at) throw IOException("The backup is damaged")
            return message.copyOfRange(at, at + length.toInt()).also { at += length.toInt() }
        }
        return buildList {
            while (at < message.size) {
                val key = varint()
                val value: Any = when ((key and 7).toInt()) {
                    0 -> varint()
                    1 -> bytes(8)
                    2 -> bytes(varint())
                    5 -> bytes(4)
                    else -> throw IOException("Unknown data in the backup")
                }
                add((key ushr 3).toInt() to value)
            }
        }
    }
}
