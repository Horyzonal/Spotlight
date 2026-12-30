package zone.hory.spotlight.core

import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CancellationException

fun main(args: Array<String>) {
    if (args.singleOrNull() == "--operator-benchmark") return benchmarkSearchOperators()

    val stone = Entry("minecraft:stone", "Stone", itemId = "minecraft:stone")
    val glowstone = Entry("minecraft:glowstone", "Glowstone", itemId = "minecraft:glowstone")
    val diamond = Entry("minecraft:diamond_sword", "Diamond Sword", itemId = "minecraft:diamond_sword")
    val modded = Entry("example:ruby", "Ruby", "Rare gem", "example:ruby")
    val entries = listOf(glowstone, stone, diamond, modded)
    check(Fuzzy.search("stone", entries).first() == stone)
    check(Fuzzy.search("MINECRAFT:STONE", entries).first() == stone)
    check(Fuzzy.search("example:", entries) == listOf(modded))
    check(Fuzzy.search("dia swo", entries) == listOf(diamond))
    check(Fuzzy.search("dmnd", entries) == listOf(diamond))
    check(Fuzzy.search("stnoe", entries).first() == stone)
    check(Fuzzy.search("diamnd", entries) == listOf(diamond))
    check(Fuzzy.search("rare gem", entries) == listOf(modded))
    check(Fuzzy.search("stone ruby", entries).isEmpty())
    check(Fuzzy.search("zzzzzzzzzz", entries).isEmpty())
    check(Fuzzy.search("", entries) == entries)
    check(Fuzzy.search("", entries, setOf(stone.id), listOf(diamond.id)).take(2) == listOf(stone, diamond))
    check(Fuzzy.search("stone", entries, setOf(glowstone.id)).first() == stone)
    check(Fuzzy.search("", entries, limit = 2) == entries.take(2))
    check(Fuzzy.search("", entries, limit = 0).isEmpty())
    check(Fuzzy.search("", entries, limit = -1).isEmpty())
    check(Fuzzy.search("", List(70) { Entry("$it", "$it") }).size == 60)
    check(Fuzzy.search("  STONE  ", entries) == Fuzzy.search("stone", entries))

    checkFuzzyEquivalence()
    checkFuzzyIndex()
    checkSearchOperators()
    var cancellationChecks = 0
    check(runCatching {
        Fuzzy.search("a".repeat(5000) + "b", listOf(Entry("id", "a".repeat(5000) + "c"))) {
            ++cancellationChecks > 20
        }
    }.exceptionOrNull() is java.util.concurrent.CancellationException)
    check(Fuzzy.search("", entries, limit = 0) { true }.isEmpty())

    val model = PaletteModel()
    check(model.stage == Stage.ROOT && model.selectedItem == null && model.action == null)
    model.back()
    model.openItems()
    check(model.stage == Stage.ITEMS)
    check(runCatching { model.pickItem(Entry("air", "Air", itemId = "minecraft:air")) }.isFailure)
    check(runCatching { model.pickItem(Entry("action", "Action")) }.isFailure)
    model.pickItem(stone)
    check(model.stage == Stage.ITEM_ACTIONS && model.selectedItem == stone)
    model.startItemAction(ItemAction.PREPARE_GIVE)
    check(model.stage == Stage.QUANTITY && model.action == ItemAction.PREPARE_GIVE)
    check(runCatching { model.startItemAction(ItemAction.COPY_ID) }.isFailure)
    model.back()
    check(model.stage == Stage.ITEM_ACTIONS && model.action == null && model.selectedItem == stone)
    model.startItemAction(ItemAction.COPY_ID)
    check(model.stage == Stage.ITEM_ACTIONS && model.action == ItemAction.COPY_ID)
    model.back()
    check(model.stage == Stage.ITEMS && model.selectedItem == null && model.action == null)
    model.back()
    check(model.stage == Stage.ROOT)
    for (action in ItemAction.entries) {
        model.startItemAction(action)
        check(model.stage == Stage.ITEMS && model.action == action)
        model.pickItem(diamond)
        check(model.selectedItem == diamond && model.action == action)
        check(model.stage == if (action in listOf(ItemAction.PREPARE_GIVE, ItemAction.CREATIVE_GIVE))
            Stage.QUANTITY else Stage.ITEM_ACTIONS)
        model.back()
        check(model.stage == Stage.ITEMS && model.selectedItem == null && model.action == action)
        model.back()
        check(model.stage == Stage.ROOT && model.action == null)
    }
    model.pickItem(stone)
    check(model.stage == Stage.ITEM_ACTIONS)
    for (value in listOf(1, 64, 2304)) check(parseQuantity(value.toString()) == value)
    check(parseQuantity("6400", 6400) == 6400 && parseQuantity("6401", 6400) == null)
    for (text in listOf("", "0", "-1", "+1", "2305", "1.5", " 1", "1 ", "١", "99999999999999999999")) {
        check(parseQuantity(text) == null) { "Accepted invalid quantity: $text" }
    }

    val directory = Files.createTempDirectory("spotlight-check-")
    try {
        val path = directory.resolve("nested/preferences.properties")
        val preferences = Preferences(path, maxFavorites = 2, maxRecent = 2)
        check(preferences.favorites.isEmpty() && preferences.recent.isEmpty())
        check(preferences.toggleFavorite("minecraft:stone"))
        check(!preferences.toggleFavorite("minecraft:stone"))
        for (id in listOf("one", "two", "three")) preferences.toggleFavorite(id)
        check(preferences.favorites == setOf("two", "three"))
        for (id in listOf("one", "two", "one", "three")) preferences.recordRecent(id)
        check(preferences.recent == listOf("three", "one"))
        preferences.toggleFavorite("mod:宝石=\\\n")
        val loaded = Preferences(path, maxFavorites = 2, maxRecent = 2)
        check(loaded.favorites == preferences.favorites && loaded.recent == preferences.recent)
        check(Preferences(path, maxFavorites = 1, maxRecent = 1).recent == listOf("three"))
        check(runCatching { preferences.recordRecent(" ") }.isFailure)
        val blockedPath = directory.resolve("blocked")
        val blocked = Preferences(blockedPath)
        Files.createDirectory(blockedPath)
        Files.writeString(blockedPath.resolve("keep"), "occupied")
        check(runCatching { blocked.recordRecent("one") }.isFailure)
        check(blocked.recent.isEmpty())
        check(runCatching { blocked.toggleFavorite("one") }.isFailure)
        check(blocked.favorites.isEmpty())
        Files.writeString(path, "recent.count=oops\n")
        check(runCatching { Preferences(path) }.isFailure)
        Files.list(directory).use { paths -> check(paths.noneMatch { it.fileName.toString().endsWith(".tmp") }) }
    } finally {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }
    println("Core checks passed")
}

