package com.chmouel.liseur.data.mobi

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.zip.InflaterInputStream

/** A MOBI file that cannot be read; [isProtected] when that is because it has DRM. */
class MobiException(message: String, val isProtected: Boolean = false) : IOException(message)

/** One line of a book's table of contents. [target] is a byte offset, or a fragment and an offset in it. */
internal class MobiTocEntry(val label: String, val target: List<Int>, val children: MutableList<MobiTocEntry> = mutableListOf())

internal class MobiMetadata(
    val title: String,
    val authors: List<String>,
    val language: String,
    val publisher: String?,
    val description: String?,
    val date: String?,
    val rightToLeft: Boolean,
)

/** An index record's entries, and the strings they refer to by offset. */
internal class MobiIndex(val entries: List<Entry>, val strings: Map<Int, ByteArray>) {
    class Entry(val name: String, val tags: Map<Int, List<Int>>)
}

/**
 * The records of an unprotected Kindle file: MOBI 6, KF8 (AZW3), or both in
 * one file, in which case the KF8 half is read unless [preferMobi6][MobiFile] is set.
 *
 * Follows the MIT-licensed `mobi.js` of foliate-js, Copyright (c) 2022 John
 * Factotum; see `LICENSE-foliate-js`.
 */
internal class MobiFile(private val file: RandomAccessFile, preferMobi6: Boolean = false) {

    private val offsets: LongArray
    private val header: ByteArray
    private val exth: Map<Int, List<ByteArray>>

    /** Where the half that is read starts; its own record numbers count from here. */
    private val base: Int
    private val firstResource: Int

    val isKf8: Boolean

    init {
        val start = readAt(0, 78)
        if (String(start, 60, 8, Charsets.ISO_8859_1) != "BOOKMOBI") throw MobiException("Not a MOBI file")
        val count = start.u16(76)
        val table = readAt(78, count * 8)
        offsets = LongArray(count + 1) { if (it < count) table.u32(it * 8) else file.length() }

        val first = checkedHeader(0)
        val firstExth = readExth(first)
        firstResource = first.field(108) ?: NONE
        val boundary = firstExth[EXTH_BOUNDARY]?.first()?.takeIf { it.size == 4 }?.i32(0) ?: NONE
        val second = if (!preferMobi6 && first.version() < 8 && boundary in 1 until count) {
            runCatching { checkedHeader(boundary) }.getOrNull()?.takeIf { it.version() >= 8 }
        } else {
            null
        }
        base = if (second != null) boundary else 0
        header = second ?: first
        exth = if (second != null) readExth(second) else firstExth
        isKf8 = header.version() >= 8
    }

    /** The text of the book, markup included, as the bytes its offsets count. */
    val text: ByteArray by lazy(::readText)

    val charset: Charset by lazy {
        if (header.u32(28) == UTF_8.toLong()) Charsets.UTF_8 else MobiCharset.detect(text)
    }

    val metadata: MobiMetadata by lazy {
        val titleAt = header.i32(84)
        val titleLength = header.i32(88)
        val fullName = if (titleAt >= 0 && titleLength > 0 && titleAt + titleLength <= header.size) {
            decodeName(header.copyOfRange(titleAt, titleAt + titleLength))
        } else {
            ""
        }
        MobiMetadata(
            title = (strings(EXTH_TITLE).firstOrNull() ?: fullName.trim()).ifBlank { "MOBI" },
            authors = strings(EXTH_AUTHOR),
            language = strings(EXTH_LANGUAGE).firstOrNull()?.takeIf(LANGUAGE_TAG::matches) ?: localeLanguage(),
            publisher = strings(EXTH_PUBLISHER).firstOrNull(),
            description = strings(EXTH_DESCRIPTION).firstOrNull(),
            date = strings(EXTH_DATE).firstOrNull(),
            rightToLeft = strings(EXTH_PAGE_PROGRESSION).firstOrNull() == "rtl",
        )
    }

    /** The cover's resource number, if the book names one. */
    val cover: Int?
        get() = exth[EXTH_COVER]?.first()?.takeIf { it.size == 4 }?.i32(0)?.takeIf { it >= 0 }

