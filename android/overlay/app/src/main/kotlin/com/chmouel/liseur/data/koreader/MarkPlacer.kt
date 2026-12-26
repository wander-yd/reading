package com.chmouel.liseur.data.koreader

/**
 * [text] without what two renderings of one book differ in: blanks, invisible
 * characters, broken ones, and the `&` that KOReader drops when nothing it
 * knows follows.
 */
private class Folded(val text: String) {
    /** Where each character of [letters] is in [text]. */
    private val origin: IntArray
    val letters: String

    init {
        val kept = StringBuilder(text.length)
        val from = IntArray(text.length)
        for (at in text.indices) {
            if (dropped(text[at])) continue
            from[kept.length] = at
            kept.append(text[at])
        }
        letters = kept.toString()
        origin = from.copyOf(kept.length)
    }

    fun originalOf(letter: Int): Int = origin[letter]

    /** How many letters come before [at] in [text]. */
    fun lettersBefore(at: Int): Int = origin.binarySearch(at).let { if (it >= 0) it else -it - 1 }

    companion object {
        private const val IGNORED = "\u00AD\u200B\u200C\u200D\u2060\uFEFF\uFFFD&"

        fun dropped(char: Char) = char.isWhitespace() || char.isISOControl() || char in IGNORED

        fun fold(text: String): String = text.filterNot(::dropped)
    }
}

/** A passage in part [part] of the book as this app shows it, as offsets in the text of that part. */
internal data class PlacedMark(val part: Int, val start: Int, val end: Int)

/**
 * Finds what was marked in KOReader in the book as this app shows it.
 *
 * [nodes] is the book as KOReader sees it, and [parts] is the text of each part
 * as shown here. For a converted MOBI these are laid out differently, so a
 * passage is found by what it says, and by what is around it when the book says
 * it more than once.
 */
internal class MarkPlacer(nodes: List<CreText>, private val parts: List<String>) {

    private val nodeStarts = HashMap<String, Int>()
    private val nodeTexts = HashMap<String, String>()
    private val theirs: Folded
    private val ours = Folded(parts.joinToString(""))
    private val partStarts = parts.runningFold(0) { at, part -> at + part.length }

    init {
        val text = StringBuilder()
        for (node in nodes) {
            nodeStarts[node.pointer] = text.length
            nodeTexts[node.pointer] = node.text
            text.append(node.text)
        }
        theirs = Folded(text.toString())
    }

    /** Where [mark] is, or null when that is not certain. */
    fun place(mark: KoreaderMark): PlacedMark? {
        val quote = Folded.fold(mark.text)
        val pointed = pointedAt(mark, quote)
        if (pointed != null) return match(pointed.first, pointed.last + 1)
        // Its place is not where the file says, so only a passage that is there once will do.
        if (mark.textEdited || quote.isEmpty()) return null
        val at = ours.letters.indexOf(quote)
        if (at < 0 || ours.letters.indexOf(quote, at + 1) >= 0) return null
        return placed(at, at + quote.length)
    }

    /** The letters of [theirs] that [mark] covers, provided they are its text. */
    private fun pointedAt(mark: KoreaderMark, quote: String): IntRange? {
        val start = letterAt(mark.pos0) ?: return null
        if (mark.textEdited) {
            val end = mark.pos1?.let(::letterAt) ?: return null
            return (start until end).takeUnless { it.isEmpty() }
        }
        if (quote.isEmpty() || !theirs.letters.startsWith(quote, start)) return null
        return start until start + quote.length
    }

    /** What letter of [theirs] the [pointer] stands before. */
    private fun letterAt(pointer: String): Int? {
        val name = pointer.substringBeforeLast('.')
        val offset = pointer.substringAfterLast('.', "").toIntOrNull() ?: return null
        val start = nodeStarts[name] ?: return null
        val text = nodeTexts.getValue(name)
        if (offset < 0 || offset > text.codePointCount(0, text.length)) return null
        return theirs.lettersBefore(start + text.offsetByCodePoints(0, offset))
    }

    /** The passage here that says what [start] to [end] does there, in the same surroundings. */
    private fun match(start: Int, end: Int): PlacedMark? {
        val quote = theirs.letters.substring(start, end)
        val expected = start.toDouble() / theirs.letters.length * ours.letters.length
        var best = -1
        var bestContext = -1
        var found = 0
        var at = ours.letters.indexOf(quote)
        while (at >= 0) {
            found++
            val context = commonBefore(start, at) + commonAfter(end, at + quote.length)
            if (context > bestContext ||
                (context == bestContext && Math.abs(at - expected) < Math.abs(best - expected))
            ) {
                best = at
                bestContext = context
            }
            at = ours.letters.indexOf(quote, at + 1)
        }
        if (found == 0 || (found > 1 && bestContext < ENOUGH_CONTEXT)) return null
        return placed(best, best + quote.length)
    }

    private fun commonBefore(their: Int, our: Int): Int {
        var common = 0
        while (common < CONTEXT && common < their && common < our &&
            theirs.letters[their - 1 - common] == ours.letters[our - 1 - common]
        ) common++
        return common
    }

    private fun commonAfter(their: Int, our: Int): Int {
        var common = 0
        while (common < CONTEXT && their + common < theirs.letters.length && our + common < ours.letters.length &&
            theirs.letters[their + common] == ours.letters[our + common]
        ) common++
        return common
    }

    /** A passage that runs on into the next part is cut there: the reader draws within one part. */
    private fun placed(start: Int, end: Int): PlacedMark {
        val first = ours.originalOf(start)
        val part = partStarts.binarySearch(first).let { if (it >= 0) it else -it - 2 }
            .let { found -> (found until parts.size).first { partStarts[it + 1] > first } }
        val lastLetter = minOf(end, ours.lettersBefore(partStarts[part + 1])) - 1
        return PlacedMark(part, first - partStarts[part], ours.originalOf(lastLetter) + 1 - partStarts[part])
    }

    private companion object {
        const val CONTEXT = 200
        const val ENOUGH_CONTEXT = 8
    }
}
