package zone.hory.spotlight.platform

import net.minecraft.client.Minecraft
import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.world.Difficulty
import net.minecraft.world.level.GameType
import net.minecraft.world.effect.MobEffect
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.ai.attributes.Attribute
import net.minecraft.world.item.Item
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.gamerules.GameRule

internal val selectionRegistries = mapOf(
    SelectionKind.ITEMS to "item", SelectionKind.ATTRIBUTES to "attribute",
    SelectionKind.ENTITY_TYPES to "entity_type", SelectionKind.DAMAGE_TYPES to "damage_type",
    SelectionKind.EFFECTS to "mob_effect", SelectionKind.ENCHANTMENTS to "enchantment",
    SelectionKind.BIOMES to "worldgen/biome", SelectionKind.GAMERULES to "game_rule",
    SelectionKind.STRUCTURES to "worldgen/structure", SelectionKind.PARTICLES to "particle_type",
    SelectionKind.SOUNDS to "sound_event", SelectionKind.BLOCKS to "block",
    SelectionKind.FEATURES to "worldgen/configured_feature", SelectionKind.FUNCTIONS to "function",
    SelectionKind.ADVANCEMENTS to "advancement", SelectionKind.RECIPES to "recipe",
    SelectionKind.LOOT_TABLES to "loot_table", SelectionKind.PREDICATES to "predicate",
    SelectionKind.ITEM_MODIFIERS to "item_modifier"
)

internal object CommandCatalog {
    private fun registries(): List<Registry<*>> {
        val access = Minecraft.getInstance().connection?.registryAccess()
        return (access?.registries()?.map { it.value() }?.toList().orEmpty() +
            BuiltInRegistries.REGISTRY.toList()).distinctBy { it.key().identifier() }
    }

    fun registry(id: String): Registry<*>? = registries().firstOrNull {
        it.key().identifier().toString() == if (':' in id) id else "minecraft:$id"
    }

    private data class EntriesKey(val registry: Registry<*>, val kind: SelectionKind)
    private val entriesCache = HashMap<EntriesKey, RegistryEntriesCache<CommandSuggestion>>()
    private val tagEntriesCache = HashMap<EntriesKey, RegistryEntriesCache<CommandSuggestion>>()
    private val catalogCache = HashMap<SelectionKind, RegistryEntriesCache<CommandSuggestion>>()
    private val sortedCatalogCache = HashMap<SelectionKind, SortedEntriesCache<CommandSuggestion>>()
    private var connection: Any? = null

    @Synchronized
    fun entries(registry: Registry<*>, kind: SelectionKind, tags: Boolean = false): List<CommandSuggestion> {
        val client: Minecraft? = Minecraft.getInstance()
        if (connection !== client?.connection) {
            entriesCache.clear()
            tagEntriesCache.clear()
            catalogCache.clear()
            sortedCatalogCache.clear()
            connection = client?.connection
        }
        val key = EntriesKey(registry, kind)
        val cache = (if (tags) tagEntriesCache else entriesCache).getOrPut(key) { RegistryEntriesCache() }
        val context = listOf(registry, net.minecraft.locale.Language.getInstance(), client?.resourceManager, client?.connection)
        return if (tags) registry.tags.use { source ->
            cache.getFrom(context, source.iterator(), { it.key() }, { it }) { buildEntries(registry, kind, tags) }
        } else cache.getFrom(context, registry.entrySet().iterator(), { it.key }, { it.value }) {
            buildEntries(registry, kind, tags)
        }
    }

    private fun buildEntries(registry: Registry<*>, kind: SelectionKind, tags: Boolean): List<CommandSuggestion> {
        val started = SearchDiagnostics.start()
        val rows = if (tags) registry.tags.map {
            val id = "#${it.key().location()}"
            entry(id, id, registry.key().identifier().toString(), SelectionKind.TAGS)
        }.toList() else registry.entrySet().map { (key, value) ->
            val id = key.identifier().toString()
            val title = when (value) {
                is Item -> Component.translatable(value.descriptionId).string
                is Block -> value.name.string
                is EntityType<*> -> value.description.string
                is MobEffect -> value.displayName.string
                is Attribute -> Component.translatable(value.descriptionId).string
                is Enchantment -> value.description().string
                is GameRule<*> -> Component.translatable(value.descriptionId).string
                else -> id
            }
            val detail = if (value is GameRule<*>) "$id · ${value.valueClass().simpleName}" else id
            entry(id, title, detail, kind, if (kind in setOf(SelectionKind.ITEMS, SelectionKind.EFFECTS, SelectionKind.ENTITY_TYPES)) id else null)
        }
        SearchDiagnostics.record(SearchDiagnostics.Stage.CATALOG_ENTRIES, started, output = rows.size)
        return rows
    }