    /** The number of a record named by the header field at [at], or null when the book has none. */
    fun recordNumber(at: Int): Int? = header.field(at)?.takeIf { it != NONE && base + it < offsets.size - 1 }

    fun record(number: Int): ByteArray = absoluteRecord(base + number)

    /** An image, a font (unscrambled) or another embedded file, or null when it is missing. */
    fun resource(number: Int): ByteArray? {
        if (firstResource == NONE || number < 0 || firstResource + number >= offsets.size - 1) return null
        val data = absoluteRecord(firstResource + number)
        return if (data.startsWith("FONT")) runCatching { font(data) }.getOrNull() else data
    }

    fun decode(bytes: ByteArray): String = String(bytes, charset)

    fun index(number: Int): MobiIndex {
        val main = record(number)
        if (!main.startsWith("INDX")) throw MobiException("Broken index")
        val tagx = main.i32(4)
        if (!main.startsWith("TAGX", tagx)) throw MobiException("Broken index")
        val controlBytes = main.i32(tagx + 8)
        val tagTable = (tagx + 12 until tagx + main.i32(tagx + 4) step 4).map { main.copyOfRange(it, it + 4) }
        val recordCount = main.i32(24)

        val strings = HashMap<Int, ByteArray>()
        for (i in 0 until main.i32(52)) {
            val data = record(number + recordCount + 1 + i)
            var at = 0
            while (at < data.size) {
                val length = VarLen(data, at)
                val from = at + length.size
                val to = from + length.value
                if (to > data.size) break
                strings[i * 0x10000 + at] = data.copyOfRange(from, to)
                at = to
            }
        }

        val entries = ArrayList<MobiIndex.Entry>()
        for (i in 1..recordCount) {
            val data = record(number + i)
            if (!data.startsWith("INDX")) throw MobiException("Broken index")
            val positions = data.i32(20) + 4
            repeat(data.i32(24)) { entry ->
                val at = data.u16(positions + 2 * entry)
                val nameEnd = at + 1 + data.u8(at)
                val name = String(data, at + 1, nameEnd - at - 1, Charsets.UTF_8)
                entries += MobiIndex.Entry(name, readTags(data, nameEnd, controlBytes, tagTable))
            }
        }
        return MobiIndex(entries, strings)
    }

    /** The table of contents, with [positionTag] naming the index tag that holds each entry's place. */
    fun toc(): List<MobiTocEntry> {
        val index = index(recordNumber(HEADER_NCX) ?: return emptyList())
        val positionTag = if (isKf8) 6 else 1
        val entries = index.entries.map { entry ->
            val label = entry.tags[3]?.firstOrNull()?.let(index.strings::get)?.let(::decode).orEmpty()
            MobiTocEntry(unescape(label), entry.tags[positionTag].orEmpty())
        }
        val roots = ArrayList<MobiTocEntry>()
        entries.forEachIndexed { i, entry ->
            // A parent is always listed before its children.
            val parent = index.entries[i].tags[21]?.firstOrNull()?.takeIf { it < i }
            (if (parent == null) roots else entries[parent].children) += entry
        }
        return roots
    }

    private fun readTags(data: ByteArray, start: Int, controlBytes: Int, tagTable: List<ByteArray>): Map<Int, List<Int>> {
        class Pending(val tag: Int, val count: Int?, val bytes: Int, val valuesPerEntry: Int)

        var at = start + controlBytes
        var controlByte = start
        val pending = ArrayList<Pending>()
        for (definition in tagTable) {
            val tag = definition.u8(0)
            val valuesPerEntry = definition.u8(1)
            val mask = definition.u8(2)
            if (definition.u8(3) and 1 != 0) {
                controlByte++
                continue
            }
            val value = data.u8(controlByte) and mask
            when {
                value == 0 -> Unit
                value == mask && Integer.bitCount(mask) > 1 -> {
                    val bytes = VarLen(data, at)
                    at += bytes.size
                    pending += Pending(tag, null, bytes.value, valuesPerEntry)
                }
                else -> pending += Pending(tag, value shr Integer.numberOfTrailingZeros(mask), 0, valuesPerEntry)
            }
        }
        return pending.associate { item ->
            val values = ArrayList<Int>()
            val end = at + item.bytes
            while (if (item.count != null) values.size < item.count * item.valuesPerEntry else at < end) {
                if (at >= data.size) throw MobiException("Broken index")
                val value = VarLen(data, at)
                values += value.value
                at += value.size
            }
            item.tag to values
        }
    }

