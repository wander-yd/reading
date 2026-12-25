package com.chmouel.liseur.data.mobi

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/**
 * The newer format, close to an EPUB taken apart: files cut into a skeleton
 * and fragments, followed by the style sheets, with `kindle:` addresses.
 */
internal class Kf8Content(private val book: MobiFile) {

    private class Fragment(val number: Int, val insertAt: Int, val offset: Int, val length: Int)
    private class Section(val name: String, val bytes: ByteArray, val fragmentStarts: Map<Int, Int>)

    private val text = book.text
    private val flows: List<IntRange> = readFlows()
    private val resources = sortedSetOf<Int>()
    private val extras = LinkedHashMap<String, ByteArray>()
    private val extraNames = HashMap<Int, String>()

    /** The id each `(fragment, offset)` a link names has, once [name] has seen it. */
    private val ids = HashMap<Pair<Int, Int>, String?>()

    fun read(): EpubContent {
        val sections = readSections()
        val sectionOf = HashMap<Int, Section>()
        sections.forEach { section -> section.fragmentStarts.keys.forEach { sectionOf[it] = section } }

        val toc = runCatching { book.toc() }.getOrDefault(emptyList())
        val targets = LinkedHashSet<Pair<Int, Int>>()
        fun collect(entry: MobiTocEntry) {
            if (entry.target.size >= 2) targets += entry.target[0] to entry.target[1]
            entry.children.forEach(::collect)
        }
        toc.forEach(::collect)
        for (section in sections) {
            POSITION.findAll(String(section.bytes, Charsets.ISO_8859_1)).mapNotNullTo(targets, ::position)
        }
        val named = sections.associateWith { section -> name(section, targets.filter { sectionOf[it.first] === section }) }

        fun href(target: Pair<Int, Int>): String? {
            val section = sectionOf[target.first] ?: return null
            return section.name + ids[target]?.let { "#" + escape(it) }.orEmpty()
        }

        val metadata = book.metadata
        val parts = sections.map { section ->
            val markup = xmlText(book.decode(named.getValue(section)))
                .replace(POSITION) { match -> position(match)?.let(::href) ?: "#" }
                .let(::localAddresses)
                .replace(AID, "")
            EpubPart(section.name, if (isXhtml(markup)) markup else repaired(markup, metadata))
        }

        fun entries(from: List<MobiTocEntry>): List<EpubTocEntry> = from.flatMap { entry ->
            val href = if (entry.target.size >= 2) href(entry.target[0] to entry.target[1]) else null
            val children = entries(entry.children)
            if (href == null) children else listOf(EpubTocEntry(entry.label, href, children))
        }
        return EpubContent(parts, entries(toc), extras, resources)
    }

    private fun readFlows(): List<IntRange> {
        val table = book.recordNumber(MobiFile.HEADER_FLOWS)?.let(book::record)
        if (table == null || !table.startsWith("FDST")) return listOf(text.indices)
        return (0 until table.i32(8)).map { table.i32(12 + it * 8) until minOf(table.i32(16 + it * 8), text.size) }
    }

    private fun readSections(): List<Section> {
        val skeletons = book.index(book.recordNumber(MobiFile.HEADER_SKELETONS) ?: throw MobiException("The book has no text")).entries
        val fragments = book.recordNumber(MobiFile.HEADER_FRAGMENTS)?.let(book::index)?.entries.orEmpty().map { entry ->
            Fragment(
                number = entry.tags.getValue(4)[0],
                insertAt = entry.name.trim().toInt(),
                offset = entry.tags.getValue(6)[0],
                length = entry.tags.getValue(6)[1],
            )
        }
        var used = 0
        val sections = skeletons.mapIndexedNotNull { i, skeleton ->
            val count = skeleton.tags.getValue(1)[0]
            val (offset, length) = skeleton.tags.getValue(6)
            val own = fragments.subList(used, used + count)
            used += count
            if (own.isEmpty()) null else assemble("part%05d.xhtml".format(i), offset, length, own)
        }
        if (sections.isEmpty()) throw MobiException("The book has no text")
        return sections
    }

    /** Puts [fragments] back where they were cut out of the file that starts at [offset]. */
    private fun assemble(name: String, offset: Int, length: Int, fragments: List<Fragment>): Section {
        val out = StringBuilder(String(text, offset, length, Charsets.ISO_8859_1))
        val starts = LinkedHashMap<Int, Int>()
        var from = offset + length
        for (fragment in fragments) {
            val at = (fragment.insertAt - offset).coerceIn(0, out.length)
            out.insert(at, String(text, from, fragment.length, Charsets.ISO_8859_1))
            for (entry in starts) if (entry.value > at) entry.setValue(entry.value + fragment.length)
            starts[fragment.number] = at
            from += fragment.length
        }
        return Section(name, out.toString().toByteArray(Charsets.ISO_8859_1), starts)
    }

