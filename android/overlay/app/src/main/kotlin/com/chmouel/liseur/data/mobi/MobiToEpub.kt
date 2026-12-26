package com.chmouel.liseur.data.mobi

import com.chmouel.liseur.domain.BookFingerprints
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.GregorianCalendar
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.jsoup.nodes.Entities

/** A document of the book being written. [body] is a whole XHTML file. */
internal class EpubPart(val name: String, val body: String)

/** A heading of the table of contents, with the file (and place in it) it leads to. */
internal class EpubTocEntry(val label: String, val href: String, val children: List<EpubTocEntry>)

/** What either half of a MOBI file turns into. */
internal class EpubContent(
    val parts: List<EpubPart>,
    val toc: List<EpubTocEntry>,
    /** Style sheets and drawings, by file name. */
    val extras: Map<String, ByteArray>,
    /** The numbers of the resources the parts and extras use. */
    val resources: Set<Int>,
)

/**
 * Rewrites a MOBI file as an EPUB, which is all the reader can show.
 *
 * The same MOBI always gives the same bytes, so importing a book twice finds
 * the first copy. The MOBI's own KOReader fingerprint travels inside the EPUB:
 * a KOReader device names the book by it, and never sees this file.
 */
object MobiToEpub {

    /** Whether [stream] starts as a MOBI file does. */
    fun isMobi(stream: InputStream): Boolean {
        val start = ByteArray(68)
        var size = 0
        while (size < start.size) {
            val read = stream.read(start, size, start.size - size)
            if (read < 0) return false
            size += read
        }
        return MobiFile.isMobi(start)
    }

    /** Writes [mobi] to [output] as an EPUB. Throws [MobiException] when it is protected or broken. */
    fun convert(mobi: File, output: OutputStream) {
        try {
            RandomAccessFile(mobi, "r").use { write(MobiFile(it), BookFingerprints.partialMd5(mobi), output) }
        } catch (e: IndexOutOfBoundsException) {
            throw MobiException("Broken MOBI file: $e")
        } catch (e: IllegalArgumentException) {
            throw MobiException("Broken MOBI file: $e")
        } catch (e: NegativeArraySizeException) {
            throw MobiException("Broken MOBI file: $e")
        } catch (e: NoSuchElementException) {
            throw MobiException("Broken MOBI file: $e")
        } catch (e: OutOfMemoryError) {
            throw MobiException("MOBI file too large to convert: $e")
        } catch (e: StackOverflowError) {
            throw MobiException("Broken MOBI file: $e")
        }
    }

