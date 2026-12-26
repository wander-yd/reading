package com.chmouel.liseur.data.koreader

import com.chmouel.liseur.data.bookorbit.BookOrbitEpubPackage
import com.chmouel.liseur.data.mobi.MobiFile
import com.chmouel.liseur.data.mobi.MobiToEpub
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/** The texts of a book: as KOReader names them, and as this app shows them. */
internal object KoreaderBook {

    /** The text nodes KOReader finds in [file], a MOBI or an EPUB. */
    fun nodes(file: File): List<CreText> {
        if (file.inputStream().use(MobiToEpub::isMobi)) {
            // KOReader reads the older half of a file that has both.
            return RandomAccessFile(file, "r").use { input ->
                val mobi = MobiFile(input, preferMobi6 = true)
                CreDom.ofMobi(mobi.decode(mobi.text))
            }
        }
        val spine = BookOrbitEpubPackage.parse(file).spine
        return ZipFile(file).use { zip ->
            spine.flatMapIndexed { index, item ->
                val entry = zip.getEntry(item.href)
                    ?.takeIf { it.size <= BookOrbitEpubPackage.MAX_XML_BYTES }
                    ?: return@flatMapIndexed emptyList()
                val markup = zip.getInputStream(entry).use { it.readBytes() }.toString(Charsets.UTF_8)
                CreDom.ofSpineFile(markup.removePrefix("\uFEFF"), index + 1, spine.size)
            }
        }
    }

    /** The text of an XHTML file the way the page's `body.textContent` has it, less scripts and styles. */
    fun shownText(xhtml: String): String {
        val body = Jsoup.parse(xhtml, "", Parser.xmlParser()).getElementsByTag("body").first() ?: return ""
        val text = StringBuilder()
        fun collect(node: Node) {
            for (child in node.childNodes()) {
                if (child is TextNode) {
                    text.append(child.wholeText)
                } else if (child is Element && child.normalName() != "script" && child.normalName() != "style") {
                    collect(child)
                }
            }
        }
        collect(body)
        return text.toString()
    }
}
