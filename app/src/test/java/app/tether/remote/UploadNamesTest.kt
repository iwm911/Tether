package app.tether.remote

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class UploadNamesTest {

    @Test
    fun aNameFromAnotherAppCannotLeaveTheFolder() {
        assertEquals("passwd", UploadNames.safe("../../etc/passwd"))
        assertEquals("b.txt", UploadNames.safe("a\\b.txt"))
        assertEquals("ab.txt", UploadNames.safe("a\nb.txt"))
        assertEquals("upload", UploadNames.safe(".."))
        assertEquals("upload", UploadNames.safe(""))
        assertEquals("/a.txt", UploadNames.join("/", "a.txt"))
        assertEquals("/p/a.txt", UploadNames.join("/p", "a.txt"))
    }

    @Test
    fun theNumberGoesBeforeTheEnding() {
        assertEquals("report (1).pdf", UploadNames.numbered("report.pdf", 1))
        assertEquals("a (2).tar.gz", UploadNames.numbered("a.tar.gz", 2))
        assertEquals(".env (1)", UploadNames.numbered(".env", 1))
        assertEquals("Makefile (1)", UploadNames.numbered("Makefile", 1))
    }

    @Test
    fun takenAndRepeatedNamesGetTheNextFreeNumber() = runBlocking {
        val there = setOf("a.txt", "a (1).txt")
        val names = UploadNames.free(listOf("a.txt", "b.txt", "b.txt")) { asked -> asked.filterTo(HashSet()) { it in there } }
        assertEquals(listOf("a (2).txt", "b.txt", "b (1).txt"), names)
    }
}
