package zone.hory.spotlight.core

/** Literal-only Markdown subset; never interprets HTML, links, JSON or commands. */
internal object NoteMarkdown {
    const val MAX_TEXT_LENGTH = 8192

    data class Run(val text: String, val bold: Boolean = false, val italic: Boolean = false, val code: Boolean = false)
    data class Edit(val text: String, val anchor: Int, val cursor: Int)

    fun validateDraft(text: String) {
        require(text.isNotBlank() && text.length <= MAX_TEXT_LENGTH &&
            text.none { it.isISOControl() && it != '\n' }) {
            "Note must contain 1..$MAX_TEXT_LENGTH UTF-16 units; only newline controls allowed"
        }
    }

    /** Keep the original selection direction; an empty selection leaves the caret inside the markers. */
    fun wrap(text: String, anchor: Int, cursor: Int, marker: String): Edit {
        require(marker == "**" || marker == "_") { "Unsupported note marker" }
        require(anchor in 0..text.length && cursor in 0..text.length) { "Invalid note selection" }
        fun boundary(index: Int) = index == 0 || index == text.length ||
            !(text[index - 1].isHighSurrogate() && text[index].isLowSurrogate())
        require(boundary(anchor) && boundary(cursor)) { "Selection splits a Unicode character" }
        require(text.length + marker.length * 2 <= MAX_TEXT_LENGTH) { "Formatting exceeds $MAX_TEXT_LENGTH UTF-16 units" }
        val start = minOf(anchor, cursor)
        val end = maxOf(anchor, cursor)
        val selected = text.substring(start, end)
        if ('\n' in selected) {
            val lines = selected.split('\n')
            val formatted = lines.joinToString("\n") { if (it.isEmpty()) it else marker + it + marker }
            val result = text.take(start) + formatted + text.substring(end)
            require(result.length <= MAX_TEXT_LENGTH) { "Formatting exceeds $MAX_TEXT_LENGTH UTF-16 units" }
            val selectionStart = start
            val selectionEnd = start + formatted.length
            return Edit(result, if (anchor <= cursor) selectionStart else selectionEnd, if (anchor <= cursor) selectionEnd else selectionStart)
        }
        return Edit(text.take(start) + marker + selected + marker + text.substring(end),
            anchor + marker.length, cursor + marker.length)
    }

    fun parse(text: String): List<Run> {
        val runs = mutableListOf<Run>()
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        lines.forEachIndexed { index, raw ->
            if (index > 0) runs += Run("\n")
            var line = raw
            val hashes = line.takeWhile { it == '#' }.length
            val heading = hashes in 1..6 && line.getOrNull(hashes) == ' '
            if (heading) line = line.drop(hashes + 1)
            else if (line.length >= 2 && line[0] in "-*+" && line[1] == ' ') line = "• " + line.drop(2)
            inline(line, heading, false, 0, runs)
        }
        return runs
    }

    private fun inline(text: String, bold: Boolean, italic: Boolean, depth: Int, runs: MutableList<Run>) {
        val plain = StringBuilder()
        fun emit(value: String, code: Boolean = false) {
            // Native text rendering recognizes legacy section codes; preview cannot inject those either.
            val safe = value.replace("\t", "    ").map { if (it == '§' || it.isISOControl()) '\uFFFD' else it }.joinToString("")
            if (safe.isNotEmpty()) runs += Run(safe, bold, italic, code)
        }
        fun flush() { emit(plain.toString()); plain.setLength(0) }
        var i = 0
        while (i < text.length) {
            if (text[i] == '\\' && text.getOrNull(i + 1)?.let { it in "\\*_`" } == true) {
                plain.append(text[i + 1]); i += 2; continue
            }
            val marker = when {
                text.startsWith("**", i) -> "**"
                text[i] == '_' -> "_"

                text[i] == '`' -> "`"
                else -> null
            }
            val end = if (marker != null && depth < 8) closing(text, i + marker.length, marker) else -1
            if (marker != null && end > i + marker.length) {
                flush()
                val body = text.substring(i + marker.length, end)
                if (marker == "`") emit(body, code = true)
                else inline(body, bold || marker == "**", italic || marker != "**", depth + 1, runs)
                i = end + marker.length
            } else {
                plain.append(text[i]); i++
            }
        }
        flush()
    }

    private fun closing(text: String, start: Int, marker: String): Int {
        var i = start
        while (i < text.length) {
            if (marker != "`" && text[i] == '\\') { i += 2; continue }
            if (text.startsWith(marker, i)) return i
            if (marker != "`" && text[i] == '`') {
                val end = text.indexOf('`', i + 1)
                if (end >= 0) { i = end + 1; continue }
            }
            i++
        }
        return -1
    }
}
