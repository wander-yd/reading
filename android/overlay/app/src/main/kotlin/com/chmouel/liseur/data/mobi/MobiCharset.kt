package com.chmouel.liseur.data.mobi

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * The encoding of a book whose header does not say UTF-8.
 *
 * The header only has a word for Windows-1252 besides, so older Chinese books
 * say that and hold GBK or Big5. The text itself is asked instead.
 */
internal object MobiCharset {

    fun detect(text: ByteArray): Charset {
        val fallback = Charset.forName("windows-1252")
        if (text.count { it < 0 } < MIN_HIGH_BYTES) return fallback
        if (isUtf8(text)) return Charsets.UTF_8
        val sample = text.copyOf(minOf(text.size, SAMPLE))
        return listOf("GB18030", "Big5")
            .filter(Charset::isSupported)
            .map(Charset::forName)
            .map { it to commonShare(String(sample, it)) }
            .filter { (_, share) -> share >= MIN_COMMON_SHARE }
            .maxByOrNull { (_, share) -> share }
            ?.first
            ?: fallback
    }

    fun isUtf8(text: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(text))
        true
    } catch (_: CharacterCodingException) {
        false
    }

    /** How many of the characters outside ASCII are among the most used in Chinese. */
    private fun commonShare(text: String): Double {
        val foreign = text.count { it.code > 0x7f }
        return if (foreign == 0) 0.0 else text.count { it in COMMON }.toDouble() / foreign
    }

    private const val MIN_HIGH_BYTES = 8
    private const val SAMPLE = 256 * 1024
    private const val MIN_COMMON_SHARE = 0.08
    private val COMMON = "，。、的一是不了在人有我他這这個个們们來来到時时大地為为子中你說说生國国年著着就那和要她出也得里裡後后自以會会".toSet()
}
