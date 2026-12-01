package app.tether.ui.chat.render

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A file name in Claude's reply is a link only when the file is on the machine. */
class FileLinksTest {
    private val palette = MdPalette(
        Color.Black, Color.Gray, Color.Blue, Color.Black, Color.White, Color.Black, Color.Gray, Color.Gray, Color.Green, Color.White,
    )

    private fun inlines(md: String): List<MdInline> =
        (MarkdownParser.parse(md).single() as MdBlock.Paragraph).inlines

    private fun links(md: String, found: Set<String>): List<String> {
        val rich = buildRich(inlines(md), palette, found::contains)
        return rich.text.getLinkAnnotations(0, rich.text.length).map { r ->
            rich.text.text.substring(r.start, r.end) + " -> " + (r.item as LinkAnnotation.Url).url
        }
    }

    @Test
    fun aFileNotOnTheMachineIsPlainText() {
        // The reported case: Claude names a file it hasn't written yet.
        val md = "Not yet done: full route, DRC gate, fab package, `ARCHITECTURE_V4.0.md`."
        assertEquals(emptyList<String>(), links(md, found = emptySet()))
    }

    @Test
    fun aFileOnTheMachineIsALink() {
        val md = "See `ARCHITECTURE_V4.0.md`."
        assertEquals(listOf("ARCHITECTURE_V4.0.md -> tether-file:ARCHITECTURE_V4.0.md"), links(md, found = setOf("ARCHITECTURE_V4.0.md")))
    }

    @Test
    fun barePathsAndMarkdownLinksFollowTheSameRule() {
        val md = "Wrote /home/me/out/chart.png and [the notes](docs/notes.md); also /home/me/gone.png and [web](https://x.io)."
        assertEquals(
            listOf(
                "/home/me/out/chart.png -> tether-file:/home/me/out/chart.png",
                "the notes -> tether-file:docs/notes.md",
                "web -> https://x.io",
            ),
            links(md, found = setOf("/home/me/out/chart.png", "docs/notes.md")),
        )
    }

    @Test
    fun targetsAreWhatTheRendererAsksAbout() {
        val md = "`a.md`, /x/b.png, [c](c.md), [w](https://x.io), `ls -la`, `Main.kt`"
        assertEquals(listOf("a.md", "/x/b.png", "c.md"), FilePreview.linkTargets(inlines(md)))
        // Every target, once found, is linked; nothing else is.
        assertEquals(3, links(md, found = setOf("a.md", "/x/b.png", "c.md")).count { it.contains("tether-file:") })
        assertTrue(links(md, found = setOf("a.md", "/x/b.png", "c.md")).none { it.contains("Main.kt") })
    }

    // ── which files get checked, and when ──

    @Test
    fun aNeverCheckedFileIsDue() {
        val checks = FileChecks(recheckMs = 5_000)
        assertEquals(listOf("/p/a.md"), checks.due(listOf("/p/a.md"), now = 0))
    }

    @Test
    fun aFoundFileIsNotCheckedAgain() {
        val checks = FileChecks(recheckMs = 5_000)
        checks.record(listOf("/p/a.md"), present = setOf("/p/a.md"), now = 0)
        assertTrue(checks.isFound("/p/a.md"))
        assertEquals(emptyList<String>(), checks.due(listOf("/p/a.md"), now = 60_000))
    }

    @Test
    fun aMissingFileIsCheckedAgainLaterSoItBecomesALinkOnceWritten() {
        val checks = FileChecks(recheckMs = 5_000, maxRecheckMs = 60_000)
        checks.record(listOf("/p/a.md"), present = emptySet(), now = 0)
        assertEquals(emptyList<String>(), checks.due(listOf("/p/a.md"), now = 4_999))
        assertEquals(listOf("/p/a.md"), checks.due(listOf("/p/a.md"), now = 5_000))
        checks.record(listOf("/p/a.md"), present = setOf("/p/a.md"), now = 5_000)
        assertTrue(checks.isFound("/p/a.md"))
    }

    @Test
    fun aNameThatStaysMissingIsCheckedLessAndLessOften() {
        val checks = FileChecks(recheckMs = 5_000, maxRecheckMs = 60_000)
        var now = 0L
        val gaps = ArrayList<Long>()
        repeat(7) {
            checks.record(listOf("/p/a.md"), present = emptySet(), now = now)
            var next = now
            while (checks.due(listOf("/p/a.md"), next).isEmpty()) next += 1_000
            gaps += next - now
            now = next
        }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L, 60_000L), gaps)
    }

    @Test
    fun aCheckWithNoLinkIsRetriedSoon() {
        val checks = FileChecks(recheckMs = 5_000, retryMs = 1_000)
        checks.failed(listOf("/p/a.md"), now = 0) // not connected yet
        assertEquals(emptyList<String>(), checks.due(listOf("/p/a.md"), now = 999))
        assertEquals(listOf("/p/a.md"), checks.due(listOf("/p/a.md"), now = 1_000))
    }
}