    private fun readText(): ByteArray {
        val decompress: (ByteArray) -> ByteArray = when (header.u16(0)) {
            1 -> { data -> data }
            2 -> ::unpackPalmDoc
            HUFF_CDIC -> MobiHuffman(
                huff = record(header.i32(112)),
                dictionaries = (1 until header.i32(116)).map { record(header.i32(112) + it) },
            )::unpack
            else -> throw MobiException("Unknown compression")
        }
        val flags = if (16 + header.i32(20) >= 244) header.u16(242) else 0
        val out = ByteArrayOutputStream()
        for (i in 1..header.u16(8)) {
            val data = record(i)
            out.write(decompress(data.copyOf(textEnd(data, flags))))
            if (out.size() > MAX_TEXT) throw MobiException("The text is too large")
        }
        return out.toByteArray()
    }

    /** Where a text record's text stops and the extra entries that [flags] announces begin. */
    private fun textEnd(data: ByteArray, flags: Int): Int {
        var end = data.size
        repeat(Integer.bitCount(flags shr 1)) {
            var size = 0
            for (at in maxOf(0, end - 4) until end) {
                val byte = data.u8(at)
                if (byte and 0x80 != 0) size = 0
                size = (size shl 7) or (byte and 0x7f)
            }
            end -= size
            if (end < 0) throw MobiException("Broken text record")
        }
        if (flags and 1 != 0 && end > 0) end -= (data.u8(end - 1) and 3) + 1
        return maxOf(end, 0)
    }

    private fun checkedHeader(number: Int): ByteArray {
        val data = absoluteRecord(number)
        if (data.size < 132 || !data.startsWith("MOBI", 16)) throw MobiException("Not a MOBI book")
        if (data.u16(12) != 0) throw MobiException("This book has DRM", isProtected = true)
        return data
    }

    private fun readExth(header: ByteArray): Map<Int, List<ByteArray>> {
        val start = 16 + header.i32(20)
        if (header.i32(128) and 0x40 == 0 || !header.startsWith("EXTH", start)) return emptyMap()
        val records = LinkedHashMap<Int, MutableList<ByteArray>>()
        var at = start + 12
        repeat(header.i32(start + 8)) {
            if (at + 8 > header.size) return records
            val length = header.i32(at + 4)
            if (length < 8 || at + length > header.size) return records
            records.getOrPut(header.i32(at)) { ArrayList() } += header.copyOfRange(at + 8, at + length)
            at += length
        }
        return records
    }

    private fun strings(type: Int): List<String> =
        exth[type].orEmpty().map { unescape(decodeName(it)).trim() }.filter(String::isNotEmpty)

    /** Some tools write the title and author as UTF-8 whatever the text is in. */
    private fun decodeName(bytes: ByteArray): String =
        String(bytes, if (MobiCharset.isUtf8(bytes)) Charsets.UTF_8 else charset)

    private fun localeLanguage(): String {
        val locale = header.i32(92)
        return when (locale and 0x3ff) {
            4 -> if ((locale shr 10) and 0x3f in setOf(1, 3, 5)) "zh-Hant" else "zh"
            9 -> "en"
            17 -> "ja"
            18 -> "ko"
            else -> when (charset.name()) {
                "Big5" -> "zh-Hant"
                "GB18030" -> "zh"
                else -> "und"
            }
        }
    }

