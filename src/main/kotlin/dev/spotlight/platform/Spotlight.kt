package dev.spotlight.platform

import dev.spotlight.core.Entry
import dev.spotlight.core.Preferences
import dev.spotlight.core.CommandSettings
import dev.spotlight.core.SpotlightSettings
import dev.spotlight.core.LocationStore
import dev.spotlight.core.LocationAdapter
import net.minecraft.network.chat.Component

import net.minecraft.world.level.storage.LevelResource
import java.security.MessageDigest
import java.util.UUID
import dev.spotlight.ui.SpotlightScreen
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

    @Volatile private var itemCache: Pair<Any, List<Entry>>? = null
    fun items(): List<Entry> {
        val key = Triple(BuiltInRegistries.ITEM, BuiltInRegistries.ITEM.entrySet().size, Minecraft.getInstance()?.options?.languageCode)
        itemCache?.let { if (it.first == key) return it.second }
        val entries = BuiltInRegistries.ITEM.filter { it != Items.AIR }.map { item ->
            val id = BuiltInRegistries.ITEM.getKey(item).toString()
            Entry("item:$id", ItemStack(item).hoverName.string, id, id)
        }
        itemCache = key to entries
        return entries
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
    @Volatile private var blockCache: Pair<Any, List<Entry>>? = null
    fun blocks(): List<Entry> {
        val key = Triple(BuiltInRegistries.BLOCK, BuiltInRegistries.BLOCK.entrySet().size, Minecraft.getInstance()?.options?.languageCode)
        blockCache?.let { if (it.first == key) return it.second }
        val entries = BuiltInRegistries.BLOCK.map { block ->
            val id = BuiltInRegistries.BLOCK.getKey(block).toString()
            Entry("block:$id", block.name.string, id, id)
        }
        blockCache = key to entries
        return entries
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
        val command = validatedSlash(text)
        requireNotNull(Minecraft.getInstance().connection) { "Join a world first" }.sendCommand(command)
    }

    fun dispatch(command: SpotlightCommand) {
        accessError(command)?.let { error(it) }
        command.unavailable()?.let { error(it) }
        if (command.input == CommandInput.NONE) run(command, CommandContext()) else openCommand(command.id)
    }

    fun run(command: SpotlightCommand, context: CommandContext) {
        accessError(command)?.let { error(it) }
        val before = dev.spotlight.ui.ToastManager.shown
        val screenBefore = Minecraft.getInstance().screen
        command.execute(context)
        if (dev.spotlight.ui.ToastManager.shown == before && Minecraft.getInstance().screen === screenBefore) {
            notifySpotlight("${command.title} completed")
        }
    }

    fun macroCommands(): List<SpotlightCommand> = MacroRuntime.commands()
    fun allCommands(): List<SpotlightCommand> = commands + macroCommands() + CustomCommands.commands() + serverCommands() + ClientItemStorage.kitCommands()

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

    fun serverCommands(): List<SpotlightCommand> {
        val connection = Minecraft.getInstance().connection ?: return emptyList()
        return connection.commands.root.children.mapNotNull { node ->
            val name = node.name
            if (!name.matches(Regex("[a-zA-Z0-9_:.+-]+"))) null
            else SpotlightCommand("server:$name", "/$name", "Execute server command directly via palette", unavailable = ::worldUnavailable) {
                requestedCommandId = null
                requestedQuery = "/$name "
                open()
            }
        }.sortedBy { it.title }
    }
}


fun Spotlight.loadExtensions() {
    ServiceLoader.load(SpotlightExtension::class.java, SpotlightExtension::class.java.classLoader)
        .forEach { it.registerCommands() }
}

internal fun notifySpotlight(message: String) {
    dev.spotlight.ui.ToastManager.show("Spotlight", message)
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
