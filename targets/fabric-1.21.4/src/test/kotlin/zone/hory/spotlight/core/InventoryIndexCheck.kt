package zone.hory.spotlight.core

import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.WRITE
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.GZIPOutputStream
import kotlin.system.measureNanoTime

object InventoryIndexCheck {
    @JvmStatic fun main(args: Array<String>) {
        val directory = Files.createTempDirectory("inventory-index-check-").toRealPath()
        try {
            if (args.singleOrNull() == "--benchmark") return benchmark(directory.resolve("benchmark.bin"))
            searchChecks()
            missingChecks()
            storeChecks(directory)
            cancellationChecks(directory)
            budgetChecks(directory)
            aggregateChecks(directory)
            byteLimitChecks(directory)
            checkpointChecks(directory)
            symlinkChecks(directory)
            journalChecks(directory)
            compressionChecks(directory)
            failureChecks(directory)
        } finally {
            Files.walk(directory).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        println("InventoryIndexCheck passed")
    }

    private fun item(slot: Int = 0, count: Int = 1, variant: String = "") = IndexedInventoryItem(
        slot, "minecraft:diamond_sword", "Diamond Sword 鑽石 劍", count, 100, 90,
        listOf("minecraft:sharpness V"), listOf("minecraft:custom_name=寶劍"), variant,
    )

    private fun source(key: String, items: List<IndexedInventoryItem>, live: Boolean = true) =
        InventorySource(key, "Chest $key", "minecraft:overworld", 1, -64, 3, 1234L, items, live)

    private fun searchChecks() {
        val live = source("live", listOf(item(count = 2), item(1, 3)))
        val stale = source("stale", listOf(item(2)), false)
        val different = source("different", listOf(item(3, variant = "named")))
        val absent = source("absent", listOf(IndexedInventoryItem(0, "minecraft:stone", "Stone", 99)))
        val sources = listOf(live, stale, different, absent)
        fun search(query: String) = InventorySearch.search(query, sources)
        check(search("").size == 5)
        check(search("durability").isEmpty())
        check(search("qty").isEmpty())
        check(search("dimaond sword").size == 4)
        check(search("鑽石\u3000劍").size == 4)
        check(search("minecraft:diamond_sword").size == 4)
        check(search("sword qty:>=3 ench:SHARP component:寶劍").single().item.slot == 1)
        check(search("qty:>=99").single().source == absent)
        check(search("qty:>99").isEmpty())
        check(search("qty:<=1").size == 2)
        check(search("qty:=2").single().item.count == 2)
        check(search("qty:2").single().item.count == 2)
        check(search("qty:>=9223372036854775807").isEmpty())
        check(search("durability:<11").size == 4)
        check(search("durability:<10").isEmpty())
        check(search("durability:>=0").none { it.source == absent })
        check(search("is:low_durability").size == 4)
        check(search("is:duplicate").map { it.item.slot } == listOf(0, 1))
        check(search("is:duplicate qty:>=3").single().item.slot == 1)
        check(InventorySearch.search("is:duplicate", listOf(live.copy(items = listOf(item(count = 99))), stale)).isEmpty())
        check(InventorySearch.search("is:duplicate", listOf(live.copy(items = listOf(item())), live.copy(items = listOf(item())))).isEmpty())
        check(InventorySearch.search("is:duplicate", listOf(live.copy(items = listOf(item())), source("second", listOf(item())))).size == 2)
        check(InventorySearch.search("is:duplicate", listOf(live.copy(items = listOf(item())), different)).isEmpty())
        check(InventorySearch.search("is:duplicate", listOf(live.copy(items = listOf(item(count = 0), item(1))))).isEmpty())
        val edges = source("edges", listOf(
            item().copy(maxDamage = 101, damage = 91),
            item(1).copy(maxDamage = 101, damage = 90),
            item(2).copy(maxDamage = Int.MAX_VALUE, damage = Int.MAX_VALUE),
            item(3).copy(maxDamage = 0, damage = 0),
        ))
        check(InventorySearch.search("is:low_durability", listOf(edges)).map { it.item.slot } == listOf(0, 2))
        check(InventorySearch.search("durability:<1", listOf(edges)).single().item.slot == 2)
        for (query in listOf("qty:", "qty:>=", "qty:1.5", "qty:-1", "qty:=>2", "qty:999999999999999999999", "durability:no", "durability:<=-2")) {
            val failure = fails<IllegalArgumentException> { search(query) }
            check(failure.message.orEmpty().contains("use"))
        }
        fails<IllegalArgumentException> { search("ench:") }
        fails<IllegalArgumentException> { search("component:") }
        fails<IllegalArgumentException> { search("is:unknown") }
        fails<CancellationException> { InventorySearch.search("", emptyList()) { true } }
        var calls = 0
        fails<CancellationException> { InventorySearch.search("is:duplicate sword", sources) { ++calls >= 8 } }
        calls = 0
        fails<CancellationException> { InventorySearch.search("diamond", sources) { ++calls >= 15 } }
        val locale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            check(search("DIAMOND ENCH:SHARPNESS").size == 4)
        } finally {
            Locale.setDefault(locale)
        }
    }