private fun checkFuzzyEquivalence() {
    val random = kotlin.random.Random(264)
    val parts = listOf("Stone", "İ", "I", "ı", "ß", "Σ", "ς", "宝石", "é", "e\u0301", "😀", "_", ":", " ", "\t", "", "123", "sword")
    fun text(): String = List(random.nextInt(1, 5)) { parts.random(random) }.joinToString("")
    val entries = List(120) { Entry(if (it % 7 == 0) "duplicate" else text(), text(), text(), if (it % 3 == 0) null else text()) }
    val favorites = entries.shuffled(random).take(20).map { it.id }.toSet()
    val recent = entries.shuffled(random).take(30).map { it.id } + listOf("duplicate", "duplicate")
    val queries = listOf("", " ", "STONE", "i", "İ", "σ", "宝石", "😀", "stone sword", "stnoe", "e\u0301") +
        List(250) { text() + if (random.nextBoolean()) " " + text() else "" }
    val alphabet = listOf("a", "b", "c")
    var strings = listOf("")
    val candidates = mutableListOf<String>()
    repeat(6) {
        strings = strings.flatMap { prefix -> alphabet.map { prefix + it } }
        if (it >= 2) candidates.addAll(strings)
    }
    val distanceEntries = candidates.mapIndexed { index, value -> Entry("id$index", value) }
    for (query in candidates.filterIndexed { index, _ -> index % 7 == 0 }) {
        check(Fuzzy.search(query, distanceEntries, limit = distanceEntries.size) ==
            ReferenceFuzzy.search(query, distanceEntries, limit = distanceEntries.size)) { "Distance mismatch for $query" }
    }
    repeat(100) {
        val sample = List(random.nextInt(1, 50)) { entries.random(random) }
        val query = queries.random(random)
        val favoriteIds = sample.shuffled(random).take(random.nextInt(sample.size + 1)).map { it.id }.toSet()
        val history = List(random.nextInt(30)) { sample.random(random).id }
        val limit = random.nextInt(-1, sample.size + 5)
        check(Fuzzy.search(query, sample, favoriteIds, history, limit) ==
            ReferenceFuzzy.search(query, sample, favoriteIds, history, limit)) { "Random mismatch for $query, limit $limit" }
    }
    val originalLocale = java.util.Locale.getDefault()
    try {
        for (locale in listOf(java.util.Locale.US, java.util.Locale.forLanguageTag("tr-TR"))) {
            java.util.Locale.setDefault(locale)
            for (query in queries) for (limit in listOf(-1, 0, 1, 20, 200)) {
                val expected = ReferenceFuzzy.search(query, entries, favorites, recent, limit)
                check(Fuzzy.search(query, entries, favorites, recent, limit) == expected) { "Mismatch for $query in $locale, limit $limit" }
            }
        }
        val entry = entries.first()
        check(entry.copy() == entry && entry.copy(title = "changed") != entry)
    } finally {
        java.util.Locale.setDefault(originalLocale)
    }
}

