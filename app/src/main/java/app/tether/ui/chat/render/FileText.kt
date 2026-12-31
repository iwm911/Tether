package app.tether.ui.chat.render

/** One row of a text file on screen: its line [number] (null where a very long line goes on), and its colours. */
data class TextRow(val number: Int?, val text: String, val spans: List<SynSpan>)

/** Turns a file's bytes into the rows the viewer lists. Pure Kotlin so it is unit-testable. */
object FileText {
    private const val SNIFF_BYTES = 8_000
    private const val TAB = "    "

    /** A line longer than this (minified code) goes on in more rows: one huge text can't be laid out. */
    internal const val MAX_ROW_CHARS = 1_000

    /** [bytes] as UTF-8 text, or null when they aren't text (a zero byte near the start, as git decides it). */
    fun decode(bytes: ByteArray): String? {
        for (i in 0 until minOf(bytes.size, SNIFF_BYTES)) if (bytes[i] == 0.toByte()) return null
        return bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }

    fun rows(text: String, language: String?): List<TextRow> {
        val src = text.replace("\r\n", "\n").replace("\t", TAB).removeSuffix("\n")
        if (src.isEmpty()) return emptyList()
        val spans = SyntaxHighlighter.highlight(src, language).sortedBy { it.start }
        val out = ArrayList<TextRow>()
        var next = 0 // first span that may still reach the current row
        var start = 0
        var number = 1
        while (true) {
            val lineEnd = src.indexOf('\n', start).let { if (it < 0) src.length else it }
            var from = start
            do {
                var to = minOf(from + MAX_ROW_CHARS, lineEnd)
                if (to < lineEnd && src[to - 1].isHighSurrogate()) to-- // keep an emoji whole
                while (next < spans.size && spans[next].end <= from) next++
                val here = ArrayList<SynSpan>()
                var i = next
                while (i < spans.size && spans[i].start < to) {
                    val s = maxOf(spans[i].start, from)
                    val e = minOf(spans[i].end, to)
                    if (e > s) here += SynSpan(s - from, e - from, spans[i].kind)
                    i++
                }
                out += TextRow(if (from == start) number else null, src.substring(from, to), here)
                from = to
            } while (from < lineEnd)
            if (lineEnd == src.length) return out
            start = lineEnd + 1
            number++
        }
    }
}
