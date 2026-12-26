package com.chmouel.liseur.data.koreader

import org.jsoup.nodes.Entities

/** A text node of the tree KOReader makes of a book. [pointer] is what KOReader calls it, without an offset. */
internal class CreText(val pointer: String, val text: String)

/**
 * The text nodes KOReader's engine (crengine) finds in a book, in reading
 * order, under the names it gives them. KOReader keeps a highlight as two such
 * names with offsets, so they have to be worked out just as the engine does:
 * a paragraph counted differently puts every later highlight in another one.
 *
 * This follows the engine's own HTML parser (`LVXMLParser`,
 * `ldomDocumentWriterFilter`), oddities included, for the DOM version KOReader
 * has used since 2024 (20240114). A style sheet that changes what is a block is
 * the one thing it does not see: that only matters for blank text nodes.
 */
internal object CreDom {
    const val VERSION = 20240114

    /** The nodes of a MOBI, whose [markup] is one long HTML text. */
    fun ofMobi(markup: String): List<CreText> {
        val builder = LooseBuilder()
        Parser(markup, builder).parse()
        return builder.root.texts("")
    }

    /** The nodes of the `<body>` of one spine file of an EPUB that has [count] of them. [number] counts from 1. */
    fun ofSpineFile(markup: String, number: Int, count: Int): List<CreText> {
        val builder = StrictBuilder()
        Parser(markup, builder).parse()
        val body = builder.body ?: return emptyList()
        return body.texts(if (count == 1) "/body/DocFragment/body" else "/body/DocFragment[$number]/body")
    }

    private class Node(val name: String, val parent: Node?) {
        val id = ORDER[name] ?: OTHER
        val pre: Boolean = name in PREFORMATTED || parent?.pre == true
        val children = ArrayList<Any>()

        /** Whether the engine lays this out as a block. An inline element with nothing but blocks in it becomes one. */
        private val block: Boolean by lazy(LazyThreadSafetyMode.NONE) {
            if (id <= SPECIAL_END && name !in INLINE) {
                true
            } else {
                val elements = children.filterIsInstance<Node>().filter { it.name !in HIDDEN }
                elements.isNotEmpty() && elements.all { it.block } && children.none { it is String && !blank(it) }
            }
        }

        /** [children] without the blank texts next to blocks, which the engine drops when it lays out the page. */
        private fun shown(): List<Any> {
            if (pre || children.none { it is Node && it.block }) return children
            if (id > SPECIAL_END || name in INLINE) {
                if (block) return children
                return children.filterIndexed { at, child ->
                    child is Node || !blank(child as String) ||
                        listOf(at - 1, at + 1).none { (children.getOrNull(it) as? Node)?.block == true }
                }
            }
            val shown = ArrayList<Any>(children.size)
            val run = ArrayList<Any>()
            fun endRun() {
                val inner = run.dropWhile { it is String && blank(it) }
                val last = inner.lastOrNull()
                shown.addAll(if (last is String && blank(last)) inner.dropLast(1) else inner)
                run.clear()
            }
            for (child in children) {
                if (child is Node && child.block) {
                    endRun()
                    shown += child
                } else {
                    run += child
                }
            }
            endRun()
            return shown
        }

        fun texts(path: String): List<CreText> = ArrayList<CreText>().also { collect(path, it) }

        private fun collect(path: String, into: MutableList<CreText>) {
            val children = shown()
            val names = children.filterIsInstance<Node>().groupingBy { it.name }.eachCount()
            val textCount = children.count { it is String }
            val seen = HashMap<String, Int>()
            var textsSeen = 0
            for (child in children) {
                if (child is Node) {
                    val index = (seen[child.name] ?: 0) + 1
                    seen[child.name] = index
                    if (child.name in HIDDEN) continue
                    child.collect(if (names.getValue(child.name) > 1) "$path/${child.name}[$index]" else "$path/${child.name}", into)
                } else {
                    textsSeen++
                    into += CreText(if (textCount > 1) "$path/text()[$textsSeen]" else "$path/text()", child as String)
                }
            }
        }
    }

    private abstract class Builder {
        var current: Node? = null

        val pre: Boolean get() = current?.pre == true

        abstract fun open(name: String)

        /** At the end of an opening tag. */
        open fun entered() = Unit
        abstract fun close(name: String, selfClosing: Boolean)
        abstract fun text(text: String)

