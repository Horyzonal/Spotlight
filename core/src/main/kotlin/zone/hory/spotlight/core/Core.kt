package zone.hory.spotlight.core

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.Properties

data class Entry(val id: String, val title: String, val detail: String = "", val itemId: String? = null, val searchMetadata: List<String> = emptyList()) {
    internal val searchFields by lazy(LazyThreadSafetyMode.PUBLICATION) {
        (listOf(title, id, itemId.orEmpty(), detail) + searchMetadata).filter { it.isNotBlank() }
            .map { SearchField(it.lowercase(Locale.ROOT).trim()) }.distinctBy { it.text }
    }
}

internal class SearchField(val text: String) {
    companion object { private val WORD_BREAK = Regex("[^\\p{L}\\p{N}]+") }
    val words by lazy(LazyThreadSafetyMode.PUBLICATION) { text.split(WORD_BREAK).filter { it.isNotEmpty() } }
}

object Fuzzy {
    private val WHITESPACE = Regex("\\s+")


    private class DistanceRows {
        var rows = Array(3) { IntArray(0) }
        fun of(size: Int): Array<IntArray> {
            if (rows[0].size < size) rows = Array(3) { IntArray(size) }
            return rows
        }
    }

    fun search(
        query: String,
        entries: List<Entry>,
        favorites: Set<String> = emptySet(),
        recent: List<String> = emptyList(),
        limit: Int = 60,
        cancelled: () -> Boolean = { false },
    ): List<Entry> = searchWithFields(query, entries, favorites, recent, limit, cancelled) { _, entry -> entry.searchFields }

    internal fun searchWithFields(
        query: String,
        entries: List<Entry>,
        favorites: Set<String>,
        recent: List<String>,
        limit: Int,
        cancelled: () -> Boolean,
        includedAt: ((Int) -> Boolean)? = null,
        fieldsAt: (Int, Entry) -> List<SearchField>,
    ): List<Entry> {
        if (limit <= 0) return emptyList()
        val words = normalize(query).split(WHITESPACE).filter { it.isNotEmpty() }
        fun checkCancelled() { if (cancelled()) throw java.util.concurrent.CancellationException() }
        if (words.isEmpty()) {
            val history = recent.withIndex().reversed().associate { it.value to it.index }
            val ranked = favorites.isNotEmpty() || history.isNotEmpty()
            val found = ArrayList<Entry>(minOf(limit, entries.size))
            entries.forEachIndexed { index, entry ->
                if (includedAt == null || includedAt(index)) {
                    checkCancelled()
                    if (ranked || found.size < limit) found.add(entry)
                }
            }
            checkCancelled()
            if (ranked) {
                val order = compareBy<Entry> { if (it.id in favorites) 0 else 1 }
                    .thenBy { history[it.id] ?: Int.MAX_VALUE }
                found.sortWith { a, b -> checkCancelled(); order.compare(a, b) }
            }
            return if (found.size <= limit) found else found.take(limit)
        }
        val scoresByWord = HashMap<String, HashMap<String, Int>>()
        var memoizedPairs = 0
        val rows = DistanceRows()
        val history = recent.withIndex().reversed().associate { it.value to it.index }
        val order = compareBy<Ranked> { it.score }
            .thenBy { if (it.entry.id in favorites) 0 else 1 }
            .thenBy { history[it.entry.id] ?: Int.MAX_VALUE }
            .thenBy { it.index }
        val allEntries = if (limit >= entries.size) ArrayList<Ranked>() else null
        val bestEntries = if (allEntries == null) java.util.PriorityQueue<Ranked>(order.reversed()) else null
        entries.withIndex().forEach { indexed ->
            if (includedAt != null && !includedAt(indexed.index)) return@forEach
            checkCancelled()
            val entry = indexed.value
            var total = 0
            for (word in words) {
                checkCancelled()
                var best: Int? = null
                for (field in fieldsAt(indexed.index, entry)) {
                    checkCancelled()
                    val ceiling = best ?: Int.MAX_VALUE
                    val cached = scoresByWord[word]?.get(field.text)
                    // Negative values encode a proven lower bound, not an exact/no-match score.
                    val value = if (cached != null && cached >= 0) cached.takeIf { it < ceiling }
                    else if (cached != null && ceiling <= -cached) null
                    else score(word, field, ceiling, rows, ::checkCancelled).also {
                        // One budget across all tokens; new pairs beyond it use exact uncached scoring.
                        if (cached != null || memoizedPairs < 4096) {
                            scoresByWord.getOrPut(word) { HashMap() }[field.text] = it ?: -ceiling
                            if (cached == null) memoizedPairs++
                        }
                    }
                    if (value == null) continue
                    if (best == null || value < best) best = value
                    if (best == 0) break
                }
                total += best ?: return@forEach
            }
            val ranked = Ranked(indexed.index, entry, total)
            if (allEntries != null) allEntries.add(ranked)
            else {
                val best = requireNotNull(bestEntries)
                if (best.size < limit) best.add(ranked)
                else if (order.compare(ranked, best.peek()) < 0) {
                    best.poll()
                    best.add(ranked)
                }
            }
        }
        checkCancelled()
        val sorted = allEntries ?: ArrayList(requireNotNull(bestEntries))
        sorted.sortWith { a, b -> checkCancelled(); order.compare(a, b) }
        return sorted.map { it.entry }
    }

