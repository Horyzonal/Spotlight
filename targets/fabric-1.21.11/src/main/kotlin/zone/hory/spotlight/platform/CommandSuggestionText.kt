package zone.hory.spotlight.platform

enum class SelectionKind {
    ITEMS, ADVANCEMENTS, ATTRIBUTES, ENTITY_TYPES, PLAYERS, DAMAGE_TYPES, DIFFICULTIES,
    EFFECTS, ENCHANTMENTS, BIOMES, GAMEMODES, GAMERULES, STRUCTURES, IP, PARTICLES,
    SOUNDS, RECIPES, TAGS, TIMES, WEATHERS, BLOCKS, ENTITIES, DIMENSIONS, FUNCTIONS,
    FEATURES, LOOT_TABLES, PREDICATES, ITEM_MODIFIERS, REGISTRY
}

data class CommandSuggestion(
    val value: String,
    val title: String,
    val detail: String = "",
    val start: Int,
    val end: Int,
    val kind: SelectionKind? = null,
    val iconId: String? = null
) {
    internal val normalizedValue: String by lazy { value.lowercase() }
    internal val normalizedTitle: String by lazy { title.lowercase() }
}

internal fun validatedSlash(text: String): String {
    require(validCommandText(text)) { "Command must start with /, contain no control characters, and fit 32767 characters after /" }
    return text.substring(1).also {
        require(it.isNotBlank() && !it.startsWith('/')) { "Enter one slash command" }
    }
}

internal fun collapseCommandSpaces(text: String): String {
    val sb = StringBuilder(text.length)
    var quote = 0.toChar()
    var escaped = false
    var space = false
    for (c in text) {
        if (quote != 0.toChar()) {
            sb.append(c)
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == quote -> quote = 0.toChar()
            }
            space = false
            continue
        }
        when {
            c == '"' || c == '\'' -> { quote = c; sb.append(c); space = false }
            c == ' ' -> { if (!space) sb.append(c); space = true }
            else -> { sb.append(c); space = false }
        }
    }
    return sb.toString()
}

internal fun commandExecutionText(text: String, greedyStart: (String) -> Int? = { null }): String {
    if (!validCommandText(text)) return text
    val normalized = StringBuilder(text.length)
    val positions = ArrayList<Int>(text.length)
    val brackets = ArrayDeque<Char>()
    var quote: Char? = null
    var escaped = false
    var tokenStart = true
    text.forEachIndexed { index, c ->
        if (quote == null && brackets.isEmpty() && c == ' ' &&
            (normalized.lastOrNull() == ' ' || (normalized.length == 1 && normalized[0] == '/'))) return@forEachIndexed
        normalized.append(c)
        positions += index
        if (quote != null) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == quote -> quote = null
            }
        } else when {
            (c == '"' || c == '\'') && (tokenStart || brackets.isNotEmpty()) -> quote = c
            c in "[{(" -> brackets.addLast(c)
            c in "]})" && brackets.lastOrNull() == when (c) { ']' -> '['; '}' -> '{'; else -> '(' } -> brackets.removeLast()
        }
        tokenStart = c == ' ' || (index == 0 && c == '/')
    }
    val collapsed = normalized.toString()
    val start = greedyStart(collapsed)
    if (start != null && start in positions.indices) {
        return collapsed.substring(0, start) + text.substring(positions[start])
    }
    return if (quote == null && brackets.isEmpty()) collapsed.trimEnd(' ') else collapsed
}

internal fun validCommandText(text: String): Boolean =
    text.startsWith('/') && text.length in 2..32768 && text.none { it.isISOControl() }

internal fun commandAlias(value: String): String? = when (value.lowercase()) {
    "me", "m" -> "@s"
    "everyone" -> "@a"
    "random" -> "@r"
    "nearest" -> "@p"
    "entities" -> "@e"
    else -> null
}

internal fun replaceCommandSuggestion(text: String, suggestion: CommandSuggestion): String {
    require(text.startsWith('/')) { "Command must begin with /" }
    require(suggestion.start in 1..text.length && suggestion.end in suggestion.start..text.length) {
        "Invalid command replacement span: ${suggestion.start}..${suggestion.end}"
    }
    return text.replaceRange(suggestion.start, suggestion.end, suggestion.value)
}


