package zone.hory.spotlight.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterOutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.Collections
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.concurrent.CancellationException

internal data class IndexedInventoryItem(
    val slot: Int,
    val id: String,
    val name: String,
    val count: Int,
    val maxDamage: Int = 0,
    val damage: Int = 0,
    val enchantments: List<String> = emptyList(),
    val components: List<String> = emptyList(),
    val variant: String = "",
)

internal data class InventorySource(
    val key: String,
    val name: String,
    val dimension: String,
    val x: Int? = null,
    val y: Int? = null,
    val z: Int? = null,
    val observedAt: Long,
    val items: List<IndexedInventoryItem>,
    val live: Boolean = false,
)

internal data class InventorySearchHit(val source: InventorySource, val item: IndexedInventoryItem)

internal object InventorySearch {
    private val whitespace = Regex("(?U)\\s+")
    private val number = Regex("(>=|<=|>|<|=)?([0-9]+)")

    fun search(
        query: String,
        sources: List<InventorySource>,
        cancelled: () -> Boolean = { false },
    ): List<InventorySearchHit> {
        fun checkCancelled() {
            inventoryCheckInterrupted()
            if (cancelled()) throw CancellationException("Inventory search cancelled")
        }
        checkCancelled()
        val filters = mutableListOf<(InventorySource, IndexedInventoryItem) -> Boolean>()
        val words = mutableListOf<String>()
        var duplicates = false
        for (token in query.trim().split(whitespace).filter { it.isNotEmpty() }) {
            checkCancelled()
            val prefix = token.substringBefore(':', "").lowercase(Locale.ROOT)
            val value = token.substringAfter(':', "")
            when (prefix) {
                "qty", "durability" -> {
                    val match = number.matchEntire(value)
                    val amount = match?.groupValues?.get(2)?.toLongOrNull()
                    require(amount != null) { "Invalid $prefix filter '$token'; use $prefix:${if (prefix == "qty") ">=1" else "<10"} (nonnegative integer within Long range)" }
                    val operator = match?.groupValues?.get(1).orEmpty().ifEmpty { "=" }
                    val compare: (Long) -> Boolean = { actual ->
                        when (operator) {
                            ">=" -> actual >= amount
                            "<=" -> actual <= amount
                            ">" -> actual > amount
                            "<" -> actual < amount
                            else -> actual == amount
                        }
                    }
                    filters += { _, item ->
                        if (prefix == "qty") compare(item.count.toLong())
                        else item.maxDamage > 0 && compare((item.maxDamage.toLong() - item.damage).coerceAtLeast(0))
                    }
                }
                "ench", "component" -> {
                    require(value.isNotEmpty()) { "Empty $prefix filter; use $prefix:substring" }
                    val needle = value.lowercase(Locale.ROOT)
                    filters += { _, item ->
                        (if (prefix == "ench") item.enchantments else item.components).any {
                            checkCancelled()
                            needle in it.lowercase(Locale.ROOT)
                        }
                    }
                }
                "is" -> when (value.lowercase(Locale.ROOT)) {
                    "duplicate" -> duplicates = true
                    "low_durability" -> filters += { _, item ->
                        item.maxDamage > 0 && (item.maxDamage.toLong() - item.damage).coerceAtLeast(0) * 10 <= item.maxDamage.toLong()
                    }
                    else -> throw IllegalArgumentException("Unknown is filter '$token'; use is:duplicate or is:low_durability")
                }
                else -> words += token
            }
        }
        val slots = mutableMapOf<Pair<String, String>, MutableSet<Pair<String, Int>>>()
        if (duplicates) for (source in sources) {
            checkCancelled()
            if (source.live) for (item in source.items) {
                checkCancelled()
                if (item.count > 0) slots.getOrPut(item.id to item.variant) { mutableSetOf() }.add(source.key to item.slot)
            }
        }
        val hits = mutableListOf<InventorySearchHit>()
        for (source in sources) {
            checkCancelled()
            for (item in source.items) {
                checkCancelled()
                if (item.count <= 0) continue
                if (duplicates && (!source.live || (slots[item.id to item.variant]?.size ?: 0) < 2)) continue
                if (filters.all { checkCancelled(); it(source, item) }) hits += InventorySearchHit(source, item)
            }
        }
        checkCancelled()
        if (words.isEmpty()) return hits
        val entries = hits.mapIndexed { index, hit ->
            checkCancelled()
            Entry(index.toString(), hit.item.name)
        }
        return Fuzzy.searchWithFields(words.joinToString(" "), entries, emptySet(), emptyList(), hits.size,
            { checkCancelled(); false }) { index, _ ->
            listOf(SearchField(hits[index].item.id.lowercase(Locale.ROOT)), SearchField(hits[index].item.name.lowercase(Locale.ROOT)))
        }.map { checkCancelled(); hits[it.id.toInt()] }.also { checkCancelled() }
    }