    private fun missingChecks() {
        check(InventorySearch.missing(emptyList(), emptyList()).isEmpty())
        val required = listOf(item(count = 99), item(1, 99), item(2, 2, "named"))
        val available = listOf(item(count = 50), item(1, 49), item(2, 1, "named"))
        val missing = InventorySearch.missing(required, available)
        check(missing.map { it.variant to it.count } == listOf("" to 99, "named" to 1))
        val split = InventorySearch.missing(required, emptyList())
        check(split.map { it.count } == listOf(99, 99, 2))
        check(InventorySearch.missing(required, required).isEmpty())
        check(InventorySearch.missing(listOf(item(count = 1)), listOf(item(count = 99, variant = "named"))).single().count == 1)
        check(InventorySearch.missing(listOf(item(count = 0)), emptyList()).isEmpty())
        fails<IllegalArgumentException> { InventorySearch.missing(listOf(item(count = -1)), emptyList()) }
        fails<IllegalArgumentException> { InventorySearch.missing(emptyList(), listOf(item(count = -1))) }
        val large = List(3) { item(it, Int.MAX_VALUE) }
        check(InventorySearch.missing(large, large).isEmpty())
        check(InventorySearch.missing(listOf(item(count = 99)), large).isEmpty())
        fails<IllegalArgumentException> { InventorySearch.missing(large, emptyList()) }
        fails<IllegalArgumentException> { InventorySearch.missing(List(32769) { item() }, emptyList()) }
        val many = List(32768) { item(it, 99) }
        check(InventorySearch.missing(many, emptyList()).sumOf { it.count.toLong() } == 32768L * 99)
        interrupted { InventorySearch.missing(required, available) }
    }

