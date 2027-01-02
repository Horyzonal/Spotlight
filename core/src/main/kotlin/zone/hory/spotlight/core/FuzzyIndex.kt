package zone.hory.spotlight.core

import java.util.concurrent.CancellationException

/** Immutable, incrementally-built snapshot of a fuzzy-search catalog. */
class FuzzyIndex private constructor(
    val entries: List<Entry>,
    val generation: Long,
    val indexedCount: Int,
) {
    /** Entries visited, including oversized entries left for search to initialize. */
    val isComplete: Boolean get() = indexedCount == entries.size

    fun step(
        maxMillis: Long = 2,
        maxEntries: Int = 64,
        currentGeneration: () -> Long = { generation },
    ): FuzzyIndex {
        require(maxMillis >= 0) { "maxMillis must be non-negative" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        val budgetNanos = if (maxMillis > Long.MAX_VALUE / 1_000_000) Long.MAX_VALUE else maxMillis * 1_000_000
        val started = System.nanoTime()
        var nextCount = indexedCount
        while (nextCount < entries.size && nextCount - indexedCount < maxEntries) {
            checkGeneration(currentGeneration)
            if (System.nanoTime() - started >= budgetNanos) break
            val entry = entries[nextCount]
            if (entry.title.length.toLong() + entry.id.length + (entry.itemId?.length ?: 0) + entry.detail.length <= 4096) {
                entry.searchFields.forEach { it.words }
            }
            nextCount++
        }
        checkGeneration(currentGeneration)
        return if (nextCount == indexedCount) this else FuzzyIndex(entries, generation, nextCount)
    }

    fun search(
        query: String,
        favorites: Set<String> = emptySet(),
        recent: List<String> = emptyList(),
        limit: Int = 60,
        cancelled: () -> Boolean = { false },
        include: (Entry) -> Boolean = { true },
        metadata: (Entry) -> List<String> = { emptyList() },
    ): List<Entry> {
        // Keep include eager, including blank queries/nonpositive limits, without copying entries.
        val included = BooleanArray(entries.size) { include(entries[it]) }
        return Fuzzy.searchWithFields(query, entries, favorites, recent, limit, cancelled, { included[it] }) { _, entry ->
            val fields = entry.searchFields
            val extra = metadata(entry)
            if (extra.isEmpty()) fields
            else fields + extra.map { SearchField(it.lowercase(java.util.Locale.ROOT)) }
        }
    }

    private fun checkGeneration(currentGeneration: () -> Long) {
        if (currentGeneration() != generation) throw CancellationException("Fuzzy index generation superseded")
    }

    companion object {
        fun create(entries: List<Entry>, generation: Long): FuzzyIndex =
            FuzzyIndex(entries.toList(), generation, 0)
    }
}
