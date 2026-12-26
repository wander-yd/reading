package com.chmouel.liseur.data.koreader

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A passage marked in KOReader, as its metadata file has it. */
internal data class KoreaderMark(
    /** When it was made, on the clock of that device. KOReader does not change it later. */
    val datetime: String,
    val color: String?,
    /** The passage. The reader can have rewritten it, and then [textEdited] is set. */
    val text: String,
    val textEdited: Boolean,
    val note: String?,
    val chapter: String?,
    /** Where it starts and ends: a text node and an offset in it. */
    val pos0: String,
    val pos1: String?,
    /** All that the file says about it. */
    val item: Map<*, *> = emptyMap<Any, Any>(),
) {
    /** [datetime] in epoch milliseconds, for a device in the same time zone. */
    fun createdAt(zone: ZoneId): Long? = try {
        LocalDateTime.parse(datetime, DATETIME).atZone(zone).toInstant().toEpochMilli()
    } catch (_: DateTimeException) {
        null
    }

    companion object {
        private val DATETIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)

        /** [time], in epoch milliseconds, the way KOReader writes it. */
        fun datetime(time: Long, zone: ZoneId): String = DATETIME.format(Instant.ofEpochMilli(time).atZone(zone))
    }
}

/** What is of use in KOReader's metadata file. [domVersion] is how it numbers the parts of the book. */
internal class KoreaderMetadata(val marks: List<KoreaderMark>, val domVersion: Int?)

/** The `metadata.<ext>.lua` that KOReader keeps in the `.sdr` folder beside a book. It is only read here. */
internal object KoreaderSidecar {

    /**
     * What the app calls itself in the files it leaves for KOReader, which
     * passes over a file with its own name in it.
     */
    private const val DEVICE = "reading-app"

    /**
     * A file that KOReader takes [items] over from when it opens the book, and
     * then deletes. An item it has already is replaced when that one is older.
     * Without a time for the whole file it removes nothing: with one, it drops
     * every older mark of its own that is not in the file.
     */
    fun importFile(items: List<Map<*, *>>): ByteArray = LuaData.write(
        linkedMapOf(
            "annotations" to items.withIndex().associate { (index, item) -> index + 1 to item },
            "datetime" to "",
            "device_id" to DEVICE,
        ),
    )

    /** Whether this app made the import file [bytes], rather than KOReader on some device. */
    fun isOurs(bytes: ByteArray): Boolean = try {
        LuaData.read(bytes)["device_id"] == DEVICE
    } catch (_: LuaDataException) {
        false
    }

    /** The highlights and notes in [file]. Marked pages, and marks in books with fixed pages, are left out. */
    fun read(file: ByteArray): KoreaderMetadata {
        val metadata = LuaData.read(file)
        val annotations = metadata["annotations"] as? Map<*, *> ?: emptyMap<Any, Any>()
        return KoreaderMetadata(
            marks = annotations.entries
                .sortedBy { it.key as? Long ?: Long.MAX_VALUE }
                .mapNotNull { (_, item) -> (item as? Map<*, *>)?.let(::mark) },
            domVersion = (metadata["cre_dom_version"] as? Double)?.toInt(),
        )
    }

    private fun mark(item: Map<*, *>): KoreaderMark? {
        fun text(key: String) = (item[key] as? String)?.takeIf { it.isNotBlank() }
        if (item["drawer"] == null) return null
        return KoreaderMark(
            datetime = text("datetime") ?: return null,
            color = text("color"),
            text = text("text") ?: return null,
            textEdited = item["text_edited"] == true,
            note = text("note"),
            chapter = text("chapter"),
            pos0 = text("pos0") ?: return null,
            pos1 = text("pos1"),
            item = item,
        )
    }
}