    private fun storeChecks(directory: Path) {
        val path = directory.resolve("scope/dimension.bin")
        var store = InventoryIndexStore(path)
        check(!store.enabled && store.sources.isEmpty() && !Files.exists(path))
        fails<IllegalStateException> { store.replace(listOf(source("one", listOf(item())))) }
        fails<IllegalStateException> { store.upsert(source("one", listOf(item()))) }
        check(!Files.exists(path))
        store.setEnabled(true)
        check(InventoryIndexStore(path).enabled)
        val enchantments = mutableListOf("sharpness")
        val components = mutableListOf("custom_name")
        val items = mutableListOf(item(variant = "exact\u0000variant").copy(enchantments = enchantments, components = components))
        val input = mutableListOf(source("one", items), source("two", listOf(item(4))).copy(x = null, y = null, z = null))
        val expected = input.map { it.copy(live = false) }
        store.replace(input)
        check(store.sources == expected)
        val snapshot = store.sources
        val baseline = Files.readAllBytes(path)
        input.clear()
        items.clear()
        enchantments.clear()
        components.clear()
        check(store.sources[0].items[0].enchantments == listOf("sharpness"))
        check(store.sources[0].items[0].components == listOf("custom_name"))
        fails<UnsupportedOperationException> { (snapshot as MutableList<*>).clear() }
        fails<UnsupportedOperationException> { (snapshot[0].items as MutableList<*>).clear() }
        fails<UnsupportedOperationException> { (snapshot[0].items[0].enchantments as MutableList<*>).clear() }
        fails<UnsupportedOperationException> { (snapshot[0].items[0].components as MutableList<*>).clear() }
        val reloaded = InventoryIndexStore(path)
        check(reloaded.enabled && reloaded.sources == snapshot && reloaded.sources.none { it.live })
        check(InventorySearch.search("is:duplicate", reloaded.sources).isEmpty())

        fun rejected(sources: List<InventorySource>) {
            fails<IllegalArgumentException> { store.replace(sources) }
            check(Files.readAllBytes(path).contentEquals(baseline))
            check(store.enabled && store.sources === snapshot)
        }
        val one = source("one", listOf(item()))
        rejected(listOf(one.copy(items = List(257) { item(it) })))
        rejected(listOf(one, one))
        rejected(listOf(one.copy(items = listOf(item(), item()))))
        rejected(listOf(one.copy(key = "")))
        rejected(listOf(one.copy(observedAt = -1)))
        for (invalid in listOf(item(count = 0), item(count = 100), item(slot = -1), item().copy(id = ""),
            item().copy(maxDamage = -1), item().copy(damage = 101), item().copy(damage = -1),
            item().copy(maxDamage = 0, damage = 1), item().copy(name = "x".repeat(32769)),
            item().copy(enchantments = List(257) { "x" }), item().copy(components = List(257) { "x" }))) {
            rejected(listOf(one.copy(items = listOf(invalid))))
        }
        interrupted { store.replace(listOf(one)) }
        interrupted { store.setEnabled(false) }
        interrupted { store.clear() }
        check(store.sources === snapshot && Files.readAllBytes(path).contentEquals(baseline))

        val orphan = path.resolveSibling(".spotlight-inventory-interrupted.tmp")
        Files.write(orphan, byteArrayOf(1, 2, 3))
        check(InventoryIndexStore(path).sources == snapshot)
        val unrelated = path.resolveSibling("unrelated.tmp")
        Files.write(unrelated, byteArrayOf(4))
        store.clear()
        check(store.enabled && store.sources.isEmpty())
        check(snapshot.size == 2 && snapshot[0].items.size == 1)
        check(InventoryIndexStore(path).let { it.enabled && it.sources.isEmpty() })
        check(Files.readAllBytes(orphan).contentEquals(byteArrayOf(1, 2, 3)))
        check(Files.readAllBytes(unrelated).contentEquals(byteArrayOf(4)))
        Files.list(path.parent).use { paths ->
            check(paths.noneMatch { it.fileName.toString().startsWith(".spotlight-inventory-") && it != orphan })
        }
        store.replace(listOf(one))
        val retained = store.sources
        store.setEnabled(false)
        check(!store.enabled && store.sources == retained)
        val disabled = InventoryIndexStore(path)
        check(!disabled.enabled && disabled.sources == retained)
        val disabledBytes = Files.readAllBytes(path)
        fails<IllegalStateException> { disabled.upsert(one.copy(key = "rejected")) }
        fails<IllegalStateException> { disabled.replace(emptyList()) }
        check(!disabled.enabled && disabled.sources == retained)
        check(Files.readAllBytes(path).contentEquals(disabledBytes))
        InventoryIndexStore.compress(path)
        val restored = InventoryIndexStore(path)
        check(!restored.enabled && restored.sources == retained)
        restored.setEnabled(true)
        check(restored.enabled && restored.sources == retained)
        check(InventoryIndexStore(path).let { it.enabled && it.sources == retained })
        restored.setEnabled(false)
        restored.clear()
        check(!restored.enabled && restored.sources.isEmpty())
        check(InventoryIndexStore(path).let { !it.enabled && it.sources.isEmpty() })
        check(Files.readAllBytes(path).contentEquals(ByteBuffer.allocate(13)
            .putInt(0x53504956).putInt(1).put(0.toByte()).putInt(0).array()))
        restored.setEnabled(true)
        restored.upsert(one)
        check(InventoryIndexStore(path).let { it.enabled && it.sources == retained })
        store = restored

        val maxSources = List(128) { index -> source("$index", List(256) { item(it, 99) }) }
        store.replace(maxSources)
        check(inventorySnapshotBytes(maxSources) >= Files.size(path))
        check(InventoryIndexStore(path).sources.sumOf { it.items.size } == 32768)
        store.replace(listOf(one.copy(items = listOf(item().copy(variant = "寶".repeat(32768))))))
        check(InventoryIndexStore(path).sources.single().items.single().variant.length == 32768)
        store.clear()

        fun corrupt(bytes: ByteArray) {
            Files.write(path, bytes)
            check(runCatching { InventoryIndexStore(path) }.isFailure)
            check(Files.readAllBytes(path).contentEquals(bytes))
        }
        corrupt(byteArrayOf())
        corrupt(baseline.copyOf(baseline.size - 1))
        corrupt(baseline + byteArrayOf(0))
        corrupt(baseline.copyOf().also { ByteBuffer.wrap(it).putInt(0, 0) })
        corrupt(baseline.copyOf().also { ByteBuffer.wrap(it).putInt(4, 2) })
        corrupt(baseline.copyOf().also { it[8] = 2 })
        val disabledBaseline = baseline.copyOf().also { it[8] = 0 }
        Files.write(path, disabledBaseline)
        check(InventoryIndexStore(path).let { !it.enabled && it.sources == snapshot })
        check(Files.readAllBytes(path).contentEquals(disabledBaseline))
        corrupt(baseline.copyOf().also { ByteBuffer.wrap(it).putInt(9, -1) })
        corrupt(baseline.copyOf().also { ByteBuffer.wrap(it).putInt(9, Int.MAX_VALUE) })
        corrupt(baseline.copyOf().also { ByteBuffer.wrap(it).putInt(13, Int.MAX_VALUE) })
        corrupt(ByteArray(8 * 1024 * 1024 + 1))
        Files.write(path, baseline)
        check(InventoryIndexStore(path).sources == snapshot)
    }

