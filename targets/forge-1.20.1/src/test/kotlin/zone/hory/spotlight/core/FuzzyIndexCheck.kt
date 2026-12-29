package zone.hory.spotlight.core

import java.util.concurrent.CancellationException

internal fun checkFuzzyIndex() {
    val entries = listOf(
        Entry("minecraft:stone", "Stone", itemId = "minecraft:stone"),
        Entry("minecraft:glowstone", "Glowstone", itemId = "minecraft:glowstone"),
        Entry("example:ruby", "Ruby", "Rare gem", "example:ruby"),
        Entry("mod:treasure", "宝石", "İstanbul"),
    )
    val generation = 7L
    val mutableEntries = entries.toMutableList()
    val snapshot = FuzzyIndex.create(mutableEntries, generation)
    mutableEntries.clear()
    check(snapshot.entries == entries)
    check(snapshot.step(maxMillis = 0) === snapshot)
    check(runCatching { snapshot.step(maxMillis = 0) { generation + 1 } }.exceptionOrNull() is CancellationException)
    check(runCatching { snapshot.step(maxMillis = -1) }.exceptionOrNull() is IllegalArgumentException)
    check(runCatching { snapshot.step(maxEntries = 0) }.exceptionOrNull() is IllegalArgumentException)
    check(snapshot.step(maxMillis = Long.MAX_VALUE, maxEntries = 1).indexedCount == 1)
    var index = FuzzyIndex.create(entries, generation)
    check(index.indexedCount == 0 && !index.isComplete)
    val partialResults = index.search("stnoe", limit = entries.size)
    check(partialResults == Fuzzy.search("stnoe", entries, limit = entries.size))
    val nextGeneration = generation + 1
    check(runCatching { index.step(maxMillis = 10_000, maxEntries = 2) { nextGeneration } }
        .exceptionOrNull() is CancellationException)
    index = index.step(maxMillis = 10_000, maxEntries = 2) { generation }
    check(index.indexedCount == 2 && !index.isComplete)
    for (query in listOf("", "stone", "MINECRAFT:STONE", "rare gem", "stnoe", "宝石", "istanbul", "missing")) {
        check(index.search(query, limit = entries.size) == Fuzzy.search(query, entries, limit = entries.size)) {
            "Partial index mismatch for $query"
        }
    }
    index = index.step(maxMillis = 10_000, maxEntries = entries.size) { generation }
    check(index.isComplete && index.indexedCount == entries.size)
    check(index.search("rare gem", favorites = setOf("example:ruby"), recent = listOf("minecraft:stone")) ==
        Fuzzy.search("rare gem", entries, setOf("example:ruby"), listOf("minecraft:stone")))
    check(runCatching { index.step(currentGeneration = { generation + 1 }) }.exceptionOrNull() is CancellationException)
    check(index.step(maxMillis = 0).indexedCount == index.indexedCount)

    val oversized = Entry("oversized", "x".repeat(4097))
    val oversizedIndex = FuzzyIndex.create(listOf(oversized), generation).step(maxMillis = 10_000)
    check(oversizedIndex.isComplete)
    check(oversizedIndex.search("oversized") == Fuzzy.search("oversized", listOf(oversized)))

    var calls = 0
    check(runCatching { snapshot.step(maxMillis = 10_000) { if (++calls > 1) generation + 1 else generation } }
        .exceptionOrNull() is CancellationException)
    benchmarkBuild()
}

private fun benchmarkBuild() {
    for (size in listOf(1_000, 10_000, 50_000)) {
        val entries = List(size) { index ->
            Entry("mod:item_$index", "Synthetic Item $index", "category ${index % 100}", "mod:item_$index")
        }
        val index = FuzzyIndex.create(entries, 1L)
        val start = System.nanoTime()
        val next = index.step(maxMillis = 2, maxEntries = Int.MAX_VALUE)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        println("FuzzyIndex build benchmark: size=$size built=${next.indexedCount} elapsedMs=$elapsedMs")
    }
}