    fun missing(required: List<IndexedInventoryItem>, available: List<IndexedInventoryItem>): List<IndexedInventoryItem> {
        inventoryCheckInterrupted()
        require(required.size <= INVENTORY_MAX_ITEMS && available.size <= INVENTORY_MAX_ITEMS) { "Kit inputs exceed $INVENTORY_MAX_ITEMS items" }
        fun totals(items: List<IndexedInventoryItem>): Map<Pair<String, String>, Long> {
            val result = linkedMapOf<Pair<String, String>, Long>()
            for (item in items) {
                inventoryCheckInterrupted()
                require(item.count >= 0) { "Kit counts must be nonnegative" }
                val key = item.id to item.variant
                result[key] = Math.addExact(result[key] ?: 0L, item.count.toLong())
            }
            return result
        }
        val needed = totals(required)
        val present = totals(available)
        val deficits = needed.mapValues { (key, count) -> (count - (present[key] ?: 0)).coerceAtLeast(0) }
        require(deficits.values.sumOf { (it + 98) / 99 } <= INVENTORY_MAX_ITEMS) {
            "Kit deficit exceeds $INVENTORY_MAX_ITEMS stacks of 99; split the kit into smaller requests"
        }
        val templates = required.associateBy { it.id to it.variant }
        return buildList {
            for ((key, deficit) in deficits) {
                var remaining = deficit
                while (remaining > 0) {
                    inventoryCheckInterrupted()
                    val count = minOf(remaining, 99).toInt()
                    add(templates.getValue(key).copy(count = count))
                    remaining -= count
                }
            }
        }
    }
}

private const val INVENTORY_MAX_ITEMS = 128 * 256
private fun inventoryCheckInterrupted() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("Inventory operation interrupted")
}

private const val HEADER_BYTES = 13L
private const val SOURCE_BYTES = 27L // Three lengths, coordinate flags, timestamp, item count.
private const val ITEM_BYTES = 36L // Slot, three lengths, count, damage fields, two metadata counts.

private fun inventoryLimit(ok: Boolean, limit: String) {
    require(ok) { "Inventory history exceeds $limit. Back up the cache, then reduce or clear history before retrying." }
}

// Each source contribution excludes the header; a journal pays for one header per record.
internal data class InventoryUsage(var bytes: Long = HEADER_BYTES, var items: Int = 0, var metadata: Int = 0) {
    fun add(source: InventorySource, sign: Int = 1) {
        inventoryCheckInterrupted()
        inventoryLimit(source.items.size <= InventoryIndexStore.MAX_SLOTS, "${InventoryIndexStore.MAX_SLOTS} slots per source")
        bytes += sign * (SOURCE_BYTES + coordinateBytes(source) + 2L * (source.key.length.toLong() + source.name.length + source.dimension.length))
        items += sign * source.items.size
        for (item in source.items) {
            inventoryCheckInterrupted()
            bytes += sign * (ITEM_BYTES + 2L * (item.id.length.toLong() + item.name.length + item.variant.length))
            fun fields(values: List<String>) {
                inventoryLimit(values.size <= InventoryIndexStore.MAX_METADATA, "${InventoryIndexStore.MAX_METADATA} fields per list")
                metadata += sign * values.size
                for (value in values) bytes += sign * (4L + 2L * value.length)
            }
            fields(item.enchantments)
            fields(item.components)
        }
    }