        protected fun append(node: Node, text: String, beforeLast: Boolean = false) {
            if (node.children.isEmpty() && !node.pre && node.id <= SPECIAL_END && node.name !in INLINE && blank(text)) return
            var kept = text
            if (node.children.isEmpty() && (node.name == "pre" || node.name == "textarea")) kept = kept.removePrefix("\n")
            if (beforeLast) node.children.add(node.children.size - 1, kept) else node.children.add(kept)
        }
    }

    /** For the files of an EPUB: tags mean what they say. */
    private class StrictBuilder : Builder() {
        var body: Node? = null
            private set

        override fun open(name: String) {
            val inside = current
            if (inside == null) {
                if (name == "body" && body == null) current = Node(name, null).also { body = it }
                return
            }
            current = Node(name, inside).also { inside.children += it }
        }

        override fun close(name: String, selfClosing: Boolean) {
            var node = current
            while (node != null && node.name != name) node = node.parent
            if (node != null) current = node.parent
        }

        override fun text(text: String) {
            val node = current ?: return
            if (node.name !in NO_TEXT) append(node, text)
        }
    }

    /** For everything else: much as a browser does with loose HTML. */
    private class LooseBuilder : Builder() {
        val root = Node("", null)
        private var htmlSeen = false
        private var headSeen = false
        private var bodySeen = false
        private var lastParagraph: Node? = null
        private var fostered: Node? = null
        private var beforeFostering: Node? = null
        private var emptyElement = false
        private var ignored = false

        init {
            current = root
        }

        private val currentId: Int get() = current?.id ?: 0

        override fun open(name: String) {
            if (name.startsWith("?")) {
                ignored = true
                return
            }
            val id = ORDER[name] ?: OTHER
            var beforeLast = false
            var accepted = true
            if (startsFostering(id)) beforeLast = true else accepted = prepareOpening(name, id)
            if (!accepted) {
                ignored = true
                return
            }
            val parent = current ?: root
            val node = Node(name, parent)
            if (beforeLast) parent.children.add(parent.children.size - 1, node) else parent.children += node
            current = node
            if (beforeLast) fostered = node
            if (name == "p") lastParagraph = node
        }

        override fun entered() {
            if (ignored) {
                ignored = false
            } else if (emptyElement) {
                emptyElement = false
                current = current?.parent
            }
        }

        private fun insert(name: String) {
            open(name)
            entered()
        }

        private fun ensureBody(name: String, id: Int, text: Boolean) {
            if (bodySeen) return
            if (!headSeen) {
                if (!htmlSeen) {
                    htmlSeen = true
                    if (name != "html") insert("html")
                }
                if (id in HEAD..LINK || name == "noscript") {
                    headSeen = true
                    if (name != "head") insert("head")
                }
            }
            if (id >= BODY || (text && (current?.name == "html" || current?.name == "head"))) {
                if (headSeen) close("head", false) else headSeen = true
                bodySeen = true
                if (name != "body") insert("body")
            }
        }

        /** Closes and adds what a new [name] needs closed and added. False when the tag is to be passed over. */
        private fun prepareOpening(name: String, id: Int): Boolean {
            ensureBody(name, id, text = false)
            when (name) {
                "th", "td" -> {
                    closeUpTo { if (it.name == "td" || it.name == "th") true else if (it.name in TABLE_SCOPE) false else null }
                    if (currentId !in TABLE..TR) return false
                    if (current?.name != "tr") insert("tr")
                }
                "tr" -> {
                    closeNamed(name, TABLE_SCOPE)
                    if (currentId !in TABLE..TFOOT) return false
                    if (currentId !in THEAD..TFOOT) insert("tbody")
                }
                "col" -> {
                    closeNamed(name, TABLE_SCOPE)
                    if (currentId !in TABLE..TD) return false
                    if (current?.name != "colgroup") insert("colgroup")
                }
                "thead", "tbody", "tfoot", "caption", "colgroup" -> {
                    closeUpTo { if (it.parent?.name == "table") true else if (it.name in TABLE_SCOPE) false else null }
                    if (current?.name != "table") return false
                }
                "li" -> closeUpTo { if (it.name == "li") true else if (it.stopsListItem) false else null }
                "dt", "dd" -> closeUpTo { if (it.name == "dt" || it.name == "dd") true else if (it.stopsListItem) false else null }
                "select" -> closeUpTo { if (it.name == name) true else if (it.name != "optgroup" && it.name != "option") false else null }
            }
            if (id in CLOSES_PARAGRAPH) lastParagraph?.let(::closeTo)
            when {
                id in H1..H6 -> if (currentId in H1..H6) current?.let(::closeTo)
                current?.name == "option" && (name == "option" || name == "optgroup") -> current?.let(::closeTo)
                name == "rbc" || name == "rtc" -> while (current?.name in RUBY) current?.let(::closeTo)
                name == "rb" -> while (current?.name in RUBY && current?.name != "rbc") current?.let(::closeTo)
                name == "rt" || name == "rp" -> while (current?.name in RUBY && current?.name != "rtc") current?.let(::closeTo)
            }
            emptyElement = name in EMPTY
            return true
        }

