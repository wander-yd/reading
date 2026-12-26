package com.chmouel.liseur.data.koreader

import java.io.ByteArrayOutputStream

/** The file is not the plain data that KOReader writes. */
internal class LuaDataException(message: String) : Exception(message)

/**
 * Reads the Lua files KOReader keeps its data in. They are read as data and
 * never run: anything but one returned table of literals is refused.
 *
 * A table comes back as a map whose keys are strings and whole numbers
 * (as [Long]); values are maps, strings, [Double]s and booleans.
 */
internal class LuaData private constructor(private val bytes: ByteArray) {

    private var at = 0
    private var depth = 0

    private fun file(): Map<Any, Any> {
        skipBlank()
        if (word() != "return") fail("no table is returned")
        skipBlank()
        if (peek() != '{') fail("no table is returned")
        val table = table()
        skipBlank()
        if (at < bytes.size) fail("something follows the table")
        return table
    }

    private fun table(): Map<Any, Any> {
        if (++depth > MAX_DEPTH) fail("tables are nested too deeply")
        at++
        val table = LinkedHashMap<Any, Any>()
        var next = 1L
        while (true) {
            skipBlank()
            if (peek() == '}') break
            val key: Any = if (peek() == '[') {
                at++
                skipBlank()
                val read = when (val value = value()) {
                    is String -> value
                    is Double -> if (value == value.toLong().toDouble()) value.toLong() else value
                    else -> fail("not a key")
                }
                skipBlank()
                expect(']')
                skipBlank()
                expect('=')
                skipBlank()
                read
            } else {
                next++
            }
            value()?.let { table[key] = it }
            skipBlank()
            if (peek() == ',' || peek() == ';') at++ else if (peek() != '}') fail("a table is not closed")
        }
        at++
        depth--
        return table
    }

    private fun value(): Any? = when (val char = peek()) {
        '{' -> table()
        '"', '\'' -> string(char)
        else -> when (val word = word()) {
            "nil" -> null
            "true" -> true
            "false" -> false
            else -> word.toDoubleOrNull() ?: fail("not a value: $word")
        }
    }

    private fun string(quote: Char): String {
        at++
        val text = ByteArrayOutputStream()
        while (true) {
            when (val char = next()) {
                quote -> return text.toString("UTF-8")
                '\\' -> escape(text)
                '\n' -> fail("a string is not closed")
                else -> text.write(char.code)
            }
        }
    }

    private fun escape(text: ByteArrayOutputStream) {
        when (val char = next()) {
            'n' -> text.write('\n'.code)
            'r' -> text.write('\r'.code)
            't' -> text.write('\t'.code)
            'a' -> text.write(7)
            'b' -> text.write(8)
            'f' -> text.write(12)
            'v' -> text.write(11)
            '\\', '"', '\'', '\n' -> text.write(char.code)
            in '0'..'9' -> {
                var code = char - '0'
                repeat(2) { if (at < bytes.size && peek() in '0'..'9') code = code * 10 + (next() - '0') }
                if (code > 255) fail("not a character: $code")
                text.write(code)
            }
            else -> fail("not an escape: $char")
        }
    }

    private fun word(): String {
        val start = at
        while (at < bytes.size && (peek().isLetterOrDigit() || peek() in "+-._")) at++
        return String(bytes, start, at - start, Charsets.ISO_8859_1)
    }

    private fun skipBlank() {
        while (at < bytes.size) {
            if (peek() in " \t\r\n") {
                at++
            } else if (peek() == '-' && at + 1 < bytes.size && bytes[at + 1].toInt().toChar() == '-') {
                while (at < bytes.size && peek() != '\n') at++
            } else {
                return
            }
        }
    }

    private fun peek(): Char = if (at < bytes.size) (bytes[at].toInt() and 0xff).toChar() else fail("the file is cut off")

    private fun next(): Char = peek().also { at++ }

    private fun expect(char: Char) {
        if (next() != char) fail("$char is missing")
    }

    private fun fail(reason: String): Nothing = throw LuaDataException("$reason, at byte $at")

    companion object {
        private const val MAX_DEPTH = 100

        fun read(bytes: ByteArray): Map<Any, Any> = LuaData(bytes).file()

        /** [table] as a file that [read] and KOReader read. Its values are of the kinds [read] gives, or whole numbers. */
        fun write(table: Map<*, *>): ByteArray = buildString {
            append("return ")
            value(table, 0)
            append("\n")
        }.toByteArray()

        private fun StringBuilder.value(value: Any?, depth: Int) {
            when (value) {
                is Map<*, *> -> {
                    append("{\n")
                    for ((key, item) in value) {
                        append("    ".repeat(depth + 1)).append('[')
                        value(key, depth)
                        append("] = ")
                        value(item, depth + 1)
                        append(",\n")
                    }
                    append("    ".repeat(depth)).append('}')
                }
                is String -> string(value)
                is Double -> if (value == value.toLong().toDouble()) append(value.toLong()) else append(value)
                is Long, is Int, is Boolean -> append(value)
                else -> throw IllegalArgumentException("Not plain data: $value")
            }
        }

        private fun StringBuilder.string(text: String) {
            append('"')
            for (char in text) {
                when {
                    char == '"' || char == '\\' -> append('\\').append(char)
                    char == '\n' -> append("\\n")
                    char < ' ' || char == '\u007F' -> append('\\').append(char.code.toString().padStart(3, '0'))
                    else -> append(char)
                }
            }
            append('"')
        }
    }
}