    /** The KOReader fingerprint of the MOBI that [epub] was made from, or null for any other EPUB. */
    fun sourcePartialMd5(epub: InputStream): String? = try {
        val zip = ZipInputStream(epub)
        zip.nextEntry
        val source = zip.nextEntry
        if (source?.name != SOURCE_ENTRY) {
            null
        } else {
            val text = ByteArray(33)
            var size = 0
            while (size < text.size) {
                val read = zip.read(text, size, text.size - size)
                if (read < 0) break
                size += read
            }
            String(text, 0, size, Charsets.US_ASCII).takeIf(PARTIAL_MD5::matches)
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        // An entry name that is not text.
        null
    }

    private fun write(book: MobiFile, partialMd5: String, output: OutputStream) {
        val content = if (book.isKf8) Kf8Content(book).read() else Mobi6Content(book).read()
        val metadata = book.metadata
        val resources = LinkedHashMap<Int, Pair<String, ByteArray>>()
        for (number in (content.resources + setOfNotNull(book.cover)).sorted()) {
            val data = book.resource(number) ?: continue
            resources[number] = resourceName(number) to data
        }

        ZipOutputStream(output).use { zip ->
            zip.stored("mimetype", "application/epub+zip".toByteArray())
            zip.stored(SOURCE_ENTRY, partialMd5.toByteArray())
            zip.deflated("META-INF/container.xml", CONTAINER.toByteArray())
            zip.deflated("OEBPS/content.opf", opf(metadata, partialMd5, content, resources, book.cover).toByteArray())
            zip.deflated("OEBPS/nav.xhtml", nav(metadata, content).toByteArray())
            for (part in content.parts) zip.deflated("OEBPS/${part.name}", part.body.toByteArray())
            for ((name, data) in content.extras) zip.deflated("OEBPS/$name", data)
            for ((name, data) in resources.values) zip.deflated("OEBPS/$name", data)
        }
    }

    private fun opf(
        metadata: MobiMetadata,
        partialMd5: String,
        content: EpubContent,
        resources: Map<Int, Pair<String, ByteArray>>,
        cover: Int?,
    ) = buildString {
        append(XML_HEADER)
        append("<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"id\">\n")
        append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n")
        append("<dc:identifier id=\"id\">urn:mobi:").append(partialMd5).append("</dc:identifier>\n")
        append("<dc:title>").append(escape(metadata.title)).append("</dc:title>\n")
        append("<dc:language>").append(escape(metadata.language)).append("</dc:language>\n")
        for (author in metadata.authors) append("<dc:creator>").append(escape(author)).append("</dc:creator>\n")
        metadata.publisher?.let { append("<dc:publisher>").append(escape(it)).append("</dc:publisher>\n") }
        metadata.description?.let { append("<dc:description>").append(escape(it)).append("</dc:description>\n") }
        metadata.date?.let { append("<dc:date>").append(escape(it)).append("</dc:date>\n") }
        append("<meta property=\"dcterms:modified\">2000-01-01T00:00:00Z</meta>\n")
        append("</metadata>\n<manifest>\n")
        append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
        content.parts.forEachIndexed { i, part ->
            append("<item id=\"part$i\" href=\"${part.name}\" media-type=\"application/xhtml+xml\"/>\n")
        }
        content.extras.keys.forEachIndexed { i, name ->
            append("<item id=\"extra$i\" href=\"$name\" media-type=\"${if (name.endsWith(".svg")) "image/svg+xml" else "text/css"}\"/>\n")
        }
        for ((number, resource) in resources) {
            val properties = if (number == cover) " properties=\"cover-image\"" else ""
            append("<item id=\"resource$number\" href=\"${resource.first}\" media-type=\"${mediaType(resource.second)}\"$properties/>\n")
        }
        append("</manifest>\n<spine").append(if (metadata.rightToLeft) " page-progression-direction=\"rtl\"" else "").append(">\n")
        content.parts.indices.forEach { append("<itemref idref=\"part$it\"/>\n") }
        append("</spine>\n</package>\n")
    }

    private fun nav(metadata: MobiMetadata, content: EpubContent) = buildString {
        fun list(entries: List<EpubTocEntry>) {
            append("<ol>")
            for (entry in entries) {
                append("<li><a href=\"").append(escape(entry.href)).append("\">")
                append(escape(entry.label.ifBlank { "…" })).append("</a>")
                if (entry.children.isNotEmpty()) list(entry.children)
                append("</li>")
            }
            append("</ol>")
        }
        append(XML_HEADER)
        append("<html xmlns=\"$XHTML\" xmlns:epub=\"$EPUB\"><head><title>").append(escape(metadata.title))
        append("</title></head><body><nav epub:type=\"toc\">")
        list(content.toc.ifEmpty { listOf(EpubTocEntry(metadata.title, content.parts.first().name, emptyList())) })
        append("</nav></body></html>\n")
    }

    private fun mediaType(data: ByteArray): String = when {
        data.startsWith("PNG", 1) -> "image/png"
        data.startsWith("GIF8") -> "image/gif"
        data.startsWith("BM") -> "image/bmp"
        data.startsWith("RIFF") && data.startsWith("WEBP", 8) -> "image/webp"
        data.size > 1 && data.u16(0) == 0xffd8 -> "image/jpeg"
        data.startsWith("OTTO") || (data.size > 3 && data.i32(0) == 0x00010000) -> "font/otf"
        else -> "application/octet-stream"
    }

    private fun ZipOutputStream.deflated(name: String, data: ByteArray) {
        putNextEntry(ZipEntry(name).apply { time = entryTime() })
        write(data)
        closeEntry()
    }

    private fun ZipOutputStream.stored(name: String, data: ByteArray) {
        putNextEntry(
            ZipEntry(name).apply {
                time = entryTime()
                method = ZipEntry.STORED
                size = data.size.toLong()
                compressedSize = data.size.toLong()
                crc = CRC32().apply { update(data) }.value
            },
        )
        write(data)
        closeEntry()
    }

    // The archive stores the local time, so this gives the same bytes in every
    // time zone. ZipEntry.setTimeLocal would do, but needs Android 15.
    private fun entryTime(): Long = GregorianCalendar(2000, 0, 1, 12, 0).timeInMillis

    private const val SOURCE_ENTRY = "META-INF/mobi-partial-md5"
    private val PARTIAL_MD5 = Regex("[0-9a-f]{32}")
    private const val CONTAINER =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles>" +
            "<rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/>" +
            "</rootfiles></container>\n"
}

internal const val XML_HEADER = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
internal const val XHTML = "http://www.w3.org/1999/xhtml"
internal const val EPUB = "http://www.idpf.org/2007/ops"

/** What the file that holds resource [number] is called. The media type is in the manifest. */
internal fun resourceName(number: Int) = "resource%05d".format(number)

/** [text] fit for an XML file, in an attribute or between tags. */
internal fun escape(text: String): String = xmlText(text)
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Titles and labels are kept as they would stand in HTML. */
internal fun unescape(text: String): String = Entities.unescape(text)

/** [text] without the control characters and lone surrogates that XML does not allow. */
internal fun xmlText(text: String): String {
    fun allowed(at: Int): Boolean {
        val char = text[at]
        return when {
            char.isHighSurrogate() -> at + 1 < text.length && text[at + 1].isLowSurrogate()
            char.isLowSurrogate() -> at > 0 && text[at - 1].isHighSurrogate()
            else -> char >= ' ' && char < '\uFFFE' || char == '\n' || char == '\t' || char == '\r'
        }
    }
    if (text.indices.all(::allowed)) return text
    return buildString(text.length) { text.indices.forEach { if (allowed(it)) append(text[it]) } }
}