    private fun font(data: ByteArray): ByteArray {
        val flags = data.i32(8)
        val body = data.copyOfRange(data.i32(12), data.size)
        if (flags and 2 != 0) {
            val keyLength = data.i32(16)
            val key = data.copyOfRange(data.i32(20), data.i32(20) + keyLength)
            for (i in 0 until minOf(if (keyLength == 16) 1024 else 1040, body.size)) {
                body[i] = (body[i].toInt() xor key[i % keyLength].toInt()).toByte()
            }
        }
        if (flags and 1 == 0) return body
        val out = ByteArrayOutputStream()
        InflaterInputStream(body.inputStream()).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_FONT) throw MobiException("The font is too large")
            }
        }
        return out.toByteArray()
    }

    private fun absoluteRecord(number: Int): ByteArray {
        if (number < 0 || number >= offsets.size - 1) throw MobiException("Missing record")
        val length = offsets[number + 1] - offsets[number]
        if (length < 0 || length > MAX_RECORD) throw MobiException("Broken record")
        return readAt(offsets[number], length.toInt())
    }

    private fun readAt(at: Long, length: Int): ByteArray {
        if (at < 0 || at + length > file.length()) throw MobiException("The file is cut short")
        file.seek(at)
        return ByteArray(length).also(file::readFully)
    }

    private fun ByteArray.version() = i32(36)

    /** A header field, or null when this book's header stops before it. */
    private fun ByteArray.field(at: Int): Int? = if (at + 4 <= minOf(16 + i32(20), size)) i32(at) else null

    companion object {
        const val HEADER_FLOWS = 192
        const val HEADER_NCX = 244
        const val HEADER_FRAGMENTS = 248
        const val HEADER_SKELETONS = 252

        private const val NONE = -1
        private const val UTF_8 = 65001
        private const val HUFF_CDIC = 17480
        private const val MAX_RECORD = 64L * 1024 * 1024
        private const val MAX_TEXT = 128 * 1024 * 1024
        private const val MAX_FONT = 64 * 1024 * 1024

        private const val EXTH_AUTHOR = 100
        private const val EXTH_PUBLISHER = 101
        private const val EXTH_DESCRIPTION = 103
        private const val EXTH_DATE = 106
        private const val EXTH_BOUNDARY = 121
        private const val EXTH_COVER = 201
        private const val EXTH_TITLE = 503
        private const val EXTH_LANGUAGE = 524
        private const val EXTH_PAGE_PROGRESSION = 527

        private val LANGUAGE_TAG = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")

        /** Whether the first bytes of a file, at least 68, are a MOBI file's. */
        fun isMobi(start: ByteArray): Boolean = start.size >= 68 && start.startsWith("BOOKMOBI", 60)
    }
}

/** A number spread over up to four bytes, seven bits each, the last one marked by its top bit. */
internal class VarLen(data: ByteArray, at: Int) {
    val value: Int
    val size: Int

    init {
        var number = 0
        var used = 0
        // String records are padded with zeros, so a number can run into the end.
        while (used < 4 && at + used < data.size) {
            val byte = data.u8(at + used)
            number = (number shl 7) or (byte and 0x7f)
            used++
            if (byte and 0x80 != 0) break
        }
        value = number
        size = maxOf(used, 1)
    }
}

internal fun unpackPalmDoc(data: ByteArray): ByteArray {
    var out = ByteArray(4096)
    var size = 0
    fun put(byte: Int) {
        if (size == out.size) out = out.copyOf(size * 2)
        out[size++] = byte.toByte()
    }
    var at = 0
    while (at < data.size) {
        val byte = data.u8(at++)
        when {
            byte in 1..8 -> repeat(byte) { if (at < data.size) put(data.u8(at++)) }
            byte <= 0x7f -> put(byte)
            byte >= 0xc0 -> {
                put(' '.code)
                put(byte xor 0x80)
            }
            at < data.size -> {
                val pair = (byte shl 8) or data.u8(at++)
                val distance = (pair and 0x3fff) shr 3
                if (distance == 0 || distance > size) throw MobiException("Broken text record")
                repeat((pair and 7) + 3) { put(out[size - distance].toInt()) }
            }
        }
    }
    return out.copyOf(size)
}

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xff
internal fun ByteArray.u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
internal fun ByteArray.i32(at: Int): Int = (u16(at) shl 16) or u16(at + 2)
internal fun ByteArray.u32(at: Int): Long = i32(at).toLong() and 0xffffffffL
internal fun ByteArray.startsWith(magic: String, at: Int = 0): Boolean =
    at >= 0 && at + magic.length <= size && magic.indices.all { this[at + it].toInt() == magic[it].code }
