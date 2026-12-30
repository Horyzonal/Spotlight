package zone.hory.spotlight.ui

import zone.hory.spotlight.core.Entry

internal val searchableSettings = listOf(
    zone.hory.spotlight.core.Entry("setting:replace_key", "Replace command key", "Spotlight settings · slash command"),
    zone.hory.spotlight.core.Entry("setting:palette_size", "Palette size", "Spotlight settings · UI scale"),
    zone.hory.spotlight.core.Entry("setting:animation_speed", "Animation speed", "Spotlight settings · transition speed"),
    zone.hory.spotlight.core.Entry("setting:animations", "Animations", "Spotlight settings · reduce animation motion"),
    zone.hory.spotlight.core.Entry("setting:close_key", "Press open key again to close", "Spotlight settings · keyboard"),
    zone.hory.spotlight.core.Entry("setting:grid", "Three-column grid", "Spotlight settings · layout"),
    zone.hory.spotlight.core.Entry("setting:side_preview", "Side preview", "Spotlight settings · selected result details · wide screens"),
    zone.hory.spotlight.core.Entry("setting:macros", "Run argument-free macros immediately", "Spotlight settings"),
    zone.hory.spotlight.core.Entry("setting:chat_history", "Retain chat history per server", "Spotlight settings"),
    zone.hory.spotlight.core.Entry("setting:clipboard_history", "Retain Spotlight clipboard history", "Spotlight settings · local only"),
    zone.hory.spotlight.core.Entry("setting:recommendations", "Context recommendations", "Spotlight settings"),
    zone.hory.spotlight.core.Entry("setting:hotkey", "Spotlight hotkey", "Open keybind keyboard shortcut controls"),
)

// Blank queries have no fuzzy work: populate initial rows without an asynchronous completion.
internal fun blankPaletteResults(query: String, filtered: Boolean, entries: List<Entry>,
    favorites: Set<String>, recent: List<String>): List<Entry>? =
    if (!filtered && query.isBlank()) zone.hory.spotlight.core.Fuzzy.search(query, entries, favorites, recent, entries.size) else null

internal enum class PaletteStage { ROOT, ITEMS, ACTIONS, QUANTITY, NUMBER, ENTITY, BLOCK, LOCATION, LOCATIONS }

internal fun recommendations(stage: PaletteStage, query: String, held: Boolean, equipment: Boolean, banner: Boolean,
    targetedBlock: Boolean = false, targetedEntity: Boolean = false, tasks: Boolean = false): Set<String> {
    if (stage != PaletteStage.ROOT || query.isNotBlank()) return emptySet()
    return buildSet {

        if (equipment) { add("enchants"); add("unbreakable") }
        if (banner) add("banner_editor")


        if (tasks) add("tasks")
    }
}

internal fun <T> rankRecommendations(entries: List<T>, recommended: (T) -> Boolean, blocked: (T) -> Boolean): List<T> {
    val (unavailable, available) = entries.partition(blocked)
    fun ranked(group: List<T>): List<T> {
        val (suggested, other) = group.partition(recommended)
        return suggested + other
    }
    return ranked(available) + ranked(unavailable)
}

internal data class GiveArguments(val target: String, val item: String, val count: String)


internal fun parseGive(text: String): GiveArguments? {
    if (!text.startsWith("/give") || (text.length > 5 && !text[5].isWhitespace())) return null
    val rest = text.removePrefix("/give").trimStart()
    if (rest.isEmpty()) return GiveArguments("@s", "", "")
    var depth = 0
    var quote: Char? = null
    var escaped = false
    val tokens = mutableListOf<String>()
    var start = 0
    for ((index, char) in rest.withIndex()) {
        if (escaped) { escaped = false; continue }
        if (char == '\\') { escaped = true; continue }
        if (quote != null) { if (char == quote) quote = null; continue }
        if (char == '"' || char == '\'') quote = char
        else if (char == '[' || char == '{') depth++
        else if (char == ']' || char == '}') depth--
        else if (char.isWhitespace() && depth == 0) {
            if (index > start) tokens += rest.substring(start, index)
            start = index + 1
        }
    }
    if (start < rest.length) tokens += rest.substring(start)

    val explicit = tokens.firstOrNull()?.startsWith('@') == true ||
        (tokens.size >= 2 && !tokens[1].matches(Regex("[+-]?[0-9]+")))
    val target = if (explicit) tokens.first() else "@s"
    val args = if (explicit) tokens.drop(1) else tokens
    if (depth != 0 || quote != null || args.size > 2) return null

    if (args.firstOrNull()?.any { it in "[{" } == true) return null
    return GiveArguments(target, args.getOrNull(0).orEmpty(), args.getOrNull(1).orEmpty())
}

