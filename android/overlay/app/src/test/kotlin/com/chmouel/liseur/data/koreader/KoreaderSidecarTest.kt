package com.chmouel.liseur.data.koreader

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KoreaderSidecarTest {
    @Test
    fun `highlights and notes are read in their order, and marked pages are not`() {
        val file = requireNotNull(javaClass.getResourceAsStream("/koreader/metadata.mobi.lua")).use { it.readBytes() }

        val marks = KoreaderSidecar.marks(file)

        assertEquals(
            listOf(
                KoreaderMark(
                    datetime = "2026-12-26 10:05:09", color = "gray", text = "天地玄黃宇宙", textEdited = false,
                    note = "第一行\n他說：\"好\"。\\ \t尾", chapter = "第1章",
                    pos0 = "/html/body/body/p[4]/text().6", pos1 = "/html/body/body/p[4]/text().12",
                ),
                KoreaderMark(
                    datetime = "2026-12-26 10:09:00", color = "blue", text = "改過的文字", textEdited = true,
                    note = null, chapter = null,
                    pos0 = "/html/body/body/p[20]/text().0", pos1 = "/html/body/body/p[21]/text().3",
                ),
            ),
            marks,
        )
        assertEquals(
            Instant.parse("2026-12-26T02:05:09Z").toEpochMilli(),
            marks.first().createdAt(ZoneId.of("Asia/Kuala_Lumpur")),
        )
        assertNull(marks.first().copy(datetime = "yesterday").createdAt(ZoneId.of("UTC")))
    }

    @Test
    fun `a file without marks has none`() {
        assertTrue(KoreaderSidecar.marks("return {}".toByteArray()).isEmpty())
        assertTrue(KoreaderSidecar.marks("return { [\"annotations\"] = {}, }".toByteArray()).isEmpty())
    }

    @Test
    fun `anything but data is refused`() {
        for (
            text in listOf(
                "", "return", "return os.execute(\"x\")", "return { [\"a\"] = os.exit() }", "x = {}", "return {} x",
                "return { [\"a\"] = \"cut o", "return { [\"a\"] = 1", "return { [\"a\"] = \"\\999\" }",
                "return " + "{".repeat(100_000),
            )
        ) {
            assertThrows(text.take(40), LuaDataException::class.java) { LuaData.read(text.toByteArray()) }
        }
    }
}
