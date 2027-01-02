package zone.hory.spotlight.core

/** Value-free shape. Choices must come from booleans or native enum serialization, never arbitrary strings. */
data class NbtShape(
    val type: String,
    val keys: Map<String, NbtShape> = emptyMap(),
    val element: NbtShape? = null,
    val choices: List<String> = emptyList()
)

data class NbtCandidate(
    val value: String, val start: Int, val end: Int,
    val type: String, val parentTypes: List<String>, val detail: String
)

object NbtCompletion {
    const val MAX_INPUT = 8192
    const val MAX_DEPTH = 32
    const val MAX_CANDIDATES = 128

    fun complete(text: String, start: Int, shape: NbtShape, cursor: Int = text.length, path: Boolean = false, maxCandidates: Int = MAX_CANDIDATES, structures: Boolean = false): List<NbtCandidate> {
        // UTF-8 byte size is in [length, 3*length]; only materialize bytes near the limit (as RemoteHeads does).
        if (text.length > MAX_INPUT || (text.length > MAX_INPUT / 3 && text.toByteArray(Charsets.UTF_8).size > MAX_INPUT) || start !in 0..cursor || cursor > text.length) return emptyList()
        return Parser(text, cursor, maxCandidates.coerceIn(1, 4096), structures).run(start, shape, path)
    }

    fun expectedType(text: String, shape: NbtShape, cursor: Int = text.length): String? {
        if (text.length > MAX_INPUT || cursor !in 0..text.length || text.toByteArray(Charsets.UTF_8).size > MAX_INPUT) return null
        val parser = Parser(text, cursor, MAX_CANDIDATES, false)
        parser.run(0, shape, false)
        return parser.expectedType
    }

    fun typeHint(type: String?): String = when (type) {
        "byte" -> "Enter a byte number, e.g. 1b"
        "short" -> "Enter a short integer, e.g. 1s"
        "int" -> "Enter a whole number, e.g. 1"
        "long" -> "Enter a long integer, e.g. 1L"
        "float" -> "Enter a decimal number, e.g. 1.0f"
        "double" -> "Enter a decimal number, e.g. 1.0d"
        "string" -> "Enter quoted text, e.g. \"Hello\""
        "boolean" -> "Enter true / false or 1b / 0b"
        "compound" -> "Enter {key:value}; Tab suggests available fields"
        "list" -> "Enter [value, value]; Tab suggests element values"
        "int_array", "int array" -> "Enter whole numbers: [I;1,2,3]"
        "byte_array", "byte array" -> "Enter bytes: [B;1b,2b]"
        "long_array", "long array" -> "Enter long integers: [L;1L,2L]"
        else -> "Enter an SNBT value; Tab completes known fields"
    }