internal data class BlockSearchArguments(val block: String, val count: Int?)

internal fun blockSearchArguments(text: String): BlockSearchArguments {
    val words = text.trim().split(Regex("\\s+"))
    val count = words.lastOrNull()?.takeIf { it.matches(Regex("[+-]?[0-9]+")) }
    if (count == null || words.size == 1) return BlockSearchArguments(text.trim(), null)
    val number = requireNotNull(count.toIntOrNull()?.takeIf { it in 1..64 }) { "Block count must be a whole number from 1 to 64" }
    return BlockSearchArguments(words.dropLast(1).joinToString(" "), number)
}

internal fun directBlockSearch(text: String): BlockSearchArguments? =
    Regex("^(?:search|find) blocks?\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(text.trim())
        ?.groupValues?.get(1)?.let(::blockSearchArguments)

internal data class PaletteState(
    val stage: PaletteStage = PaletteStage.ROOT,
    val commandId: String? = null,
    val itemId: String? = null,
    var query: String = "",
    val give: GiveArguments? = null,
    val within: List<Entry>? = null,
    val originalQuery: String? = null,
    var selectedId: String? = null,
) {
    val rootSearch get() = stage == PaletteStage.ROOT && within == null
}

internal fun ghostSuffix(query: String, completion: String?): String? = completion
    ?.takeIf { query.isNotBlank() && it.length > query.length && it.startsWith(query, ignoreCase = true) }
    ?.drop(query.length)

internal fun withPins(matches: List<Entry>, catalog: List<Entry>, pins: Set<String>): List<Entry> {
    if (pins.isEmpty()) return matches
    return catalog.filter { it.id in pins } + matches.filterNot { it.id in pins }
}

internal fun sidePreviewWidth(width: Int, panel: Int) = minOf(256, width - panel - 24).takeIf { it >= 176 } ?: 0

internal class PaletteFlow {
    var state = PaletteState()
        private set
    private val history = ArrayDeque<PaletteState>()
    private val future = ArrayDeque<PaletteState>()
    val canBack get() = history.isNotEmpty()
    val canForward get() = future.isNotEmpty()

    fun edit(text: String) {
        if (state.query == text) return
        future.clear()
        state.query = text
        state.selectedId = null
    }

    fun narrow(matches: List<Entry>) {
        val teleport = state.rootSearch && state.query.startsWith("tp ")
        push(state.copy(query = "", within = matches.toList(), originalQuery = state.query,
            stage = if (teleport) PaletteStage.LOCATION else state.stage,
            commandId = if (teleport) "spotlight:tp" else state.commandId))
    }

    fun quantity(commandId: String, itemId: String) = push(PaletteState(PaletteStage.QUANTITY, commandId, itemId))

    fun blockCount(id: String) = push(PaletteState(PaletteStage.NUMBER, "spotlight:find_blocks", id, "1"))

    fun chooseItem(id: String, needsQuantity: Boolean) {
        require(id.isNotBlank())
        push(state.copy(within = null, originalQuery = null, selectedId = null,
            stage = if (state.commandId == null && state.give == null) PaletteStage.ACTIONS else if (needsQuantity) PaletteStage.QUANTITY else state.stage,
            itemId = id,
            query = if (needsQuantity && (state.commandId != null || state.give != null)) state.give?.count.orEmpty() else "",
        ))
    }

    fun chooseCommand(id: String, needsItem: Boolean, needsQuantity: Boolean) {
        require(id.isNotBlank())
        push(state.copy(within = null, originalQuery = null, selectedId = null,
            stage = if (needsItem && state.itemId == null) PaletteStage.ITEMS else if (needsQuantity) PaletteStage.QUANTITY else state.stage,
            commandId = id,
            query = "",
        ))
    }

    fun start(stage: PaletteStage, commandId: String? = null, query: String = "") =
        push(PaletteState(stage, commandId, query = query))

    fun startGive(arguments: GiveArguments) = push(PaletteState(PaletteStage.ITEMS, query = arguments.item, give = arguments))

    private fun push(next: PaletteState) {
        future.clear()
        history.addLast(state)
        state = next
    }

    fun back(): Boolean {
        if (history.isEmpty()) return false
        future.addLast(state)
        state = history.removeLast()
        return true
    }

    fun forward(): Boolean {
        if (!canForward) return false
        history.addLast(state)
        state = future.removeLast()
        return true
    }
}