    operator fun plus(other: InventoryUsage) = InventoryUsage(bytes + other.bytes, items + other.items, metadata + other.metadata)

    fun fitsJournal() = bytes <= InventoryIndexStore.MAX_JOURNAL_BYTES && items <= InventoryIndexStore.MAX_ITEMS &&
        metadata <= InventoryIndexStore.MAX_METADATA_FIELDS

    fun checkLimits() {
        inventoryLimit(bytes <= InventoryIndexStore.MAX_BYTES, "64 MiB decoded")
        inventoryLimit(items <= InventoryIndexStore.MAX_ITEMS, "${InventoryIndexStore.MAX_ITEMS} items")
        inventoryLimit(metadata <= InventoryIndexStore.MAX_METADATA_FIELDS, "${InventoryIndexStore.MAX_METADATA_FIELDS} metadata fields")
    }
}

private fun coordinateBytes(source: InventorySource) =
    (if (source.x == null) 0 else 4) + (if (source.y == null) 0 else 4) + (if (source.z == null) 0 else 4)

// Retain the conservative estimate for callers budgeting all three coordinates.
internal fun inventorySnapshotBytes(sources: List<InventorySource>): Long {
    val usage = InventoryUsage(HEADER_BYTES)
    for (source in sources) {
        usage.add(source)
        usage.bytes += 12 - coordinateBytes(source)
    }
    return usage.bytes
}

internal class InventoryIndexStore(private val path: Path) {
    var enabled: Boolean = false
        private set
    private val byKey = linkedMapOf<String, InventorySource>()
    private var snapshot: List<InventorySource>? = null
    val sources: List<InventorySource> @Synchronized get() = snapshot ?: immutable(byKey.values.toList()).also { snapshot = it }
    private var usage: InventoryUsage
    private var journalUsage = InventoryUsage(0)
    private var journalCount = 0
    private val target = path.toAbsolutePath()
    private val gzip = target.resolveSibling("${target.fileName}.gz")
    private val journal = target.resolveSibling("${target.fileName}.journal")
    private var sequence = 0L
    private var writeFailed = false

    init {
        checkPaths()
        val recover = !Files.exists(target, NOFOLLOW_LINKS) && Files.exists(gzip, NOFOLLOW_LINKS)
        val base = when {
            recover -> read(gzip, compressed = true)
            Files.exists(target, NOFOLLOW_LINKS) -> read(target)
            else -> false to emptyList()
        }
        enabled = base.first
        base.second.associateByTo(byKey) { it.key }
        replay()
        usage = measure(byKey.values)
        // Re-encode only the validated base, never copy an unchecked second expansion of the archive.
        if (recover) atomicWrite(target, "recovery") { encode(it, enabled, base.second, ::inventoryCheckInterrupted) }
    }

    @Synchronized fun setEnabled(enabled: Boolean) = commit(enabled, sources)

    @Synchronized fun replace(sources: List<InventorySource>, cancelled: () -> Boolean = { false }) {
        check(enabled) { "Enable inventory history before replacing sources" }
        commit(true, sources, cancelled)
    }

    @Synchronized fun clear() = commit(enabled, emptyList())

    /** Single writer per path. Forces file/directory before return; reopen after uncertain publication. */
    @Synchronized fun upsert(source: InventorySource) {
        check(enabled) { "Enable inventory history before updating sources" }
        check(!writeFailed) { "Reopen inventory store after failed publication" }
        checkPaths()
        val previous = byKey[source.key]
        if (previous == null) checkSourceCount(byKey.size + 1)
        validate(source, ::inventoryCheckInterrupted)
        val record = InventoryUsage().apply { add(source) }
        val updated = usage + record
        updated.bytes -= HEADER_BYTES
        if (previous != null) updated.add(previous, -1)
        updated.checkLimits()
        if (journalCount >= MAX_JOURNAL_ENTRIES || sequence == Long.MAX_VALUE || !(journalUsage + record).fitsJournal()) checkpoint()
        ensureParent()
        if (!Files.exists(journal, NOFOLLOW_LINKS)) Files.createDirectory(journal)
        syncDirectory(target.parent)
        val entry = journal.resolve("${(sequence + 1).toString().padStart(20, '0')}.entry")
        lateinit var next: InventorySource
        val recorded = InventoryUsage(0)
        atomicWrite(entry, "upsert", beforePublish = {
            next = read(it, budget = recorded, entry = true).second.single()
            require(recorded == record) { "Inventory source changed during upsert" }
        }) { output ->
            encode(output, true, listOf(source), ::inventoryCheckInterrupted)
        }
        sequence++
        journalCount++
        journalUsage += recorded
        usage = updated
        byKey[source.key] = next
        snapshot = null
    }