    @Synchronized
    fun catalog(kind: SelectionKind): List<CommandSuggestion> {
        val client = Minecraft.getInstance()
        check(client.isSameThread) { "CommandSuggestions.catalog must run on client thread" }
        val started = SearchDiagnostics.start()
        if (kind == SelectionKind.TAGS || kind in selectionRegistries) {
            val rows = buildCatalog(kind, client)
            SearchDiagnostics.record(SearchDiagnostics.Stage.CATALOG, started, output = rows.size)
            return rows
        }
        val rows = catalogCache.getOrPut(kind) { RegistryEntriesCache() }.get(
            listOf(net.minecraft.locale.Language.getInstance(), client.resourceManager, client.connection,
                if (kind == SelectionKind.PLAYERS) client.player?.uuid else null),
            when (kind) {
                SelectionKind.PLAYERS -> client.connection?.onlinePlayers?.map { it.profile.id() to it.profile.name() }.orEmpty()
                SelectionKind.ADVANCEMENTS -> client.connection?.advancements?.tree()?.nodes()?.map { it.holder().id() to it }.orEmpty()
                SelectionKind.SOUNDS -> client.soundManager.availableSounds.map { it to it }
                SelectionKind.DIMENSIONS -> client.connection?.levels()?.map { it.identifier() to it }.orEmpty()
                else -> emptyList()
            },
            valuesByEquality = kind == SelectionKind.PLAYERS
        ) { buildCatalog(kind, client) }
        SearchDiagnostics.record(SearchDiagnostics.Stage.CATALOG, started, output = rows.size)
        return rows
    }

    private fun buildCatalog(kind: SelectionKind, client: Minecraft): List<CommandSuggestion> {
        val rows = when (kind) {
            SelectionKind.PLAYERS -> client.connection?.onlinePlayers?.map {
                val profile = it.profile
                entry(profile.name(), profile.name(), "${profile.id()}${if (profile.id() == client.player?.uuid) " · me" else ""}", kind, profile.id().toString())
            }.orEmpty()
            SelectionKind.ENTITIES -> listOf(
                entry("@s", "Me", "Executing entity", kind), entry("@a", "Everyone", "All players", kind),
                entry("@p", "Nearest player", "Nearest player", kind), entry("@r", "Random player", "Random player", kind),
                entry("@e", "All entities", "Entity selector", kind),
                entry("@n", "Nearest entity", "Nearest entity", kind)
            )
            SelectionKind.ADVANCEMENTS -> client.connection?.advancements?.tree()?.nodes()?.map {
                val holder = it.holder()
                entry(holder.id().toString(), net.minecraft.advancements.Advancement.name(holder).string,
                    "Client-known advancement · ${holder.id()}", kind)
            }.orEmpty()
            SelectionKind.SOUNDS -> client.soundManager.availableSounds.map {
                entry(it.toString(), it.toString(), "Loaded sound resource", kind)
            }
            SelectionKind.DIFFICULTIES -> Difficulty.values().map { entry(it.serializedName, it.displayName.string, "", kind) }
            SelectionKind.GAMEMODES -> GameType.values().map { entry(it.serializedName, it.longDisplayName.string, "", kind) }
            SelectionKind.DIMENSIONS -> client.connection?.levels()?.map { entry(it.identifier().toString(), it.identifier().toString(), "", kind) }.orEmpty()
            SelectionKind.TAGS -> registries().flatMap { entries(it, kind, tags = true) }
            SelectionKind.TIMES -> listOf("day", "noon", "night", "midnight").map { entry(it, it, "Time preset", kind) }
            SelectionKind.WEATHERS -> listOf("clear", "rain", "thunder").map { entry(it, it, "Weather", kind) }

            SelectionKind.IP -> emptyList()

            SelectionKind.RECIPES -> registry("recipe")?.let { entries(it, kind) }.orEmpty()
            else -> selectionRegistries[kind]?.let { registry(it) }?.let { entries(it, kind) }.orEmpty()
        }
        return sortedCatalogCache.getOrPut(kind) { SortedEntriesCache { it.value } }.get(rows)
    }

    private fun entry(value: String, title: String, detail: String, kind: SelectionKind, icon: String? = null) =
        CommandSuggestion(value, title, detail, 0, 0, kind, icon)
}