    private fun cancellationChecks(directory: Path) {
        val path = directory.resolve("cancellation/history.bin")
        val store = InventoryIndexStore(path)
        store.setEnabled(true)
        val original = listOf(source("original", listOf(item())))
        val replacement = listOf(source("replacement", listOf(item().copy(
            name = "寶劍".repeat(2048), enchantments = listOf("sharpness", "unbreaking"),
            components = listOf("custom_name", "lore"), variant = "new",
        ))))
        var checks = 0
        store.replace(replacement) { checks++; false }
        val encoded = Files.readAllBytes(path)
        check(checks > 10)
        store.replace(original)
        val baseline = Files.readAllBytes(path)
        val snapshot = store.sources
        var sawCompleteTemporary = false
        for (cancelAt in 1..checks) {
            var calls = 0
            fails<CancellationException> {
                store.replace(replacement) {
                    calls++
                    check(store.enabled && store.sources === snapshot)
                    if (cancelAt == checks && calls == checks) {
                        // The final callback runs immediately before atomic publication.
                        Files.list(path.parent).use { paths ->
                            val temporary = paths.filter { it.fileName.toString().startsWith(".spotlight-inventory-") }.toList()
                            check(temporary.size == 1)
                            check(Files.readAllBytes(temporary.single()).contentEquals(encoded))
                            sawCompleteTemporary = true
                        }
                    }
                    calls == cancelAt
                }
            }
            check(calls == cancelAt)
            check(store.enabled && store.sources === snapshot)
            check(Files.readAllBytes(path).contentEquals(baseline))
            check(InventoryIndexStore(path).sources == snapshot)
            Files.list(path.parent).use { paths ->
                check(paths.noneMatch { it.fileName.toString().startsWith(".spotlight-inventory-") })
            }
        }
        check(sawCompleteTemporary)
        store.replace(replacement) { false }
        check(Files.readAllBytes(path).contentEquals(encoded))
        store.clear()
        check(store.enabled && store.sources.isEmpty())
        store.setEnabled(false)
        check(!store.enabled)
    }

    private fun budgetChecks(directory: Path) {
        val path = directory.resolve("budget.bin")
        val store = InventoryIndexStore(path)
        store.setEnabled(true)
        check(inventorySnapshotBytes(emptyList()) == 13L)
        check(inventorySnapshotBytes(emptyList()) >= Files.size(path))
        val minimal = source("minimal", emptyList()).copy(x = null, y = null, z = null)
        val unicode = source("unicode", listOf(item().copy(
            id = "test:\u0000寶", name = "寶劍\uD83D\uDDE1", enchantments = listOf("", "附魔\u0000"),
            components = listOf("component:" + "\uD83D\uDDE1".repeat(1024)), variant = "寶".repeat(32768),
        )))
        val emptyMetadata = source("empty-metadata", listOf(item().copy(enchantments = emptyList(), components = emptyList())))
        for (sources in listOf(listOf(minimal), listOf(unicode), listOf(emptyMetadata), listOf(minimal, unicode, emptyMetadata))) {
            val estimate = inventorySnapshotBytes(sources)
            store.replace(sources)
            check(estimate >= Files.size(path))
            check(estimate == inventorySnapshotBytes(store.sources))
        }
        val withCoordinates = emptyMetadata
        val withoutCoordinates = withCoordinates.copy(x = null, y = null, z = null)
        check(inventorySnapshotBytes(listOf(withCoordinates)) == inventorySnapshotBytes(listOf(withoutCoordinates)))
        val largeItem = item().copy(components = List(256) { "x".repeat(32768) })
        val oversized = listOf(source("oversized", List(256) { largeItem.copy(slot = it) }))
        check(inventorySnapshotBytes(oversized) > Int.MAX_VALUE.toLong())
        check(inventorySnapshotBytes(oversized) > 8L * 1024 * 1024)
    }

    private fun limit(reason: String, block: () -> Unit) {
        val message = fails<IllegalArgumentException>(block).message.orEmpty()
        check(reason in message && "Back up" in message) { message }
    }

    private fun aggregateChecks(directory: Path) {
        val path = directory.resolve("aggregate.bin")
        val store = InventoryIndexStore(path)
        store.setEnabled(true)
        val full = List(InventoryIndexStore.MAX_SOURCES) { source("key$it", emptyList(), false) }
        store.replace(full)
        val refreshed = full.first().copy(observedAt = 5678L)
        store.upsert(refreshed)
        val snapshot = store.sources
        val raw = Files.readAllBytes(path)
        val extra = source("more", listOf(item()), false)
        limit("sources") { store.upsert(extra) }
        limit("sources") { store.replace(full + extra) }
        limit("characters") { store.replace(listOf(extra.copy(name = "a".repeat(InventoryIndexStore.MAX_CHARS + 1)))) }
        check(store.sources === snapshot && snapshot.first() == refreshed)
        check(Files.readAllBytes(path).contentEquals(raw) && InventoryIndexStore(path).sources == snapshot)

        // A valid one-source journal record with a new key cannot bypass the merged cap.
        val entry = path.resolveSibling("aggregate.bin.journal/00000000000000000001.entry")
        val saved = Files.readAllBytes(entry)
        Files.write(entry, saved.copyOf().also { ByteBuffer.wrap(it).putChar(17, 'X') })
        limit("sources") { InventoryIndexStore(path) }
        check(Files.readAllBytes(path).contentEquals(raw))
        Files.write(entry, saved)
        store.clear()
        val slots = List(InventoryIndexStore.MAX_SLOTS) { IndexedInventoryItem(it, "a", "b", 1) }
        val dense = List(InventoryIndexStore.MAX_ITEMS / slots.size) { source("dense$it", slots, false) }
        limit("items") { store.replace(dense + extra) }
        store.replace(dense)
        limit("items") { store.upsert(extra) }
        check(store.sources.sumOf { it.items.size } == InventoryIndexStore.MAX_ITEMS)
        // Append a source ending at the slots count: reject the aggregate before reading any slot.
        FileChannel.open(path, WRITE).use { it.write(ByteBuffer.allocate(4).putInt(0, dense.size + 1), 9) }
        DataOutputStream(Files.newOutputStream(path, APPEND)).use { out ->
            repeat(3) { out.writeInt(1); out.writeChar('z'.code) }
            repeat(3) { out.writeBoolean(false) }
            out.writeLong(0)
            out.writeInt(1)
        }
        limit("items") { InventoryIndexStore(path) }
        val fields = List(InventoryIndexStore.MAX_METADATA) { "" }
        val decorated = slots.map { it.copy(enchantments = fields, components = fields) }
        val rich = List(InventoryIndexStore.MAX_METADATA_FIELDS / (slots.size * fields.size * 2)) { source("rich$it", decorated) }
        val richStore = InventoryIndexStore(directory.resolve("rich.bin"))
        richStore.setEnabled(true)
        limit("metadata") { richStore.replace(rich + extra) }
        richStore.replace(rich)
        limit("metadata") { richStore.upsert(extra) }
        richStore.upsert(rich.first().copy(observedAt = 4321L))
        check(richStore.sources.first().observedAt == 4321L)
    }