    /** The section's bytes with an id on every tag that one of [targets] points to. */
    private fun name(section: Section, targets: List<Pair<Int, Int>>): ByteArray {
        val markup = String(section.bytes, Charsets.ISO_8859_1)
        val added = java.util.TreeMap<Int, String>()
        val known = HashMap<Int, String>()
        for (target in targets) {
            val at = section.fragmentStarts.getValue(target.first) + target.second
            if (at > markup.length) continue
            val open = markup.lastIndexOf('<', maxOf(at - 1, 0))
            val inTag = open >= 0 && at > open && markup.lastIndexOf('>', maxOf(at - 1, 0)) < open
            val tag = TAG.find(markup, if (inTag) open else at) ?: continue
            val start = tag.range.first
            if (tag.groupValues[1].lowercase() in HEAD_TAGS) continue
            ids[target] = known.getOrPut(start) {
                ID.find(tag.value)?.groupValues?.get(1)?.let { book.decode(it.toByteArray(Charsets.ISO_8859_1)) }
                    ?: "kindle-${target.first}-${target.second}".also { added[start + 1 + tag.groupValues[1].length] = " id=\"$it\"" }
            }
        }
        if (added.isEmpty()) return section.bytes
        val out = StringBuilder(markup)
        for ((at, id) in added.descendingMap()) out.insert(at, id)
        return out.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun position(match: MatchResult): Pair<Int, Int>? {
        val fragment = match.groupValues[1].toIntOrNull(32) ?: return null
        val offset = match.groupValues[2].toIntOrNull(32) ?: return null
        return fragment to offset
    }

    /** [content] with its `kindle:` addresses replaced by files, which are noted down to be written. */
    private fun localAddresses(content: String): String = content
        .replace(FLOW) { match ->
            match.groupValues[1].toIntOrNull(32)?.let { extra(it, match.groupValues[2]) } ?: "missing"
        }
        .replace(EMBED) { match ->
            val number = match.groupValues[1].toIntOrNull(32)?.minus(1)
            if (number != null && book.resource(number) != null) {
                resources += number
                resourceName(number)
            } else {
                "missing"
            }
        }

    private fun extra(number: Int, type: String): String? {
        extraNames[number]?.let { return it }
        val range = flows.getOrNull(number) ?: return null
        val name = "flow%04d.%s".format(number, if (type.contains("svg")) "svg" else "css")
        // Named before it is read, because style sheets can import each other.
        extraNames[number] = name
        extras[name] = localAddresses(book.decode(text.copyOfRange(range.first, range.last + 1))).toByteArray()
        return name
    }

    private fun isXhtml(markup: String): Boolean = try {
        var root: String? = null
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: org.xml.sax.Attributes?) {
                if (root == null) root = uri
            }

            override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))
            override fun fatalError(e: org.xml.sax.SAXParseException) = throw e
        }
        SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader.apply {
            contentHandler = handler
            entityResolver = handler
            errorHandler = handler
        }.parse(InputSource(StringReader(markup)))
        root == XHTML
    } catch (_: SAXException) {
        false
    }

    private fun repaired(markup: String, metadata: MobiMetadata): String {
        val document = MobiMarkup.parse(markup)
        val styles = document.select("link[rel=stylesheet], style").joinToString("") {
            MobiMarkup.clean(it)
            it.outerHtml()
        }
        document.select("head > *").remove()
        val body = document.body()
        val content = MobiMarkup.inner(body)
        MobiMarkup.clean(body)
        val attributes = body.attributes().joinToString("") { " ${it.key}=\"${escape(it.value)}\"" }
        return MobiMarkup.page(metadata.title, metadata.language, styles, content, attributes)
    }

    private companion object {
        val POSITION = Regex("kindle:pos:fid:([0-9A-Va-v]+):off:([0-9A-Va-v]+)")
        val FLOW = Regex("kindle:flow:([0-9A-Va-v]+)(?:\\?mime=([\\w.+/-]+))?")
        val EMBED = Regex("kindle:embed:([0-9A-Va-v]+)(?:\\?mime=[\\w.+/-]+)?")
        val TAG = Regex("<([A-Za-z][A-Za-z0-9:]*)[^<>]*>")
        val ID = Regex("\\sid\\s*=\\s*[\"']([^\"']+)[\"']")
        val AID = Regex("\\said=\"[^\"]*\"")
        val HEAD_TAGS = setOf("html", "head", "title", "meta", "link", "style")
    }
}