    private class Parser(val text: String, val cursor: Int, val maxCandidates: Int, val structures: Boolean) {
        var expectedType: String? = null
        var pos = 0
        var result = emptyList<NbtCandidate>()
        fun space() { while (pos < cursor && text[pos].isWhitespace()) pos++ }
        fun peek(): Char? = text.getOrNull(pos)?.takeIf { pos < cursor }
        fun quoted(): Boolean {
            val quote = text[pos++]
            while (pos < cursor) {
                val c = text[pos++]
                if (c == '\\') { if (pos < cursor) pos++ else return false }
                else if (c == quote) return true
            }
            return false
        }
        fun decode(raw: String): String {
            if (raw.firstOrNull() !in listOf('\'', '"')) return raw
            val quote = raw.first()
            val slashCount = raw.dropLast(1).takeLastWhile { it == '\\' }.length
                        val body = raw.drop(1).let { if (raw.length > 1 && it.endsWith(quote) && slashCount % 2 == 0) it.dropLast(1) else it }
            return body.replace("\\$quote", "$quote").replace("\\\\", "\\")
        }
        fun keyText(key: String, quote: Char?, path: Boolean): String {
            if (quote == null && key.isNotEmpty() && key.all { it.isLetterOrDigit() || it in "_+-" || (!path && it == '.') }) return key
            val q = quote ?: '"'
            return q + key.replace("\\", "\\\\").replace("$q", "\\$q") + q
        }
        fun offer(shape: NbtShape, parents: List<String>, begin: Int, keys: Boolean, path: Boolean = false, excluded: Set<String> = emptySet()) {
            expectedType = if (keys) "compound" else shape.type
            val raw = text.substring(begin, cursor)
            val prefix = if (keys) decode(raw) else raw
            val quote = raw.firstOrNull()?.takeIf { it == '\'' || it == '"' }
            var end = cursor
            if (quote != null) {
                while (end < text.length) {
                    val c = text[end++]
                    if (c == '\\' && end < text.length) end++ else if (c == quote) break
                }
            } else {
                while (end < text.length && !text[end].isWhitespace() && text[end] !in if (path) ".[]{}:," else ":,{}[]=") end++
            }
            val after = text.substring(end).trimStart()
            result = (if (keys) shape.keys.asSequence().filter { it.key !in excluded }.map { (key, child) ->
                Triple(key, keyText(key, quote, path) + if (!path && !after.startsWith(':')) ":" else "", child.type)
            } else (shape.choices + if (structures) when (shape.type) {
                            "compound" -> listOf("{")
                            "list" -> listOf("[")
                            "string" -> listOf("\"")
                            else -> emptyList()
                        } else emptyList()).distinct().asSequence().map { Triple(it, it, shape.type) })
                .filter { it.first.startsWith(prefix, ignoreCase = true) }
                .take(maxCandidates)
                .map { (_, value, type) -> NbtCandidate(value, begin, end, type, parents, "Observed $type · ${parents.joinToString(" / ")}") }.toList()
        }
        // Scan the whole current compound, including siblings after the cursor. Nested compounds have independent keys.
        private fun compoundKeys(start: Int, editing: Int): Set<String> {
            val keys = mutableSetOf<String>()
            var i = start + 1
            var depth = 0
            var expectKey = true
            while (i < text.length) {
                val c = text[i]
                if (c.isWhitespace()) { i++; continue }
                if (depth == 0 && c == '}') break
                if (depth == 0 && expectKey && c != ',') {
                    val begin = i
                    if (c == '\'' || c == '"') {
                        val quote = c
                        i++
                        while (i < text.length) {
                            if (text[i] == '\\') i = minOf(text.length, i + 2)
                            else if (text[i++] == quote) break
                        }
                    } else while (i < text.length && !text[i].isWhitespace() && text[i] !in ":,{}[]") i++
                    val end = i
                    while (i < text.length && text[i].isWhitespace()) i++
                    if (text.getOrNull(i) != ':') return keys
                    if (begin != editing) keys += decode(text.substring(begin, end))
                    expectKey = false
                    i++
                    continue
                }
                when (c) {
                    '\'', '"' -> {
                        i++
                        while (i < text.length) {
                            if (text[i] == '\\') i = minOf(text.length, i + 2)
                            else if (text[i++] == c) break
                        }
                        continue
                    }
                    '{', '[', '(' -> depth++
                    '}', ']', ')' -> { if (depth == 0) break; depth-- }
                    ',' -> if (depth == 0) expectKey = true
                }
                i++
            }
            return keys
        }

        fun run(start: Int, shape: NbtShape, path: Boolean): List<NbtCandidate> {
            pos = start
            if (path) path(shape) else value(shape, emptyList(), 0)
            return result
        }
        private fun closing(value: String, parents: List<String>) {
            if (structures && text.getOrNull(cursor) != value.first()) result = listOf(
                NbtCandidate(value, cursor, cursor, "delimiter", parents, "Close value"))
        }