    private data class Ranked(val index: Int, val entry: Entry, val score: Int)
    private fun normalize(text: String) = text.lowercase(Locale.ROOT).trim()

    private fun score(query: String, field: SearchField, ceiling: Int, rows: DistanceRows, checkCancelled: () -> Unit): Int? {
        val text = field.text
        if (query == text) return 0
        if (ceiling <= 10) return null
        if (text.startsWith(query)) return 10
        if (ceiling <= 15) return null
        val words = field.words
        if (query in words) return 15
        if (ceiling <= 20) return null
        if (words.any { it.startsWith(query) }) return 20
        if (ceiling <= 30) return null
        if (query in text) return 30
        if (ceiling <= 40) return null
        var position = 0
        var first = -1
        var last = -1
        for (character in query) {
            checkCancelled()
            position = text.indexOf(character, position)
            if (position < 0) break
            if (first < 0) first = position
            last = position++
        }
        if (position >= 0) return (40 + (last - first + 1 - query.length).coerceAtMost(15)).takeIf { it < ceiling }
        // Exact word/text matches above rule out distance zero; typos cannot beat 61.
        if (ceiling <= 61) return null
        val tolerance = minOf(if (query.length >= 6) 2 else if (query.length >= 3) 1 else 0, ceiling - 61)
        if (tolerance == 0) return null
        var best = tolerance + 1
        for (word in words) {
            checkCancelled()
            val bound = best - 1
            if (kotlin.math.abs(query.length - word.length) <= bound) {
                best = minOf(best, editDistance(query, word, rows.of(word.length + 1), bound, checkCancelled))
                if (best <= 1) return 60 + best
            }
        }
        if (kotlin.math.abs(query.length - text.length) < best && !(words.size == 1 && words[0] == text)) {
            best = minOf(best, editDistance(query, text, rows.of(text.length + 1), best - 1, checkCancelled))
        }
        return if (best <= tolerance) 60 + best else null
    }

    private fun editDistance(left: String, right: String, rows: Array<IntArray>, tolerance: Int, checkCancelled: () -> Unit): Int {
        var previous = rows[0]
        var beforePrevious = rows[1]
        var current = rows[2]
        val outside = tolerance + 1
        for (j in 0..right.length) previous[j] = if (j <= tolerance) j else outside
        for (i in 1..left.length) {
            checkCancelled()
            val start = maxOf(1, i - tolerance)
            val end = minOf(right.length, i + tolerance)
            current[0] = if (i <= tolerance) i else outside
            if (start > 1) current[start - 1] = outside
            for (j in start..end) {
                current[j] = minOf(current[j - 1] + 1, previous[j] + 1,
                    previous[j - 1] + if (left[i - 1] == right[j - 1]) 0 else 1)
                if (i > 1 && j > 1 && left[i - 1] == right[j - 2] && left[i - 2] == right[j - 1]) {
                    current[j] = minOf(current[j], beforePrevious[j - 2] + 1)
                }
            }
            if (end < right.length) current[end + 1] = outside
            val reuse = beforePrevious
            beforePrevious = previous
            previous = current
            current = reuse
        }
        return previous[right.length]
    }

}

enum class ItemAction { COPY_ID, PREPARE_GIVE, CREATIVE_GIVE, FIND_INVENTORY }
enum class Stage { ROOT, ITEMS, ITEM_ACTIONS, QUANTITY }

fun parseQuantity(text: String, max: Int = 2304): Int? =
    text.takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it in 1..max }

