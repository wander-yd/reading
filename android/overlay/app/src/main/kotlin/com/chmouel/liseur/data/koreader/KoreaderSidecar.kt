package com.chmouel.liseur.data.koreader

import java.time.DateTimeException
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
) {
    /** [datetime] in epoch milliseconds, for a device in the same time zone. */
    fun createdAt(zone: ZoneId): Long? = try {
        LocalDateTime.parse(datetime, DATETIME).atZone(zone).toInstant().toEpochMilli()
    } catch (_: DateTimeException) {
        null
    }

    private companion object {
        val DATETIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
    }
}

/** The `metadata.<ext>.lua` that KOReader keeps in the `.sdr` folder beside a book. It is only read here. */
internal object KoreaderSidecar {

    /** The highlights and notes in [file]. Marked pages, and marks in books with fixed pages, are left out. */
    fun marks(file: ByteArray): List<KoreaderMark> {
        val annotations = LuaData.read(file)["annotations"] as? Map<*, *> ?: return emptyList()
        return annotations.entries
            .sortedBy { it.key as? Long ?: Long.MAX_VALUE }
            .mapNotNull { (_, item) -> (item as? Map<*, *>)?.let(::mark) }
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
        )
    }
}