    private fun commit(nextEnabled: Boolean, nextSources: List<InventorySource>, cancelled: () -> Boolean = { false }) {
        fun checkCancelled() {
            inventoryCheckInterrupted()
            if (cancelled()) throw CancellationException("Inventory snapshot cancelled")
        }
        checkCancelled()
        check(!writeFailed) { "Reopen inventory store after failed publication" }
        checkPaths()
        measure(nextSources, ::checkCancelled)
        val recorded = InventoryUsage(0)
        var next: Pair<Boolean, List<InventorySource>>? = null
        atomicWrite(target, "replace", ::checkCancelled, beforePublish = { temporary ->
            next = read(temporary, budget = recorded, checkCancelled = ::checkCancelled)
            // Only checkpoint once the replacement validates. Old records must not replay
            // over a clear/replace; interrupted cleanup must still recover the old state.
            if (journalEntries().isNotEmpty()) checkpoint()
            // A stale archive must never restore old history or consent after clear/toggle.
            Files.deleteIfExists(gzip)
            syncDirectory(target.parent)
        }) { encode(it, nextEnabled, nextSources, ::checkCancelled) }
        val loaded = checkNotNull(next)
        enabled = loaded.first
        byKey.clear()
        loaded.second.associateByTo(byKey) { it.key }
        snapshot = loaded.second
        usage = recorded
    }

    private fun measure(values: Collection<InventorySource>, checkCancelled: () -> Unit = ::inventoryCheckInterrupted): InventoryUsage {
        checkSourceCount(values.size)
        val total = InventoryUsage()
        for (source in values) {
            checkCancelled()
            total.add(source)
            total.checkLimits()
        }
        return total
    }

    private fun checkSourceCount(count: Int) {
        inventoryLimit(count in 0..MAX_SOURCES, "$MAX_SOURCES sources")
    }

    private fun checkpoint() {
        atomicWrite(target, "checkpoint") { encode(it, enabled, sources, ::inventoryCheckInterrupted) }
        removeJournal()
    }

    private fun replay() {
        val entries = journalEntries()
        if (entries.isEmpty()) return
        require(enabled) { "Inventory journal requires an enabled snapshot" }
        // Checkpoint may already include later replacements. Bound the journal independently,
        // then measure the final merge, not an intermediate mix of new and old versions.
        for (entry in entries) {
            val source = read(entry, budget = journalUsage, entry = true).second.single()
            byKey[source.key] = source
            checkSourceCount(byKey.size)
            sequence = entry.fileName.toString().removeSuffix(".entry").toLong()
        }
        journalCount = entries.size
    }

    private fun journalEntries(): List<Path> {
        checkPaths()
        if (!Files.exists(journal, NOFOLLOW_LINKS)) return emptyList()
        var count = 0
        var temporary = 0
        var bytes = 0L
        return Files.list(journal).use { paths ->
            paths.filter { entry ->
                checkPath(entry)
                val name = entry.fileName.toString()
                if (name.endsWith(".entry")) {
                    require(name.length == 26 && name.take(20).all { it in '0'..'9' } &&
                        name.take(20).toLongOrNull()?.let { it > 0 } == true) { "Invalid inventory journal name: $entry" }
                    inventoryLimit(++count <= MAX_JOURNAL_ENTRIES, "$MAX_JOURNAL_ENTRIES journal entries")
                    val size = Files.size(entry)
                    inventoryLimit(size <= MAX_JOURNAL_BYTES - bytes, "64 MiB of journal entries")
                    bytes += size
                    true
                } else {
                    inventoryLimit(++temporary <= MAX_JOURNAL_ENTRIES, "$MAX_JOURNAL_ENTRIES journal temporary files")
                    require(name.startsWith(".spotlight-inventory-") && name.endsWith(".tmp")) { "Unknown inventory journal file: $entry" }
                    false // An unpublished/torn atomic-write temporary is never replayed.
                }
            }.sorted().toList()
        }
    }

