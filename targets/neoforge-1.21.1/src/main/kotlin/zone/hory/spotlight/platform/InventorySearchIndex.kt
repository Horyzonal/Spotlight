package zone.hory.spotlight.platform

import zone.hory.spotlight.core.IndexedInventoryItem
import zone.hory.spotlight.core.InventoryIndexStore

import zone.hory.spotlight.core.InventorySource


import zone.hory.spotlight.ui.PaletteInventoryScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen
import net.minecraft.client.gui.screens.inventory.InventoryScreen
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.Tag
import net.minecraft.world.InteractionResult
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.ItemEnchantments
import net.minecraft.world.level.storage.LevelResource
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors


internal fun indexedInventoryItem(slot: Int, stack: ItemStack,
    registries: net.minecraft.core.HolderLookup.Provider? = Minecraft.getInstance().connection?.registryAccess(),
): IndexedInventoryItem? {
    if (stack.isEmpty) return null
    fun canonical(tag: Tag): String = when (tag) {
        is CompoundTag -> tag.allKeys.sorted().joinToString(prefix = "{", postfix = "}") {
            "$it:${canonical(requireNotNull(tag.get(it)))}"
        }
        is net.minecraft.nbt.ListTag -> tag.joinToString(prefix = "[", postfix = "]") { canonical(it) }
        else -> tag.toString()
    }
    val ops = registries?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
    val fields = stack.components.map { component ->
        val id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(component.type()).toString()
        val encoded = component.encodeValue(ops).result().orElse(null)
        id to if (encoded != null) canonical(encoded) else component.value().toString()
    }.sortedBy { it.first }
    val signature = fields.joinToString("\n") { "${it.first}=${it.second}" }
    require(signature.length <= 65536) { "Item components exceed inventory indexing limit" }
    val variant = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
    val enchantments = listOf(DataComponents.ENCHANTMENTS, DataComponents.STORED_ENCHANTMENTS).flatMap { type ->
        stack.getOrDefault(type, ItemEnchantments.EMPTY).entrySet().map {
            "${it.key.unwrapKey().orElseThrow().location()} ${it.key.value().description().string} ${it.intValue}"
        }
    }.distinct().take(128)
    return IndexedInventoryItem(slot, BuiltInRegistries.ITEM.getKey(stack.item).toString(), stack.hoverName.string.take(4096),
        stack.count.coerceIn(1, 99), stack.maxDamage.coerceAtLeast(0), stack.damageValue.coerceIn(0, stack.maxDamage.coerceAtLeast(0)),
        enchantments.map { it.take(4096) }, fields.take(128).map { "${it.first}=${it.second}".take(4096) }, variant)
}

internal fun indexedInventoryItems(
    stacks: List<Pair<Int, ItemStack>>,
    convert: (Int, ItemStack) -> IndexedInventoryItem? = { slot, stack -> indexedInventoryItem(slot, stack) },
    failed: (Int, Exception) -> Unit,
): List<IndexedInventoryItem> = stacks.mapNotNull { (slot, stack) ->
    try { convert(slot, stack) } catch (failure: Exception) {
        failed(slot, failure)
        if (stack.isEmpty) null else {
            val id = BuiltInRegistries.ITEM.getKey(stack.item).toString()
            IndexedInventoryItem(slot, id, id, stack.count.coerceIn(1, 99), variant = "unavailable:$slot:$id")
        }
    }
}


private val legacyInventoryCacheName = Regex("[0-9a-f]{64}\\.bin")

private fun checkInventoryCachePath(path: Path, directory: Boolean = false) {
    val target = path.toAbsolutePath()
    var part = target.root
    for (element in target) {
        part = part.resolve(element)
        require(!Files.isSymbolicLink(part)) { "Refusing symlink cache path: $part" }
        if (Files.exists(part, NOFOLLOW_LINKS)) {
            require(if (part == target && !directory) Files.isRegularFile(part, NOFOLLOW_LINKS) else Files.isDirectory(part, NOFOLLOW_LINKS)) {
                "Invalid inventory cache path: $part"
            }
        }
    }
}

