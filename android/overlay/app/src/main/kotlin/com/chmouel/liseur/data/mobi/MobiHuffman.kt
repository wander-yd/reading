package com.chmouel.liseur.data.mobi

import java.io.ByteArrayOutputStream

/**
 * The HUFF/CDIC compression of some MOBI files: codes that stand for phrases
 * in a dictionary, where a phrase may itself be compressed.
 */
internal class MobiHuffman(private val huff: ByteArray, dictionaries: List<ByteArray>) {

    private class Phrase(var bytes: ByteArray, var unpacked: Boolean)

    private val byPrefix: Int
    private val byLength: Int
    private val phrases = ArrayList<Phrase>()

    init {
        if (!huff.startsWith("HUFF")) throw MobiException("Broken compression table")
        byPrefix = huff.i32(8)
        byLength = huff.i32(12)
        for (record in dictionaries) {
            if (!record.startsWith("CDIC")) throw MobiException("Broken compression table")
            val start = record.i32(4)
            val count = minOf(1L shl record.i32(12).coerceIn(0, 30), record.u32(8) - phrases.size).toInt()
            for (i in 0 until count) {
                val at = start + record.u16(start + 2 * i)
                val size = record.u16(at)
                phrases += Phrase(record.copyOfRange(at + 2, at + 2 + (size and 0x7fff)), size and 0x8000 != 0)
            }
        }
    }

    fun unpack(data: ByteArray): ByteArray = unpack(data, 0)

    private fun unpack(data: ByteArray, depth: Int): ByteArray {
        if (depth > MAX_DEPTH) throw MobiException("Broken compression table")
        val out = ByteArrayOutputStream()
        val length = data.size * 8
        var at = 0
        while (at < length) {
            val bits = bitsAt(data, at)
            val entry = huff.i32(byPrefix + 4 * (bits ushr 24).toInt())
            var codeLength = entry and 0x1f
            if (codeLength == 0) throw MobiException("Broken text record")
            var last = (entry ushr 8).toLong()
            if (entry and 0x80 == 0) {
                while (codeLength <= 32 && bits ushr (32 - codeLength) < huff.u32(byLength + 8 * (codeLength - 1))) codeLength++
                if (codeLength > 32) throw MobiException("Broken text record")
                last = huff.u32(byLength + 8 * (codeLength - 1) + 4)
            }
            at += codeLength
            if (at > length) break
            val phrase = phrases.getOrNull((last - (bits ushr (32 - codeLength))).toInt())
                ?: throw MobiException("Broken text record")
            if (!phrase.unpacked) {
                phrase.bytes = unpack(phrase.bytes, depth + 1)
                phrase.unpacked = true
            }
            out.write(phrase.bytes)
            if (out.size() > MAX_RECORD_TEXT) throw MobiException("Broken text record")
        }
        return out.toByteArray()
    }

    /** The 32 bits that start at bit [at], with zeros past the end. */
    private fun bitsAt(data: ByteArray, at: Int): Long {
        var bits = 0L
        for (i in 0..4) bits = (bits shl 8) or (if (at / 8 + i < data.size) data.u8(at / 8 + i) else 0).toLong()
        return (bits ushr (8 - at % 8)) and 0xffffffffL
    }

    private companion object {
        const val MAX_DEPTH = 32
        const val MAX_RECORD_TEXT = 1024 * 1024
    }
}
