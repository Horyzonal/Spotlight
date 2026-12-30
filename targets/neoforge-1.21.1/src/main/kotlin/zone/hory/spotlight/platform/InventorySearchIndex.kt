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

internal fun indexedInventoryItem(slot: Int, stack: ItemStack,
    registries: net.minecraft.core.HolderLookup.Provider? = Minecraft.getInstance().connection?.registryAccess(),
): IndexedInventoryItem? {
    if (stack.isEmpty) return null
    fun canonical(tag: Tag): String = when (tag) {
        is CompoundTag -> tag.allKeys.sorted().joinToString(prefix = "{", postfix = "}") {
            "${net.minecraft.nbt.StringTag.valueOf(it)}:${canonical(requireNotNull(tag.get(it)))}"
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

    private val writer = InventoryWriter(::sameInventoryContainerLocation)
    private var lastObservation: InventorySource? = null
    private var store: InventoryIndexStore? = null
    @Volatile private var storePath: Path? = null
    private var configRoot: Path? = null
    private var suppressedMenu: AbstractContainerMenu? = null
    private var context: Pair<String, String>? = null
    private var connection: Any? = null
    private var failed = false
    private var worldRoot: Path? = null
    private var legacyRoots = emptyList<Path>()
    private var hasLegacy = false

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

        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { event: net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.RightClickBlock ->
            if (event.level === client.level) pendingPosition = event.pos.immutable() to System.currentTimeMillis()
        }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { event: net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.EntityInteract ->
            if (event.level === client.level) pendingPosition = null
        }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { event: net.neoforged.neoforge.client.event.ScreenEvent.Init.Post -> observe(event.screen) }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { _: net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut -> reset() }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener { _: net.neoforged.neoforge.event.GameShuttingDownEvent -> writer.stop() }
    }

    private fun invalidateWrites() {
        writer.invalidate()
        lastObservation = null
    }

    private fun reset() {
        invalidateWrites()
        context = null
        connection = null
        store = null
        storePath = null
        failed = false

        remembered = emptyList()
        clearLiveSources()
        status = null
        reportedItems.clear()
        worldRoot = null
        legacyRoots = emptyList()
        hasLegacy = false
    }


    private fun clearLiveSources() {
        live = emptyList()
        suppressedMenu = null
        openScreen = null
        openMenu = null
        openSource = null
        lastObservation = null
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
                    configRoot = root
                    worldRoot = client.singleplayerServer?.getWorldPath(LevelResource.ROOT)?.toAbsolutePath()?.normalize()
                    legacyRoots = listOfNotNull(root.resolve(next.first), worldRoot?.resolve("spotlight-inventory"))

                    val scope = worldRoot?.let { readInventoryWorldId(it)?.let(::inventoryWorldScope) }
                        ?: if (worldRoot == null) inventoryServerScope(next.first) else null
                    synchronized(writer) {
                        storePath = scope?.let { root.resolve(it).resolve("world.bin") }
                        store = storePath?.let { path ->
                            inventoryFilePath(path)
                            if (Files.exists(path, NOFOLLOW_LINKS) || Files.exists(path.resolveSibling("world.bin.gz"), NOFOLLOW_LINKS))
                                InventoryIndexStore(path) else null
                        }
                        remembered = store?.sources.orEmpty()
                    }
                    try {
                        hasLegacy = legacyRoots.any(::inventoryLegacyAvailable)
                    } catch (failure: Exception) {
                        status = "Legacy import unavailable: ${failure.message}. Current history is unaffected."
                        log.warn("Cannot inspect legacy inventory history", failure)
                    }
                }
            }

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
        lastObservation = null
        previous = emptyList()
        tick()
    }

    fun tick() {
        try {
            ensureContext()
            acceptWrites()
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
            lastObservation = null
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
        val target = store
        if (target?.enabled == true && !failed && menu !== suppressedMenu && lastObservation?.items != items) {
            // A new menu always records one observation, even if its stacks match an earlier visit.
            val saved = source.copy(live = false)
            if (writer.submit(target, saved)) lastObservation = saved
            else {
                status = "Inventory writer busy. Reopen this container to save it; earlier snapshots are unchanged."
            }
        }
        return source
    }

    private fun acceptWrites() {
        val result = writer.poll() ?: return
        remembered = result.sources
        if (result.error != null) status = result.error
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
            inventoryFilePath(file)
            Files.delete(file)
        }
    }

    fun needsRecovery(): Boolean = failed && storePath != null

    fun clear(recover: Boolean = false) {
        ensureContext()
        check(context != null) { "Join a world first" }
        check(!failed || recover && needsRecovery()) { "Cannot clear an unavailable cache. Check its path and reconnect." }
        check(!recover || needsRecovery()) { "Cache state changed; confirm again" }
        invalidateWrites()
        synchronized(writer) {
            val path = storePath?.toAbsolutePath()
            if (path == null) {
                remembered = emptyList()
                suppressedMenu = openMenu
                status = "No remembered snapshots; recording remains off. Legacy history is unchanged."
                return
            }
            inventoryFilePath(path)
            if (recover) {
                val backup = inventoryQuarantine(requireNotNull(configRoot), path)
                store = null
                failed = false
                remembered = emptyList()
                suppressedMenu = openMenu
                status = "Recording off. Unreadable history preserved in ${backup.fileName} under spotlight/inventory-index."
                return
            }
            removeLegacyCaches()
            store?.clear()
            failed = false
        }
        remembered = emptyList()
        suppressedMenu = openMenu
        status = if (store?.enabled == true)
            "Remembered snapshots cleared across all dimensions; reopen containers to remember again."
        else "Remembered snapshots cleared across all dimensions; recording remains off. Legacy history is unchanged."
    }
    fun historyEnabled(): Boolean { ensureContext(); return !failed && store?.enabled == true }

    fun legacyAvailable(): Boolean { ensureContext(); return hasLegacy }

    private fun consentPath(): Path {
        check(context != null && !failed) { "Inventory cache unavailable; reconnect before changing recording" }
        storePath?.let { return it }
        val root = requireNotNull(configRoot)
        val scope = worldRoot?.let { inventoryWorldScope(createInventoryWorldId(it)) }
            ?: inventoryServerScope(requireNotNull(context).first)
        return root.resolve(scope).resolve("world.bin").also { storePath = it }
    }

    fun setHistoryEnabled(enabled: Boolean) {
        ensureContext()
        check(context != null && !failed) { "Join a world with an available inventory cache first" }
        invalidateWrites()
        synchronized(writer) {
            if (enabled) {
                val path = consentPath()
                val target = store ?: InventoryIndexStore(path)
                target.setEnabled(true)
                store = target
            } else store?.setEnabled(false)
            remembered = store?.sources.orEmpty()
        }
        previous = emptyList()
        suppressedMenu = null
        status = if (enabled) "Recording enabled for this world/server; only opened containers are remembered."
            else "Recording off; existing history retained and searchable. Use Clear to delete snapshots."
    }

    fun importLegacy() {
        ensureContext()
        check(!historyEnabled()) { "Disable recording before importing legacy history" }
        check(hasLegacy) { "No legacy inventory history found" }
        invalidateWrites()
        synchronized(writer) {
            val path = consentPath()
            store = inventoryImportLegacy(requireNotNull(configRoot), path.parent.fileName.toString(), legacyRoots)
            remembered = requireNotNull(store).sources
        }
        status = "Legacy snapshots imported; recording remains off. Originals retained; enable recording separately."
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
