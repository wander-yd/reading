package com.chmouel.liseur.data.mobi

import java.io.ByteArrayOutputStream
import org.jsoup.nodes.Element

/**
 * The older format: one long HTML text, whose links and table of contents
 * name places by byte offset, and whose paragraphs are laid out with `width`
 * (the indent) and `height` (the space above).
 */
internal class Mobi6Content(private val book: MobiFile) {

    private val text = book.text

    /** The text with one character per byte, so that positions in it are byte offsets. */
    private val bytes = String(text, Charsets.ISO_8859_1)
    private val resources = sortedSetOf<Int>()

    fun read(): EpubContent {
        if (text.isEmpty()) throw MobiException("The book is empty")
        val toc = runCatching { book.toc() }.getOrDefault(emptyList())
        val links = LINK.findAll(bytes).mapNotNull { it.groupValues[1].toIntOrNull() }
        val targets = (links + toc.flatMap(::offsets)).filter { it in text.indices }.toSortedSet()
        val starts = splits(toc.flatMap(::offsets).filter { it in text.indices })
        fun href(offset: Int): String? {
            if (offset !in targets) return null
            val part = starts.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
            return "${partName(part)}#${anchor(offset)}"
        }

        val metadata = book.metadata
        val parts = starts.mapIndexed { i, start ->
            val end = starts.getOrElse(i + 1) { text.size }
            val document = MobiMarkup.parse(section(start, end, targets.subSet(start, end)))
            document.select("guide, reference, head > *").remove()
            val body = document.body()
            for (element in body.allElements) adapt(element, ::href)
            EpubPart(partName(i), MobiMarkup.page(metadata.title, metadata.language, STYLE_LINK, MobiMarkup.inner(body)))
        }

        fun entries(from: List<MobiTocEntry>): List<EpubTocEntry> = from.flatMap { entry ->
            val href = entry.target.firstOrNull()?.let(::href)
            val children = entries(entry.children)
            if (href == null) children else listOf(EpubTocEntry(entry.label, href, children))
        }
        return EpubContent(
            parts = parts,
            toc = entries(toc).ifEmpty { linkedToc(::href) },
            extras = mapOf("mobi.css" to STYLE.toByteArray()),
            resources = resources,
        )
    }

    private fun offsets(entry: MobiTocEntry): List<Int> = entry.target.take(1) + entry.children.flatMap(::offsets)

    /** Where the parts start: at the page breaks, and more often where these are too far apart to lay out quickly. */
    private fun splits(chapters: List<Int>): List<Int> {
        val starts = sortedSetOf(0)
        PAGE_BREAK.findAll(bytes).mapTo(starts) { it.range.first }
        var ends = starts.drop(1) + text.size
        starts.toList().zip(ends)
            .filter { (start, end) -> end - start > LARGE_PART }
            .forEach { (start, end) -> chapters.filterTo(starts) { it in start until end } }
        ends = starts.drop(1) + text.size
        starts.toList().zip(ends).forEach { (start, end) ->
            var last = start
            while (end - last > LARGE_PART) {
                last = BLOCK.find(bytes, last + LARGE_PART / 2)?.range?.first ?: break
                if (last < end) starts += last else break
            }
        }
        // A part with nothing to show would be a blank page.
        val all = starts.toList()
        val filled = all.filterIndexed { i, start -> hasContent(start, all.getOrElse(i + 1) { text.size }) }
        return (listOf(0) + filled.drop(1)).distinct()
    }

    private fun hasContent(start: Int, end: Int): Boolean {
        val part = bytes.substring(start, end)
        return part.contains("<img", ignoreCase = true) ||
            part.replace(HEAD, "").replace(TAG, "").replace("&nbsp;", "").any { it > ' ' }
    }

