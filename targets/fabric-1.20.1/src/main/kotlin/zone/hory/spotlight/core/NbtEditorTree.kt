package zone.hory.spotlight.core

/** Half-open UTF-16 value span; root path is empty, child segments are decoded keys or decimal indices. */
data class NbtEditorNode(
    val path: List<String>,
    val label: String,
    val start: Int,
    val end: Int,
    val depth: Int,
    val container: Boolean,
    val type: String
)

object NbtEditorTree {
    const val MAX_INPUT = 32 * 1024
    const val MAX_DEPTH = 32
    const val MAX_NODES = 1024

    fun parse(text: String): List<NbtEditorNode> {
        bounded(text)
        return Parser(text).run()
    }

    /** Validates both the selected span and the complete resulting document. */
    fun replace(text: String, node: NbtEditorNode, value: String): String {
        require(node in parse(text)) { "Node does not match document" }
        parse(value)
        require(text.length.toLong() - (node.end - node.start) + value.length <= MAX_INPUT) { "Input too large" }
        return text.replaceRange(node.start, node.end, value).also { parse(it) }
    }

    private fun bounded(text: String) {
        require(text.length <= MAX_INPUT && text.toByteArray(Charsets.UTF_8).size <= MAX_INPUT) { "Input exceeds 32 KiB" }
    }

    private val integer = Regex("[+-]?[0-9]+")
    private val decimal = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
    private val functionName = Regex("[A-Za-z_][A-Za-z0-9_:.-]*")
    private fun bare(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "._+-"

    private class Parser(val text: String) {
        var pos = 0
        val nodes = mutableListOf<NbtEditorNode>()
        fun peek(): Char? = text.getOrNull(pos)
        fun space() { while (peek()?.isWhitespace() == true) pos++ }
        fun take(c: Char): Boolean = if (peek() == c) { pos++; true } else false
        fun expect(c: Char) { require(take(c)) { "Expected '$c' at $pos" } }

        fun run(): List<NbtEditorNode> {
            value(emptyList(), "root", 0)
            space()
            require(pos == text.length) { "Unexpected input at $pos" }
            return nodes.toList()
        }

        fun quoted(): String {
            val quote = text[pos++]
            val decoded = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                if (c == quote) return decoded.toString()
                if (c == '\\') {
                    require(pos < text.length) { "Unfinished escape" }
                    val escaped = text[pos++]
                    require(escaped == quote || escaped == '\\') { "Invalid escape at ${pos - 1}" }
                    decoded.append(escaped)
                } else decoded.append(c)
            }
            require(false) { "Unclosed quote" }
            return ""
        }

        fun key(): String {
            if (peek() == '\'' || peek() == '"') return quoted()
            val start = pos
            while (peek()?.let { bare(it) } == true) pos++
            require(pos > start) { "Expected key at $pos" }
            return text.substring(start, pos)
        }

        fun value(path: List<String>, label: String, depth: Int): String {
            require(depth <= MAX_DEPTH) { "Depth exceeds $MAX_DEPTH" }
            require(nodes.size < MAX_NODES) { "Too many nodes" }
            space()
            val start = pos
            val index = nodes.size
            nodes.add(NbtEditorNode(path, label, start, start, depth, false, ""))
            val type = when (peek()) {
                '{' -> {
                    pos++
                    space()
                    val keys = HashSet<String>()
                    if (!take('}')) while (true) {
                        val key = key()
                        require(keys.add(key)) { "Duplicate key: $key" }
                        space()
                        expect(':')
                        value(path + key, key, depth + 1)
                        space()
                        if (take('}')) break
                        expect(',')
                        space()
                        if (take('}')) break
                    }
                    "compound"
                }
                '[' -> {
                    pos++
                    space()
                    val marker = peek()
                    val arrayType = if (marker in listOf('B', 'I', 'L') && text.getOrNull(pos + 1) == ';') {
                        pos += 2
                        when (marker) { 'B' -> "byte"; 'I' -> "int"; else -> "long" }
                    } else null
                    space()
                    var element = 0
                    if (!take(']')) while (true) {
                        val child = value(path + element.toString(), element.toString(), depth + 1)
                        require(arrayType == null || child == arrayType) { "Expected $arrayType array element" }
                        element++
                        space()
                        if (take(']')) break
                        expect(',')
                        space()
                        if (take(']')) break
                    }
                    if (arrayType == null) "list" else "${arrayType}_array"
                }
                '\'', '"' -> { quoted(); "string" }
                else -> primitive(depth)
            }
            nodes[index] = NbtEditorNode(path, label, start, pos, depth, type == "compound" || type == "list" || type.endsWith("_array"), type)
            return type
        }

        fun primitive(depth: Int): String {
            val start = pos
            while (peek()?.let { bare(it) || it == ':' } == true) pos++
            require(pos > start) { "Expected value at $pos" }
            val token = text.substring(start, pos)
            if (peek() == '(') {
                require(functionName.matches(token)) { "Invalid function name" }
                // Native function arguments stay opaque, but delimiters and nesting remain bounded.
                val stack = ArrayList<Char>()
                do {
                    when (val c = peek()) {
                        null -> require(false) { "Unclosed function" }
                        '\'', '"' -> quoted()
                        '(', '[', '{' -> {
                            require(depth + stack.size < MAX_DEPTH) { "Function nesting exceeds $MAX_DEPTH" }
                            stack.add(when (c) { '(' -> ')'; '[' -> ']'; else -> '}' })
                            pos++
                        }
                        ')', ']', '}' -> {
                            require(stack.isNotEmpty() && stack.removeAt(stack.lastIndex) == c) { "Mismatched delimiter at $pos" }
                            pos++
                        }
                        else -> pos++
                    }
                } while (stack.isNotEmpty())
                return "primitive"
            }
            require(':' !in token) { "Unexpected ':' at $start" }
            if (token == "true" || token == "false") return "boolean"
            val body = token.dropLast(1)
            return when {
                token.last().lowercaseChar() == 'b' && integer.matches(body) -> "byte"
                token.last().lowercaseChar() == 's' && integer.matches(body) -> "short"
                token.last().lowercaseChar() == 'l' && integer.matches(body) -> "long"
                token.last().lowercaseChar() == 'f' && decimal.matches(body) -> "float"
                token.last().lowercaseChar() == 'd' && decimal.matches(body) -> "double"
                integer.matches(token) -> "int"
                decimal.matches(token) -> "double"
                else -> "string"
            }
        }
    }
}