    private fun removeJournal() {
        // Keep unrelated/torn temporary files for diagnosis; only committed entries belong to us.
        for (entry in journalEntries()) {
            failureInjector?.invoke("journal.beforeDeleteEntry")
            Files.delete(entry)
            failureInjector?.invoke("journal.afterDeleteEntry")
        }
        if (Files.exists(journal, NOFOLLOW_LINKS)) syncDirectory(journal)
        sequence = 0
        journalCount = 0
        journalUsage = InventoryUsage(0)
    }

    private fun checkPaths() {
        checkPath(target)
        checkPath(gzip)
        checkPath(journal, directory = true)
    }

    private fun checkPath(file: Path, directory: Boolean = false) {
        var current = file.root
        for (part in file) {
            inventoryCheckInterrupted()
            current = current.resolve(part)
            require(!Files.isSymbolicLink(current)) { "Inventory store refuses symlink paths: $current" }
            if (Files.exists(current, NOFOLLOW_LINKS)) {
                require(if (current == file && !directory) Files.isRegularFile(current, NOFOLLOW_LINKS) else Files.isDirectory(current, NOFOLLOW_LINKS)) {
                    "Invalid inventory store path: $current"
                }
            }
        }
    }

    private fun ensureParent() {
        checkPaths()
        val missing = mutableListOf<Path>()
        var parent = target.parent
        while (!Files.exists(parent, NOFOLLOW_LINKS)) {
            missing.add(parent)
            parent = parent.parent
        }
        for (directory in missing.asReversed()) {
            Files.createDirectory(directory)
            syncDirectory(directory.parent)
        }
        checkPaths()
    }