private object ReferenceFuzzy {
    private val WORD_BREAK = Regex("[^\\p{L}\\p{N}]+")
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
    ): List<Entry> {
        if (limit <= 0) return emptyList()
        val words = normalize(query).split(WHITESPACE).filter { it.isNotEmpty() }
        val rows = DistanceRows()
        val history = recent.withIndex().reversed().associate { it.value to it.index }
        return entries.withIndex().mapNotNull { indexed ->
            val entry = indexed.value
            val fields = listOf(entry.title, entry.id, entry.itemId.orEmpty(), entry.detail).filter { it.isNotBlank() }.map(::normalize)
            val scores = words.map { word -> fields.mapNotNull { score(word, it, rows) }.minOrNull() }
            if (scores.any { it == null }) null
            else Ranked(indexed.index, entry, scores.sumOf { it!! })
        }.sortedWith(compareBy<Ranked> { it.score }
            .thenBy { if (it.entry.id in favorites) 0 else 1 }
            .thenBy { history[it.entry.id] ?: Int.MAX_VALUE }
            .thenBy { it.index })
            .take(limit).map { it.entry }
    }

    private data class Ranked(val index: Int, val entry: Entry, val score: Int)
    private fun normalize(text: String) = text.lowercase(Locale.ROOT).trim()

    private fun score(query: String, text: String, rows: DistanceRows): Int? {
        if (query == text) return 0
        if (text.startsWith(query)) return 10
        val words = text.split(WORD_BREAK).filter { it.isNotEmpty() }
        if (query in words) return 15
        if (words.any { it.startsWith(query) }) return 20
        if (query in text) return 30
        var position = 0
        var first = -1
        var last = -1
        for (character in query) {
            position = text.indexOf(character, position)
            if (position < 0) break
            if (first < 0) first = position
            last = position++
        }
        if (position >= 0) return 40 + (last - first + 1 - query.length).coerceAtMost(15)
        val tolerance = if (query.length >= 6) 2 else if (query.length >= 3) 1 else 0
        if (tolerance == 0) return null
        val distance = (words + text).mapNotNull { word ->
            if (kotlin.math.abs(query.length - word.length) > tolerance) null
            else editDistance(query, word, rows.of(word.length + 1))
        }.minOrNull() ?: return null
        return if (distance <= tolerance) 60 + distance else null
    }

    private fun editDistance(left: String, right: String, rows: Array<IntArray>): Int {
        var previous = rows[0]
        var beforePrevious = rows[1]
        var current = rows[2]
        for (j in 0..right.length) previous[j] = j
        for (i in left.indices) {
            current[0] = i + 1
            for (j in right.indices) {
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1,
                    previous[j] + if (left[i] == right[j]) 0 else 1)
                if (i > 0 && j > 0 && left[i] == right[j - 1] && left[i - 1] == right[j]) {
                    current[j + 1] = minOf(current[j + 1], beforePrevious[j - 1] + 1)
                }
            }
            val reuse = beforePrevious
            beforePrevious = previous
            previous = current
            current = reuse
        }
        return previous[right.length]
    }

}