        private val Node.stopsListItem: Boolean
            get() = id <= SPECIAL_END && name != "div" && name != "p" && name != "address"

        override fun close(name: String, selfClosing: Boolean) {
            val id = ORDER[name] ?: OTHER
            when {
                name in EMPTY -> if (name == "br" && !selfClosing) insert("br")
                name == current?.name -> current?.let(::closeTo)
                name == "p" && lastParagraph == null -> {
                    insert("p")
                    current?.let(::closeTo)
                }
                id > SPECIAL_END -> closeUpTo { if (it.name == name) true else if (it.id in 1..SPECIAL_END) false else null }
                id in H1..H6 -> closeUpTo { if (it.id in H1..H6) true else if (it.name in MAIN_SCOPE) false else null }
                name == "li" -> closeNamed(name, LIST_SCOPE)
                id in TABLE..TD -> closeNamed(name, TABLE_SCOPE)
                else -> closeNamed(name, MAIN_SCOPE)
            }
        }

        private fun closeNamed(name: String, scope: Set<String>) =
            closeUpTo { if (it.name == name) true else if (it.name in scope) false else null }

        /** Closes the nearest element [wanted] says true to, unless it says false to one before that. */
        private fun closeUpTo(wanted: (Node) -> Boolean?) {
            var node = current
            while (node != null) {
                val found = wanted(node)
                if (found == true) return closeTo(node)
                if (found == false || node === fostered) return
                node = node.parent
            }
        }

        private fun closeTo(target: Node) {
            while (true) {
                val node = current ?: return
                if (node === root) return
                if (node.name == "body") {
                    bodySeen = false
                } else if (node.name == "html") {
                    headSeen = false
                    htmlSeen = false
                }
                if (node === lastParagraph) lastParagraph = null
                if (node === fostered) {
                    current = beforeFostering
                    beforeFostering = null
                    fostered = null
                    return
                }
                current = node.parent
                if (node === target) return
            }
        }

        /** Content that a table cannot hold goes in front of it. */
        private fun startsFostering(id: Int): Boolean {
            val node = current ?: return false
            if (node.id in TABLE..TR && node.name != "caption") {
                if (id in TABLE..TD) return false
                var table: Node? = node
                while (table != null && table.name != "table") table = table.parent
                val parent = table?.parent ?: return false
                beforeFostering = node
                current = parent
                return true
            }
            if (id in TABLE..TD) fostered?.let(::closeTo)
            return false
        }

        override fun text(text: String) {
            val blank = blank(text)
            if (!bodySeen && !blank && (current === root || current?.name == "html" || current?.name == "head")) {
                ensureBody("", 0, text = true)
            }
            val fosters = (current?.id ?: 0) in TABLE..TR && current?.name != "caption" && !blank && startsFostering(0)
            append(current ?: root, text, beforeLast = fosters)
            if (fosters) {
                current = beforeFostering
                beforeFostering = null
                fostered = null
            }
        }
    }

    /** Cuts markup into tags and texts the way the engine does, which differs from any standard in small ways. */
    private class Parser(private val source: String, private val builder: Builder) {
        private var at = 0
        private var rawElement: String? = null

        fun parse() {
            at = source.indexOf('<') + 1
            if (at == 0) return
            while (at < source.length) {
                // Here [at] is behind a '<'.
                if (!tag()) return
            }
        }

        /** Reads the tag and the text behind it. False at the end of the source. */
        private fun tag(): Boolean {
            val first = source[at]
            skipSpaces()
            if (at >= source.length) return false
            if (first == '!' && source.startsWith("!--", at)) {
                val end = source.indexOf("-->", at + 2)
                if (end < 0) return false
                at = end + 3
                return texts()
            }
            if (first == '!' && source.startsWith("![CDATA[", at)) {
                at += 8
                val end = source.indexOf("]]>", at)
                val stop = if (end < 0) source.length else end
                emit(at, stop, cdata = true)
                if (end < 0) return false
                at = end + 3
                return texts()
            }
            val closing = first == '/'
            val instruction = first == '?'
            if (closing || instruction) at++
            val name = identifier()?.lowercase()
            if (name == null || peek() == '=') return skipTag()
            if (closing) {
                builder.close(name, false)
                return skipTag()
            }
            val shown = if (instruction) "?$name" else name
            builder.open(shown)
            if (name == "style" || name == "script") rawElement = name
            return attributes(name)
        }

