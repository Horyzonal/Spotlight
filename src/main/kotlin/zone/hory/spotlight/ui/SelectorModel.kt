package zone.hory.spotlight.ui


internal fun selectorSpan(text: String, cursor: Int): IntRange? {
    var quote: Char? = null
    var escaped = false
    var start = -1
    var depth = 0
    for (i in text.indices) {
        val c = text[i]
        if (quote != null) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == quote) quote = null
        } else when {
            c == '"' || c == '\'' -> quote = c
            start < 0 && c == '@' && (i == 0 || text[i - 1].isWhitespace()) && text.getOrNull(i + 1)?.let { it in "seaprn" } == true -> start = i
            start >= 0 && c == '[' -> depth++
            start >= 0 && c == ']' -> depth--
            start >= 0 && c.isWhitespace() && depth == 0 -> {
                if (cursor in start..i) return start until i
                start = -1
            }
        }
    }
    return if (start >= 0 && cursor in start..text.length) start until text.length else null
}

internal data class SelectorOption(val key: String, val raw: String)

internal data class SelectorModel(val base: String, val options: List<SelectorOption>) {
    fun text() = base + if (options.isEmpty()) "" else options.joinToString(",", "[", "]") { it.raw }
    fun set(key: String, value: String): SelectorModel {
        require(key.matches(Regex("[a-z_]+"))) { "Invalid selector flag" }
        require(value.isNotBlank() || key == "tag" && value.isEmpty()) { "Enter flag value" }
        
        val parsed = parse("$base[$key=$value]")
        require(parsed.options.size == 1) { "Enter one flag value" }
        val index = options.indexOfFirst { it.key == key }
        return copy(options = if (index < 0) options + parsed.options.single()
            else options.toMutableList().also { it[index] = parsed.options.single() })
    }

    companion object {
        fun parse(text: String): SelectorModel {
            require(text.none { it.isISOControl() }) { "Control characters not allowed" }
            require(text.length >= 2 && text[0] == '@' && text[1] in "seaprn") { "Choose vanilla selector" }
            if (text.length == 2) return SelectorModel(text, emptyList())
            require(text[2] == '[' && text.last() == ']') { "Close selector brackets" }
            val rawParts = mutableListOf<String>()
            val stack = ArrayDeque<Char>()
            var quote: Char? = null
            var escaped = false
            var start = 3
            for (i in 3 until text.lastIndex) {
                val c = text[i]
                if (quote != null) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == quote) quote = null
                } else when (c) {
                    '"', '\'' -> quote = c
                    '[', '{', '(' -> stack.addLast(c)
                    ']', '}', ')' -> require(stack.removeLastOrNull() == when (c) { ']' -> '['; '}' -> '{'; else -> '(' }) { "Unbalanced selector value" }
                    ',' -> if (stack.isEmpty()) {
                        rawParts += text.substring(start, i)
                        start = i + 1
                    }
                    '\\' -> error("Escape only inside quoted values")
                }
            }
            require(quote == null && !escaped && stack.isEmpty()) { "Unbalanced selector value" }
            if (start < text.lastIndex) rawParts += text.substring(start, text.lastIndex)
            else require(rawParts.isEmpty()) { "Trailing comma" }
            val merged = mutableListOf<String>()
            for (raw in rawParts) {
                val prev = merged.lastOrNull()
                if (prev != null && '=' !in raw && prev.substringBefore('=').trim() in listOf("tag", "tags")) merged[merged.lastIndex] = "$prev,$raw"
                else merged += raw
            }
            return SelectorModel(text.take(2), merged.map { option(it) })
        }

        private fun option(raw: String): SelectorOption {
            val key = raw.substringBefore('=').trim()
            val value = raw.substringAfter('=')
            require('=' in raw && key.matches(Regex("[a-z_]+")) && (value.isNotBlank() || key == "tag" && value.isEmpty())) { "Expected flag=value" }
            if ((key == "tag" || key == "tags") && value.isNotEmpty()) require(value.split(',').all { it.isNotBlank() }) { "Empty tag in list" }
            return SelectorOption(key, raw)
        }
    }
}
