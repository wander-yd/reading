package com.chmouel.liseur.data.koreader

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `.nodes` files are what KOReader's own engine (crengine, commit b32a88ff,
 * the one in v2026.07) finds in the files beside them, which are random text in
 * markup as untidy as that of real books.
 */
class CreDomTest {
    @Test
    fun `a MOBI has the text nodes KOReader finds`() = check("mobi", CreDom.ofMobi(resource("mobi.html")))

    @Test
    fun `a MOBI file is read as KOReader reads it`() {
        val file = File.createTempFile("mobi6", ".mobi")
        try {
            requireNotNull(javaClass.getResourceAsStream("/mobi/mobi6.mobi")).use { from -> file.outputStream().use(from::copyTo) }
            check("mobi6", KoreaderBook.nodes(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `an EPUB chapter has the text nodes KOReader finds`() =
        check("chapter", CreDom.ofSpineFile(resource("chapter.xhtml"), number = 1, count = 1))

    @Test
    fun `chapters are numbered only when there are more`() {
        val markup = "<html><body><p>a</p><p>b</p></body></html>"

        assertEquals(
            listOf("/body/DocFragment/body/p[1]/text()", "/body/DocFragment/body/p[2]/text()"),
            CreDom.ofSpineFile(markup, 1, 1).map { it.pointer },
        )
        assertEquals("/body/DocFragment[3]/body/p[1]/text()", CreDom.ofSpineFile(markup, 3, 4).first().pointer)
    }

    @Test
    fun `a long paragraph is in pieces`() {
        val nodes = CreDom.ofMobi("<html><body><p>${"字".repeat(20_000)}</p></body></html>")

        assertEquals(3, nodes.size)
        assertEquals("/html/body/body/p/text()[3]", nodes.last().pointer.replace("/html/body/p", "/html/body/body/p"))
        assertEquals(20_000, nodes.sumOf { it.text.length })
    }

    private fun check(name: String, nodes: List<CreText>) = assertEquals(
        resource("$name.nodes").trimEnd('\n'),
        nodes.joinToString("\n") { "${it.pointer}\t${it.text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")}" },
    )

    private fun resource(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/koreader/$name")).use { it.readBytes().decodeToString() }
}
