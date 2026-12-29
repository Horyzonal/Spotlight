package zone.hory.spotlight.platform

import zone.hory.spotlight.core.Entry
import zone.hory.spotlight.core.Preferences
import zone.hory.spotlight.core.CommandSettings
import zone.hory.spotlight.core.SpotlightSettings
import zone.hory.spotlight.core.LocationStore
import zone.hory.spotlight.core.LocationAdapter
import net.minecraft.network.chat.Component

import net.minecraft.world.level.storage.LevelResource
import java.security.MessageDigest
import java.util.UUID
import zone.hory.spotlight.ui.SpotlightScreen
import net.neoforged.fml.loading.FMLPaths
import java.util.ServiceLoader
import net.minecraft.client.Minecraft

import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import java.util.Collections

internal fun promoteBlock(results: List<Entry>, query: String, blockId: String?): List<Entry> {
    if (query.isNotBlank() || blockId == null) return results
    val index = results.indexOfFirst { it.id == "block:$blockId" }
    if (index <= 0) return results
    return listOf(results[index]) + results.take(index) + results.drop(index + 1)
}

internal class RegistryEntriesCache<T> {
    private var context: List<Any?>? = null
    private var values: List<Pair<Any, Any>> = emptyList()
    private var rows: List<T>? = null

    fun size(): Int = rows?.size ?: 0

    @Synchronized
    fun get(context: List<Any?>, values: List<Pair<Any, Any>>, valuesByEquality: Boolean = false, build: () -> List<T>): List<T> {
        val previous = this.context
        if (previous != null && previous.size == context.size && previous.indices.all { previous[it] === context[it] } &&
            this.values.size == values.size && values.indices.all {
                this.values[it].first == values[it].first &&
                    (if (valuesByEquality) this.values[it].second == values[it].second else this.values[it].second === values[it].second)
            }) return rows!!
        return Collections.unmodifiableList(build().toList()).also { this.context = context.toList(); this.values = values.toList(); rows = it }
    }
}

enum class CommandInput { NONE, ITEM, ITEM_QUANTITY, NUMBER, ENTITY, BLOCK, LOCATION }

data class CommandAccess(
    val menuSafe: Boolean = false,
    val minPermission: Int = 0,
    val gamemode: net.minecraft.world.level.GameType? = null,
)

data class CommandContext(val itemId: String? = null, val quantity: Int = 1, val text: String = "")

data class SpotlightCommand(
    val id: String,
    val title: String,
    val description: String = "",
    val input: CommandInput = CommandInput.NONE,
    val unavailable: () -> String? = { null },
    val access: CommandAccess = CommandAccess(),
    val execute: (CommandContext) -> Unit,
)

fun interface SpotlightExtension {
    fun registerCommands()
}

object Spotlight {
    private val registeredCommands = mutableListOf<SpotlightCommand>()
    val commands: List<SpotlightCommand> = Collections.unmodifiableList(registeredCommands)
    private val savedPreferences by lazy {
        Preferences(FMLPaths.CONFIGDIR.get().resolve("spotlight.properties"))
    }

    fun register(command: SpotlightCommand) {
        require(ResourceLocation.tryParse(command.id) != null && ':' in command.id) { "Command ID must be namespaced: ${command.id}" }
        require(command.title.isNotBlank()) { "Command title must not be blank" }
        require(commands.none { it.id == command.id }) { "Duplicate Spotlight command: ${command.id}" }
        registeredCommands.add(command)
    }

    internal fun registryCacheSummary(): String = "Registry caches: ${itemCache.size()} items / ${blockCache.size()} blocks"
    private val itemCache = RegistryEntriesCache<Entry>()
    fun items(): List<Entry> {
        val registry = BuiltInRegistries.ITEM
        val client: Minecraft? = Minecraft.getInstance()
        return itemCache.get(listOf(registry, net.minecraft.locale.Language.getInstance(), client?.resourceManager, client?.connection),
            registry.entrySet().map { it.key to it.value }) {
            registry.filter { it != Items.AIR }.map { item ->
                val id = registry.getKey(item).toString()
                val stack = ItemStack(item)
                Entry("item:$id", stack.hoverName.string, id, id, ItemFacts.searchMetadata(stack))
            }
        }
    }

    fun stack(id: String): ItemStack {
        val key = requireNotNull(ResourceLocation.tryParse(id)) { "Invalid item ID: $id" }
        require(BuiltInRegistries.ITEM.containsKey(key)) { "Unknown item: $id" }
        val item = requireNotNull(BuiltInRegistries.ITEM.get(key)) { "Unknown item: $id" }
        require(item != Items.AIR) { "Air is not an item action target" }
        return ItemStack(item)
    }

    private val savedSettings by lazy { loadStore("commands", ::CommandSettings) }
    private val savedLocations by lazy { loadStore("locations", ::LocationStore) }
    var requestedCommandId: String? = null

