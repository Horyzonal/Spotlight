package zone.hory.spotlight.platform

import zone.hory.spotlight.commands.creativePlan
import zone.hory.spotlight.commands.chunkInfo
import com.mojang.serialization.JsonOps
import zone.hory.spotlight.core.ColoredRun
import zone.hory.spotlight.core.StyledText
import zone.hory.spotlight.core.TextStyle
import net.minecraft.network.chat.ComponentSerialization
import zone.hory.spotlight.core.Entry
import zone.hory.spotlight.core.Fuzzy
import zone.hory.spotlight.core.LocationStore
import zone.hory.spotlight.core.CommandSettings
import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.storage.LevelData
import java.nio.file.Files
import zone.hory.spotlight.ui.fillModes
import zone.hory.spotlight.ui.fillModeHelp
import zone.hory.spotlight.ui.cloneMasks
import zone.hory.spotlight.ui.cloneModes
import zone.hory.spotlight.ui.uuidEntries
import zone.hory.spotlight.ui.pingEntries
import zone.hory.spotlight.ui.fluctuatingVisualPing
import zone.hory.spotlight.ui.visualPacketCycle
import zone.hory.spotlight.ui.visualPacketProgress
import zone.hory.spotlight.ui.emojiEntries
import java.util.UUID
import net.minecraft.SharedConstants
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.server.Bootstrap
import net.minecraft.server.packs.PackType
import net.minecraft.server.packs.resources.MultiPackResourceManager
import net.minecraft.tags.TagLoader
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items