    private fun byteLimitChecks(directory: Path) {
        val path = directory.resolve("bytes.bin")
        val journal = directory.resolve("bytes.bin.journal")
        val gzip = directory.resolve("bytes.bin.gz")
        val max = InventoryIndexStore.MAX_BYTES
        val store = InventoryIndexStore(path)
        store.setEnabled(true)
        val text = "x".repeat(InventoryIndexStore.MAX_CHARS)
        val fields = List(InventoryIndexStore.MAX_METADATA) { text }
        val items = List(4) { IndexedInventoryItem(it, "a", "b", 1, components = fields) }
        val big = source("big", items, false)
        val excess = inventorySnapshotBytes(listOf(big)) - max
        val last = text.drop((excess / 2).toInt())
        val exact = big.copy(items = items.dropLast(1) + items.last().copy(components = fields.dropLast(1) + last))
        check(inventorySnapshotBytes(listOf(exact)) == max)
        limit("64 MiB") { store.replace(listOf(big)) }
        limit("64 MiB") { store.upsert(big) }
        check(!Files.exists(journal) && store.sources.isEmpty())
        store.upsert(exact)
        val entry = journal.resolve("00000000000000000001.entry")
        check(Files.size(entry) == max)
        limit("64 MiB") { store.upsert(source("extra", emptyList())) }
        check(store.sources.single() == exact && Files.size(path) == 13L)
        val second = journal.resolve("00000000000000000002.entry")
        Files.write(second, byteArrayOf(0))
        limit("journal") { InventoryIndexStore(path) }
        Files.delete(second)
        val small = big.copy(items = emptyList())
        store.upsert(small) // Old journal exactly full; checkpoint before publishing this entry.
        check(Files.size(path) == max && Files.size(entry) < max && !Files.exists(second))
        check(InventoryIndexStore(path).sources == listOf(small))
        Files.delete(entry)
        // Grow only the last declared UTF-16 field. Decoding must stop before consuming it.
        FileChannel.open(path, WRITE).use {
            it.write(ByteBuffer.allocate(4).putInt(0, last.length + 1), max - 8 - 2L * last.length)
        }
        GZIPOutputStream(Files.newOutputStream(gzip)).use {
            Files.copy(path, it)
            it.write(byteArrayOf(0, 0))
        }
        val compressed = Files.size(gzip)
        check(compressed < max / 100)
        Files.write(path, byteArrayOf(0), APPEND)
        limit("64 MiB") { InventoryIndexStore(path) }
        check(Files.size(path) == max + 1)
        Files.delete(path)
        limit("64 MiB") { InventoryIndexStore(path) }
        check(!Files.exists(path) && Files.size(gzip) == compressed)
        FileChannel.open(gzip, WRITE).use { it.write(ByteBuffer.wrap(byteArrayOf(0)), InventoryIndexStore.MAX_GZIP_BYTES) }
        limit("compressed") { InventoryIndexStore(path) }
        check(!Files.exists(path))
    }

