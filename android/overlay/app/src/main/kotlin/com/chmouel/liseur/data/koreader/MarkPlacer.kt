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

/** A passage as KOReader names its two ends. [end] is behind its last character. */
internal data class PointedMark(val start: String, val end: String)

/**
 * Finds what was marked in KOReader in the book as this app shows it, and the
 * other way round.
 *
 * [nodes] is the book as KOReader sees it, and [parts] is the text of each part
 * as shown here. For a converted MOBI these are laid out differently, so a
 * passage is found by what it says, and by what is around it when the book says
 * it more than once.
 */
internal class MarkPlacer(private val nodes: List<CreText>, private val parts: List<String>) {

    private val nodeStarts = nodes.runningFold(0) { at, node -> at + node.text.length }
    private val nodeNumbers = nodes.withIndex().associate { (number, node) -> node.pointer to number }
    private val theirs = Folded(nodes.joinToString("") { it.text })
    private val ours = Folded(parts.joinToString(""))
    private val partStarts = parts.runningFold(0) { at, part -> at + part.length }

    /** Where [mark] is, or null when that is not certain. */
    fun place(mark: KoreaderMark): PlacedMark? {
        val quote = Folded.fold(mark.text)
        val pointed = pointedAt(mark, quote)
        if (pointed != null) return same(pointed, theirs, ours)?.let(::placed)
        // Its place is not where the file says, so only a passage that is there once will do.
        if (mark.textEdited || quote.isEmpty()) return null
        val at = ours.letters.indexOf(quote)
        if (at < 0 || ours.letters.indexOf(quote, at + 1) >= 0) return null
        return placed(at until at + quote.length)
    }

    /**
     * What KOReader would call the passage [quote] in part [part], which starts
     * about [progression] of the way through it. [before] and [after] are what
     * is around it. Null when it is not certain which passage that is.
     */
    fun point(part: Int, quote: String, before: String, after: String, progression: Double?): PointedMark? {
        val said = Folded(before + quote + after)
        val from = said.lettersBefore(before.length) until said.lettersBefore(before.length + quote.length)
        if (from.isEmpty()) return null
        val within = ours.lettersBefore(partStarts[part]) until ours.lettersBefore(partStarts[part + 1])
        val expected = progression?.let { within.first + it * (within.last + 1 - within.first) }
        val here = same(from, said, ours, within, expected) ?: return null
        val there = same(here, ours, theirs) ?: return null
        val last = theirs.originalOf(there.last)
        val width = if (theirs.text[last].isHighSurrogate() && last + 1 < theirs.text.length) 2 else 1
        return PointedMark(pointer(theirs.originalOf(there.first), 0), pointer(last, width))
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
        val offset = pointer.substringAfterLast('.', "").toIntOrNull() ?: return null
        val number = nodeNumbers[pointer.substringBeforeLast('.')] ?: return null
        val text = nodes[number].text
        if (offset < 0 || offset > text.codePointCount(0, text.length)) return null
        return theirs.lettersBefore(nodeStarts[number] + text.offsetByCodePoints(0, offset))
    }

    /** The name of the place [past] characters behind [at] in the text of [theirs], in the node [at] is in. */
    private fun pointer(at: Int, past: Int): String {
        val number = partAt(nodeStarts, at)
        val text = nodes[number].text
        return "${nodes[number].pointer}.${text.codePointCount(0, at - nodeStarts[number] + past)}"
    }

    /**
     * The passage in [to] that says what [passage] says in [from], in the same
     * surroundings, or null when there is none or it is not certain which.
     */
    private fun same(
        passage: IntRange,
        from: Folded,
        to: Folded,
        within: IntRange = to.letters.indices,
        expected: Double? = passage.first.toDouble() / from.letters.length * to.letters.length,
    ): IntRange? {
        val quote = from.letters.substring(passage)
        fun context(at: Int): Int {
            var before = 0
            while (before < CONTEXT && before < passage.first && before < at &&
                from.letters[passage.first - 1 - before] == to.letters[at - 1 - before]
            ) before++
            val end = passage.last + 1
            var after = 0
            while (after < CONTEXT && end + after < from.letters.length && at + quote.length + after < to.letters.length &&
                from.letters[end + after] == to.letters[at + quote.length + after]
            ) after++
            return before + after
        }

        var best = -1
        var bestContext = -1
        var found = 0
        var at = to.letters.indexOf(quote, within.first)
        while (at >= 0 && at + quote.length <= within.last + 1) {
            found++
            val context = context(at)
            if (context > bestContext ||
                (context == bestContext && expected != null && Math.abs(at - expected) < Math.abs(best - expected))
            ) {
                best = at
                bestContext = context
            }
            at = to.letters.indexOf(quote, at + 1)
        }
        if (found == 0 || (found > 1 && bestContext < ENOUGH_CONTEXT)) return null
        return best until best + quote.length
    }

    /** A passage that runs on into the next part is cut there: the reader draws within one part. */
    private fun placed(letters: IntRange): PlacedMark {
        val start = ours.originalOf(letters.first)
        val part = partAt(partStarts, start)
        val last = minOf(letters.last, ours.lettersBefore(partStarts[part + 1]) - 1)
        return PlacedMark(part, start - partStarts[part], ours.originalOf(last) + 1 - partStarts[part])
    }

    /** Which of the pieces with these [starts] the character [at] is in. Some can be empty. */
    private fun partAt(starts: List<Int>, at: Int): Int {
        var number = starts.binarySearch(at).let { if (it >= 0) it else -it - 2 }
        while (starts[number + 1] <= at) number++
        return number
    }

    private companion object {
        const val CONTEXT = 200
        const val ENOUGH_CONTEXT = 8
    }
}