internal object PlatformCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        LookActionsCheck.main(emptyArray())
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val animationChoices = zone.hory.spotlight.core.NbtCompletion.complete("{type:", 0, ItemNbtEditor.animationShape()).map { it.value }
        check(animationChoices.toSet() == net.minecraft.world.item.SwingAnimationType.values().map {
            net.minecraft.nbt.StringTag.valueOf(it.serializedName).toString()
        }.toSet())
        check(BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(net.minecraft.core.component.DataComponents.SWING_ANIMATION).toString() == "minecraft:swing_animation")
        for (choice in animationChoices) {
            val tag = net.minecraft.nbt.TagParser.parseCompoundFully("{type:$choice,duration:6}")
            net.minecraft.world.item.component.SwingAnimation.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, tag).getOrThrow()
        }
        check(chatTimestampNeeded(null, 0))
        check(!chatTimestampNeeded(1_000, 2_000))
        check(chatTimestampNeeded(1_000, 301_000))
        zone.hory.spotlight.ui.SoundMenuCheck.main(emptyArray())
        zone.hory.spotlight.ui.CurrentSongCheck.run()
        val registries = VanillaRegistries.createLookup()
        val nbtOps = registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE)
        val rawItem = """{id:"minecraft:stone",count:1,components:{"minecraft:custom_data":{flag:true}}}"""
        ItemNbtInputGuard.validate(rawItem)
        val nbtStack = ItemStack.CODEC.parse(nbtOps, net.minecraft.nbt.TagParser.parseCompoundFully(rawItem)).getOrThrow()
        ItemStack.validateStrict(nbtStack).getOrThrow()
        check(nbtStack.`is`(Items.STONE) && nbtStack.count == 1)
        val encodedItem = ItemStack.CODEC.encodeStart(nbtOps, nbtStack).getOrThrow().toString()
        check(ItemStack.matches(nbtStack, ItemStack.CODEC.parse(nbtOps,
            net.minecraft.nbt.TagParser.parseCompoundFully(encodedItem)).getOrThrow()))
        check(runCatching { net.minecraft.nbt.TagParser.parseCompoundFully("$rawItem trailing") }.isFailure)
        val booleanShape = requireNotNull(NbtSuggestions.componentShape(net.minecraft.core.component.TypedDataComponent(
            net.minecraft.core.component.DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true), registries))
        check(booleanShape.type == "boolean")
        check(zone.hory.spotlight.core.NbtCompletion.complete("", 0, booleanShape).map { it.value } == listOf("false", "true", "0b", "1b"))
        for (animation in net.minecraft.world.item.ItemUseAnimation.values()) {
            val tag = net.minecraft.nbt.StringTag.valueOf(animation.serializedName)
            check(net.minecraft.world.item.ItemUseAnimation.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, tag).getOrThrow() == animation)
        }

        val formatted = StyledText(listOf(ColoredRun("red\n", 0xFF0000), ColoredRun("blue\n\n", 0x0000FF)),
            TextStyle(bold = true, italic = false, underlined = true, strikethrough = true, obfuscated = true))
        val component = CreativeText.component(formatted)
        check(component.string == "red\nblue\n\n")
        check(component.style.isBold && !component.style.isItalic && component.style.isUnderlined &&
            component.style.isStrikethrough && component.style.isObfuscated)
        check(component.siblings.map { it.style.color!!.value } == listOf(0xFF0000, 0x0000FF))
        val ops = registries.createSerializationContext(JsonOps.INSTANCE)
        val encoded = ComponentSerialization.CODEC.encodeStart(ops, component).getOrThrow()
        check(ComponentSerialization.CODEC.parse(ops, encoded).getOrThrow() == component)
        val lines = CreativeText.loreLines(formatted)
        check(lines.map { it.string } == listOf("red", "blue", "", ""))
        check(lines.all { it.style == component.style })
        check(lines[0].siblings.single().style.color!!.value == 0xFF0000)
        check(lines[1].siblings.single().style.color!!.value == 0x0000FF)
        val mixed = CreativeText.loreLines(StyledText(listOf(ColoredRun("a", 1), ColoredRun("b\nc", 2))))
        check(mixed.map { it.string } == listOf("ab", "c"))
        check(mixed[0].siblings.map { it.style.color!!.value } == listOf(1, 2))
        check(CreativeText.loreLines(StyledText(emptyList())).single().string.isEmpty())
        check(CreativeText.loreLines(StyledText(listOf(ColoredRun("\n".repeat(255), 0)))).size == 256)
        check(runCatching { CreativeText.loreLines(StyledText(listOf(ColoredRun("\n".repeat(256), 0)))) }.isFailure)
        CreativeText.validateTextSize(lines, registries)
        val oversized = StyledText(List(4096) { ColoredRun("x", it) })
        check(runCatching { CreativeText.validateTextSize(listOf(CreativeText.component(oversized)), registries) }.isFailure)
        val command = SpotlightCommand("check:registry", "Registry check") {}
        Spotlight.register(command)
        check(Spotlight.commands == listOf(command))
        check(runCatching { Spotlight.register(command) }.isFailure)
        check(runCatching { (Spotlight.commands as MutableList<SpotlightCommand>).clear() }.isFailure)
        check(Spotlight.commands == listOf(command))
        check(CommandContext().text == "")
        check(!SpotlightClient.shouldReplaceCommandKey())
        val hotkeys = (('A'..'Z') + ('0'..'9')).map { it.toString() } + (1..25).map { "F$it" } +
            listOf("SPACE", "TAB", "ENTER", "ESCAPE", "BACKSPACE", "DELETE", "INSERT", "HOME", "END",
                "PAGEUP", "PAGEDOWN", "UP", "DOWN", "LEFT", "RIGHT", "MINUS", "EQUAL", "LEFT_BRACKET",
                "RIGHT_BRACKET", "BACKSLASH", "SEMICOLON", "APOSTROPHE", "GRAVE_ACCENT", "COMMA", "PERIOD",
                "SLASH", "CAPS_LOCK", "SCROLL_LOCK", "NUM_LOCK", "PRINT_SCREEN", "PAUSE", "KP_DECIMAL",
                "KP_DIVIDE", "KP_MULTIPLY", "KP_SUBTRACT", "KP_ADD", "KP_ENTER", "KP_EQUAL") + (0..9).map { "KP_$it" }
        hotkeys.forEach { check(hotkeyCode(it) != null) { "Unsupported hotkey: $it" } }
        check(hotkeyCode("PAGEUP") == com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP)
        check(hotkeyCode("KP_ENTER") == com.mojang.blaze3d.platform.InputConstants.KEY_NUMPADENTER)
        check(hotkeyCode("KP_DECIMAL") == org.lwjgl.glfw.GLFW.GLFW_KEY_KP_DECIMAL)
        check(hotkeyCode("UNSUPPORTED") == null)
        zone.hory.spotlight.core.SpotlightSettingsCheck.main(emptyArray())
        check(Spotlight.requestedQuery == null)
        Spotlight.requestedQuery = "/seed "
        check(Spotlight.requestedQuery == "/seed ")
        Spotlight.requestedQuery = null
        check(CommandInput.entries.containsAll(listOf(CommandInput.NUMBER, CommandInput.ENTITY, CommandInput.BLOCK, CommandInput.LOCATION)))
        check(validatedSlash("/time set day") == "time set day")
        check(validatedSlash("/" + "x".repeat(32767)).length == 32767)
        for (text in listOf("", "/", "//tp", "tp", "/say hi\nstop", "/say hi\rstop", "/say\u0000hi", "/" + "x".repeat(32768))) {
            check(runCatching { validatedSlash(text) }.isFailure) { "Accepted invalid slash text" }
        }
        val cache = RegistryEntriesCache<Any>()
        val language = Any()
        val resource = Any()
        val connection = Any()
        val value = Any()
        fun cached(lang: Any = language, resources: Any = resource, conn: Any = connection, id: String = "one", item: Any = value) =
            cache.get(listOf(lang, resources, conn), listOf(id to item)) { listOf(Any()) }
        val original = cached()
        check(cached() === original && cached()[0] === original[0])
        check(cached(lang = Any()) !== original)
        check(cached(resources = Any()) !== cached())
        check(cached(conn = Any()) !== cached())
        check(cached(id = "two") !== cached())
        check(cached(item = Any()) !== cached())
        val playerName = String(charArrayOf('p', 'l', 'a', 'y', 'e', 'r'))
        val identityRows = cached(item = playerName)
        check(cached(item = String(playerName.toCharArray())) !== identityRows)
        val playerCache = RegistryEntriesCache<Any>()
        fun cachedPlayer(name: String) = playerCache.get(listOf(connection), listOf("id" to name), valuesByEquality = true) { listOf(Any()) }
        val playerRows = cachedPlayer(playerName)
        check(cachedPlayer(String(playerName.toCharArray())) === playerRows)
        check(cachedPlayer("renamed") !== playerRows)
        check(Spotlight.blocks().any { it.detail == "minecraft:stone" })
        check(Spotlight.blocks() === Spotlight.blocks())
        val beforeTags = Spotlight.operatorGeneration()
        val ordinaryBlocks = Spotlight.blocks()
        val ordinaryItems = Spotlight.items()
        val operatorBlocks = Spotlight.operatorBlocks()
        val operatorItems = Spotlight.operatorItems()
        check(ordinaryItems === Spotlight.items() && operatorItems === Spotlight.operatorItems())
        check(operatorBlocks === Spotlight.operatorBlocks() && beforeTags === Spotlight.operatorGeneration())
        check(operatorBlocks.map { it.id } == ordinaryBlocks.map { it.id })
        check(operatorItems.map { it.id } == ordinaryItems.map { it.id })
        check(Spotlight.catalogEntry(ordinaryItems.first().id, false) === ordinaryItems.first())
        check(Spotlight.catalogEntry(operatorItems.first().id, true) === operatorItems.first())
        check(ordinaryItems.none { row -> row.searchMetadata.any { it.startsWith("tag:") || it.startsWith("color:") } })
        check(Spotlight.operatorColorStatus() != null && "color" !in Spotlight.operatorSuggestions())
        check(Spotlight.operatorSuggestions() === Spotlight.operatorSuggestions())
        val blocks = listOf(Entry("block:minecraft:dirt", "Dirt"), Entry("block:minecraft:stone", "Stone"), Entry("block:minecraft:grass_block", "Grass"))
        check(promoteBlock(blocks, "", "minecraft:stone") == listOf(blocks[1], blocks[0], blocks[2]))
        check(promoteBlock(blocks, " ", "minecraft:stone").first() == blocks[1])
        check(promoteBlock(blocks, "stone", "minecraft:stone") == blocks)
        check(promoteBlock(blocks, "", null) == blocks)
        check(promoteBlock(blocks, "", "minecraft:missing") == blocks)
        check(promoteBlock(blocks, "", "minecraft:dirt") == blocks)
        check(zone.hory.spotlight.ui.fillBlockIcon("minecraft:air").isEmpty)
        check(zone.hory.spotlight.ui.fillBlockIcon("minecraft:water").isEmpty)
        val stoneIcon = zone.hory.spotlight.ui.BlockIcon("minecraft:stone")
        check(stoneIcon.visible && stoneIcon.block.item == Items.STONE)
        val glassIcon = zone.hory.spotlight.ui.BlockIcon("minecraft:glass")
        check(glassIcon.visible && glassIcon.block.item == Items.GLASS && glassIcon.tool == null)
        check(!zone.hory.spotlight.ui.BlockIcon("missing:block").visible)
        check(zone.hory.spotlight.ui.BlockIcon("minecraft:missing").tool == null)
        check(zone.hory.spotlight.ui.fillBlockIcon("missing:block").isEmpty)
        val stone = ItemStack(Items.STONE)
        val itemIcon = checkNotNull(zone.hory.spotlight.ui.itemBlockIcon(stone))
        check(itemIcon.block === stone)
        check(zone.hory.spotlight.ui.itemBlockIcon(ItemStack(Items.STICK)) == null)
        val existing = listOf(ItemStack.EMPTY, stone.copyWithCount(60), ItemStack(Items.DIRT))
        val plan = creativePlan(existing, stone, 68) { 64 }
        check(plan.map { it.first } == listOf(1, 0))
        check(plan.map { it.second.count } == listOf(64, 64))
        check(existing[0].isEmpty && existing[1].count == 60 && existing[2].item == Items.DIRT)
        check(runCatching { creativePlan(existing, stone, 69) { 64 } }.isFailure)
        check(existing[0].isEmpty && existing[1].count == 60)
        val tools = creativePlan(List(3) { ItemStack.EMPTY }, ItemStack(Items.DIAMOND_SWORD), 3) { 64 }
        check(tools.size == 3 && tools.all { it.second.count == 1 })
        check(runCatching { creativePlan(existing, stone, 0) { 64 } }.isFailure)
        check(runCatching { creativePlan(existing, stone, 2305) { 64 } }.isFailure)
        check(runCatching { creativePlan(existing, ItemStack.EMPTY, 1) { 64 } }.isFailure)
        check(creativePlan(listOf(ItemStack.EMPTY, ItemStack.EMPTY), stone, 32) { 16 }.all { it.second.count == 16 })
        registerBuiltIns()
        check(Spotlight.commands.none { command ->
            listOf("creative only", "creative apply", "requires creative", "creative mode required").any { it in command.description.lowercase() }
        })
        check(Spotlight.commands.single { it.id == "spotlight:copy_coordinates" }.description == "Copy your current coordinates.")

        val actualIDs = Spotlight.commands.drop(1).map { it.id.removePrefix("spotlight:") }
        val expected = listOf(
            "quick_clear", "quick_marker_clear", "quick_inspect", "quick_find_held", "quick_find_dropped", "quick_copy_coords", "quick_copy_block_id", "quick_return_marker", "quick_hotbar_tool", "alarms", "alarm_real", "alarm_minecraft", "clock_settings", "stopwatch", "abandon_clock_capture", "abandon_all_clocks", "timer", "timer_duration", "timer_pause", "timer_resume", "timer_reset", "timer_restart", "timer_cancel", "timer_copy", "compare_items", "measure", "measure_swap", "measure_change_a", "measure_change_b", "measure_copy",
            "inspector", "registry", "components", "keybinds", "translations", "resources",
            "performance", "diagnostics", "report", "safe_mode",
            "death_history", "screenshots", "player_notes", "world_notes", "copy_location_formats",
            "join_server", "shutdown", "clipboard_history", "notifications", "about", "tasks", "look", "fov", "gamma", "find_entities", "find_blocks", "tp", "sync_locations", "add_location", "spawn_location", "copy_item_id",
            "creative_give", "command_give", "inventory_search", "find_inventory", "copy_coordinates", "seed", "uuid", "ping",
                        "gamemode_survival", "gamemode_creative", "gamemode_adventure", "gamemode_spectator", "settings", "custom_commands", "minecraft_settings", "extensions_catalog",
            "light_level", "biome", "moon_phase", "local_difficulty", "smelt_time", "chunk_info", "dimension_info", "world_time", "heightmap",
            "facing", "position", "fps", "memory", "player_info", "targeted_block", "targeted_entity", "effects", "connection", "server_plugins",
            "item_dyed_color", "item_glint", "make_edible", "item_model", "item_stack_size", "item_durability", "item_gliding", "item_tooltip", "item_always_edible", "item_consume_particles", "nbt_editor", "text_editor", "copy_item_data", "clear_item_name", "clear_item_lore", "fill", "clone",
                        "snake", "dino", "2048", "tetris", "banner_editor", "recipes", "sound_manager", "music_player", "current_song", "themes", "unbreakable", "kits", "client_chest", "item_archive", "mods", "wiki", "chat", "emoji", "head_database", "server_heads", "player_skull", "enchants",
        )
        check(actualIDs == expected) { "Expected: $expected\nActual: $actualIDs" }
        check(Spotlight.commands.single { it.id == "spotlight:settings" }.title == "Settings")
        check(Spotlight.commands.single { it.id == "spotlight:minecraft_settings" }.title == "Minecraft settings")
        for (id in listOf("light_level", "biome", "moon_phase", "local_difficulty", "smelt_time", "chunk_info", "dimension_info", "world_time", "heightmap")) {
            check(Spotlight.commands.single { it.id == "spotlight:$id" }.input == CommandInput.NONE)
        }
        for ((id, title) in listOf("sound_manager" to "Sounds", "music_player" to "Music player", "current_song" to "Current song")) {
            val audio = Spotlight.commands.single { it.id == "spotlight:$id" }
            check(audio.title == title && audio.input == CommandInput.NONE)
            check(audio.unavailable() == null)
        }
        check(Spotlight.commands.single { it.id == "spotlight:sound_manager" }.description == "Browse, preview, and stop sounds.")
        val themes = Spotlight.commands.single { it.id == "spotlight:themes" }
        check(themes.title == "Themes" && themes.input == CommandInput.NONE && themes.unavailable() == null)
        val themeProperties = java.util.Properties().apply {
            load(zone.hory.spotlight.core.ThemeLibrary.serialize(zone.hory.spotlight.core.Theme.defaults).reader())
        }
        val themeValues = themeProperties.stringPropertyNames().associateWith(themeProperties::getProperty)
        check(zone.hory.spotlight.ui.validateThemeDraft("Draft", themeValues) == zone.hory.spotlight.core.Theme.defaults)
        for ((key, value) in listOf("colors.overlay" to "#FFFFFF", "colors.text" to "#GGFFFFFF", "layout.rowHeight" to "21", "layout.widgetHeight" to "41", "layout.paletteWidth" to "160.0", "font" to "bad font")) {
            check(runCatching { zone.hory.spotlight.ui.validateThemeDraft("Draft", themeValues + (key to value)) }.isFailure)
        }
        for (metric in zone.hory.spotlight.core.ThemeMetric.entries) {
            for (number in listOf(metric.min, metric.max)) {
                check(zone.hory.spotlight.ui.validateThemeDraft("Draft", themeValues + ("layout.${metric.key}" to number.toString())).metrics[metric.key] == number)
            }
            for (number in listOf(metric.min - 1, metric.max + 1)) {
                check(runCatching { zone.hory.spotlight.ui.validateThemeDraft("Draft", themeValues + ("layout.${metric.key}" to number.toString())) }.isFailure)
            }
        }
        for (name in listOf("", "x".repeat(65), "bad\nname", "bad\u2028name")) {
            check(runCatching { zone.hory.spotlight.ui.validateThemeDraft(name, themeValues) }.isFailure)
        }
        check(runCatching { zone.hory.spotlight.ui.validateThemeDraft("Draft", themeValues - "colors.overlay") }.isFailure)
        check(runCatching { zone.hory.spotlight.ui.validateThemeDraft("Draft", themeValues + ("unknown" to "1")) }.isFailure)
        check(zone.hory.spotlight.ui.themePickerArgb(0x12345678, 0xABCDEF) == 0x12ABCDEF)
        check(zone.hory.spotlight.ui.themePickerArgb(0x00345678, 0xABCDEF) == 0x00ABCDEF)
        val recipes = Spotlight.commands.single { it.id == "spotlight:recipes" }
        check(recipes.title == "Crafting recipes" && recipes.input == CommandInput.NONE)
        zone.hory.spotlight.ui.RecipeScreenCheck.main(emptyArray())
        for (id in listOf("fill", "clone")) {
            val region = Spotlight.commands.single { it.id == "spotlight:$id" }
            check(region.title == id && region.input == CommandInput.NONE)

        }
        check(fillModes(emptyList()) == listOf("replace", "destroy", "keep", "hollow", "outline"))
        check(fillModes(listOf("outline", "keep", "replace", "strict", "unknown")) == listOf("replace", "keep", "outline"))
        check(fillModes(listOf("unknown")) == fillModes(emptyList()))
        check(fillModes(emptyList()).all { fillModeHelp(it).isNotBlank() })
        check(cloneMasks == listOf("replace", "masked"))
        check(cloneModes == listOf("normal", "force", "move"))
        check(chunkInfo(BlockPos(-1, -65, -513)) == "chunk X/Z=-1, -33; sectionY=-5; local block X/Y/Z=15, 15, 15; region file=r.-1.-2.mca; region-local chunk X/Z=31, 31")
        check(chunkInfo(BlockPos(512, 64, 511)) == "chunk X/Z=32, 31; sectionY=4; local block X/Y/Z=0, 0, 15; region file=r.1.0.mca; region-local chunk X/Z=0, 31")
        check(chunkInfo(BlockPos.ZERO) == "chunk X/Z=0, 0; sectionY=0; local block X/Y/Z=0, 0, 0; region file=r.0.0.mca; region-local chunk X/Z=0, 0")
        val aliasDirectory = Files.createTempDirectory("spotlight-alias-check")
        val aliasPath = aliasDirectory.resolve("commands.dat")
        try {
            val settings = CommandSettings(aliasPath)
            val modes = listOf("survival", "creative", "adventure", "spectator")
            val shortNames = listOf("gms", "gmc", "gma", "gmsp")
            check(builtInAliases.size == 8)
            check(runCatching { (builtInAliases as MutableMap<String, String>).clear() }.isFailure)
            for ((index, mode) in modes.withIndex()) {
                val id = "spotlight:gamemode_$mode"
                val gamemode = Spotlight.commands.single { it.id == id }
                check(gamemode.title == "Gamemode: ${mode.replaceFirstChar { it.uppercaseChar() }}")
                check(gamemode.input == CommandInput.NONE)
                for (alias in listOf(shortNames[index], "gm$index")) {
                    check(fallbackAlias(" ${alias.uppercase(java.util.Locale.ROOT)} ", settings.aliases) == id)
                    check(Spotlight.builtinAlias(alias) == id)
                    check(alias in aliasesForCommand(id, settings.aliases))
                    check(alias in gamemode.description)
                }
            }
            for (invalid in listOf("", "gm", "gm4", "/gmc", "gmc extra", "gmc\ngm1")) {
                check(fallbackAlias(invalid, settings.aliases) == null)
            }
            check(!Files.exists(aliasPath))
            settings.setAlias("check:registry", "gmc")
            settings.setAlias("spotlight:gamemode_creative", "mycreative")
            val saved = Files.readAllBytes(aliasPath)
            check(fallbackAlias(" GMC ", settings.aliases) == "check:registry")
            check(fallbackAlias("gm1", settings.aliases) == "spotlight:gamemode_creative")
            check(fallbackAlias("mycreative", settings.aliases) == "spotlight:gamemode_creative")
            check(aliasesForCommand("spotlight:gamemode_creative", settings.aliases) == listOf("mycreative", "gm1"))
            check(aliasesForCommand("check:registry", settings.aliases) == listOf("gmc"))
            check(aliasesForCommand("check:missing", settings.aliases).isEmpty())
            check(Files.readAllBytes(aliasPath).contentEquals(saved))
            check(CommandSettings(aliasPath).aliases == settings.aliases)
        } finally {
            Files.deleteIfExists(aliasPath)
            Files.deleteIfExists(aliasDirectory)
        }
        val seed = Spotlight.commands.single { it.id == "spotlight:seed" }
        check(seed.title == "seed" && seed.input == CommandInput.NONE)
        val uuid = Spotlight.commands.single { it.id == "spotlight:uuid" }
        check(uuid.title == "uuid" && uuid.input == CommandInput.NONE)
        val ping = Spotlight.commands.single { it.id == "spotlight:ping" }
        check(ping.title == "Ping" && ping.input == CommandInput.NONE)

        val playerId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val entityId = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val loadedPlayer = Entry(playerId.toString(), "Loaded player", "minecraft:player")
        val entity = Entry(entityId.toString(), "Pet", "minecraft:wolf")
        val uuids = uuidEntries(listOf(playerId to "Online player"), listOf(loadedPlayer, entity, entity))
        check(uuids == listOf(Entry(playerId.toString(), "Online player", "minecraft:player"), entity))
        check(uuidEntries(listOf(playerId to "Unloaded player"), emptyList()).single().id == playerId.toString())
        check(uuidEntries(emptyList(), listOf(loadedPlayer)).single() == loadedPlayer)
        check(uuidEntries(emptyList(), emptyList()).isEmpty())
        check(Fuzzy.search("Online", uuids).first().id == playerId.toString())
        check(Fuzzy.search("wolf", uuids).single() == entity)
        check(Fuzzy.search(entityId.toString(), uuids).first() == entity)
        val pings = pingEntries(listOf(
            Triple(entityId, "Zulu", -1), Triple(playerId, "alice", 0),
            Triple(UUID(0, 3), "Bob", 125), Triple(UUID(0, 4), "Carol", Int.MIN_VALUE),
        ))
        check(pings.map { it.title } == listOf("alice", "Bob", "Carol", "Zulu"))
        check(pings.map { it.detail } == listOf("0 ms", "125 ms", "Unknown", "Unknown"))
        check(pings.first().id == playerId.toString())
        check(pingEntries(emptyList()).isEmpty())
        check(pingEntries(listOf(Triple(playerId, "Self", 42))).single() == Entry(playerId.toString(), "Self", "42 ms"))
        check(Fuzzy.search("bob", pings).single().title == "Bob")
        check(Fuzzy.search("missing", pings).isEmpty())
        val manyPings = pingEntries((1..100).map { Triple(UUID(0, it.toLong()), "Player$it", it) })
        check(Fuzzy.search("", manyPings, limit = manyPings.size).size == 100)
        check(pingEntries(listOf(Triple(playerId, "Self", 99))).single().detail == "99 ms")
        check(fluctuatingVisualPing(100, 0) == 100)
        check(fluctuatingVisualPing(100, 7) != 100)
        check((0..60).all { fluctuatingVisualPing(100, it) in 75..125 })
        check(fluctuatingVisualPing(0, 7) == 0)
        check(runCatching { fluctuatingVisualPing(-1, 0) }.isFailure)
        check(visualPacketCycle(0) == 0 && visualPacketProgress(0, 0) == null)
        check(visualPacketCycle(50) == 2 && visualPacketCycle(100) == 2)
        check(visualPacketCycle(1000) == 20)
        check(visualPacketProgress(0, 1000) == 0f)
        check(kotlin.math.abs(visualPacketProgress(5, 1000)!! - 0.5f) < 0.001f)
        check(visualPacketProgress(19, 1000) == 0f)
        check(visualPacketCycle(25) <= visualPacketCycle(50))
        val emoji = emojiEntries()
        check(emoji.size == emoji.map { it.id }.toSet().size)
        check(emoji.size == 67)
        check(Fuzzy.search("heart", emoji).single { it.detail == "❤" }.id == "heavy_black_heart")
        check(emoji.single { it.id == "cloud" }.detail == "☁")
        check(Fuzzy.search("not_an_emoji", emoji).isEmpty())
        check(Spotlight.commands.single { it.id == "spotlight:add_location" }.input == CommandInput.NONE)
        check(Spotlight.commands.single { it.id == "spotlight:spawn_location" }.title == "Spawn location")
        val spawnData = LevelData.RespawnData.of(Level.NETHER, BlockPos(0, 64, -12), 0f, 0f)
        val spawnDraft = LocationActions.spawnDraft(spawnData, "world-a")
        check(spawnDraft.id == "spawn" && spawnDraft.name == "Spawnpoint location")
        check(spawnDraft.dimension == "minecraft:the_nether" && spawnDraft.scope == "world-a")
        check(spawnDraft.x == 0.0 && spawnDraft.y == 64.0 && spawnDraft.z == -12.0)
        val directory = Files.createTempDirectory("spotlight-location-check")
        val path = directory.resolve("locations.dat")
        try {
            val store = LocationStore(path)
            val custom = spawnDraft.copy(id = "custom", name = "Home")
            store.put(custom)
            LocationActions.saveSpawn(store, spawnDraft)
            LocationActions.saveSpawn(store, spawnDraft.copy(x = 123.0))
            LocationActions.saveSpawn(store, spawnDraft.copy(scope = "world-b", x = 456.0))
            check(store.list("world-a").toSet() == setOf(custom, spawnDraft))
            check(LocationStore(path).list("world-a").toSet() == setOf(custom, spawnDraft))
            check(store.list("world-b").single().x == 456.0)
        } finally {
            Files.deleteIfExists(path)
            Files.deleteIfExists(directory)
        }
        val optionsDir = Files.createTempDirectory("spotlight-options-check")
        val optionsPath = optionsDir.resolve("extended.properties")
        try {
            val options = ExtendedOptionsStore(optionsPath)
            options.save(5.0, 90)
            check(options.gamma == 5.0 && options.fov == 90)
            check(ExtendedOptionsStore(optionsPath).gamma == 5.0)
            val threads = (0 until 4).map { t ->
                Thread { repeat(25) { options.save((t * 25 + it).toDouble(), t * 25 + it) } }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            val last = ExtendedOptionsStore(optionsPath)
            check(last.gamma == options.gamma && last.fov == options.fov)
        } finally {
            Files.deleteIfExists(optionsPath)
            Files.deleteIfExists(optionsDir)
        }
        check(stripChatFormatting("§7[§bAdmin§7] §fSteve§7: hi") == "[Admin] Steve: hi")
        check(matchChatPlayer("[Admin] Steve", listOf("Steve", "Steve2")) == "Steve")
        check(matchChatPlayer("Steve2", listOf("Steve", "Steve2")) == "Steve2")
        check(matchChatPlayer("[VIP] Alex [MVP]", listOf("Steve", "Alex")) == null)
        check(matchChatPlayer("Steve joined", listOf("Steve")) == null)
        check(matchChatPlayer("Notch", listOf("Steve")) == null)
        check(matchChatPlayer("Steve", emptyList()) == null)
        ClientDebugCheck.run()
        val vanilla = net.minecraft.server.packs.VanillaPackResourcesBuilder().pushJarResources().exposeNamespace("minecraft")
            .build(net.minecraft.server.packs.PackLocationInfo("vanilla", net.minecraft.network.chat.Component.literal("vanilla"),
                net.minecraft.server.packs.repository.PackSource.BUILT_IN, java.util.Optional.empty()))
        MultiPackResourceManager(PackType.SERVER_DATA, listOf(vanilla)).use { resources ->
            val catalogs = net.minecraft.core.RegistryAccess.ImmutableRegistryAccess(listOf(BuiltInRegistries.BLOCK, BuiltInRegistries.ITEM))
            TagLoader.loadTagsForExistingRegistries(resources, catalogs).forEach { it.apply() }
        }
        Spotlight.invalidateRegistry()
        val afterTags = Spotlight.operatorGeneration()
        check(beforeTags !== afterTags && Spotlight.blocks() !== ordinaryBlocks && Spotlight.items() !== ordinaryItems)
        check(Spotlight.operatorBlocks() !== operatorBlocks && Spotlight.operatorItems() !== operatorItems)
        check("tag:logs" in Spotlight.blocks().first { it.detail == "minecraft:oak_log" }.searchMetadata)
        for (rows in listOf(Spotlight.operatorItems(), Spotlight.operatorBlocks())) {
            val log = rows.first { it.detail == "minecraft:oak_log" }
            check("tag:minecraft:logs" in log.searchMetadata && "tag:logs" !in log.searchMetadata)
        }
        val suggestions = Spotlight.operatorSuggestions()
        check(suggestions.values.all { it == it.distinct().sorted() })
        check("minecraft:logs" in suggestions.getValue("tag") && "minecraft" in suggestions.getValue("mod"))
        check(suggestions["tier"] == listOf("diamond", "iron", "stone"))
        check(suggestions["tool"] == listOf("axe", "hoe", "pickaxe", "shovel"))
        check(suggestions["is"] == listOf("enchanted", "food"))
        BlockPalette.invalidateRegistry()
        check(Spotlight.operatorGeneration() !== afterTags && Spotlight.operatorSuggestions() !== suggestions)
        check(zone.hory.spotlight.ui.itemBlockIcon(stone)?.tool?.item == Items.WOODEN_PICKAXE)
        check(zone.hory.spotlight.ui.BlockIcon("minecraft:iron_ore").tool?.item == Items.STONE_PICKAXE)
        check(zone.hory.spotlight.ui.itemBlockIcon(ItemStack(Items.DIAMOND_ORE))?.tool?.item == Items.IRON_PICKAXE)
        check(zone.hory.spotlight.ui.BlockIcon("minecraft:obsidian").tool?.item == Items.DIAMOND_PICKAXE)
        check(zone.hory.spotlight.ui.BlockIcon("minecraft:oak_log").tool?.item == Items.WOODEN_AXE)
        check(zone.hory.spotlight.ui.BlockIcon("minecraft:glass").tool == null)
        println("Platform checks passed")
    }
}