    var requestedQuery: String? = null

    var spotlightSettings: SpotlightSettings? = null
        internal set
    var spotlightSettingsError: String? = null
        private set

    internal fun initializeSpotlightSettings() {
        try {
            spotlightSettings = SpotlightSettings(FMLPaths.CONFIGDIR.get().resolve("spotlight/settings.properties"))
        } catch (failure: Exception) {
            spotlightSettingsError = "Cannot load Spotlight settings: ${failure.message}. Original preserved."
            notifySpotlight(spotlightSettingsError!!)
        }
    }

    fun settings(): CommandSettings = savedSettings

    fun builtinAlias(text: String): String? = builtInAliases[text.trim().lowercase(java.util.Locale.ROOT)]
    fun resolveAlias(text: String): String? = fallbackAlias(text, settings().aliases)
    fun commandAliases(commandId: String): List<String> = aliasesForCommand(commandId, settings().aliases)
    fun resolveCommandAlias(query: String): SpotlightCommand? = resolveAlias(query)?.let { id ->
        allCommands().firstOrNull { it.id == id }
    }
    fun locations(): LocationStore = savedLocations
    fun entities(): List<Entry> = entityEntries()
    private val blockCache = RegistryEntriesCache<Entry>()
    fun blocks(): List<Entry> {
        val registry = BuiltInRegistries.BLOCK
        val client: Minecraft? = Minecraft.getInstance()
        return blockCache.get(listOf(registry, net.minecraft.locale.Language.getInstance(), client?.resourceManager, client?.connection),
            registry.entrySet().map { it.key to it.value }) {
            registry.map { block ->
                val id = registry.getKey(block).toString()
                Entry("block:$id", block.name.string, id, id, ItemFacts.searchMetadata(id, block))
            }
        }
    }
    internal fun targetedBlockId(): String? {
        val client = Minecraft.getInstance()
        val hit = client.hitResult as? net.minecraft.world.phys.BlockHitResult ?: return null
        if (hit.type != net.minecraft.world.phys.HitResult.Type.BLOCK) return null
        val level = client.level ?: return null
        val pos = hit.blockPos
        val chunk = level.chunkSource.getChunk(pos.x shr 4, pos.z shr 4, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false) ?: return null
        return BuiltInRegistries.BLOCK.getKey(chunk.getBlockState(pos).block).toString()
    }

    fun locationEntries(): List<Entry> = if (worldUnavailable() != null) emptyList() else locations().list(scope()).map {
        Entry("location:${it.id}", it.name, "${it.dimension} · ${it.x}, ${it.y}, ${it.z}", it.id)
    }