    /** The markup from [start] to [end], with an anchor at each of [targets]. */
    private fun section(start: Int, end: Int, targets: Set<Int>): String {
        val out = ByteArrayOutputStream(end - start + targets.size * 32)
        var copied = start
        for (target in targets) {
            // An offset inside a tag means the tag.
            val open = bytes.lastIndexOf('<', target - 1)
            val at = if (open >= start && bytes.lastIndexOf('>', target - 1) < open) open else target
            if (at > copied) {
                out.write(text, copied, at - copied)
                copied = at
            }
            out.write("<a id=\"${anchor(target)}\"></a>".toByteArray())
        }
        out.write(text, copied, end - copied)
        return book.decode(out.toByteArray()).replace(PAGE_BREAK, "")
    }

    private fun adapt(element: Element, href: (Int) -> String?) {
        val target = element.attr("filepos").toIntOrNull()
        if (target != null) href(target)?.let { element.attr("href", it) }
        element.removeAttr("filepos")

        when (element.tagName()) {
            "img" -> {
                val number = element.attr("recindex").toIntOrNull()?.minus(1)
                if (number != null && book.resource(number) != null) {
                    resources += number
                    element.attr("src", resourceName(number))
                } else {
                    element.removeAttr("src")
                }
                if (!element.hasAttr("alt")) element.attr("alt", "")
                IMAGE_NUMBERS.forEach(element::removeAttr)
            }
            "p", "div", "blockquote", "li", "h1", "h2", "h3", "h4", "h5", "h6" -> {
                val style = listOfNotNull(
                    length(element, "height")?.let { "margin-top:$it" },
                    length(element, "width")?.let { "text-indent:$it" },
                    element.attr("style").ifBlank { null },
                )
                if (style.isNotEmpty()) element.attr("style", style.joinToString(";"))
            }
        }
    }

    private fun length(element: Element, name: String): String? {
        val value = element.attr(name).trim()
        element.removeAttr(name)
        val (number, unit) = LENGTH.matchEntire(value)?.destructured ?: return null
        return number + unit.ifEmpty { "px" }
    }

    /** The contents page of a book without an index. */
    private fun linkedToc(href: (Int) -> String?): List<EpubTocEntry> {
        val start = GUIDE_TOC.find(bytes)?.let { LINK.find(it.value) }?.groupValues?.get(1)?.toIntOrNull() ?: return emptyList()
        if (start !in text.indices) return emptyList()
        val end = PAGE_BREAK.find(bytes, start + 1)?.range?.first ?: text.size
        return MobiMarkup.parse(book.decode(text.copyOfRange(start, end))).select("a[filepos]").mapNotNull { link ->
            val target = link.attr("filepos").toIntOrNull()?.let(href)
            if (target == null || link.text().isBlank()) null else EpubTocEntry(link.text(), target, emptyList())
        }
    }

    private fun partName(number: Int) = "part%05d.xhtml".format(number)

    private fun anchor(offset: Int) = "filepos$offset"

    private companion object {
        const val LARGE_PART = 256 * 1024
        const val STYLE_LINK = "<link rel=\"stylesheet\" type=\"text/css\" href=\"mobi.css\"/>"

        /** What a Kindle does with a paragraph that says nothing about itself. */
        const val STYLE = "p{margin:0;text-indent:1em}\nblockquote{margin:0 0 0 1em}\nimg{max-width:100%}\n"
        val PAGE_BREAK = Regex("<\\s*/?\\s*(?:mbp:)?pagebreak[^>]*>", RegexOption.IGNORE_CASE)
        val LINK = Regex("<[^<>]+filepos=['\"]?(\\d+)[^<>]*>", RegexOption.IGNORE_CASE)
        val GUIDE_TOC = Regex("<reference[^<>]*type=['\"]?toc[^<>]*>", RegexOption.IGNORE_CASE)
        val BLOCK = Regex("<(?:p|div|h[1-6]|blockquote)[\\s>]", RegexOption.IGNORE_CASE)
        val HEAD = Regex("<head>.*?</head>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val TAG = Regex("<[^>]*>")
        val LENGTH = Regex("(-?\\d+(?:\\.\\d+)?)(em|pt|px|%)?")
        val IMAGE_NUMBERS = listOf("recindex", "hirecindex", "lorecindex")
    }
}