    private fun checkpointChecks(directory: Path) {
        val path = directory.resolve("checkpoint.bin")
        val journal = directory.resolve("checkpoint.bin.journal")
        val initial = source("original", emptyList(), false)
        val update = initial.copy(observedAt = 9876L)
        val store = InventoryIndexStore(path)
        store.setEnabled(true)
        store.upsert(initial)
        fun entry(n: Int) = journal.resolve("${n.toString().padStart(20, '0')}.entry")
        val max = InventoryIndexStore.MAX_JOURNAL_ENTRIES
        for (i in 2..max + 1) Files.createLink(entry(i), entry(1))
        limit("journal entries") { InventoryIndexStore(path) }
        check(Files.size(path) == 13L && Files.exists(entry(max + 1)))
        Files.delete(entry(max + 1))
        val full = InventoryIndexStore(path)
        inject("checkpoint.afterReplace") { full.upsert(update) }
        check(Files.exists(entry(max)) && InventoryIndexStore(path).sources == listOf(initial))
        inject("journal.afterDeleteEntry") { InventoryIndexStore(path).upsert(update) }
        check(!Files.exists(entry(1)) && Files.exists(entry(max)))
        val resumed = InventoryIndexStore(path)
        check(resumed.sources == listOf(initial))
        resumed.upsert(update)
        check(InventoryIndexStore(path).sources == listOf(update))
        resumed.upsert(initial)
        check(Files.list(journal).use { it.count() } == 1L)
        check(InventoryIndexStore(path).sources == listOf(initial))
    }

    private fun symlinkChecks(directory: Path) {
        val real = directory.resolve("real.bin")
        val store = InventoryIndexStore(real)
        store.setEnabled(true)
        store.replace(listOf(source("real", listOf(item()))))
        val baseline = Files.readAllBytes(real)
        val link = directory.resolve("link.bin")
        Files.createSymbolicLink(link, real)
        fails<IllegalArgumentException> { InventoryIndexStore(link) }
        val dangling = directory.resolve("dangling.bin")
        Files.createSymbolicLink(dangling, directory.resolve("missing.bin"))
        fails<IllegalArgumentException> { InventoryIndexStore(dangling) }
        val parentLink = directory.resolve("parent-link")
        Files.createSymbolicLink(parentLink, real.parent)
        fails<IllegalArgumentException> { InventoryIndexStore(parentLink.resolve("real.bin")) }
        val replaced = directory.resolve("replaced.bin")
        val replacedStore = InventoryIndexStore(replaced)
        replacedStore.setEnabled(true)
        Files.delete(replaced)
        Files.createSymbolicLink(replaced, real)
        fails<IllegalArgumentException> { replacedStore.replace(listOf(source("bad", listOf(item())))) }
        fails<IllegalArgumentException> { replacedStore.clear() }
        fails<IllegalArgumentException> { replacedStore.setEnabled(false) }
        check(replacedStore.enabled && replacedStore.sources.isEmpty())
        check(Files.readAllBytes(real).contentEquals(baseline))
        val parent = Files.createDirectory(directory.resolve("swapped-parent"))
        val nested = InventoryIndexStore(parent.resolve("nested.bin"))
        Files.delete(parent)
        Files.createSymbolicLink(parent, real.parent)
        fails<IllegalArgumentException> { nested.setEnabled(true) }

    }

    private fun journalChecks(directory: Path) {
        val path = directory.resolve("journal/world.bin")
        val store = InventoryIndexStore(path)
        fails<IllegalStateException> { store.upsert(source("disabled", emptyList())) }
        store.setEnabled(true)
        val original = source("original", listOf(item())).copy(live = false)
        store.replace(listOf(original))
        val raw = Files.readAllBytes(path)
        val items = mutableListOf(item(1))
        store.upsert(source("new", items))
        items.clear()
        check(Files.readAllBytes(path).contentEquals(raw)) // No full-snapshot rewrite.
        check(store.sources.last().items.size == 1)
        store.upsert(original.copy(items = listOf(item(count = 3))))
        store.upsert(original.copy(items = listOf(item(count = 4))))
        check(InventoryIndexStore(path).sources == store.sources)
        val journal = path.resolveSibling("world.bin.journal")
        val entries = Files.list(journal).use { it.sorted().toList() }
        val last = Files.readAllBytes(entries.last())
        // Every torn prefix of an unpublished entry must leave the committed snapshot/replay intact.
        val torn = journal.resolve(".spotlight-inventory-torn.tmp")
        for (length in 0 until last.size) {
            Files.write(torn, last.copyOf(length))
            check(InventoryIndexStore(path).sources == store.sources)
        }
        // Corruption of a published entry is not silently discarded; preserve originals.
        val committed = entries.last()
        Files.write(committed, last.copyOf(last.size - 1))
        check(runCatching { InventoryIndexStore(path) }.isFailure)
        check(Files.size(committed) == last.size - 1L)
        check(Files.readAllBytes(path).contentEquals(raw))
        Files.write(committed, last)
        fails<IllegalArgumentException> { store.upsert(original.copy(items = listOf(item(count = 0)))) }
        interrupted { store.upsert(original) }
        store.clear()
        check(InventoryIndexStore(path).sources.isEmpty())
        store.upsert(original)
        store.setEnabled(false)
        check(InventoryIndexStore(path).let { !it.enabled && it.sources == listOf(original) })

        val many = List(513) { source("source-$it", emptyList()) }
        store.setEnabled(true)
        store.replace(many)
        check(InventoryIndexStore(path).sources.size == many.size)
        // Checked-in v1 layout remains byte-compatible: 13-byte empty enabled snapshot.
        store.clear()
        check(Files.readAllBytes(path).contentEquals(ByteBuffer.allocate(13)
            .putInt(0x53504956).putInt(1).put(1.toByte()).putInt(0).array()))
    }