private fun legacyInventoryCaches(root: Path): List<Path> {
    checkInventoryCachePath(root, directory = true)
    if (!Files.exists(root, NOFOLLOW_LINKS)) return emptyList()
    return Files.newDirectoryStream(root).use { entries ->
        buildList {
            for (path in entries) if (legacyInventoryCacheName.matches(path.fileName.toString())) {

                checkInventoryCachePath(path)
                add(path)
            }
        }.sortedBy { it.fileName.toString() }
    }
}

/** Publish only after every legacy cache validates. Existing world.bin is authoritative after a crash. */
internal fun inventoryWorldStore(root: Path): InventoryIndexStore {
    val path = root.resolve("world.bin")
    val legacy = legacyInventoryCaches(root)
    val store = InventoryIndexStore(path)
    val exists = Files.exists(path, NOFOLLOW_LINKS) || Files.exists(root.resolve("world.bin.gz"), NOFOLLOW_LINKS)
    val merged = linkedMapOf<String, InventorySource>()
    var enabled = false
    for (file in legacy) {
        if (!exists) {
            val old = InventoryIndexStore(file)
            enabled = enabled || old.enabled
            for (source in old.sources) {
                val previous = merged[source.key]
                if (previous == null || source.observedAt > previous.observedAt) merged[source.key] = source
            }

        }
    }
    if (!exists && legacy.isNotEmpty()) {

        Files.createDirectories(root)
        checkInventoryCachePath(root, directory = true)
        val staging = Files.createTempDirectory(root, ".spotlight-inventory-migration-")
        val stagedPath = staging.resolve("world.bin")
        try {
            val staged = InventoryIndexStore(stagedPath)
            if (enabled) {
                staged.setEnabled(true)
                staged.replace(merged.values.toList())
            } else staged.clear()
            checkInventoryCachePath(path)
            // Publish the complete, fsynced file atomically without replacing a concurrent world.bin.
            Files.createLink(path, stagedPath)
            java.nio.channels.FileChannel.open(root, java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(stagedPath)
            Files.deleteIfExists(staging)
        }
    }
    // Commit precedes cleanup; otherwise off/clear could resurrect dimension-private history.
    for (file in legacy) {
        checkInventoryCachePath(file)
        Files.delete(file)
    }
    return if (!exists && legacy.isNotEmpty()) InventoryIndexStore(path) else store
}

internal object InventorySearchIndex {

    const val SLOT_LIMIT = 256
    @Volatile var status: String? = null
        private set
    private val client get() = Minecraft.getInstance()
    private val log = org.slf4j.LoggerFactory.getLogger("spotlight-inventory")
    private val reportedItems = mutableSetOf<String>()

    private fun snapshot(stacks: List<Pair<Int, ItemStack>>): List<IndexedInventoryItem> = indexedInventoryItems(stacks) { slot, failure ->
        val id = stacks.firstOrNull { it.first == slot }?.second?.item?.let { BuiltInRegistries.ITEM.getKey(it).toString() }.orEmpty()
        status = "Basic item search available; metadata unavailable for $id in slot $slot. See latest.log."
        if (reportedItems.add(id)) log.warn("Cannot index metadata for {} in slot {}; keeping ID/count searchable", id, slot, failure)
    }
    private val writer = Executors.newSingleThreadExecutor { task -> Thread(task, "spotlight-inventory-cache").apply { isDaemon = true } }
    private val lock = Any()
    @Volatile private var epoch = 0L
    private var store: InventoryIndexStore? = null
    @Volatile private var storePath: Path? = null
    private var configRoot: Path? = null
    private var suppressedMenu: AbstractContainerMenu? = null
    private var context: Pair<String, String>? = null
    private var connection: Any? = null
    private var failed = false

    private var live = emptyList<InventorySource>()
    private var remembered = emptyList<InventorySource>()
    private var pendingPosition: Pair<BlockPos, Long>? = null
    private var openScreen: AbstractContainerScreen<*>? = null
    private var openMenu: AbstractContainerMenu? = null
    private var openSource: InventorySource? = null
    private var previous = emptyList<ItemStack>()

    private var initialized = false

    fun initialize() {
        if (initialized) return
        initialized = true
        val root = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().resolve("spotlight/inventory-index")
        configRoot = root
        try { inventoryPrepareConfig(root); compressInactive(root) }
        catch (failure: Exception) { log.warn("Cannot prepare inventory index config; retrying on world join", failure) }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { event: net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.RightClickBlock ->
            if (event.level === client.level) pendingPosition = event.pos.immutable() to System.currentTimeMillis()
        }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { event: net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.EntityInteract ->
            if (event.level === client.level) pendingPosition = null
        }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { event: net.neoforged.neoforge.client.event.ScreenEvent.Init.Post -> observe(event.screen) }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { _: net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut -> reset() }
    }

    private fun reset() {
        epoch++
        context = null
        connection = null
        store = null
        storePath = null
        failed = false

        remembered = emptyList()
        clearLiveSources()
        status = null
        reportedItems.clear()
        configRoot?.let(::compressInactive)
    }

    private fun compressInactive(root: Path) {
        writer.execute {
            synchronized(lock) {
                try { inventoryCompressInactive(root, storePath?.parent?.fileName?.toString()) }
                catch (failure: Exception) { log.warn("Inactive inventory compression failed; originals preserved", failure) }
            }
        }
    }

    private fun clearLiveSources() {
        live = emptyList()
        suppressedMenu = null
        openScreen = null
        openMenu = null
        openSource = null
        pendingPosition = null
        previous = emptyList()
    }

    private fun ensureContext(): Boolean {
        if (client.player == null || client.level == null || client.connection == null) {
            if (context != null) reset()
            return false
        }
        val dimensionId = Spotlight.dimension()
        try {
            if (context?.second != dimensionId || connection !== client.connection) {
                val next = Spotlight.scope() to dimensionId
                if (context?.first == next.first && connection === client.connection) {
                    context = next
                    clearLiveSources()
                } else {
                    reset()
                    context = next
                    connection = client.connection
                    val root = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().resolve("spotlight/inventory-index")
                    val legacy = client.singleplayerServer?.getWorldPath(LevelResource.ROOT)?.resolve("spotlight-inventory")
                    configRoot = root
                    synchronized(lock) {
                        storePath = root.resolve(next.first).resolve("world.bin")
                        store = inventoryConfigStore(root, next.first, legacy)
                        remembered = store!!.sources
                    }
                    compressInactive(root)
                }
            }
            if (!failed) synchronized(lock) { store?.takeUnless { it.enabled }?.setEnabled(true) }
        } catch (failure: Exception) {
            failed = true
            status = "World/server inventory cache unavailable (all dimensions): ${failure.message}. Cache data preserved; live search only."
            log.warn("Cannot load inventory search cache; live indexing remains enabled", failure)
        }
        return !failed
    }

    private fun observe(screen: Screen) {
        ensureContext()
        if (screen !is AbstractContainerScreen<*> || screen is InventoryScreen || screen is CreativeModeInventoryScreen) return
        val menu = screen.menu
        if (menu !== client.player?.containerMenu || menu === client.player?.inventoryMenu) return

        if (openMenu === menu) { openScreen = screen; return }
        val dimension = context?.second ?: return
        val position = pendingPosition?.takeIf { System.currentTimeMillis() - it.second in 0..2000 }?.first
        pendingPosition = null
        val target = inventoryContainerTarget(position, menu)
        val name = screen.title.string.take(512) + when {
            target != null -> " · ${target.name}"
            position != null -> " · last interaction ${position.x}, ${position.y}, ${position.z}"
            else -> ""
        }
        openSource = InventorySource(target?.key ?: "opened:${UUID.randomUUID()}", name, target?.dimension ?: dimension,
            target?.x, target?.y, target?.z, observedAt = System.currentTimeMillis(), items = emptyList(), live = true)
        openMenu = menu
        openScreen = screen
        previous = emptyList()
        tick()
    }

    fun tick() {
        try {
            ensureContext()
            if (client.player != null) capture()
            if (status?.startsWith("Inventory update failed:") == true) status = null
        } catch (failure: Exception) {
            previous = emptyList()
            log.error("Inventory indexing failed; retrying next update", failure)
            status = "Inventory update failed: ${failure.message}. See latest.log; retrying automatically."
        }
    }

    private fun capture() {

        val player = client.player ?: return
        val dimension = context?.second ?: return
        val menu = openMenu?.takeIf { it === player.containerMenu && it !== player.inventoryMenu }
        val raw = (0 until player.inventory.containerSize.coerceAtMost(SLOT_LIMIT)).map { player.inventory.getItem(it) } +
            menu?.slots.orEmpty().filter { it.container !== player.inventory }.take(SLOT_LIMIT).map { it.item }
        if (raw.size == previous.size && raw.indices.all { ItemStack.matches(raw[it], previous[it]) } && live.isNotEmpty() &&
            (menu != null) == live.any { it.key != "player" }) return
        val now = System.currentTimeMillis()
        val inventory = snapshot((0 until player.inventory.containerSize.coerceAtMost(SLOT_LIMIT)).map { it to player.inventory.getItem(it) })
        val sources = mutableListOf(InventorySource("player", "Player inventory", dimension, observedAt = now, items = inventory, live = true))
        if (menu != null) {
            rememberMenu(menu)?.let { sources += it }
        } else {

            suppressedMenu = null
            openScreen = null
            openMenu = null
            openSource = null
        }
        live = sources
        previous = raw.map { it.copy() }
    }

    private fun rememberMenu(menu: AbstractContainerMenu): InventorySource? {
        if (connection !== client.connection || menu !== openMenu || menu !== client.player?.containerMenu ||
            menu === client.player?.inventoryMenu || openSource?.dimension != context?.second ||
            context?.second != Spotlight.dimension()) return null
        val inventory = client.player?.inventory ?: return null
        val items = snapshot(menu.slots.filter { it.container !== inventory }.take(SLOT_LIMIT).map { it.index to it.item })
        val source = openSource?.copy(items = items, observedAt = System.currentTimeMillis()) ?: return null
        if (store?.enabled == true && !failed && menu !== suppressedMenu) {
            val replaced = remembered.any { it.key != source.key && sameInventoryContainerLocation(it, source) }
            if (replaced || remembered.firstOrNull { it.key == source.key }?.items != items) {
                val saved = source.copy(live = false)
                try {
                    synchronized(lock) {
                        val target = requireNotNull(store)
                        if (replaced) target.replace(target.sources.filterNot { it.key == saved.key || sameInventoryContainerLocation(it, saved) } + saved)
                        else target.upsert(saved)
                    }
                    remembered = requireNotNull(store).sources
                } catch (failure: Exception) {
                    failed = true
                    status = "Inventory cache save failed: ${failure.message}. Previous committed data preserved; reconnect to retry."
                    log.warn("Cannot persist inventory observation", failure)
                }
            }
        }
        return source
    }


    internal fun diagnosticSummary(): String = "Inventory index: ${remembered.size} remembered / ${live.size} live sources; store ${if (store == null) "closed" else "open"}; failed=$failed"

    fun sources(): List<InventorySource> {
        tick()
        val liveKeys = live.mapTo(mutableSetOf()) { it.key }
        return live + remembered.filterNot { it.key in liveKeys }
    }


    private fun removeLegacyCaches() {
        val files = legacyInventoryCaches(requireNotNull(storePath).parent)
        for (file in files) {
            checkInventoryCachePath(file)
            Files.delete(file)
        }
    }

    fun clear() {
        ensureContext()
        check(context != null) { "Join a world first" }
        epoch++
        synchronized(lock) {
            val path = requireNotNull(storePath).toAbsolutePath()
            checkInventoryCachePath(path)
            removeLegacyCaches()
            if (failed) {
                store = InventoryIndexStore(path)
            }
            requireNotNull(store).apply {
                clear()
                if (!enabled) setEnabled(true)
            }
            failed = false
        }
        remembered = emptyList()
        suppressedMenu = openMenu
        status = "Remembered snapshots cleared for this world/server across all dimensions; reopen containers to remember again."
    }
    fun scopeToken(): Any? { ensureContext(); return context?.let { it.first to connection } }
    fun open(source: InventorySource, parent: Screen) {
        val current = sources().firstOrNull { it.key == source.key && it.live }
        check(source.live && current != null && source.dimension == context?.second && current.dimension == source.dimension) {
            "Source is stale; Spotlight never opens containers automatically"
        }
        if (source.key == "player") client.setScreen(PaletteInventoryScreen(parent, ""))
        else {
            val screen = openScreen
            check(screen != null && screen.menu === client.player?.containerMenu) { "Container is no longer open" }
            client.setScreen(screen)
        }
    }
}