    fun scope(): String {
        val client = Minecraft.getInstance()
        check(worldUnavailable() == null) { "Join a world first" }
        val identity = client.singleplayerServer?.let {
            "world:" + it.getWorldPath(LevelResource.ROOT).toRealPath().toString()
        } ?: "server:" + requireNotNull(client.currentServer) { "Server identity unavailable" }.ip.trim().lowercase(java.util.Locale.ROOT)
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun dimension(): String = requireNotNull(Minecraft.getInstance().level) { "Join a world first" }.dimension().location().toString()

    fun executeSlash(text: String) {
        validatedSlash(text)
        val command = validatedSlash(CommandSuggestions.executionText(text))
        requireNotNull(Minecraft.getInstance().connection) { "Join a world first" }.sendCommand(command)
    }

    fun dispatch(command: SpotlightCommand) {
        accessError(command)?.let { error(it) }
        command.unavailable()?.let { error(it) }
        if (command.input == CommandInput.NONE) run(command, CommandContext()) else openCommand(command.id)
    }

    fun run(command: SpotlightCommand, context: CommandContext) {
        accessError(command)?.let { error(it) }
        val before = zone.hory.spotlight.ui.ToastManager.shown
        val screenBefore = Minecraft.getInstance().screen
        try {
            command.execute(context)
            DiagnosticCounters.command(true)
        } catch (failure: Exception) {
            DiagnosticCounters.command(false)
            throw failure
        }
        if (zone.hory.spotlight.ui.ToastManager.shown == before && Minecraft.getInstance().screen === screenBefore) {
            notifySpotlight("${command.title} completed")
        }
    }

    fun macroCommands(): List<SpotlightCommand> = if (SafeMode.active) emptyList() else MacroRuntime.commands()
    fun allCommands(): List<SpotlightCommand> = Collections.unmodifiableList(
        (commands + macroCommands() + (if (SafeMode.active) emptyList() else CustomCommands.commands()) + serverCommands() + ClientItemStorage.kitCommands()).toList()
    )

    fun openCommand(id: String) {
        val command = allCommands().firstOrNull { it.id == id } ?: error("Unknown command: $id")
        if (id.startsWith("server:") || id.startsWith("macro:")) {
            command.unavailable()?.let { error(it) }
            run(command, CommandContext())
        } else {
            requestedCommandId = id
            open()
        }
    }

    fun registerLocationAdapter(adapter: LocationAdapter) = LocationAdapters.register(adapter)
    fun syncLocations(): String = LocationAdapters.sync()
    fun locationSyncStatus(): String = LocationAdapters.status()

    fun preferences(): Preferences = savedPreferences

    fun inMenu(): Boolean = Minecraft.getInstance().player == null

    fun accessError(command: SpotlightCommand): String? {
        if (SafeMode.blocked(command.id)) return "Custom commands and macros are disabled in safe mode"
        val client = Minecraft.getInstance()
        val access = command.access
        val player = client.player
        // 1.21.1 has no server.permissions API; LocalPlayer syncs its op level via entity events 24..28,
        // so Entity.hasPermissions is the client-side equivalent of Permission.HasCommandLevel.
        val granted = access.minPermission <= 0 || player?.hasPermissions(access.minPermission) == true
        return accessReason(access, player == null, granted, client.gameMode?.playerMode)
    }

    @JvmOverloads
    fun open(parent: Screen? = Minecraft.getInstance().screen, openedByKey: Boolean = false) {
        Minecraft.getInstance()!!.setScreen(SpotlightScreen(parent, openedByKey))
    }

    private var serverCommandConnection: Any? = null
    private var serverCommandTree: Any? = null
    private var serverCommandRows: List<SpotlightCommand> = emptyList()

    fun serverCommands(): List<SpotlightCommand> {
        val connection = Minecraft.getInstance().connection ?: run {
            serverCommandConnection = null
            serverCommandTree = null
            serverCommandRows = emptyList()
            return emptyList()
        }
        val dispatcher = connection.commands
        if (serverCommandConnection === connection && serverCommandTree === dispatcher) return serverCommandRows
        return Collections.unmodifiableList(dispatcher.root.children.mapNotNull { node ->
            val name = node.name
            if (!name.matches(Regex("[a-zA-Z0-9_:.+-]+"))) null
            else SpotlightCommand("server:$name", "/$name", "Execute server command directly via palette", unavailable = ::worldUnavailable) {
                requestedCommandId = null
                requestedQuery = "/$name "
                open()
            }
        }.sortedBy { it.title }).also { serverCommandConnection = connection; serverCommandTree = dispatcher; serverCommandRows = it }
    }
}


fun Spotlight.loadExtensions() {
    ServiceLoader.load(SpotlightExtension::class.java, SpotlightExtension::class.java.classLoader)
        .forEach { it.registerCommands() }
}

internal fun notifySpotlight(message: String) {
    zone.hory.spotlight.ui.ToastManager.show("Spotlight", message)
}

private fun <T> loadStore(name: String, create: (java.nio.file.Path) -> T): T {
    val directory = FMLPaths.CONFIGDIR.get()
    return try { create(directory.resolve("spotlight-$name.dat")) } catch (failure: Exception) {
        notifySpotlight("Cannot load $name: ${failure.message}. Original preserved; recovery store used.")
        create(directory.resolve("spotlight-$name-recovery-${UUID.randomUUID()}.dat"))
    }
}

internal val builtInAliases: Map<String, String> = Collections.unmodifiableMap(linkedMapOf(
    "gms" to "spotlight:gamemode_survival", "gm0" to "spotlight:gamemode_survival",
    "gmc" to "spotlight:gamemode_creative", "gm1" to "spotlight:gamemode_creative",
    "gma" to "spotlight:gamemode_adventure", "gm2" to "spotlight:gamemode_adventure",
    "gmsp" to "spotlight:gamemode_spectator", "gm3" to "spotlight:gamemode_spectator",
))


internal fun fallbackAlias(text: String, user: Map<String, String>): String? {
    val token = text.trim().lowercase(java.util.Locale.ROOT)
    return user.entries.firstOrNull { it.value == token }?.key ?: Spotlight.builtinAlias(token)
}

internal fun aliasesForCommand(commandId: String, user: Map<String, String>): List<String> =
    (listOfNotNull(user[commandId]) + builtInAliases.filter { (alias, id) ->
        id == commandId && alias !in user.values
    }.keys).distinct()

internal fun worldUnavailable(): String? =
    if (Minecraft.getInstance().player == null || Minecraft.getInstance().connection == null) "Join a world first" else null

internal fun accessReason(
    access: CommandAccess,
    inMenu: Boolean,
    permissionGranted: Boolean,
    currentGamemode: net.minecraft.world.level.GameType?,
): String? = when {
    inMenu -> if (access.menuSafe) null else "Only available in a world"
    access.minPermission > 0 && !permissionGranted -> "Requires permission level ${access.minPermission}"
    access.gamemode != null && currentGamemode != access.gamemode -> "Requires ${access.gamemode.name.lowercase()} mode"
    else -> null
}
