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

        val marks = KoreaderSidecar.read(file).marks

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
            marks.map { it.copy(item = emptyMap<Any, Any>()) },
        )
        assertEquals("2026-12-26 10:06:00", marks.first().item["datetime_updated"])
        assertEquals(
            Instant.parse("2026-12-26T02:05:09Z").toEpochMilli(),
            marks.first().createdAt(ZoneId.of("Asia/Kuala_Lumpur")),
        )
        assertNull(marks.first().copy(datetime = "yesterday").createdAt(ZoneId.of("UTC")))
    }

    @Test
    fun `an import file is read back as it was written`() {
        val item = mapOf("note" to "一\n\"二\"\\\t\u0001三", "pageno" to 12.0, "ratio" to 0.25, "text_edited" to true)

        val file = KoreaderSidecar.importFile(listOf(item, mapOf("text" to "四")), "phone")

        assertTrue(KoreaderSidecar.isOurs(file, "phone", emptyList()))
        assertTrue(!KoreaderSidecar.isOurs(file, "tablet", listOf(item)))
        val read = LuaData.read(file)
        assertEquals(mapOf(1L to item, 2L to mapOf("text" to "四")), read["annotations"])
        assertEquals("", read["datetime"])
        assertEquals("2026-12-26 10:05:09", KoreaderMark.datetime(1_798_250_709_000, ZoneId.of("Asia/Kuala_Lumpur")))
        assertTrue(!KoreaderSidecar.isOurs("return {}".toByteArray(), "phone", emptyList()))
        assertTrue(!KoreaderSidecar.isOurs("return {".toByteArray(), "phone", emptyList()))
    }

    @Test
    fun `a file of the app that does not say from which device is ours when all its marks are`() {
        fun item(place: String) = mapOf("pos0" to place, "pos1" to "$place.9")
        val file = LuaData.write(
            linkedMapOf("annotations" to mapOf(1 to item("a"), 2 to item("b")), "datetime" to "", "device_id" to "reading-app"),
        )
        assertTrue(KoreaderSidecar.isOurs(file, "phone", listOf(item("b"), item("a"), item("c"))))
        assertTrue(!KoreaderSidecar.isOurs(file, "phone", listOf(item("a"))))
        assertTrue(!KoreaderSidecar.isOurs(file, "phone", emptyList()))
    }

    @Test
    fun `a file without marks has none`() {
        assertTrue(KoreaderSidecar.read("return {}".toByteArray()).marks.isEmpty())
        val opened = KoreaderSidecar.read("return { [\"annotations\"] = {}, [\"cre_dom_version\"] = 20240114, }".toByteArray())
        assertTrue(opened.marks.isEmpty())
        assertEquals(CreDom.VERSION, opened.domVersion)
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
