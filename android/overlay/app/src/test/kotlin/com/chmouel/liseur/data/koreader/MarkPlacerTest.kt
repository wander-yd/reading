package com.chmouel.liseur.data.koreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkPlacerTest {
    private val nodes = listOf(
        CreText("/a/p[1]/text()", "春はあけぼの。やうやう白くなりゆく"),
        CreText("/a/p[2]/text()", "山ぎは少しあかりて 𠮷野の雲"),
        CreText("/a/p[3]/text()", "夏は夜。月の頃はさらなり。やうやう白くなりゆく"),
    )
    private val parts = listOf("\n春はあけぼの。やうやう 白くなりゆく\n山ぎは少しあかりて𠮷野の雲\n", "", "夏は夜。月の頃はさらなり。やうやう白くなりゆく")

    @Test
    fun `a passage that is there twice is found where it was marked`() {
        assertEquals("やうやう 白く", placed("/a/p[1]/text().7", null, "やうやう白く"))
        assertEquals(PlacedMark(2, 13, 19), MarkPlacer(nodes, parts).place(mark("/a/p[3]/text().13", null, "やうやう白く")))
    }

    @Test
    fun `offsets count characters, not halves of them`() {
        assertEquals("野の", placed("/a/p[2]/text().11", "/a/p[2]/text().13", "野の"))
    }

    @Test
    fun `a passage that runs into the next part is cut there`() {
        assertEquals("の雲", placed("/a/p[2]/text().12", "/a/p[3]/text().2", "の雲\n夏は"))
    }

    @Test
    fun `a passage whose text was rewritten is found by its ends`() {
        val mark = mark("/a/p[3]/text().0", "/a/p[3]/text().3", "Summer").copy(textEdited = true)

        assertEquals("夏は夜", shown(MarkPlacer(nodes, parts).place(mark)))
    }

    @Test
    fun `without its place, only a passage that is there once is found`() {
        assertEquals("山ぎは", placed("/elsewhere/text().3", null, "山ぎは"))
        assertEquals("山ぎは", placed("/a/p[1]/text().2", null, "山ぎは"))
        assertNull(placed("/elsewhere/text().3", null, "やうやう"))
        assertNull(placed("/a/p[1]/text().0", null, "秋は夕暮れ"))
        assertNull(placed("/a/p[1]/text()", null, "やうやう"))
    }

    @Test
    fun `a passage here gets the names KOReader has for its ends`() {
        val placer = MarkPlacer(nodes, parts)

        assertEquals(PointedMark("/a/p[2]/text().10", "/a/p[2]/text().12"), placer.point(0, "𠮷野", "あかりて", "の雲", 0.9))
        assertEquals(
            PointedMark("/a/p[1]/text().7", "/a/p[1]/text().13"),
            placer.point(0, " やうやう 白く ", "春はあけぼの。", "なりゆく", null),
        )
        assertEquals(PointedMark("/a/p[3]/text().13", "/a/p[3]/text().19"), placer.point(2, "やうやう白く", "さらなり。", "", 0.5))
        assertNull(placer.point(2, "山ぎは", "", "", 0.5))
        assertNull(placer.point(0, " ", "", "", 0.5))
    }

    private fun placed(pos0: String, pos1: String?, text: String) =
        shown(MarkPlacer(nodes, parts).place(mark(pos0, pos1, text)))

    private fun shown(place: PlacedMark?) = place?.let { parts[it.part].substring(it.start, it.end) }

    private fun mark(pos0: String, pos1: String?, text: String) =
        KoreaderMark("2026-12-26 10:00:00", null, text, false, null, null, pos0, pos1)
}