internal fun commandTokenStart(text: String): Int {
    require(text.startsWith('/')) { "Command must begin with /" }
    var start = 1
    var quote: Char? = null
    var escaped = false
    val brackets = ArrayDeque<Char>()
    for (i in 1 until text.length) {
        val c = text[i]
        if (quote != null) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == quote) quote = null
        } else when (c) {
            '"', '\'' -> quote = c
            '[', '{', '(' -> brackets.addLast(c)
            ']', '}', ')' -> if (brackets.lastOrNull() == when (c) { ']' -> '['; '}' -> '{'; else -> '(' }) brackets.removeLast()
            else -> if (c == ' ' && brackets.isEmpty()) start = i + 1
        }
    }
    return start
}

internal fun commandMatch(query: String, value: String): Int =
    commandMatchNormalized(query.lowercase(), value.lowercase())

private fun commandMatchNormalized(q: String, v: String): Int {
    if (q.isEmpty() || v == q) return 0
    if (v.startsWith(q) || v.substringAfter(':').startsWith(q)) return 1
    if (q in v) return 2
    var cursor = 0
    for (c in v) if (cursor < q.length && c == q[cursor]) cursor++
    if (cursor == q.length) return 3

    val word = v.substringAfter(':')
    if (kotlin.math.abs(q.length - word.length) > 1) return Int.MAX_VALUE
    var i = 0
    var j = 0
    var edits = 0
    while (i < q.length && j < word.length) {
        if (q[i] == word[j]) { i++; j++; continue }
        if (++edits > 1) return Int.MAX_VALUE
        when {
            q.length > word.length -> i++
            q.length < word.length -> j++
            else -> { i++; j++ }
        }
    }
    return if (edits + (q.length - i) + (word.length - j) <= 1) 4 else Int.MAX_VALUE
}


internal fun validCommandIp(value: String): Boolean {
    if (':' in value) {
        if (value.any { it !in "0123456789abcdefABCDEF:." }) return false
        return try { java.net.InetAddress.getByName(value); true } catch (_: java.net.UnknownHostException) { false }
    }
    val parts = value.split('.')
    return parts.size == 4 && parts.all { part ->
        part.length in 1..3 && (part.length == 1 || part.first() != '0') &&
            part.all { it in '0'..'9' } && (part.toIntOrNull() ?: 256) <= 255
    }
}


/** A null span uses each row's own replacement span. */
internal data class CommandSuggestionBatch(
    val rows: Iterable<CommandSuggestion>,
    val start: Int? = null,
    val end: Int? = null
) {
    init { require((start == null) == (end == null)) }
}

private data class RankedCommandSuggestion(
    val row: CommandSuggestion, val start: Int, val end: Int, val score: Int, val order: Long
)

internal fun rankCommandSuggestions(query: String, batches: Iterable<CommandSuggestionBatch>): List<CommandSuggestion> {
    val q = query.lowercase()
    val best = HashMap<Triple<Int, Int, String>, RankedCommandSuggestion>()
    val comparator = compareBy<RankedCommandSuggestion>({ it.score }, { it.row.value }, { it.order })
    var order = 0L
    for (batch in batches) for (row in batch.rows) {
        val currentOrder = order++
        val value = row.normalizedValue
        var score = commandMatchNormalized(q, value)
        if (score != 0) {
            if (row.normalizedTitle != value) score = minOf(score, commandMatchNormalized(q, row.normalizedTitle))
            if (query.equals("me", true) && row.kind == SelectionKind.PLAYERS && " · me" in row.detail) score = 0
        }
        if (score == Int.MAX_VALUE) continue
        val start = batch.start ?: row.start
        val end = batch.end ?: row.end
        val key = Triple(start, end, row.value)
        val previous = best[key]
        if (previous == null || score < previous.score) {
            best[key] = RankedCommandSuggestion(row, start, end, score, currentOrder)
        }
    }
    val top = java.util.PriorityQueue<RankedCommandSuggestion>(128, comparator.reversed())
    for (candidate in best.values) {
        if (top.size < 128) top.add(candidate)
        else if (comparator.compare(candidate, top.peek()) < 0) {
            top.poll()
            top.add(candidate)
        }
    }
    return top.sortedWith(comparator).map {
        if (it.start == it.row.start && it.end == it.row.end) it.row
        else it.row.copy(start = it.start, end = it.end)
    }
}