    private fun compressionChecks(directory: Path) {
        val path = directory.resolve("compression/world.bin")
        val gzip = path.resolveSibling("world.bin.gz")
        val store = InventoryIndexStore(path)
        store.setEnabled(true)
        val large = source("large", listOf(item().copy(components = List(140) { "寶".repeat(32768) })))
        store.replace(List(130) { source("$it", emptyList()) } + large)
        store.upsert(source("journal", listOf(item())))
        val expected = store.sources
        check(Files.size(path) > 8L * 1024 * 1024)
        InventoryIndexStore.compress(path)
        check(!Files.exists(path) && Files.exists(gzip))
        val archive = Files.readAllBytes(gzip)
        val restored = InventoryIndexStore(path)
        check(restored.sources == expected && Files.size(path) > 8L * 1024 * 1024)
        // Raw is authoritative, even when the archive differs or is corrupt.
        Files.write(gzip, byteArrayOf(1, 2, 3))
        check(InventoryIndexStore(path).sources == expected)
        Files.write(gzip, archive)
        restored.clear()
        check(!Files.exists(gzip) && InventoryIndexStore(path).sources.isEmpty())
        Files.delete(path)
        check(InventoryIndexStore(path).sources.isEmpty()) // No stale archive resurrection.
        Files.write(gzip, archive.copyOf(archive.size - 4))
        check(runCatching { InventoryIndexStore(path) }.isFailure)
        check(!Files.exists(path) && Files.size(gzip) == archive.size - 4L)
        Files.write(gzip, archive.copyOf().also { it[it.size - 8] = (it[it.size - 8].toInt() xor 1).toByte() })
        check(runCatching { InventoryIndexStore(path) }.isFailure)
        check(!Files.exists(path))
        Files.write(gzip, archive)
        val badEntry = path.resolveSibling("world.bin.journal/00000000000000000001.entry")
        Files.write(badEntry, ByteBuffer.allocate(13).putInt(InventoryIndexStore.MAGIC).putInt(1).put(1).putInt(2).array())
        fails<IllegalArgumentException> { InventoryIndexStore(path) }
        check(!Files.exists(path) && Files.readAllBytes(gzip).contentEquals(archive))
        Files.delete(badEntry)
        val recovered = InventoryIndexStore(path)
        val raw = Files.readAllBytes(path)
        Files.write(path, raw.copyOf(raw.size - 1))
        val corrupt = Files.readAllBytes(path)
        check(runCatching { InventoryIndexStore(path) }.isFailure)
        check(runCatching { InventoryIndexStore.compress(path) }.isFailure)
        check(Files.readAllBytes(path).contentEquals(corrupt))
        check(Files.readAllBytes(gzip).contentEquals(archive))
        Files.write(path, raw)
        check(recovered.sources == expected)

        val journal = path.resolveSibling("world.bin.journal")
        val victim = directory.resolve("symlink-victim")
        Files.write(victim, byteArrayOf(7))
        val link = journal.resolve("00000000000000000001.entry")
        Files.createSymbolicLink(link, victim)
        fails<IllegalArgumentException> { InventoryIndexStore(path) }
        Files.delete(link)
        Files.delete(gzip)
        Files.createSymbolicLink(gzip, victim)
        fails<IllegalArgumentException> { InventoryIndexStore(path) }
        check(Files.readAllBytes(victim).contentEquals(byteArrayOf(7)))
        Files.delete(gzip)
        Files.createSymbolicLink(gzip, directory.resolve("missing-archive"))
        fails<IllegalArgumentException> { InventoryIndexStore.compress(path) }
        Files.delete(gzip)
        Files.delete(journal)
        Files.createSymbolicLink(journal, directory)
        fails<IllegalArgumentException> { InventoryIndexStore(path) }
        Files.delete(journal)
        Files.createDirectory(journal)
        Files.createSymbolicLink(journal.resolve(".spotlight-inventory-torn.tmp"), victim)
        fails<IllegalArgumentException> { InventoryIndexStore(path) }
    }

    private fun inject(boundary: String, block: () -> Unit) {
        class InterruptedWrite : RuntimeException()
        var reached = false
        InventoryIndexStore.failureInjector = {
            if (it == boundary) { reached = true; throw InterruptedWrite() }
        }
        try {
            fails<InterruptedWrite>(block)
            check(reached) { "Boundary not reached: $boundary" }
        } finally {
            InventoryIndexStore.failureInjector = null
        }
    }