        fun value(shape: NbtShape?, parents: List<String>, depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            space()
            if (pos == cursor) { if (shape != null) offer(shape, parents, pos, false); return false }
            when (peek()) {
                '{' -> {
                    val compoundStart = pos
                    pos++
                    space()
                    if (peek() == '}') { pos++; return true }
                    while (pos <= cursor) {
                        space()
                        val begin = pos
                        if (pos == cursor) { if (shape != null) offer(shape, parents + shape.type, begin, true, excluded = compoundKeys(compoundStart, begin)); return false }
                        if (peek() == '\'' || peek() == '"') {
                            if (!quoted()) { if (shape != null) offer(shape, parents + shape.type, begin, true, excluded = compoundKeys(compoundStart, begin)); return false }
                        } else {
                            while (pos < cursor && !text[pos].isWhitespace() && text[pos] !in ":,{}[]") pos++
                        }
                        val key = decode(text.substring(begin, pos))
                        space()
                        if (pos == cursor) { if (shape != null) offer(shape, parents + shape.type, begin, true, excluded = compoundKeys(compoundStart, begin)); return false }
                        if (peek() != ':') return false
                        pos++
                        if (!value(shape?.keys?.get(key), parents + (shape?.type ?: "compound"), depth + 1)) return false
                        space()
                        if (pos == cursor) { closing("}", parents); return false }
                        when (peek()) {
                            '}' -> { pos++; return true }
                            ',' -> pos++
                            else -> return false
                        }
                    }
                }
                '[' -> {
                    pos++
                    space()
                    val typed = peek() in listOf('B', 'I', 'L', 'b', 'i', 'l') && pos + 1 < cursor && text[pos + 1] == ';'
                    if (typed) pos += 2
                    space()
                    if (peek() == ']') { pos++; return true }
                    while (pos <= cursor) {
                        if (!value(if (typed) null else shape?.element, parents + (shape?.type ?: "list"), depth + 1)) return false
                        space()
                        if (pos == cursor) { closing("]", parents); return false }
                        when (peek()) {
                            ']'  -> { pos++; return true }
                            ',' -> pos++
                            else -> return false
                        }
                    }
                }
                '\'', '"' -> {
                                    val begin = pos
                                    val closed = quoted()
                                    if (!closed && shape != null) {
                                        offer(shape, parents, begin, false)
                                        if (result.isEmpty() && !text.substring(begin + 1, cursor).endsWith('\\')) closing(text[begin].toString(), parents)
                                    }
                                    return closed
                                }
                else -> {
                    val begin = pos
                    while (pos < cursor && !text[pos].isWhitespace() && text[pos] !in ",]}{") pos++
                    if (pos == cursor) { if (shape != null) offer(shape, parents, begin, false); return false }
                    return pos > begin
                }
            }
            return false
        }
        fun path(root: NbtShape) {
            var shape: NbtShape? = root
            val parents = mutableListOf<String>()
            while (pos <= cursor && parents.size <= MAX_DEPTH) {
                val current = shape ?: return
                val begin = pos
                if (pos == cursor) { offer(current, parents + current.type, begin, true, true); return }
                if (peek() == '{') { value(current, parents, parents.size); return }
                if (peek() == '\'' || peek() == '"') {
                    if (!quoted()) { offer(current, parents + current.type, begin, true, true); return }
                } else while (pos < cursor && text[pos] !in ".[{" && !text[pos].isWhitespace()) pos++
                if (pos == cursor) { offer(current, parents + current.type, begin, true, true); return }
                if (pos > begin) {
                    parents += current.type
                    shape = current.keys[decode(text.substring(begin, pos))] ?: return
                }
                while (peek() == '[') {
                    pos++
                    shape = shape?.element ?: return
                    if (peek() == '{') { value(shape, parents + "list", parents.size); return }
                    if (peek() == '-') pos++
                    while (peek()?.isDigit() == true) pos++
                    if (peek() != ']') return
                    pos++
                }
                if (peek() == '{') { value(shape, parents, parents.size); return }
                if (peek() != '.') return
                pos++
            }
        }
    }
}