        private fun attributes(name: String): Boolean {
            while (true) {
                skipSpaces()
                if (at >= source.length) return false
                val ch = source[at]
                val next = source.getOrNull(at + 1)
                if (ch == '>' || (next == '>' && (ch == '/' || ch == '?'))) {
                    builder.entered()
                    if (ch != '>') {
                        builder.close(name, true)
                        rawElement = null
                    }
                    at += if (ch == '>') 1 else 2
                    return texts()
                }
                if (identifier() == null) {
                    val open = source.indexOf('<', at)
                    builder.entered()
                    if (open < 0) return false
                    at = open + 1
                    return at < source.length
                }
                skipSpaces()
                if (peek() != '=') continue
                at++
                skipSpaces()
                val quote = peek()?.takeIf { it == '"' || it == '\'' }
                if (quote != null) at++
                while (at < source.length) {
                    val value = source[at]
                    if (value == '>' || (quote == null && space(value))) break
                    at++
                    if (value == quote) break
                }
            }
        }

        private fun texts(): Boolean {
            val raw = rawElement
            rawElement = null
            var end = if (raw == null) source.indexOf('<', at) else source.indexOf("</$raw", at, ignoreCase = true)
            val last = end < 0
            if (last) end = source.length
            // Blank text at the very end is dropped.
            if (!last || (at until end).any { !blank(source[it]) }) emit(at, end, cdata = false)
            at = end + 1
            return !last && at < source.length
        }

        /** Hands on the text from [from] to [to], in pieces when it is long. */
        private fun emit(from: Int, to: Int, cdata: Boolean) {
            var start = from
            while (start < to) {
                var end = to
                if (to - start >= SPLIT && source.codePointCount(start, to) >= SPLIT) {
                    end = source.offsetByCodePoints(start, SPLIT)
                    for (i in end - 1 downTo start) {
                        val ch = source[i]
                        val next = if (i < end - 1) source[i + 1] else '\u0000'
                        if (ch == ' ' || (ch == '\r' && next != '\n') || (ch == '\n' && next != '\r')) {
                            end = i + 1
                            break
                        }
                    }
                }
                builder.text(decode(start, end, cdata, builder.pre))
                start = end
            }
        }

        private fun decode(from: Int, to: Int, cdata: Boolean, pre: Boolean): String {
            val out = StringBuilder(to - from)
            var spaces = false
            var i = from
            while (i < to) {
                val ch = source[i]
                when {
                    ch == '&' && !cdata -> {
                        i = entity(i + 1, to, out)
                        spaces = false
                        continue
                    }
                    pre && ch == '\r' -> if (source.getOrNull(i - 1) != '\n' && source.getOrNull(i + 1) != '\n') out.append('\n')
                    !pre && blank(ch) -> {
                        if (!spaces) out.append(' ')
                        spaces = true
                    }
                    else -> {
                        out.append(ch)
                        spaces = false
                    }
                }
                i++
            }
            return if (pre && '\t' in out) expandTabs(out) else out.toString()
        }

        /** Decodes the entity whose name starts at [from] into [out], and returns where the text goes on. */
        private fun entity(from: Int, to: Int, out: StringBuilder): Int {
            if (from >= to) return to
            val ch = source[from]
            if (ch == '#') {
                var i = from + 1
                val hex = i < to && source[i] == 'x'
                if (hex) i++
                var code = 0
                while (i < to) {
                    val digit = Character.digit(source[i], if (hex) 16 else 10)
                    if (digit < 0 || source[i] > 'f') break
                    code = code * (if (hex) 16 else 10) + digit
                    i++
                }
                if (i < to && source[i] == ';' && code != 0) {
                    val shown = if (code in 128..159) WINDOWS_1252[code - 128].code else code
                    if (Character.isValidCodePoint(shown)) out.appendCodePoint(shown)
                }
                return minOf(i + 1, to)
            }
            // Neither '&' nor what follows is kept unless it is a letter.
            if (ch !in 'a'..'z' && ch !in 'A'..'Z') return from + 1
            var end = from
            while (end < source.length && end - from < 31 && source[end] != ';' && source[end] != ' ') end++
            val ended = end < source.length && (source[end] == ';' || source[end] == ' ')
            val known = if (ended) Entities.getByName(source.substring(from, end)) else ""
            if (known.isEmpty()) {
                out.append('&').append(ch)
                return from + 1
            }
            out.append(known)
            return end + 1
        }