    private fun failureChecks(directory: Path) {
        val original = source("original", listOf(item())).copy(live = false)
        val replacement = source("replacement", listOf(item())).copy(live = false)
        for (boundary in listOf("replace.beforeReplace", "replace.afterReplace", "checkpoint.beforeReplace",
            "checkpoint.afterReplace", "journal.beforeDeleteEntry", "journal.afterDeleteEntry",
            "upsert.beforeReplace", "upsert.afterReplace")) {
            val path = directory.resolve("fail-$boundary/world.bin")
            val store = InventoryIndexStore(path)
            store.setEnabled(true)
            store.replace(listOf(original))
            if (boundary.startsWith("checkpoint") || boundary.startsWith("journal")) {
                store.upsert(replacement)
                store.upsert(original)
            }
            val before = store.sources
            inject(boundary) {
                if (boundary.startsWith("upsert")) store.upsert(replacement) else store.clear()
            }
            val loaded = InventoryIndexStore(path)
            val expected = when (boundary) {
                "replace.afterReplace" -> emptyList()
                "upsert.afterReplace" -> listOf(original, replacement)
                else -> before
            }
            check(loaded.sources == expected) { boundary }
            if (boundary.endsWith("afterReplace")) {
                fails<IllegalStateException> { store.upsert(original) }
                fails<IllegalStateException> { store.clear() }
            }
        }
        for (boundary in listOf("replace.beforeReplace", "replace.afterReplace", "checkpoint.beforeReplace",
            "checkpoint.afterReplace", "journal.beforeDeleteEntry", "journal.afterDeleteEntry")) {
            val path = directory.resolve("disable-fail-$boundary/world.bin")
            val store = InventoryIndexStore(path)
            store.setEnabled(true)
            store.upsert(original)
            store.upsert(replacement)
            inject(boundary) { store.setEnabled(false) }
            val loaded = InventoryIndexStore(path)
            check(loaded.sources == listOf(original, replacement)) { boundary }
            check(loaded.enabled == (boundary != "replace.afterReplace")) { boundary }
        }
        for (boundary in listOf("checkpoint.beforeReplace", "checkpoint.afterReplace",
            "journal.beforeDeleteEntry", "journal.afterDeleteEntry", "compression.beforeReplace",
            "compression.afterReplace", "compression.beforeDeleteRaw", "compression.afterDeleteRaw")) {
            val path = directory.resolve("compress-fail-$boundary/world.bin")
            val store = InventoryIndexStore(path)
            store.setEnabled(true)
            store.replace(listOf(original))
            store.upsert(replacement)
            store.upsert(original)
            inject(boundary) { InventoryIndexStore.compress(path) }
            check(InventoryIndexStore(path).sources == listOf(original, replacement)) { boundary }
        }
        for (boundary in listOf("recovery.beforeReplace", "recovery.afterReplace")) {
            val path = directory.resolve("recover-fail-$boundary/world.bin")
            val store = InventoryIndexStore(path)
            store.setEnabled(true)
            store.upsert(original)
            InventoryIndexStore.compress(path)
            val gzip = path.resolveSibling("world.bin.gz")
            val archive = Files.readAllBytes(gzip)
            inject(boundary) { InventoryIndexStore(path) }
            check(Files.readAllBytes(gzip).contentEquals(archive))
            check(InventoryIndexStore(path).sources == listOf(original))
        }
    }

    private fun benchmark(path: Path) {
        fun heap(): Long {
            System.gc()
            return Runtime.getRuntime().run { totalMemory() - freeMemory() }
        }
        fun seed() {
            val store = InventoryIndexStore(path)
            store.setEnabled(true)
            val stacks = List(27) { slot ->
                if (slot % 9 == 0) item(slot, variant = "sharpness=5;damage=90")
                else IndexedInventoryItem(slot, "minecraft:stone", "Stone", slot + 1)
            }
            val dataset = List(InventoryIndexStore.MAX_SOURCES) { index ->
                source("minecraft:overworld:$index,64,0", stacks, false).copy(x = index, y = 64, z = 0)
            }
            val write = measureNanoTime { store.replace(dataset) }
            println("${dataset.size} chests x ${stacks.size} stacks; ${Files.size(path)} bytes; replace ${write / 1e6} ms")
        }
        seed()
        val before = heap()
        lateinit var store: InventoryIndexStore
        val load = measureNanoTime { store = InventoryIndexStore(path) }
        val retained = heap() - before
        val updates = measureNanoTime {
            repeat(64) { store.upsert(store.sources[it].copy(observedAt = 1235L)) }
        }
        val query = measureNanoTime {
            check(InventorySearch.search("is:low_durability", store.sources).size == store.sources.size * 3)
        }
        val replay = measureNanoTime { store = InventoryIndexStore(path) }
        check(store.sources[63].observedAt == 1235L)
        println("load ${load / 1e6} ms; retained heap delta $retained bytes (post-GC); 64 upserts ${updates / 1e6} ms; " +
            "is:low_durability ${query / 1e6} ms; reload with replay ${replay / 1e6} ms")
    }

    private inline fun <reified T : Throwable> fails(block: () -> Unit): T {
        val failure = runCatching(block).exceptionOrNull()
        check(failure is T) { "Expected ${T::class.java.name}, got $failure" }
        return failure
    }

    private fun interrupted(block: () -> Unit) {
        Thread.currentThread().interrupt()
        try {
            fails<CancellationException>(block)
            check(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