private val PLAYER_NAME = Regex("[A-Za-z0-9_]{1,16}")

fun requirePlayerName(name: String): String {
    require(name.matches(PLAYER_NAME)) { "Invalid player name" }
    return name
}

class PaletteModel {
    var stage: Stage = Stage.ROOT
        private set
    var selectedItem: Entry? = null
        private set
    var action: ItemAction? = null
        private set
    private var actionFirst = false

    fun openItems() {
        stage = Stage.ITEMS
        selectedItem = null
        action = null
        actionFirst = false
    }

    fun pickItem(entry: Entry) {
        check(stage == Stage.ROOT || stage == Stage.ITEMS) { "Item picker is not active" }
        require(!entry.itemId.isNullOrBlank() && entry.itemId != "minecraft:air") { "Expected a non-air item" }
        selectedItem = entry
        stage = if (action == ItemAction.PREPARE_GIVE || action == ItemAction.CREATIVE_GIVE)
            Stage.QUANTITY else Stage.ITEM_ACTIONS
    }

    fun startItemAction(action: ItemAction) {
        check(stage != Stage.QUANTITY) { "Leave quantity stage before selecting another action" }
        this.action = action
        if (selectedItem == null) {
            actionFirst = true
            stage = Stage.ITEMS
        } else {
            stage = if (action == ItemAction.PREPARE_GIVE || action == ItemAction.CREATIVE_GIVE)
                Stage.QUANTITY else Stage.ITEM_ACTIONS
        }
    }

    fun back() {
        when (stage) {
            Stage.ROOT -> Unit
            Stage.ITEMS -> {
                stage = Stage.ROOT
                selectedItem = null
                action = null
                actionFirst = false
            }
            Stage.ITEM_ACTIONS -> {
                if (actionFirst) {
                    stage = Stage.ITEMS
                    selectedItem = null
                } else openItems()
            }
            Stage.QUANTITY -> {
                if (actionFirst) {
                    stage = Stage.ITEMS
                    selectedItem = null
                } else {
                    stage = Stage.ITEM_ACTIONS
                    action = null
                }
            }
        }
    }
}

class Preferences(
    private val path: Path,
    private val maxFavorites: Int = 128,
    private val maxRecent: Int = 60,
) {
    private var favoriteIds = linkedSetOf<String>()
    private var recentIds = emptyList<String>()
    val favorites: Set<String> get() = favoriteIds.toSet()
    val recent: List<String> get() = recentIds.toList()

    init {
        require(maxFavorites > 0 && maxRecent > 0)
        val properties = Properties()
        if (Files.exists(path)) Files.newInputStream(path).use { properties.load(it) }
        fun read(prefix: String, limit: Int): List<String> {
            val count = properties.getProperty("$prefix.count", "0").toInt()
            require(count >= 0) { "Invalid $prefix count" }
            return (0 until minOf(count, limit)).map { index ->
                requireNotNull(properties.getProperty("$prefix.$index")) { "Missing $prefix.$index" }
                    .also { require(it.isNotBlank()) { "Blank preference ID" } }
            }.distinct()
        }
        favoriteIds.addAll(read("favorites", maxFavorites))
        recentIds = read("recent", maxRecent)
    }

    fun toggleFavorite(id: String): Boolean {
        require(id.isNotBlank())
        val next = LinkedHashSet(favoriteIds)
        if (!next.remove(id)) {
            next.add(id)
            if (next.size > maxFavorites) next.remove(next.first())
        }
        save(next, recentIds)
        favoriteIds = next
        return id in next
    }

    fun recordRecent(id: String) {
        require(id.isNotBlank())
        val next = (listOf(id) + recentIds.filterNot { it == id }).take(maxRecent)
        save(favoriteIds, next)
        recentIds = next
    }

    private fun save(favorites: Set<String>, recent: List<String>) {
        val properties = Properties()
        fun put(prefix: String, ids: Collection<String>) {
            properties.setProperty("$prefix.count", ids.size.toString())
            ids.forEachIndexed { index, id -> properties.setProperty("$prefix.$index", id) }
        }
        put("favorites", favorites)
        put("recent", recent)
        val target = path.toAbsolutePath()
        Files.createDirectories(target.parent)
        val temporary = Files.createTempFile(target.parent, ".spotlight-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { properties.store(it, "Spotlight preferences") }
            Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (failure: Exception) {
            try { Files.deleteIfExists(temporary) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
}
