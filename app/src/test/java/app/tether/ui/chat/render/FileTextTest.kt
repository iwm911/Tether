package app.tether.ui.chat.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTextTest {

    @Test
    fun decodesTextAndRefusesBinary() {
        assertEquals("héllo", FileText.decode("héllo".toByteArray()))
        assertEquals("a", FileText.decode("\uFEFFa".toByteArray()))
        assertEquals("", FileText.decode(ByteArray(0)))
        assertNull(FileText.decode(byteArrayOf(0x50, 0x4b, 0, 3)))
    }

    @Test
    fun oneNumberedRowPerLine() {
        val rows = FileText.rows("a\r\n\n\tb\n", null)
        assertEquals(listOf(1, 2, 3), rows.map { it.number })
        assertEquals(listOf("a", "", "    b"), rows.map { it.text })
        assertTrue(FileText.rows("", null).isEmpty())
    }

    @Test
    fun aVeryLongLineGoesOnInUnnumberedRows() {
        val line = "x".repeat(FileText.MAX_ROW_CHARS - 1) + "😀" + "y".repeat(FileText.MAX_ROW_CHARS)
        val rows = FileText.rows("$line\nz", null)
        assertEquals(listOf(1, null, null, 2), rows.map { it.number })
        assertEquals(line, rows.dropLast(1).joinToString("") { it.text })
        assertTrue(rows[1].text.startsWith("😀"))
    }

    @Test
    fun coloursFollowTheirLines() {
        val src = "val a = 1\n/* one\ntwo */ val b\n"
        val rows = FileText.rows(src, "kotlin")
        fun of(row: Int, kind: SynKind) = rows[row].spans.filter { it.kind == kind }.map { rows[row].text.substring(it.start, it.end) }
        assertEquals(listOf("val"), of(0, SynKind.KEYWORD))
        assertEquals(listOf("/* one"), of(1, SynKind.COMMENT)) // a comment over two lines colours both
        assertEquals(listOf("two */"), of(2, SynKind.COMMENT))
        assertEquals(listOf("val"), of(2, SynKind.KEYWORD))
    }

    @Test
    fun anyFileHasAViewer() {
        assertEquals(PreviewKind.TEXT, FilePreview.viewKind("/p/src/Main.kt"))
        assertEquals(PreviewKind.TEXT, FilePreview.viewKind("/p/Makefile"))
        assertEquals(PreviewKind.IMAGE, FilePreview.viewKind("/p/a.png"))
        assertEquals(PreviewKind.MARKDOWN, FilePreview.viewKind("/p/a.md"))
    }
}
