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

// Includes the file header; UTF-16 code units match writeChar without allocating encoded strings.
internal fun inventorySnapshotBytes(sources: List<InventorySource>): Long {
    var bytes = 13L // Magic, version, consent, source count.
    fun text(value: String) { bytes += 4L + 2L * value.length }
    for (source in sources) {
        inventoryCheckInterrupted()
        bytes += 27L // Three present coordinates, timestamp, item count (null coordinates cost less).
        text(source.key)
        text(source.name)
        text(source.dimension)
        for (item in source.items) {
            inventoryCheckInterrupted()
            bytes += 24L // Slot, count, damage fields, two metadata counts.
            text(item.id)
            text(item.name)
            text(item.variant)
            for (value in item.enchantments) text(value)
            for (value in item.components) text(value)
        }
    }
    return bytes
}

internal class InventoryIndexStore(private val path: Path) {
    var enabled: Boolean = false
        private set
    private var snapshots: List<InventorySource> = emptyList()
    val sources: List<InventorySource> get() = snapshots
    private val target = path.toAbsolutePath()
    private val gzip = target.resolveSibling("${target.fileName}.gz")
    private val journal = target.resolveSibling("${target.fileName}.journal")
    private var sequence = 0L
    private var writeFailed = false

    init {
        checkPaths()
        if (!Files.exists(target, NOFOLLOW_LINKS) && Files.exists(gzip, NOFOLLOW_LINKS)) {
            // Validate the entire stream, including the gzip trailer, before publishing raw data.
            read(gzip, compressed = true)
            atomicWrite(target, "recovery", beforePublish = { read(it) }) { output ->
                Files.newInputStream(gzip, NOFOLLOW_LINKS).use { raw ->
                    GZIPInputStream(BufferedInputStream(raw)).use { input -> input.copyTo(output) }
                }
            }
        }
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            val loaded = read(target)
            enabled = loaded.first
            snapshots = loaded.second
        }
        replay()
    }

    @Synchronized fun setEnabled(enabled: Boolean) = commit(enabled, if (enabled) snapshots else emptyList())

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
        require(sequence < Long.MAX_VALUE) { "Inventory journal sequence exhausted" }
        ensureParent()
        if (!Files.exists(journal, NOFOLLOW_LINKS)) Files.createDirectory(journal)
        syncDirectory(target.parent)
        val entry = journal.resolve("${(sequence + 1).toString().padStart(20, '0')}.entry")
        var next: InventorySource? = null
        atomicWrite(entry, "upsert", beforePublish = { next = read(it).second.single() }) { output ->
            encode(output, true, listOf(source), ::inventoryCheckInterrupted)
        }
        sequence++
        val updated = ArrayList(snapshots)
        val index = updated.indexOfFirst { it.key == source.key }
        if (index < 0) updated.add(next!!) else updated[index] = next!!
        snapshots = immutable(updated)
    }

    private fun commit(nextEnabled: Boolean, nextSources: List<InventorySource>, cancelled: () -> Boolean = { false }) {
        fun checkCancelled() {
            inventoryCheckInterrupted()
            if (cancelled()) throw CancellationException("Inventory snapshot cancelled")
        }
        checkCancelled()
        check(!writeFailed) { "Reopen inventory store after failed publication" }
        checkPaths()
        ensureParent()
        // Old journal records must not replay over a new clear/replace. Checkpoint first so
        // interruption anywhere in journal removal still leaves the old committed state.
        if (journalEntries().isNotEmpty()) {
            atomicWrite(target, "checkpoint") { encode(it, enabled, snapshots, ::inventoryCheckInterrupted) }
            removeJournal()
        }
        var next: Pair<Boolean, List<InventorySource>>? = null
        atomicWrite(target, "replace", ::checkCancelled, beforePublish = { temporary ->
            next = read(temporary, checkCancelled = ::checkCancelled)
            // A stale archive must never resurrect history after clear/disable.
            Files.deleteIfExists(gzip)
            syncDirectory(target.parent)
        }) { encode(it, nextEnabled, nextSources, ::checkCancelled) }
        val loaded = checkNotNull(next)
        enabled = loaded.first
        snapshots = loaded.second
    }

    private fun replay() {
        val entries = journalEntries()
        if (entries.isEmpty()) return
        require(Files.exists(target, NOFOLLOW_LINKS) && enabled) { "Inventory journal requires an enabled snapshot" }
        val merged = snapshots.associateByTo(linkedMapOf()) { it.key }
        for (entry in entries) {
            inventoryCheckInterrupted()
            val loaded = read(entry)
            require(loaded.first && loaded.second.size == 1) { "Invalid inventory journal entry: $entry" }
            val source = loaded.second.single()
            merged[source.key] = source
            sequence = entry.fileName.toString().removeSuffix(".entry").toLong()
        }
        snapshots = immutable(merged.values.toList())
    }

    private fun journalEntries(): List<Path> {
        checkPaths()
        if (!Files.exists(journal, NOFOLLOW_LINKS)) return emptyList()
        return Files.list(journal).use { paths ->
            paths.filter { entry ->
                checkPath(entry)
                val name = entry.fileName.toString()
                if (name.endsWith(".entry")) {
                    require(name.length == 26 && name.take(20).all { it in '0'..'9' } &&
                        name.take(20).toLongOrNull()?.let { it > 0 } == true) { "Invalid inventory journal name: $entry" }
                    true
                } else {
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
        require(enabled || sources.isEmpty()) { "Disabled inventory history must be empty" }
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

    private fun read(file: Path, compressed: Boolean = false, checkCancelled: () -> Unit = ::inventoryCheckInterrupted): Pair<Boolean, List<InventorySource>> {
        checkPath(file)
        return Files.newInputStream(file, NOFOLLOW_LINKS).use { raw ->
            val buffered = BufferedInputStream(raw)
            DataInputStream(if (compressed) GZIPInputStream(buffered) else buffered).use { input ->
                decode(input, checkCancelled)
            }
        }
    }

    private fun decode(input: DataInputStream, checkCancelled: () -> Unit): Pair<Boolean, List<InventorySource>> {
        checkCancelled()
        require(input.readInt() == MAGIC) { "Invalid inventory store header" }
        require(input.readInt() == VERSION) { "Unsupported inventory store version" }
        val enabled = input.flag()
        val count = input.readInt()
        require(count >= 0 && (enabled || count == 0)) { "Invalid inventory source count" }
        val keys = mutableSetOf<String>()
        // Never allocate from the untrusted count. Each successful decode adds one source;
        // EOF rejects huge fabricated counts without a huge up-front allocation.
        val sources = mutableListOf<InventorySource>()
        repeat(count) {
            checkCancelled()
            val key = input.text(checkCancelled)
            val name = input.text(checkCancelled)
            val dimension = input.text(checkCancelled)
            fun coordinate(): Int? = if (input.flag()) input.readInt() else null
            val x = coordinate()
            val y = coordinate()
            val z = coordinate()
            val observedAt = input.readLong()
            val items = List(input.count(MAX_SLOTS)) {
                checkCancelled()
                IndexedInventoryItem(input.readInt(), input.text(checkCancelled), input.text(checkCancelled), input.readInt(),
                    input.readInt(), input.readInt(), input.texts(checkCancelled), input.texts(checkCancelled), input.text(checkCancelled))
            }
            val source = InventorySource(key, name, dimension, x, y, z, observedAt, immutable(items))
            validate(source, checkCancelled)
            require(keys.add(key)) { "Duplicate inventory source key: $key" }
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
        require(source.items.size <= MAX_SLOTS) { "Inventory source supports at most $MAX_SLOTS slots" }
        val slots = mutableSetOf<Int>()
        for (item in source.items) {
            checkCancelled()
            require(item.slot >= 0 && slots.add(item.slot)) { "Inventory slots must be nonnegative and unique per source" }
            require(item.id.isNotBlank() && item.name.isNotBlank()) { "Inventory item ID and name must not be blank" }
            require(item.count in 1..99) { "Inventory stack count must be within 1..99" }
            require(item.maxDamage >= 0 && item.damage in 0..item.maxDamage) { "Item damage must be within 0..maxDamage" }
            require(item.enchantments.size <= MAX_METADATA && item.components.size <= MAX_METADATA) { "Item metadata supports at most $MAX_METADATA fields per list" }
        }
    }

    private fun DataOutputStream.text(text: String, checkCancelled: () -> Unit) {
        checkCancelled()
        require(text.length <= MAX_CHARS) { "Inventory field exceeds $MAX_CHARS characters" }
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

    private fun DataInputStream.text(checkCancelled: () -> Unit): String {
        checkCancelled()
        val length = count(MAX_CHARS)
        return String(CharArray(length) { index ->
            if (index % 1024 == 0) checkCancelled()
            readChar()
        })
    }

    private fun DataInputStream.texts(checkCancelled: () -> Unit): List<String> {
        checkCancelled()
        return immutable(List(count(MAX_METADATA)) { text(checkCancelled) })
    }
    private fun DataInputStream.count(limit: Int): Int = readInt().also {
        require(it in 0..limit) { "Invalid inventory count; expected 0..$limit" }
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
                store.encode(it, store.enabled, store.snapshots, ::inventoryCheckInterrupted)
            }
            store.atomicWrite(store.gzip, "compression", beforePublish = { temporary ->
                store.read(temporary, compressed = true)
            }) { output ->
                // Close the deflater without closing the channel before atomicWrite forces it.
                GZIPOutputStream(object : FilterOutputStream(output) {
                    override fun close() = flush()
                }).use { compressed ->
                    val data = DataOutputStream(compressed)
                    store.encode(data, store.enabled, store.snapshots, ::inventoryCheckInterrupted)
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
        const val MAX_SLOTS = 256
        const val MAX_METADATA = 256
        const val MAX_CHARS = 32768
    }
}