        private fun expandTabs(text: CharSequence): String = buildString {
            var column = 0
            for (ch in text) {
                if (ch == '\n') column = 0
                if (ch == '\t') {
                    val width = 8 - column % 8
                    repeat(width) { append(' ') }
                    column += width
                } else {
                    append(ch)
                    column++
                }
            }
        }

        /** A name without its namespace, or null when there is none here that the engine accepts. */
        private fun identifier(): String? {
            val ch = peek() ?: return null
            if (ch !in 'a'..'z' && ch !in 'A'..'Z') return null
            val name = StringBuilder().append(ch)
            var namespaced = false
            at++
            while (at < source.length) {
                val next = source[at]
                if (next == ':') {
                    if (namespaced) break
                    namespaced = true
                    name.clear()
                } else if (next in 'a'..'z' || next in 'A'..'Z' || next in '0'..'9' || next == '-' || next == '_' || next == '.') {
                    name.append(next)
                } else {
                    break
                }
                at++
            }
            val end = peek()
            val accepted = end == null || end in " />?=\r\n"
            return if (name.isNotEmpty() && accepted) name.toString() else null
        }

        private fun skipTag(): Boolean {
            val end = source.indexOf('>', at)
            if (end < 0) return false
            at = end + 1
            return texts()
        }

        private fun skipSpaces() {
            while (at < source.length && space(source[at])) at++
        }

        private fun peek(): Char? = source.getOrNull(at)
    }

    private fun space(ch: Char) = ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r'
    private fun blank(ch: Char) = space(ch)
    private fun blank(text: String) = text.all(::blank)

    /** Longer texts become several nodes. */
    private const val SPLIT = 8192

    private const val WINDOWS_1252 =
        "\u20ac\u0081\u201a\u0192\u201e\u2026\u2020\u2021\u02c6\u2030\u0160\u2039\u0152\u008d\u017d\u008f" +
            "\u0090\u2018\u2019\u201c\u201d\u2022\u2013\u2014\u02dc\u2122\u0161\u203a\u0153\u009d\u017e\u0178"

    /** The elements the engine treats by kind, in its order: several rules are about a stretch of this list. */
    private val ORDER: Map<String, Int> = (
        "html head title style script base basefont bgsound meta link body " +
            "hr svg form pre blockquote div h1 h2 h3 h4 h5 h6 p output section ol ul li dl dt dd " +
            "table caption colgroup col thead tbody tfoot tr th td " +
            "address article aside canvas fieldset figcaption figure footer header hgroup legend main nav noscript video " +
            "center dir menu multicol noframes search listing textarea plaintext xmp details dialog summary " +
            "frame frameset iframe noembed template select button marquee applet object " +
            "optgroup option datalist map area track embed input keygen param audio source picture meter progress wbr"
        ).split(' ').withIndex().associate { (i, name) -> name to i + 1 }

    private val HEAD = ORDER.getValue("head")
    private val LINK = ORDER.getValue("link")
    private val BODY = ORDER.getValue("body")
    private val H1 = ORDER.getValue("h1")
    private val H6 = ORDER.getValue("h6")
    private val TABLE = ORDER.getValue("table")
    private val THEAD = ORDER.getValue("thead")
    private val TFOOT = ORDER.getValue("tfoot")
    private val TR = ORDER.getValue("tr")
    private val TD = ORDER.getValue("td")
    private val SPECIAL_END = ORDER.getValue("wbr")
    private val CLOSES_PARAGRAPH = ORDER.getValue("hr")..ORDER.getValue("object")
    private const val OTHER = 1000

    private val EMPTY =
        setOf("area", "base", "br", "col", "embed", "hr", "image", "img", "input", "link", "meta", "param", "source", "track", "wbr")
    private val RUBY = setOf("rbc", "rb", "rtc", "rt", "rp")
    private val PREFORMATTED = setOf("pre", "listing", "textarea", "plaintext", "xmp")
    private val HIDDEN = setOf("head", "style", "script", "rp")

    /** Elements that hold elements only. */
    private val NO_TEXT = setOf("table", "colgroup", "col", "thead", "tbody", "tfoot", "tr")

    /** Of the elements above, those in which a blank text counts even when it comes first. */
    private val INLINE = setOf("svg", "object", "option", "embed", "picture", "meter", "progress", "wbr")

    private val TABLE_SCOPE = setOf("html", "table", "template")
    private val MAIN_SCOPE = setOf("html", "table", "td", "th", "caption", "applet", "marquee", "object", "template")
    private val LIST_SCOPE = MAIN_SCOPE + setOf("ol", "ul")
}
