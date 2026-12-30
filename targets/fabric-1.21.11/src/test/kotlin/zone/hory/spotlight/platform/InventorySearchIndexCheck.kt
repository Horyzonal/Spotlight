package zone.hory.spotlight.platform

import zone.hory.spotlight.core.IndexedInventoryItem
import zone.hory.spotlight.core.InventoryIndexStore
import zone.hory.spotlight.core.InventorySearch
import zone.hory.spotlight.core.InventorySearchHit
import zone.hory.spotlight.core.InventorySource
import zone.hory.spotlight.ui.InventorySearchScreen
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.AbstractContainerWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.component.DataComponentType
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.server.Bootstrap
import net.minecraft.util.Unit as MinecraftUnit
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.MapPostProcessing
import java.nio.file.Files
import java.util.Comparator

/** Standalone main on the test runtime classpath; deliberately does not initialize Fabric events. */
object InventorySearchIndexCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val index = InventorySearchIndex
        fun field(name: String) = index.javaClass.getDeclaredField(name).apply { isAccessible = true }
        fun set(name: String, value: Any?) = field(name).set(index, value)
        val reset = index.javaClass.getDeclaredMethod("reset").apply { isAccessible = true }
        val saved = listOf("store", "storePath", "suppressedMenu", "context", "connection", "failed",
            "live", "remembered", "pendingPosition", "openScreen", "openMenu", "openSource", "previous", "status", "configRoot",
            "worldRoot", "legacyRoots", "hasLegacy")
            .associateWith { field(it).get(index) }
        InventoryIndexFilesCheck.main(emptyArray())
        InventoryWorldIdentityCheck.main(emptyArray())
        val directory = Files.createTempDirectory("spotlight-inventory-index-check-").toRealPath()
        val path = directory.resolve("world.bin")
        val failures = mutableListOf<Pair<String, Throwable>>()
        fun scenario(name: String, block: () -> Unit) {
            try {
                block()
                println("PASS: $name")
            } catch (failure: Exception) {
                failures += name to failure
                System.err.println("FAIL: $name; status=${index.status}")
                failure.printStackTrace()
            }
        }
        fun source(key: String, dimension: String = "minecraft:overworld", time: Long = 1) =
            InventorySource(key, "Chest $key", dimension, 1, 64, 2, time, emptyList())
        fun legacy(root: java.nio.file.Path, number: Int, sources: List<InventorySource>, enabled: Boolean = true): java.nio.file.Path {
            val file = root.resolve(number.toString(16).padStart(64, '0') + ".bin")
            InventoryIndexStore(file).apply {
                setEnabled(enabled)
                if (enabled) replace(sources)
            }
            return file
        }
        fun rejected(root: java.nio.file.Path) {
            val files = Files.list(root).use { it.toList() }.associateWith { Files.readAllBytes(it) }
            check(runCatching { inventoryWorldStore(root) }.isFailure) { "Invalid migration succeeded" }
            check(!Files.exists(root.resolve("world.bin")))
            files.forEach { (file, bytes) -> check(Files.readAllBytes(file).contentEquals(bytes)) { "Changed $file" } }
        }
        val writes = field("writer").get(index) as InventoryWriter
        val writer = writes.javaClass.getDeclaredField("executor").apply { isAccessible = true }.get(writes) as java.util.concurrent.ThreadPoolExecutor
        val accept = index.javaClass.getDeclaredMethod("acceptWrites").apply { isAccessible = true }
        fun awaitWrites() {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (writer.queue.isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(1)
            writer.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            accept.invoke(index)
        }
        try {
            scenario("container target guards: menu types, coordinates, dimensions, unloaded and changed blocks") {
                check(inventoryContainerInReach(20.25, 4.5))
                check(!inventoryContainerInReach(20.26, 4.5))
                check(!inventoryContainerInReach(Double.NaN, 4.5))
                check(!inventoryContainerInReach(1.0, -1.0))
                check(inventoryContainerCompatible(net.minecraft.world.level.block.Blocks.CHEST, net.minecraft.world.inventory.MenuType.GENERIC_9x3))
                check(!inventoryContainerCompatible(net.minecraft.world.level.block.Blocks.STONE, net.minecraft.world.inventory.MenuType.GENERIC_9x3))
                check(!inventoryContainerCompatible(net.minecraft.world.level.block.Blocks.HOPPER, net.minecraft.world.inventory.MenuType.GENERIC_9x3))
                val target = source("block|minecraft:overworld|1|64|2|minecraft:chest")
                check(inventoryTargetBlockId(target) == "minecraft:chest")
                val withStone = target.copy(items = listOf(IndexedInventoryItem(0, "minecraft:stone", "Stone", 8)))
                val unknown = withStone.copy(key = "opened:unknown", x = null, y = null, z = null)
                check(inventoryContainersWithItem(listOf(withStone, target, unknown, withStone), "minecraft:stone") == listOf(withStone))
                check(inventoryContainersWithItem(listOf(withStone), "minecraft:diamond").isEmpty())
                check(inventoryContainersWithItem(listOf(withStone.copy(items = listOf(withStone.items.single().copy(count = 0)))), "minecraft:stone").isEmpty())
                check(inventoryTargetReason(target, "minecraft:overworld", "minecraft:chest") == null)
                check(inventoryTargetReason(target, "minecraft:the_nether", "minecraft:chest")?.contains("travel") == true)
                check(inventoryTargetReason(target, "minecraft:overworld", null)?.contains("not loaded") == true)
                check(inventoryTargetReason(target, "minecraft:overworld", "minecraft:stone")?.contains("changed") == true)
                check(inventoryTargetBlockId(target.copy(x = 2)) == null)
                check(sameInventoryContainerLocation(target, target.copy(key = "block|minecraft:overworld|1|64|2|minecraft:barrel")))
                check(!sameInventoryContainerLocation(target, target.copy(dimension = "minecraft:the_nether")))
                check(!sameInventoryContainerLocation(target, source("unknown")))
                check(inventoryTargetReason(source("unknown"), "minecraft:overworld", "minecraft:chest")?.contains("unknown") == true)
            }
            scenario("world migration: consent, latest key, dimensions, cleanup, authoritative restart") {
                val root = Files.createDirectory(directory.resolve("migration"))
                val first = legacy(root, 1, listOf(source("shared"), source("overworld")))
                val latest = source("shared", "minecraft:the_nether", 9)
                val second = legacy(root, 2, listOf(latest, source("nether", "minecraft:the_nether")))
                val disabled = legacy(root, 3, emptyList(), enabled = false)
                val unrelated = root.resolve("notes.bin").also { Files.writeString(it, "private") }
                val store = inventoryWorldStore(root)
                check(store.enabled && store.sources.size == 3)
                check(store.sources.single { it.key == "shared" } == latest)
                check(store.sources.map { it.dimension }.toSet() == setOf("minecraft:overworld", "minecraft:the_nether"))
                check(listOf(first, second, disabled).none { Files.exists(it) })
                check(Files.readString(unrelated) == "private")
                store.setEnabled(false)
                legacy(root, 4, listOf(source("must-not-resurrect")))
                val bytes = Files.readAllBytes(root.resolve("world.bin"))
                val restarted = inventoryWorldStore(root)
                check(!restarted.enabled && restarted.sources.size == 3 && restarted.sources == store.sources)
                check(Files.readAllBytes(root.resolve("world.bin")).contentEquals(bytes))
                check(!Files.exists(root.resolve("4".padStart(64, '0') + ".bin")))
            }
            scenario("world migration: disabled consent stays disabled") {
                val root = Files.createDirectory(directory.resolve("disabled"))
                legacy(root, 1, emptyList(), enabled = false)
                check(!inventoryWorldStore(root).enabled)
                check(!InventoryIndexStore(root.resolve("world.bin")).enabled)
            }
            scenario("world migration: corrupt cache preserves every original") {
                val root = Files.createDirectory(directory.resolve("corrupt"))
                legacy(root, 1, listOf(source("valid")))
                Files.writeString(root.resolve("2".padStart(64, '0') + ".bin"), "corrupt")
                rejected(root)
            }
            scenario("world migration: more than 126 sources and 8 MiB supported") {
                val countRoot = Files.createDirectory(directory.resolve("source-limit"))
                legacy(countRoot, 1, (1..63).map { source("$it") })
                legacy(countRoot, 2, (64..127).map { source("$it") })
                check(inventoryWorldStore(countRoot).sources.size == 127)
                val byteRoot = Files.createDirectory(directory.resolve("byte-limit"))
                val items = (0..39).map { slot -> IndexedInventoryItem(slot, "minecraft:stone", "Stone", 1,
                    components = List(16) { "x".repeat(4096) }) }
                legacy(byteRoot, 1, listOf(source("one").copy(items = items)))
                legacy(byteRoot, 2, listOf(source("two").copy(items = items)))
                check(inventoryWorldStore(byteRoot).sources.size == 2)
                check(Files.size(byteRoot.resolve("world.bin")) > 8L * 1024 * 1024)
            }
            scenario("world migration: bounded hashed files, symlink refusal, no external reads") {
                val root = Files.createDirectory(directory.resolve("symlink"))
                val outside = directory.resolve("outside.bin").also { Files.writeString(it, "external private data") }
                val link = root.resolve("1".padStart(64, '0') + ".bin")
                Files.createSymbolicLink(link, outside)
                check(runCatching { inventoryWorldStore(root) }.isFailure)
                check(Files.isSymbolicLink(link) && Files.readString(outside) == "external private data")
                check(!Files.exists(root.resolve("world.bin")))
                Files.delete(link)
                Files.createSymbolicLink(root.resolve("unrelated.bin"), outside)
                check(!inventoryWorldStore(root).enabled)
                val bounded = Files.createDirectory(directory.resolve("bounded"))
                repeat(129) { legacy(bounded, it, emptyList(), enabled = false) }
                check(!inventoryWorldStore(bounded).enabled)
            }
            InventoryIndexClient().use { fixture ->
                fun seed(enabled: Boolean = true) {
                    awaitWrites()
                    reset.invoke(index)
                    if (Files.exists(directory.resolve("world.bin.journal"))) Files.walk(directory.resolve("world.bin.journal")).use { entries ->
                        entries.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
                    }
                    Files.deleteIfExists(directory.resolve("world.bin.gz"))
                    Files.deleteIfExists(path)
                    fixture.closeChest()
                    fixture.changeDimension(false)
                    fixture.player.inventory.clearContent()
                    // Seed world identity/store so dimension transitions never need FabricLoader config lookup.
                    set("context", Spotlight.scope() to "minecraft:overworld")
                    set("connection", fixture.connection)
                    set("store", InventoryIndexStore(path))
                    set("storePath", path)
                    if (enabled) index.setHistoryEnabled(true)
                }
                fun healthy() {
                    check(index.status == null || index.status ==
                        "Recording enabled for this world/server; only opened containers are remembered.") { "status=${index.status}" }
                }
                fun stoneHit(count: Int) {
                    val hits = InventorySearch.search("minecraft:stone", index.sources())
                    check(hits.any { it.source.key == "player" && it.source.live && it.item.slot == 0 && it.item.count == count }) {
                        "Missing player stone x$count: hits=$hits; status=${index.status}"
                    }
                    healthy()
                }
                fun noHistory(enabled: Boolean = index.historyEnabled()) {
                    awaitWrites()
                    check(index.historyEnabled() == enabled)
                    check((field("store").get(index) as InventoryIndexStore).enabled == enabled)
                    check((field("remembered").get(index) as List<*>).isEmpty())
                    check(InventoryIndexStore(path).let { it.enabled == enabled && it.sources.isEmpty() })
                }
                val observe = index.javaClass.getDeclaredMethod("observe", Screen::class.java).apply { isAccessible = true }
                scenario("no consent: live search, tick and scope never enable recording or create cache files") {
                    seed(false)
                    check(!index.historyEnabled() && !index.legacyAvailable())
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 12))
                    index.scopeToken()
                    repeat(3) { index.tick(); stoneHit(12) }
                    val screen = fixture.openChest()
                    screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 5))
                    observe.invoke(index, screen)
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().source.live)
                    noHistory(false)
                    fixture.closeChest()
                    index.tick()
                    check(InventorySearch.search("minecraft:diamond", index.sources()).isEmpty())
                    noHistory(false)
                    check(Files.list(directory).use { entries -> entries.noneMatch { it.fileName.toString().startsWith("world.bin") } })
                    healthy()
                    index.clear()
                    noHistory(false)
                    check(index.status?.contains("recording remains off") == true)
                }
                scenario("explicit recording: disable retains searchable history through restart, clear preserves consent") {
                    seed(false)
                    index.setHistoryEnabled(true)
                    check(index.historyEnabled() && InventoryIndexStore(path).enabled)
                    healthy()
                    val screen = fixture.openChest()
                    screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 5))
                    observe.invoke(index, screen)
                    awaitWrites()
                    val history = InventoryIndexStore(path).sources
                    check(history.single().items.single().count == 5)
                    index.setHistoryEnabled(false)
                    check(!index.historyEnabled())
                    check(InventoryIndexStore(path).let { !it.enabled && it.sources == history })
                    val bytes = Files.readAllBytes(path)
                    screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 9))
                    index.tick()
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().let { it.source.live && it.item.count == 9 })
                    fixture.closeChest()
                    index.tick()
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().let { !it.source.live && it.item.count == 5 })
                    check(Files.readAllBytes(path).contentEquals(bytes))
                    fun restart() {
                        reset.invoke(index)
                        set("context", Spotlight.scope() to "minecraft:overworld")
                        set("connection", fixture.connection)
                        set("storePath", path)
                        val store = InventoryIndexStore(path)
                        set("store", store)
                        set("remembered", store.sources)
                    }
                    restart()
                    check(!index.historyEnabled())
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().let { !it.source.live && it.item.count == 5 })
                    check(Files.readAllBytes(path).contentEquals(bytes))
                    healthy()
                    val search = InventorySearchScreen(null, "minecraft:diamond")
                    try {
                        fixture.initScreen(search, 320, 240)
                        val buttons = search.children().filterIsInstance<Button>()
                        check(buttons.single { it.message.string == "History: Off" }.active)
                        check(!buttons.single { it.message.string == "Import legacy…" }.active)
                        fun ui(name: String) = search.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(search)
                        val deadline = System.nanoTime() + 5_000_000_000L
                        while (ui("searching") == true && System.nanoTime() < deadline) {
                            fixture.runTasks()
                            Thread.sleep(1)
                        }
                        val hit = (ui("hits") as List<*>).single() as InventorySearchHit
                        check(!hit.source.live && hit.item.count == 5 && !index.historyEnabled())
                        check(Files.readAllBytes(path).contentEquals(bytes))
                    } finally {
                        search.removed()
                        fixture.closeChest()
                    }
                    index.clear()
                    noHistory(false)
                    restart()
                    noHistory(false)
                    healthy()
                    index.setHistoryEnabled(true)
                    index.clear()
                    noHistory(true)
                    restart()
                    noHistory(true)
                    healthy()
                }
                scenario("legacy import requires explicit action, retains originals, leaves recording off") {
                    seed(false)
                    val config = Files.createDirectory(directory.resolve("import-config"))
                    val root = Files.createDirectory(config.resolve(Spotlight.scope()))
                    val old = legacy(root, 1, listOf(source("imported").copy(items =
                        listOf(IndexedInventoryItem(0, "minecraft:diamond", "Diamond", 4)))))
                    val bytes = Files.readAllBytes(old)
                    set("configRoot", config)
                    set("storePath", null)
                    set("store", null)
                    set("legacyRoots", listOf(root))
                    set("hasLegacy", inventoryLegacyAvailable(root))
                    check(index.legacyAvailable() && !index.historyEnabled())
                    index.tick()
                    check(InventorySearch.search("minecraft:diamond", index.sources()).isEmpty())
                    check(Files.list(config).use { it.toList() } == listOf(root))
                    index.setHistoryEnabled(true)
                    val destination = field("storePath").get(index) as java.nio.file.Path
                    check(destination.parent.parent == config && destination.parent != root)
                    check(InventoryIndexStore(destination).let { it.enabled && it.sources.isEmpty() })
                    check(runCatching { index.importLegacy() }.isFailure)
                    index.setHistoryEnabled(false)
                    index.importLegacy()
                    check(!index.historyEnabled() && !InventoryIndexStore(destination).enabled)
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().let { !it.source.live && it.item.count == 4 })
                    check(Files.readAllBytes(old).contentEquals(bytes))
                    index.clear()
                    check(!index.historyEnabled() && InventoryIndexStore(destination).sources.isEmpty())
                    check(InventorySearch.search("minecraft:diamond", index.sources()).isEmpty())
                    check(index.legacyAvailable() && Files.readAllBytes(old).contentEquals(bytes))
                }
                scenario("unreadable history requires confirmed recovery and leaves original bytes intact") {
                    seed(false)
                    val root = Files.createDirectory(directory.resolve("recovery-config"))
                    val cache = Files.createDirectory(root.resolve("a".repeat(64)))
                    val damaged = Files.writeString(cache.resolve("world.bin"), "unreadable")
                    set("configRoot", root)
                    set("storePath", damaged)
                    set("store", null)
                    set("failed", true)
                    check(index.needsRecovery() && runCatching { index.clear() }.isFailure)
                    check(Files.readString(damaged) == "unreadable")
                    index.clear(recover = true)
                    check(!index.needsRecovery() && !index.historyEnabled() && Files.notExists(cache))
                    val backup = Files.list(root).use { it.toList().single() }
                    check(backup.fileName.toString().startsWith("recovery-"))
                    check(Files.readString(backup.resolve("world.bin")) == "unreadable")
                    set("failed", true)
                    set("storePath", null)
                    check(runCatching { index.clear() }.isFailure)
                }
                scenario("native LocalPlayer inventory, sources(), tick() updates, explicit recording") {
                    seed()
                    check(Minecraft.getInstance() === fixture.client)
                    check(fixture.client.connection === fixture.connection)
                    check(fixture.connection.registryAccess() != null)
                    check(fixture.level.dimension().identifier().toString() == "minecraft:overworld")
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 12))
                    stoneHit(12)
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 7))
                    index.tick()
                    healthy()
                    stoneHit(7)
                    noHistory()
                }
                scenario("opened menu captures immediately, skips unchanged stacks, remembers last observed contents") {
                    seed()
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 12))
                    stoneHit(12)
                    val screen = fixture.openChest()
                    val menu = screen.menu
                    menu.getSlot(0).set(ItemStack(Items.DIAMOND, 5))
                    check(menu !== fixture.player.inventoryMenu && menu === fixture.player.containerMenu)
                    check(Screen::class.java.getDeclaredField("minecraft").apply { isAccessible = true }.get(screen) === fixture.client)
                    index.tick()
                    check(InventorySearch.search("minecraft:diamond", index.sources()).isEmpty()) { "Unobserved menu indexed" }
                    observe.invoke(index, screen)
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().source.live)
                    awaitWrites()
                    check((field("remembered").get(index) as List<*>).size == 1) { "Opening did not persist" }
                    healthy()
                    fun chestHit(count: Int) {
                        val sources = index.sources()
                        check(sources.size == 2 && sources.all { it.live }) { "Expected player + live chest: $sources" }
                        val hits = InventorySearch.search("minecraft:diamond", sources)
                        check(hits.size == 1 && hits.single().source.key != "player" && hits.single().item.count == count) { "$hits" }
                        check(sources.single { it.key != "player" }.items.none { it.id == "minecraft:stone" }) { "Player slots leaked into chest" }
                        stoneHit(12)
                    }
                    chestHit(5)
                    val unchangedLive = field("live").get(index)
                    val unchangedPrevious = field("previous").get(index)
                    val unchangedHistory = field("remembered").get(index)
                    repeat(20) { index.tick() }
                    check(field("live").get(index) === unchangedLive)
                    check(field("previous").get(index) === unchangedPrevious) { "Unchanged stacks rebuilt" }
                    check(field("remembered").get(index) === unchangedHistory)
                    menu.getSlot(0).set(ItemStack(Items.DIAMOND, 9))
                    index.tick()
                    healthy()
                    chestHit(9)
                    awaitWrites()
                    check(InventoryIndexStore(path).sources.single().items.single().count == 9)
                    menu.getSlot(0).set(ItemStack(Items.DIAMOND, 17))
                    fixture.closeChest()
                    index.tick()
                    healthy()
                    val rememberedHit = InventorySearch.search("minecraft:diamond", index.sources()).single()
                    check(!rememberedHit.source.live && rememberedHit.item.count == 9) { "Closed menu captured again: $rememberedHit" }
                    awaitWrites()
                    check(InventoryIndexStore(path).sources.single().items.single().count == 9)
                }
                scenario("same-location replacement removes old block history durably") {
                    seed()
                    index.scopeToken()
                    val old = source("block|minecraft:overworld|1|64|2|minecraft:chest")
                    val replacement = old.copy(key = "block|minecraft:overworld|1|64|2|minecraft:barrel", live = true)
                    val store = field("store").get(index) as InventoryIndexStore
                    store.upsert(old)
                    set("remembered", store.sources)
                    val screen = fixture.openChest()
                    screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 2))
                    set("openScreen", screen)
                    set("openMenu", screen.menu)
                    set("openSource", replacement)
                    index.tick()
                    awaitWrites()
                    check(store.sources.single().key == replacement.key)
                    check(InventoryIndexStore(path).sources.single().key == replacement.key)
                }
                scenario("unchanged reopen refreshes once; idle and player-only changes do not write") {
                    seed()
                    val target = field("store").get(index) as InventoryIndexStore
                    val old = source("block|minecraft:overworld|1|64|2|minecraft:chest")
                    target.upsert(old)
                    set("remembered", target.sources)
                    val screen = fixture.openChest()
                    set("openMenu", screen.menu)
                    set("openSource", old.copy(live = true))
                    index.tick()
                    awaitWrites()
                    val refreshed = InventoryIndexStore(path).sources.single()
                    check(refreshed.observedAt > old.observedAt && refreshed.items == old.items)
                    val entries = directory.resolve("world.bin.journal")
                    val records = Files.list(entries).use { it.count() }
                    repeat(50) { index.tick() }
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 6))
                    index.tick()
                    awaitWrites()
                    check(InventoryIndexStore(path).sources.single() == refreshed)
                    check(Files.list(entries).use { it.count() } == records)
                }
                scenario("worker is bounded, coalesces edits and rejects completions after reset") {
                    seed()
                    val entered = java.util.concurrent.CountDownLatch(1)
                    val release = java.util.concurrent.CountDownLatch(1)
                    val screen = fixture.openChest()
                    InventoryIndexStore.failureInjector = { point ->
                        if (point == "upsert.beforeReplace") {
                            check(Thread.currentThread().name == "spotlight-inventory-cache")
                            entered.countDown()
                            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        }
                    }
                    try {
                        screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 1))
                        observe.invoke(index, screen)
                        check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        for (count in 2..20) {
                            screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, count))
                            index.tick()
                        }
                        check(writer.queue.size == 1)
                        check(InventorySearch.search("minecraft:diamond", index.sources()).single().item.count == 20)
                        reset.invoke(index)
                        check(writer.queue.isEmpty())
                        set("context", "another-server" to "minecraft:overworld")
                        set("connection", fixture.connection)
                        set("remembered", listOf(source("new-world")))
                    } finally {
                        release.countDown()
                        awaitWrites()
                        InventoryIndexStore.failureInjector = null
                    }
                    check((field("remembered").get(index) as List<*>).single() == source("new-world"))
                    check(index.status == null)
                }
                scenario("clear suppresses current menu through updates and reinit, remembers reopened menu") {
                    seed()
                    val screen = fixture.openChest()
                    screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 5))
                    observe.invoke(index, screen)
                    index.clear()
                    check(index.status?.contains("reopen containers") == true)
                    screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 9))
                    observe.invoke(index, screen)
                    repeat(3) { index.tick() }
                    awaitWrites()
                    check((field("remembered").get(index) as List<*>).isEmpty())
                    check(InventoryIndexStore(path).let { it.enabled && it.sources.isEmpty() })
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().let { it.source.live && it.item.count == 9 })
                    fixture.closeChest()
                    index.tick()
                    check(InventorySearch.search("minecraft:diamond", index.sources()).isEmpty())
                    val reopened = fixture.openChest()
                    reopened.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 3))
                    observe.invoke(index, reopened)
                    awaitWrites()
                    check(InventoryIndexStore(path).sources.single().items.single().count == 3)
                    fixture.closeChest()
                    index.tick()
                    check(InventorySearch.search("minecraft:diamond", index.sources()).single().let { !it.source.live && it.item.count == 3 })
                }
                scenario("unexpected capture failure retries automatically without empty stuck state") {
                    seed()
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 12))
                    set("previous", List(fixture.player.inventory.containerSize) { "invalid snapshot" })
                    index.tick()
                    check(index.status?.contains("retrying automatically") == true)
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 7))
                    index.tick()
                    stoneHit(7)
                }
                scenario("dimension change preserves history/store/token, drops live and previously opened source") {
                    seed()
                    val history = listOf(source("remembered"), source("nether", "minecraft:the_nether"))
                    val store = InventoryIndexStore(path).apply { setEnabled(true); replace(history) }
                    set("store", store)
                    set("remembered", store.sources)
                    val screen = fixture.openChest()
                    screen.menu.getSlot(0).set(ItemStack(Items.DIAMOND, 5))
                    val opened = source("opened:old").copy(live = true)
                    set("openScreen", screen)
                    set("openMenu", screen.menu)
                    set("openSource", opened)
                    index.tick()
                    // Wait for the existing writer before filesystem assertions; transitions must not cancel it.
                    awaitWrites()
                    val remembered = field("remembered").get(index)
                    val token = index.scopeToken()
                    val epoch = writes.generation

                    val bytes = Files.readAllBytes(path)

                    set("pendingPosition", net.minecraft.core.BlockPos(1, 64, 2) to System.currentTimeMillis())
                    fixture.changeDimension(true)
                    check(index.scopeToken() == token)
                    check(writes.generation == epoch)

                    check(field("store").get(index) === store && field("remembered").get(index) === remembered)
                    check(store.enabled)
                    check((field("live").get(index) as List<*>).isEmpty())
                    listOf("openScreen", "openMenu", "openSource", "pendingPosition", "suppressedMenu").forEach { check(field(it).get(index) == null) }
                    check(runCatching { index.open(opened, screen) }.isFailure)
                    val remember = index.javaClass.getDeclaredMethod("rememberMenu", net.minecraft.world.inventory.AbstractContainerMenu::class.java).apply { isAccessible = true }

                    check(remember.invoke(index, screen.menu) == null)
                    val sources = index.sources()
                    check(sources.single { it.key == "player" }.dimension == "minecraft:the_nether")
                    check(sources.filter { !it.live }.map { it.dimension }.toSet().size == 2)
                    check(sources.none { it.key == opened.key && it.live })
                    check(Files.readAllBytes(path).contentEquals(bytes))
                    fixture.changeDimension(false)
                    check(index.scopeToken() == token && field("store").get(index) === store)
                    check(index.sources().none { it.key == opened.key && it.live })
                    val leftover = legacy(directory, 100, history)
                    index.clear()
                    check(!Files.exists(leftover) && InventoryIndexStore(path).sources.isEmpty())
                    legacy(directory, 101, history)
                    index.clear()
                    check(!Files.exists(directory.resolve("65".padStart(64, '0') + ".bin")))
                    check(index.status?.contains("all dimensions") == true)
                    check(inventoryWorldStore(directory).enabled)
                }
                scenario("InventorySearchScreen 320x240 native rows, refresh, stable query ticks") {
                    seed()
                    fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 12))
                    fixture.player.inventory.setItem(1, ItemStack(Items.DIAMOND, 5))
                    val screen = InventorySearchScreen(null, "minecraft:stone")
                    fun ui(name: String) = screen.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(screen)
                    @Suppress("UNCHECKED_CAST")
                    fun hits() = ui("hits") as List<InventorySearchHit>
                    fun awaitResults() {
                        val deadline = System.nanoTime() + 5_000_000_000L
                        while (ui("searching") == true && System.nanoTime() < deadline) {
                            fixture.runTasks()
                            Thread.sleep(1)
                        }
                        fixture.runTasks()
                        check(ui("searching") == false) { "UI search timed out; pending=${ui("pending")}" }
                        check(ui("error") == "") { "UI error: ${ui("error")}" }
                        healthy()
                    }
                    try {
                        fixture.initScreen(screen, 320, 240)
                        val list = ui("list") as AbstractContainerWidget
                        val search = ui("search") as EditBox
                        check(list.height >= 40) { "Native list height ${list.height} < 40 at 320x240; y=${list.y}" }
                        check(list.y >= search.y + search.height && list.y + list.height <= 240) {
                            "Native list outside screen: y=${list.y}; height=${list.height}"
                        }
                        check(list in screen.children()) { "Native result list not registered as screen child" }
                        fun stoneRows(count: Int) {
                            awaitResults()
                            val current = hits()
                            check(current.size == 1 && current.single().item.id == "minecraft:stone" &&
                                current.single().item.count == count && current.single().source.live) {
                                "UI expected live stone x$count; hits=$current"
                            }
                            check(list.children().size == current.size) { "Native rows=${list.children().size}; hits=${current.size}" }
                            val row = list.children().single()
                            val hit = row.javaClass.getDeclaredField("hit").apply { isAccessible = true }.get(row)
                            check(hit == current.single()) { "Native row hit differs from UI hit: $hit" }
                            check(ui("total") == 1 && ui("dirty") == false)
                            check(search.value == "minecraft:stone" && ui("query") == search.value) { "Query changed during refresh/tick" }
                        }
                        stoneRows(12)
                        fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 7))
                        index.tick()
                        screen.javaClass.getDeclaredMethod("refresh", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                            .invoke(screen, true)
                        stoneRows(7)
                        fixture.player.inventory.setItem(0, ItemStack(Items.STONE, 4))
                        repeat(30) {
                            index.tick()
                            screen.tick()
                            fixture.runTasks()
                        }
                        stoneRows(4)
                        val stableHits = hits()
                        repeat(20) {
                            index.tick()
                            screen.tick()
                            fixture.runTasks()
                        }
                        stoneRows(4)
                        check(hits() == stableHits) { "Stable query/inventory changed UI hits" }
                        for (slot in 0 until 20) fixture.player.inventory.setItem(slot, ItemStack(Items.STONE, slot + 1))
                        search.value = ""
                        repeat(10) { index.tick(); screen.tick(); fixture.runTasks() }
                        awaitResults()
                        list.setScrollAmount(0.0)
                        val cards = list.children().map { it as net.minecraft.client.gui.components.AbstractWidget }
                        check(cards.size == 20 && cards[0].x < cards[1].x && cards[0].y == cards[1].y)
                        check(cards[2].y > cards[0].y && list.maxScrollAmount() > 0)
                        screen.setFocused(list)
                        fun gridKey(key: Int) = screen.keyPressed(net.minecraft.client.input.KeyEvent(key, 0, 0))
                        check(gridKey(com.mojang.blaze3d.platform.InputConstants.KEY_DOWN))
                        check(list.focused === cards[0])
                        check(gridKey(com.mojang.blaze3d.platform.InputConstants.KEY_RIGHT))
                        check(list.focused === cards[1])
                        check(gridKey(com.mojang.blaze3d.platform.InputConstants.KEY_DOWN))
                        check(list.focused === cards[3])
                        check(gridKey(com.mojang.blaze3d.platform.InputConstants.KEY_PAGEDOWN))
                        val selected = list.focused as net.minecraft.client.gui.components.AbstractWidget
                        check(cards.indexOf(selected) > 3 && selected.x == cards[3].x && list.scrollAmount() > 0)
                        val selectedHit = selected.javaClass.getDeclaredField("hit").apply { isAccessible = true }.get(selected) as InventorySearchHit
                        fixture.player.inventory.setItem(19, ItemStack(Items.STONE, 21))
                        repeat(10) { index.tick(); screen.tick(); fixture.runTasks() }
                        awaitResults()
                        val retained = list.focused as net.minecraft.client.gui.components.AbstractWidget
                        val retainedHit = retained.javaClass.getDeclaredField("hit").apply { isAccessible = true }.get(retained) as InventorySearchHit
                        check(retainedHit.item.slot == selectedHit.item.slot && retainedHit.item.id == selectedHit.item.id)
                        noHistory()
                        println("Native UI: 320x240; list y=${list.y}; height=${list.height}; rows=${list.children().size}; query=${search.value}")
                    } finally {
                        screen.removed()
                        fixture.runTasks()
                        fixture.closeChest()
                    }
                }
                fun <T : Any> component(type: DataComponentType<T>, value: T) {
                    val id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type).toString()
                    val stack = ItemStack(Items.STONE, 3).apply { this.set(type, value) }
                    scenario("network-only conversion: $id") {
                        seed()
                        check(type.isTransient && type.codec() == null) { "$id is not network-only" }
                        val converted = checkNotNull(indexedInventoryItem(0, stack, fixture.connection.registryAccess())) {
                            "$id unexpectedly converted to null"
                        }
                        check(converted.id == "minecraft:stone" && converted.count == 3)
                        check(converted.components.any { it.startsWith("$id=") }) { "$id missing: ${converted.components}" }
                        check(converted.variant == indexedInventoryItem(0, stack.copy(), fixture.connection.registryAccess())?.variant)
                    }
                    scenario("network-only tick: $id") {
                        seed()
                        fixture.player.inventory.setItem(0, stack)
                        index.tick()
                        healthy()
                        stoneHit(3)
                        noHistory()
                    }
                }
                component(DataComponents.CREATIVE_SLOT_LOCK, MinecraftUnit.INSTANCE)
                component(DataComponents.MAP_POST_PROCESSING, MapPostProcessing.LOCK)
                val entityRepresentation = DataComponents::class.java.fields.firstOrNull { it.name == "ENTITY_REPRESENTATION" }
                if (entityRepresentation == null) {
                    println("ENTITY_REPRESENTATION absent in this Minecraft version; native CREATIVE_SLOT_LOCK/MAP_POST_PROCESSING covered")
                } else {
                    // Only use a real Entity component where this version actually declares one.
                    check(entityRepresentation.genericType.typeName.contains("net.minecraft.world.entity.Entity")) {
                        "Inspect ENTITY_REPRESENTATION value type: ${entityRepresentation.genericType}"
                    }
                    @Suppress("UNCHECKED_CAST")
                    val type = entityRepresentation.get(null) as DataComponentType<net.minecraft.world.entity.Entity>
                    component(type, fixture.player)
                }
            }
        } finally {
            reset.invoke(index)
            awaitWrites()
            saved.forEach { (name, value) -> set(name, value) }
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
        if (failures.isNotEmpty()) {
            val failure = AssertionError("InventorySearchIndexCheck: ${failures.size} failed: ${failures.joinToString { it.first }}")
            failures.forEach { (name, cause) -> failure.addSuppressed(IllegalStateException(name, cause)) }
            throw failure
        }
        println("InventorySearchIndexCheck passed: world identity, world migration, explicit recording consent, retained history, dimension transitions, world-wide clear, native inventory/container search, UI, transient components")
    }
}