    private fun atomicWrite(
        destination: Path,
        operation: String,
        checkCancelled: () -> Unit = ::inventoryCheckInterrupted,
        beforePublish: (Path) -> Unit = {},
        write: (DataOutputStream) -> Unit,
    ) {
        ensureParent()
        checkPath(destination)
        val temporary = Files.createTempFile(destination.parent, ".spotlight-inventory-", ".tmp")
        var published = false
        try {
            FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS).use { channel ->
                val output = DataOutputStream(BufferedOutputStream(Channels.newOutputStream(channel)))
                write(output)
                output.flush()
                channel.force(true)
            }
            beforePublish(temporary)
            checkPaths()
            checkPath(destination)
            failureInjector?.invoke("$operation.beforeReplace")
            checkCancelled()
            Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
            published = true
            syncDirectory(destination.parent)
            failureInjector?.invoke("$operation.afterReplace")
        } catch (failure: Throwable) {
            if (published) writeFailed = true
            throw failure
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun encode(output: DataOutputStream, enabled: Boolean, sources: List<InventorySource>, checkCancelled: () -> Unit) {
        checkCancelled()
        output.writeInt(MAGIC)
        output.writeInt(VERSION)
        output.writeBoolean(enabled)
        output.writeInt(sources.size)
        val keys = mutableSetOf<String>()
        for (source in sources) {
            checkCancelled()
            validate(source, checkCancelled)
            require(keys.add(source.key)) { "Duplicate inventory source key: ${source.key}" }
            output.text(source.key, checkCancelled)
            output.text(source.name, checkCancelled)
            output.text(source.dimension, checkCancelled)
            for (coordinate in listOf(source.x, source.y, source.z)) {
                output.writeBoolean(coordinate != null)
                if (coordinate != null) output.writeInt(coordinate)
            }
            output.writeLong(source.observedAt)
            output.writeInt(source.items.size)
            for (item in source.items) {
                checkCancelled()
                output.writeInt(item.slot)
                output.text(item.id, checkCancelled)
                output.text(item.name, checkCancelled)
                output.writeInt(item.count)
                output.writeInt(item.maxDamage)
                output.writeInt(item.damage)
                output.texts(item.enchantments, checkCancelled)
                output.texts(item.components, checkCancelled)
                output.text(item.variant, checkCancelled)
            }
        }
        checkCancelled()
    }

    private fun read(
        file: Path,
        compressed: Boolean = false,
        budget: InventoryUsage = InventoryUsage(0),
        entry: Boolean = false,
        checkCancelled: () -> Unit = ::inventoryCheckInterrupted,
    ): Pair<Boolean, List<InventorySource>> {
        checkPath(file)
        val size = Files.size(file)
        if (compressed) inventoryLimit(size <= MAX_GZIP_BYTES, "65 MiB compressed")
        else inventoryLimit(size <= MAX_BYTES - budget.bytes, "64 MiB decoded")
        return Files.newInputStream(file, NOFOLLOW_LINKS).use { raw ->
            val stream = if (compressed) GZIPInputStream(raw, 8192) else raw
            DataInputStream(BufferedInputStream(stream)).use { input ->
                decode(input, budget, entry, checkCancelled)
            }
        }
    }

    private fun decode(input: DataInputStream, budget: InventoryUsage, entry: Boolean, checkCancelled: () -> Unit): Pair<Boolean, List<InventorySource>> {
        checkCancelled()
        require(input.readInt() == MAGIC) { "Invalid inventory store header" }
        require(input.readInt() == VERSION) { "Unsupported inventory store version" }
        val enabled = input.flag()
        val count = input.readInt()
        checkSourceCount(count)
        require(!entry || enabled && count == 1) { "Journal entry must contain one enabled inventory source" }
        // Reserve fixed-width fields at each count, variable payloads before allocation.
        budget.bytes += HEADER_BYTES + count * SOURCE_BYTES
        budget.checkLimits()
        fun text(): String {
            checkCancelled()
            val length = input.count(MAX_CHARS)
            budget.bytes += 2L * length
            budget.checkLimits()
            return String(CharArray(length) { index ->
                if (index % 1024 == 0) checkCancelled()
                input.readChar()
            })
        }
        fun texts(): List<String> {
            checkCancelled()
            val fields = input.count(MAX_METADATA)
            budget.metadata += fields
            budget.bytes += 4L * fields
            budget.checkLimits()
            return if (fields == 0) emptyList() else immutable(List(fields) { text() })
        }
        fun coordinate(): Int? {
            if (!input.flag()) return null
            budget.bytes += 4
            budget.checkLimits()
            return input.readInt()
        }
        val keys = mutableSetOf<String>()
        val sources = mutableListOf<InventorySource>()
        repeat(count) {
            checkCancelled()
            val key = text()
            require(keys.add(key)) { "Duplicate inventory source key: $key" }
            val name = text()
            val dimension = text()
            val x = coordinate()
            val y = coordinate()
            val z = coordinate()
            val observedAt = input.readLong()
            val slots = input.count(MAX_SLOTS)
            budget.items += slots
            budget.bytes += slots * ITEM_BYTES
            budget.checkLimits()
            val items = List(slots) {
                checkCancelled()
                IndexedInventoryItem(input.readInt(), text(), text(), input.readInt(),
                    input.readInt(), input.readInt(), texts(), texts(), text())
            }
            val source = InventorySource(key, name, dimension, x, y, z, observedAt, immutable(items))
            validate(source, checkCancelled)
            sources.add(source)
        }
        require(input.read() == -1) { "Unexpected trailing inventory store data" }
        checkCancelled()
        return enabled to immutable(sources)
    }

    private fun validate(source: InventorySource, checkCancelled: () -> Unit) {
        checkCancelled()
        require(source.key.isNotBlank() && source.name.isNotBlank() && source.dimension.isNotBlank()) { "Source key, name and dimension must not be blank" }
        require(source.observedAt >= 0) { "Inventory observation time must be nonnegative" }
        inventoryLimit(source.items.size <= MAX_SLOTS, "$MAX_SLOTS slots per source")
        val slots = mutableSetOf<Int>()
        for (item in source.items) {
            checkCancelled()
            require(item.slot >= 0 && slots.add(item.slot)) { "Inventory slots must be nonnegative and unique per source" }
            require(item.id.isNotBlank() && item.name.isNotBlank()) { "Inventory item ID and name must not be blank" }
            require(item.count in 1..99) { "Inventory stack count must be within 1..99" }
            require(item.maxDamage >= 0 && item.damage in 0..item.maxDamage) { "Item damage must be within 0..maxDamage" }
            inventoryLimit(item.enchantments.size <= MAX_METADATA && item.components.size <= MAX_METADATA, "$MAX_METADATA fields per list")
        }
    }

    private fun DataOutputStream.text(text: String, checkCancelled: () -> Unit) {
        checkCancelled()
        inventoryLimit(text.length <= MAX_CHARS, "$MAX_CHARS characters per field")
        writeInt(text.length)
        for (index in text.indices) {
            if (index % 1024 == 0) checkCancelled()
            writeChar(text[index].code)
        }
    }

    private fun DataOutputStream.texts(texts: List<String>, checkCancelled: () -> Unit) {
        checkCancelled()
        writeInt(texts.size)
        for (value in texts) text(value, checkCancelled)
    }


    private fun DataInputStream.count(limit: Int): Int = readInt().also {
        require(it >= 0) { "Negative inventory count" }
        inventoryLimit(it <= limit, "a field or list limit of $limit")
    }
    private fun DataInputStream.flag(): Boolean = readUnsignedByte().also {
        require(it in 0..1) { "Invalid inventory boolean" }
    } == 1

    private fun <T> immutable(values: List<T>): List<T> = Collections.unmodifiableList(values)

    companion object {
        /** Test-only process interruption boundaries; production leaves this null. */
        internal var failureInjector: ((String) -> Unit)? = null

        /** Call only after releasing all writers for this inactive world's path. */
        fun compress(path: Path) {
            val store = InventoryIndexStore(path)
            if (!Files.exists(store.target, NOFOLLOW_LINKS)) return
            // Fold the journal into raw first; old journal entries remain harmless if interrupted.
            store.atomicWrite(store.target, "checkpoint") {
                store.encode(it, store.enabled, store.sources, ::inventoryCheckInterrupted)
            }
            store.atomicWrite(store.gzip, "compression", beforePublish = { temporary ->
                store.read(temporary, compressed = true)
            }) { output ->
                // Close the deflater without closing the channel before atomicWrite forces it.
                GZIPOutputStream(object : FilterOutputStream(output) {
                    override fun close() = flush()
                }).use { compressed ->
                    val data = DataOutputStream(compressed)
                    store.encode(data, store.enabled, store.sources, ::inventoryCheckInterrupted)
                    data.flush()
                }
            }
            failureInjector?.invoke("compression.beforeDeleteRaw")
            store.removeJournal()
            store.checkPaths()
            Files.delete(store.target)
            syncDirectory(store.target.parent)
            failureInjector?.invoke("compression.afterDeleteRaw")
        }

        private fun syncDirectory(directory: Path) {
            FileChannel.open(directory, READ, NOFOLLOW_LINKS).use { it.force(true) }
        }

        const val MAGIC = 0x53504956
        const val VERSION = 1
        // Enough stacks for 4096 double chests. Leave room on disk for deflate overhead.
        const val MAX_SOURCES = 4096
        const val MAX_ITEMS = 262144
        const val MAX_METADATA_FIELDS = 1048576
        const val MAX_BYTES = 64L * 1024 * 1024
        const val MAX_GZIP_BYTES = MAX_BYTES + 1024 * 1024
        const val MAX_JOURNAL_ENTRIES = 1024
        const val MAX_JOURNAL_BYTES = MAX_BYTES
        const val MAX_SLOTS = 256
        const val MAX_METADATA = 256
        const val MAX_CHARS = 32768
    }
}
