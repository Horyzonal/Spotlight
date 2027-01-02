package zone.hory.spotlight.platform

import java.lang.management.ManagementFactory
import java.util.Collections
import kotlin.random.Random

object RegistryEntriesCacheCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val cache = RegistryEntriesCache<Any>()
        val context = MutableList<Any?>(4) { Any() }
        val source = linkedMapOf<String, Any>("a" to Any(), "b" to Any())
        var builds = 0
        var visits = 0
        fun get() = cache.getFrom(context, source.entries.iterator(), { visits++; it.key }, { it.value }) {
            builds++
            listOf(Any())
        }
        val first = get()
        check(get() === first && builds == 1 && visits == 4) // Hits still inspect every entry.
        source["a"] = Any() // Same keys/count, replaced value.
        check(get() !== first && builds == 2)
        for (index in context.indices) {
            val before = get()
            context[index] = Any() // Registry, language, resources, connection.
            check(get() !== before)
        }
        val random = Random(1)
        var previous = source.entries.map { it.key to it.value }
        var rows = get()
        repeat(500) {
            when (random.nextInt(4)) {
                0 -> source["key${random.nextInt(8)}"] = Any()
                1 -> source.remove(source.keys.firstOrNull())
                2 -> if (source.isNotEmpty()) {
                    val key = source.keys.first()
                    val value = source.remove(key)!!
                    source[key] = value // Order changes matter, including ties after sorting.
                }
                else -> Unit
            }
            val snapshot = source.entries.map { it.key to it.value }
            val changed = previous != snapshot
            val next = get()
            check((next !== rows) == changed)
            previous = snapshot
            rows = next
        }
        source.clear()
        get()
        check(get().size == 1 && cache.size() == 1)
        val stable = get()
        source["new"] = Any()
        check(runCatching {
            cache.getFrom(context, source.entries.iterator(), { it.key }, { it.value }) { error("build failed") }
        }.isFailure)
        source.clear()
        check(get() === stable) // Failed builds cannot publish a partial snapshot.
        check(runCatching { (stable as MutableList).clear() }.exceptionOrNull() is UnsupportedOperationException)

        data class EqualValue(val text: String)
        val equalCache = RegistryEntriesCache<Any>()
        fun equal(value: Any, structural: Boolean = false) = equalCache.get(context, listOf("key" to value), structural) { listOf(Any()) }
        val objectRows = equal(EqualValue("same"), true)
        check(equal(EqualValue("same"), true) !== objectRows) // Equality opt-in never weakens object identity.
        val stringRows = equal(String(charArrayOf('A', 'l', 'e', 'x')), true)
        check(equal(String(charArrayOf('A', 'l', 'e', 'x')), true) === stringRows)
        check(equal("Steve", true) !== stringRows)
        val registryStrings = equal(String(charArrayOf('A', 'l', 'e', 'x')))
        check(equal(String(charArrayOf('A', 'l', 'e', 'x'))) !== registryStrings)
        val liveCache = RegistryEntriesCache<Any>()
        val live = linkedMapOf("key" to EqualValue("same"))
        fun liveGet() = liveCache.getFrom(context, live.entries.iterator(), { it.key }, { it.value }) { listOf(Any()) }
        val liveRows = liveGet()
        live["key"] = EqualValue("same")
        check(liveGet() !== liveRows)

        data class Row(val value: String, val detail: String)
        var sortKeys = 0
        val sorted = SortedEntriesCache<Row> { sortKeys++; it.value }
        val unsorted = mutableListOf(Row("b", "first"), Row("a", "second"), Row("b", "third"))
        val output = sorted.get(unsorted)
        val keys = sortKeys
        check(output == listOf(unsorted[1], unsorted[0], unsorted[2]))
        check(sorted.get(unsorted.toList()) === output && sortKeys == keys)
        unsorted[0] = Row("b", "changed")
        check(sorted.get(unsorted) !== output)
        check(output[1].detail == "first")
        check(runCatching { (output as MutableList).clear() }.exceptionOrNull() is UnsupportedOperationException)
        val ties = listOf(Row("b", "third"), Row("a", "second"), Row("b", "first"))
        check(sorted.get(ties) == listOf(ties[1], ties[0], ties[2]))
        check(sorted.get(emptyList()).isEmpty())
        println("RegistryEntriesCacheCheck: mutation/context/identity/strings/failure/immutable/stable-sort checks passed")
        if ("--benchmark" in args) benchmark()
    }

    private fun benchmark() {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        @Suppress("DEPRECATION") // Java 17 targets lack threadId().
        val id = Thread.currentThread().id
        val source = LinkedHashMap<String, Any>()
        repeat(4096) { source["key$it"] = Any() }
        val context = listOf(Any(), Any(), Any(), Any())
        val old = SnapshotBaseline<Any>()
        val current = RegistryEntriesCache<Any>()
        fun legacy() = old.get(context, source.entries.map { it.key as Any to it.value }) { listOf(Any()) }
        fun improved() = current.getFrom(context, source.entries.iterator(), { it.key }, { it.value }) { listOf(Any()) }
        repeat(1500) { legacy(); improved() }
        fun measure(label: String, action: () -> Any) {
            val bytes = bean.getThreadAllocatedBytes(id)
            val start = System.nanoTime()
            repeat(3000) { check((action() as List<*>).size == 1) }
            println("$label: ${(bean.getThreadAllocatedBytes(id) - bytes) / 3000} bytes/hit; ${(System.nanoTime() - start) / 3000} ns/hit; 4096 entries, 3000 hits")
        }
        measure("snapshot baseline", ::legacy)
        measure("iterator cache", ::improved)
        val sorted = SortedEntriesCache<Pair<String, Any>> { it.first }
        val rows = source.entries.map { it.key to it.value }
        sorted.get(rows)
        repeat(1500) { rows.sortedBy { it.first }; sorted.get(rows) }
        fun sortMeasure(label: String, action: () -> Any) {
            val bytes = bean.getThreadAllocatedBytes(id)
            val start = System.nanoTime()
            repeat(3000) { check((action() as List<*>).size == 4096) }
            println("$label: ${(bean.getThreadAllocatedBytes(id) - bytes) / 3000} bytes/hit; ${(System.nanoTime() - start) / 3000} ns/hit")
        }
        sortMeasure("sort/copy baseline") { Collections.unmodifiableList(rows.sortedBy { it.first }.toList()) }
        sortMeasure("sorted reuse") { sorted.get(rows) }
    }

    // Original snapshot-based algorithm, retained only as a reproducible allocation baseline.
    private class SnapshotBaseline<T> {
        private var context: List<Any?>? = null
        private var values: List<Pair<Any, Any>> = emptyList()
        private var rows: List<T>? = null
        fun get(context: List<Any?>, values: List<Pair<Any, Any>>, build: () -> List<T>): List<T> {
            val previous = this.context
            if (previous != null && previous.size == context.size && previous.indices.all { previous[it] === context[it] } &&
                this.values.size == values.size && values.indices.all {
                    this.values[it].first == values[it].first && this.values[it].second === values[it].second
                }) return rows!!
            return Collections.unmodifiableList(build().toList()).also { this.context = context.toList(); this.values = values.toList(); rows = it }
        }
    }
}
