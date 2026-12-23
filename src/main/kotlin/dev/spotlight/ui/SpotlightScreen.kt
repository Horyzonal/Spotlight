package dev.spotlight.ui

import dev.spotlight.core.AdaptiveSearch
import dev.spotlight.platform.SearchDiagnostics
import dev.spotlight.core.Calculator
import dev.spotlight.core.SavedLocation

import dev.spotlight.core.Entry
import dev.spotlight.core.FuzzyIndex
import dev.spotlight.core.Preferences
import dev.spotlight.core.parseQuantity
import com.mojang.brigadier.StringReader
import dev.spotlight.platform.CommandSuggestion
import dev.spotlight.platform.CommandSuggestions
import dev.spotlight.platform.SelectionKind
import dev.spotlight.platform.ItemFacts
import net.minecraft.client.Minecraft
import net.minecraft.world.entity.LivingEntity
import net.minecraft.client.gui.components.PlayerFaceRenderer
import net.minecraft.resources.ResourceLocation
import dev.spotlight.platform.CommandContext
import dev.spotlight.platform.CommandInput
import dev.spotlight.platform.Spotlight
import dev.spotlight.platform.SpotlightCommand
import dev.spotlight.platform.aliasesForCommand
import dev.spotlight.platform.promoteBlock
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.Tooltip

import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.BannerItem
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.phys.HitResult
import dev.spotlight.platform.BackgroundTasks
import net.minecraft.core.component.DataComponents
import com.mojang.blaze3d.platform.InputConstants
import kotlin.math.sin

internal fun blockToolFor(requiresCorrectTool: Boolean, pickaxe: Boolean, axe: Boolean, shovel: Boolean, hoe: Boolean): String? {
    if (!requiresCorrectTool && !(pickaxe || axe || shovel || hoe)) return null
    val tool = when {
        pickaxe -> Items.IRON_PICKAXE
        axe -> Items.IRON_AXE
        shovel -> Items.IRON_SHOVEL
        hoe -> Items.IRON_HOE
        requiresCorrectTool -> Items.IRON_PICKAXE
        else -> return null
    }
    return BuiltInRegistries.ITEM.getKey(tool).toString()
}

internal fun requiredBlockToolId(blockId: String?): String? = try {
    val id = ResourceLocation.tryParse(blockId ?: return null) ?: return null
    val state = BuiltInRegistries.BLOCK.getOptional(id).orElse(null)?.defaultBlockState() ?: return null
    blockToolFor(state.requiresCorrectToolForDrops() || state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE) ||
        state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE) || state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL) ||
        state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_HOE), state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_PICKAXE),
        state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_AXE), state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL),
        state.`is`(net.minecraft.tags.BlockTags.MINEABLE_WITH_HOE))
} catch (_: Exception) { null }

internal class PaletteCandidates {
    private var commands: List<SpotlightCommand>? = null
    private var items: List<Entry>? = null
    private var aliases = emptyMap<String, String>()
    private var hotkeys = emptyMap<String, String>()
    private var pickerIds: Set<String>? = null
    private var connection: Any? = null
    private var language: Any? = null
    private var resources: Any? = null
    private var commandEntries: List<Entry>? = null
    private var root: List<Entry>? = null
    private var rootWithSettings: List<Entry>? = null
    private var actions: List<Entry>? = null
    private var pickerItems: List<Entry>? = null

    fun update(commands: List<SpotlightCommand>, items: List<Entry>, aliases: Map<String, String>, hotkeys: Map<String, String>,
        pickerIds: Set<String>?, connection: Any?, language: Any, resources: Any) {
        if (this.commands !== commands || this.items !== items || this.aliases != aliases || this.hotkeys != hotkeys ||
            this.pickerIds != pickerIds || this.connection !== connection || this.language !== language || this.resources !== resources) {
            this.commands = commands
            this.items = items
            this.aliases = aliases.toMap()
            this.hotkeys = hotkeys.toMap()
            this.pickerIds = pickerIds?.toSet()
            this.connection = connection
            this.language = language
            this.resources = resources
            commandEntries = null
            root = null
            rootWithSettings = null
            actions = null
            pickerItems = null
        }
    }

    fun root(withSettings: Boolean, entry: (SpotlightCommand) -> Entry): List<Entry> {
        val base = root ?: (commandEntries(entry) + requireNotNull(items)).also { root = it }
        return if (withSettings) rootWithSettings ?: (base + searchableSettings).also { rootWithSettings = it } else base
    }

    fun actions(entry: (SpotlightCommand) -> Entry): List<Entry> = actions ?: run {
        val entries = commandEntries(entry)
        requireNotNull(commands).mapIndexedNotNull { index, command ->
            entries[index].takeIf { command.input == CommandInput.ITEM || command.input == CommandInput.ITEM_QUANTITY }
        }.also { actions = it }
    }

    fun items(): List<Entry> = pickerItems ?: (pickerIds?.let { ids -> requireNotNull(items).filter { it.itemId in ids } }
        ?: requireNotNull(items)).also { pickerItems = it }

    private fun commandEntries(entry: (SpotlightCommand) -> Entry): List<Entry> =
        commandEntries ?: requireNotNull(commands).map(entry).also { commandEntries = it }
}

internal class SlashSnapshot(val text: String, val connection: Any?, val tree: Any?) {
    fun matches(text: String, connection: Any?, tree: Any?) =
        this.text == text && this.connection === connection && this.tree === tree
}

class SpotlightScreen(
    private val parent: Screen?,
    openedByKey: Boolean = false,
    private val itemPicker: ((String) -> Unit)? = null,
    private val pickerItemIds: Set<String>? = null,
) : Screen(Component.literal("Spotlight")) {
    private var closeOnOpenKeyArmed = openedByKey
    private var openingKeyReleased = false
    private val flow = PaletteFlow()
    private val history = HistoryNavigation()
    private var changingInput = false
    private var namedSubmission: String? = null
    private var commands = emptyList<SpotlightCommand>()
    private var items = emptyList<Entry>()
    private val candidates = PaletteCandidates()
    private data class SearchInput(val query: String, val index: FuzzyIndex, val favorites: Set<String>, val recent: List<String>, val limit: Int)
    private data class SearchCatalog(val stage: PaletteStage, val entries: List<Entry>, val connection: Any?, val language: Any, val resources: Any)
    private var search: AdaptiveSearch<SearchInput, Pair<PaletteStage, String>, SearchCatalog, List<Entry>>? = null
    private var catalogGeneration: SearchCatalog? = null
    private var restoreSearchSelection: String? = null
    private var searchGeneration = 0L
    private var indexGeneration = 0L
    private var fuzzyIndex: FuzzyIndex? = null
    private var searchPending = false
    private var searchStartedAt = 0L
    private var searchBlock: String? = null
    private var searchCalculation: Entry? = null
    private var results = emptyList<Entry>()
    private var recommended = emptySet<String>()
    private val rows = mutableListOf<Button>()
    private val stacks = mutableMapOf<String, ItemStack>()
    private var selectedDetail: String? = null
    private var preferences: Preferences? = null
    private var error: String? = null
    private var themeWarning: String? = null
    private lateinit var input: EditBox


    private var selected = 0
    private var offset = 0
    private var left = 0
    private var top = 0
    private var panelWidth = 0
    private var panelHeight = 0
    private val columns get() = if (Spotlight.spotlightSettings?.gridMode == true) 3 else 1
    private val visibleCapacity get() = visibleRows * columns
    private val maxOffset get() = (((results.size + columns - 1) / columns - visibleRows).coerceAtLeast(0)) * columns
    private val cardWidth get() = ((panelWidth - 24 - (columns - 1) * 6) / columns).coerceAtLeast(1)
    private var rowHeight = 30
    private var visibleRows = 1
    private var listTop = 0
    private var bottom = 0
    private var refreshing = false
    private var requestConsumed = false
    private var suggestionGeneration = 0
    private var suggestionText: String? = null
    private var suggestionSnapshot: SlashSnapshot? = null
    private var removalGeneration = 0L
    private var suggestions = emptyMap<String, CommandSuggestion>()
    private var footerTop = 0
    private var footerTextWidth = 0
    private var nowPlaying: NowPlayingWidget? = null
    private var footerLines = emptyList<net.minecraft.util.FormattedCharSequence>()
    private val entrance = CurtainEntrance()
    private val tabs = mutableListOf<SpotlightButton>()

    private var pulseTicks = 0


    override fun isPauseScreen() = false

    override fun init() {
        if (itemPicker != null && flow.state.stage == PaletteStage.ROOT) flow.start(PaletteStage.ITEMS)
        val selectedId = currentEntry()?.id
        restoreSearchSelection = selectedId
        themeWarning = SpotlightTheme.open().warnings.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        panelWidth = minOf(SpotlightTheme.metric("layout.paletteWidth", 560, 160), (width - 16).coerceAtLeast(1))
        rowHeight = if (height < 240) SpotlightTheme.metric("layout.compactRowHeight", 24, 22, 80)
            else SpotlightTheme.metric("layout.rowHeight", 30, 22, 80)

        val footerLayout = nowPlayingLayout(panelWidth)
        footerTextWidth = footerLayout.textWidth
        val hintWidth = footerTextWidth.coerceAtLeast(1)
        val hintLimit = ((height - 132) / font.lineHeight).coerceAtLeast(1)
        val hints = font.split(Component.literal(footerHints()), hintWidth)
        footerLines = if (hints.size <= hintLimit) hints else
            hints.take(hintLimit - 1) + font.split(Component.literal("${primaryModifierLabel}+K Actions"), hintWidth).take(1)
        val footerHeight = footerLines.size * font.lineHeight + 22
        visibleRows = ((height - 90 - footerHeight) / rowHeight).coerceIn(1, 9)

        panelHeight = minOf(height, 86 + visibleRows * rowHeight + footerHeight)
        if (columns == 3) {
            val listHeight = visibleRows * rowHeight
            visibleRows = paletteGridRows(listHeight, rowHeight)
            rowHeight = listHeight / visibleRows
        }
        left = (width - panelWidth) / 2
        top = ((height - panelHeight) / 2).coerceAtLeast(0)
        bottom = top + panelHeight
        listTop = top + 80
        footerTop = (bottom - footerHeight).coerceAtLeast(top)
        try {
            commands = Spotlight.allCommands().distinctBy { it.id }
        } catch (failure: Exception) {
            commands = (Spotlight.commands.toList() + Spotlight.serverCommands()).distinctBy { it.id }
            error = "Cannot load macros: ${failure.message ?: failure.javaClass.simpleName}"
        }
        try {
            items = Spotlight.items()
        } catch (failure: Exception) {
            error = "Cannot load items: ${failure.message ?: failure.javaClass.simpleName}"
        }
        try {
            preferences = Spotlight.preferences()
        } catch (failure: Exception) {
            error = "Cannot load preferences: ${failure.message ?: failure.javaClass.simpleName}"
        }
        input = addRenderableWidget(spotlightEditBox(font, left + 10, top + 29, (panelWidth - 20).coerceAtLeast(1), 20,
            Component.literal("Search commands and items")))
        input.setMaxLength(32768)
        input.setHint(Component.literal(when (flow.state.stage) {
            PaletteStage.QUANTITY -> "Quantity (blank = 1), up to ${quantityLimit()}"
            PaletteStage.NUMBER -> "Enter a number"
            else -> "Search commands, items, IDs…"
        }))
        input.value = flow.state.query
        input.setResponder { text ->
            if (!changingInput) {
                history.edited()
                val cursor = input.cursorPosition
                val expanded = if (flow.state.stage == PaletteStage.ROOT && text.startsWith('/') &&
                    cursor > 0 && text[cursor - 1] == ' ' && slashCurrent(text.removeRange(cursor - 1, cursor)))
                    CommandSuggestions.completeOnSpace(text, cursor, suggestions.values.toList()) else null
                if (expanded != null) {
                    setQuery(expanded.first, expanded.second)
                } else {
                    flow.state.query = text
                    selected = 0
                    offset = 0
                    refresh()
                }
            }
        }
        val tabWidth = ((panelWidth - 28) / 3).coerceAtLeast(1)
        val locations = flow.state.stage == PaletteStage.LOCATIONS
        tabs.clear()
        tabs += addRenderableWidget(spotlightButton("${if (!locations) "• " else ""}All · ${primaryModifierLabel}+1", left + 10, top + 54, tabWidth) {
            switchTab(false)
        })
        tabs += addRenderableWidget(spotlightButton("${if (locations) "• " else ""}Locations · ${primaryModifierLabel}+2", left + 14 + tabWidth, top + 54, tabWidth) {
            switchTab(true)
        })
        tabs += addRenderableWidget(spotlightButton("Macros · ${primaryModifierLabel}+3", left + 18 + 2 * tabWidth, top + 54, tabWidth) {
            openMacroTab(2)
        })
        nowPlaying = NowPlayingWidget(font, left + panelWidth - 12 - footerLayout.widgetWidth,
            footerTop, footerLayout.widgetWidth) { minecraft!!.setScreen(CurrentSongScreen(this)) }.also {
            addRenderableWidget(it.button)
        }

        refresh()
        if (!searchPending) results.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 }?.let {
            selected = it
            keepVisible()
            rebuildRows()
            updateSelection()
        }
        setInitialFocus(input)
        if (!requestConsumed) {
            requestConsumed = true
            val id = Spotlight.requestedCommandId
            val query = Spotlight.requestedQuery
            Spotlight.requestedCommandId = null
            Spotlight.requestedQuery = null
            if (query != null) input.value = query
            else if (id != null) command(id)?.let { startCommand(it) } ?: showError("Unknown requested command: $id")
        }
    }

    private fun setQuery(text: String, cursor: Int = text.length) {
        changingInput = true
        try {
            input.value = text
            input.setCursorPosition(cursor)
            input.setHighlightPos(cursor)
        } finally {
            changingInput = false
        }
        flow.state.query = text
        selected = 0
        offset = 0
        refresh()
    }

    private var hintKey: String? = null
    private var hintConnection: Any? = null
    private var cachedHint: String? = null
    private fun argumentHint(): String? {
        if (flow.state.stage != PaletteStage.ROOT || !input.value.startsWith('/')) return null
        val connection = Minecraft.getInstance()?.connection
        val key = input.value
        if (key != hintKey || connection !== hintConnection) {
            hintKey = key
            hintConnection = connection
            cachedHint = CommandSuggestions.argumentHint(key)
        }
        return cachedHint
    }

    private fun command(id: String?) = commands.firstOrNull { it.id == id }
    private fun commandEntry(command: SpotlightCommand, aliases: Map<String, String>, hotkeys: Map<String, String>): Entry {
        val alias = aliasesForCommand(command.id, aliases).takeIf { it.isNotEmpty() }?.joinToString(" / ")
        val hotkey = hotkeys[command.id]?.let(::displayChord)
        return Entry(command.id, if (alias == null || command.id.startsWith("macro:")) command.title else "$alias · ${command.title}",
            listOfNotNull(alias?.takeIf { command.id.startsWith("macro:") }?.let { "Command: $it" }, command.description, hotkey,
                            when (command.id) {
                                "spotlight:gamma" -> "brightness"
                                "spotlight:fov" -> "spotlight FOV"
                                else -> null
                            }).joinToString(" · "))
    }
    private fun selectedCommand(): SpotlightCommand? {
        if (flow.state.stage == PaletteStage.ROOT && input.value.startsWith('/')) {
            val name = slashCommandName(input.value) ?: return null
            val suggested = currentEntry()?.let { suggestions[it.id] }
            val selectedName = suggested?.takeIf { it.start == 1 }?.value
            return command("server:$name") ?: selectedName?.let { command("server:$it") }
        }
        return command(flow.state.commandId) ?: currentEntry()?.let { command(it.id) }
    }
    private fun currentEntry(): Entry? = results.getOrNull(selected)
    private fun unavailable(command: SpotlightCommand): String? = try {
        Spotlight.accessError(command) ?: command.unavailable()
    } catch (failure: Exception) {
        "Availability check failed: ${failure.message ?: failure.javaClass.simpleName}"
    }

    private fun entryReason(entry: Entry): String? {
        command(entry.id)?.let { return unavailable(it) }
        if (entry.id.startsWith("item:") || entry.id.startsWith("block:") || entry.id.startsWith("entity:")) {
            return dev.spotlight.platform.worldUnavailable()
        }
        return null
    }

    private fun pollSearch() {
        if (!searchPending || minecraft!!.screen !== this) return
        val state = search?.state() ?: return
        if (state.generation != searchGeneration) return
        val catalog = catalogGeneration ?: return
        if (catalog.connection !== minecraft!!.connection || catalog.language !== net.minecraft.locale.Language.getInstance() ||
            catalog.resources !== minecraft!!.resourceManager) {
            search?.reset()
            searchPending = false
            refresh()
            return
        }
        val outcome = state.result ?: return
        searchPending = false
        outcome.fold(onSuccess = { found ->
            results = found + listOfNotNull(searchCalculation)
            searchBlock?.let { results = promoteBlock(results, flow.state.query, it) }
            if (flow.state.stage == PaletteStage.ROOT && flow.state.query.isBlank()) {
                results = rankRecommendations(results, { it.id.removePrefix("spotlight:") in recommended }, { entryReason(it) != null })
            }
            selected = restoreSearchSelection?.let { id -> results.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
                ?: selected.coerceIn(0, (results.size - 1).coerceAtLeast(0))
            restoreSearchSelection = null
            offset = offset.coerceIn(0, maxOffset)
            keepVisible()
            val started = SearchDiagnostics.start()
            rebuildRows()
            SearchDiagnostics.record(SearchDiagnostics.Stage.PALETTE_ROWS, started, input = results.size)
            updateSelection()
        }, onFailure = { failure ->
            results = emptyList()
            restoreSearchSelection = null
            error = failure.message ?: failure.javaClass.simpleName
            rebuildRows()
            updateSelection()
        })
    }

    private fun refresh() {
        if (!::input.isInitialized || refreshing) return
        refreshing = true
        try {
            val state = flow.state
            if (state.stage == PaletteStage.ROOT && state.query.startsWith('/') && !Spotlight.inMenu()) {
                search?.reset()
                searchPending = false
                searchGeneration++
                refreshSlash(state.query)
                return
            }
            suggestionGeneration++
            suggestionText = null
            suggestionSnapshot = null
            suggestions = emptyMap()
            val catalogStarted = SearchDiagnostics.start()
            val settings = Spotlight.settings()
            val aliases = settings.aliases
            val hotkeys = settings.hotkeys
            candidates.update(commands, items, aliases, hotkeys, if (itemPicker != null) pickerItemIds else null,
                minecraft!!.connection, net.minecraft.locale.Language.getInstance(), minecraft!!.resourceManager)
            val commandEntry = { command: SpotlightCommand -> commandEntry(command, aliases, hotkeys) }
            val entries = when (state.stage) {
                PaletteStage.ROOT -> candidates.root(state.query.isNotBlank(), commandEntry)
                PaletteStage.ITEMS -> candidates.items()
                PaletteStage.ACTIONS -> candidates.actions(commandEntry)
                PaletteStage.QUANTITY -> listOf(command(state.commandId)?.let(commandEntry) ?: Entry("give:run", "Give ${state.itemId}", "Target: ${state.give?.target}"))
                PaletteStage.NUMBER -> listOfNotNull(command(state.commandId)?.let(commandEntry))
                PaletteStage.ENTITY -> Spotlight.entities()
                PaletteStage.BLOCK -> Spotlight.blocks()
                PaletteStage.LOCATION, PaletteStage.LOCATIONS -> Spotlight.locationEntries()
            }

            val naturalTp = state.stage == PaletteStage.ROOT && state.query.startsWith("tp ")
            val calculation = if (state.stage == PaletteStage.ROOT) Calculator.evaluate(state.query) else null
            val searchEntries = if (naturalTp) Spotlight.locationEntries().toList() else when (state.stage) {
                PaletteStage.ROOT, PaletteStage.ITEMS, PaletteStage.ACTIONS -> entries
                else -> entries.toList()
            }
            SearchDiagnostics.record(SearchDiagnostics.Stage.PALETTE_CATALOG, catalogStarted, state.query.length, output = searchEntries.size)
            val recommendedBlock = if (state.stage == PaletteStage.BLOCK && state.query.isBlank() &&
                Spotlight.spotlightSettings?.recommendations != false) Spotlight.targetedBlockId() else null
            val held = minecraft!!.player?.mainHandItem
            val equipment = held != null && !held.isEmpty && (held.maxDamage > 0 || held.item is net.minecraft.world.item.Equipable || held.isEnchantable)
            recommended = if (Spotlight.spotlightSettings?.recommendations != false) recommendations(state.stage, state.query, held != null && !held.isEmpty, equipment,
                held != null && !held.isEmpty && (held.item is BannerItem || held.`is`(Items.SHIELD)),
                minecraft!!.hitResult?.type == HitResult.Type.BLOCK, minecraft!!.hitResult?.type == HitResult.Type.ENTITY,
                BackgroundTasks.snapshot().isNotEmpty()) else emptySet()
            if (recommendedBlock != null) recommended = recommended + "block:$recommendedBlock"
            searchBlock = recommendedBlock
            searchCalculation = calculation?.let { Entry("calculator:copy", it.display, "${it.stacks} · Enter to copy answer") }
            if (state.stage == PaletteStage.QUANTITY || state.stage == PaletteStage.NUMBER) {
                search?.reset()
                searchPending = false
                searchGeneration++
                results = entries
                selected = selected.coerceIn(0, (results.size - 1).coerceAtLeast(0))
                offset = offset.coerceIn(0, maxOffset)
                keepVisible()
                rebuildRows()
                updateSelection()
            } else {
                val catalog = SearchCatalog(state.stage, searchEntries, minecraft!!.connection, net.minecraft.locale.Language.getInstance(), minecraft!!.resourceManager)
                if (catalogGeneration != catalog) {
                    search?.reset()
                    catalogGeneration = catalog
                    fuzzyIndex = FuzzyIndex.create(searchEntries, ++indexGeneration)
                }
                val index = fuzzyIndex ?: FuzzyIndex.create(searchEntries, ++indexGeneration).also { fuzzyIndex = it }
                val snapshot = SearchInput(if (naturalTp) state.query.removePrefix("tp ") else state.query, index,
                    if (naturalTp) emptySet() else preferences?.favorites.orEmpty().toSet(),
                    if (naturalTp) emptyList() else preferences?.recent.orEmpty().toList(), if (naturalTp) 4096 else searchEntries.size)
                val scheduler = search ?: AdaptiveSearch<SearchInput, Pair<PaletteStage, String>, SearchCatalog, List<Entry>>(2_000_000L, { request, cancelled ->
                    val started = SearchDiagnostics.start()
                    val found = request.index.search(request.query, request.favorites, request.recent, request.limit, cancelled)
                    SearchDiagnostics.record(SearchDiagnostics.Stage.PALETTE_RANK, started, request.query.length, request.index.entries.size, found.size)
                    found
                }).also { search = it }
                searchPending = true
                searchStartedAt = System.nanoTime()
                scheduler.submit(AdaptiveSearch.Request(++searchGeneration, snapshot, state.stage to snapshot.query, requireNotNull(catalogGeneration)))
                pollSearch()
            }
        } catch (failure: Exception) {
            search?.reset()
            searchGeneration++
            searchPending = false
            error = failure.message ?: failure.javaClass.simpleName
            results = emptyList()
            rebuildRows()
            updateSelection()
        } finally {
            refreshing = false
        }
    }

    private fun slashCurrent(text: String): Boolean {
        val connection = minecraft!!.connection
        return suggestionSnapshot?.matches(text, connection, connection?.commands) == true
    }

    private fun refreshSlash(text: String) {
        if (!slashCurrent(text)) {
            suggestionText = text
            val connection = minecraft!!.connection
            val snapshot = SlashSnapshot(text, connection, connection?.commands)
            suggestionSnapshot = snapshot
            val generation = ++suggestionGeneration
            suggestions = emptyMap()
            results = emptyList()
            CommandSuggestions.request(text) { values ->
                if (generation != suggestionGeneration || minecraft!!.screen !== this || input.value != text ||
                    flow.state.stage != PaletteStage.ROOT || !slashCurrent(text)) return@request
                val selectedId = currentEntry()?.id
                suggestions = values.associateBy { "slash:${it.start}:${it.end}:${it.value}" }
                results = suggestions.map { (id, value) -> Entry(id, value.title, value.detail.ifBlank { value.value }) }
                selected = results.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
                keepVisible()
                rebuildRows()
                updateSelection()
            }
        }
        rebuildRows()
        updateSelection()
    }

    private fun validSlash(text: String): Boolean {
        val name = text.drop(1).takeWhile { !it.isWhitespace() }
        if (dev.spotlight.platform.CustomCommands.byName(name) != null) return true
        val connection = minecraft!!.connection ?: return false
        val parsed = connection.commands.parse(StringReader(CommandSuggestions.executionText(text)).also { it.cursor = 1 }, connection.suggestionsProvider)
        return !parsed.reader.canRead() && parsed.context.lastChild.command != null
    }

    private fun openSelector(): Boolean {
        val text = input.value
        if (!text.startsWith('/')) return false
        val selector = selectorSpan(text, input.cursorPosition) ?: return false
        val connection = minecraft!!.connection
        val snapshot = SlashSnapshot(text, connection, connection?.commands)
        var expectedRemoval = removalGeneration
        minecraft!!.setScreen(SelectorScreen(this, text.substring(selector.first, selector.last + 1)) { value ->
            val currentConnection = minecraft!!.connection
            if (minecraft!!.screen !== this || removalGeneration != expectedRemoval ||
                flow.state.stage != PaletteStage.ROOT || input.value != text ||
                !snapshot.matches(text, currentConnection, currentConnection?.commands)) return@SelectorScreen
            input.value = text.replaceRange(selector.first, selector.last + 1, value)
            input.setCursorPosition(selector.first + value.length)
            setFocused(input)
        })
        expectedRemoval = removalGeneration
        return true
    }

    private fun completeSlash(suggestion: CommandSuggestion? = currentEntry()?.let { suggestions[it.id] }) {
        val text = input.value
        if (!slashCurrent(text)) { refresh(); showError("Suggestions are updating; try Tab again"); return }
        val span = selectorSpan(text, input.cursorPosition)
        if (span != null && '[' in text.substring(span.first, span.last + 1) && openSelector()) return
        if (suggestion == null) {
            if (validSlash(text)) {
                input.value = CommandSuggestions.executionText(text) + " "
                setFocused(input)
            } else showError("Incomplete command · complete argument or correct syntax")
            return
        }
        val completed = CommandSuggestions.apply(text, suggestion)
        val advance = suggestion.end == text.length && !suggestion.value.endsWith('=') && !suggestion.value.endsWith('[')
        input.value = completed + if (advance) " " else ""
        input.setCursorPosition(suggestion.start + suggestion.value.length + if (advance) 1 else 0)
        setFocused(input)
    }

    private fun renderSuggestionIcon(graphics: GuiGraphics, suggestion: CommandSuggestion, x: Int, y: Int): Boolean {
        return try {
            when (suggestion.kind) {
                SelectionKind.PLAYERS -> {
                    val player = minecraft!!.connection?.onlinePlayers?.firstOrNull { it.profile.id.toString() == suggestion.iconId } ?: return false
                    PlayerFaceRenderer.draw(graphics, player.skin, x, y, 16)
                    true
                }
                SelectionKind.EFFECTS -> {
                    val id = ResourceLocation.tryParse(suggestion.iconId ?: suggestion.value) ?: return false
                    val sprite = ResourceLocation.fromNamespaceAndPath(id.namespace, "mob_effect/${id.path}")
                    if (minecraft!!.resourceManager.getResource(ResourceLocation.fromNamespaceAndPath(id.namespace, "textures/gui/sprites/mob_effect/${id.path}.png")).isEmpty) return false
                    graphics.blitSprite(sprite, x, y, 16, 16)
                    true
                }
                SelectionKind.ENTITY_TYPES -> {
                    val entity = EntityIcons.dummy(suggestion.iconId ?: suggestion.value) ?: return false
                    EntityIcons.render(graphics, entity, x, y, 16)
                    true
                }
                else -> false
            }
        } catch (_: IllegalArgumentException) { false }
    }

    private fun keepVisible() {
        offset = paletteGridOffset(selected, offset, visibleRows, columns)
    }

    private fun itemStack(entry: Entry?): ItemStack? {
        if (entry == null) return null
        val suggestion = suggestions[entry.id]
        val id = if (suggestion?.kind == SelectionKind.ITEMS) suggestion.iconId ?: suggestion.value
            else if (entry.id.startsWith("item:")) entry.itemId else null
        if (id == null) return null
        return try {
            stacks.getOrPut(id) { Spotlight.stack(id) }.takeUnless { it.isEmpty }
        } catch (failure: Exception) {
            error = "Cannot load item: ${failure.message ?: failure.javaClass.simpleName}"
            null
        }
    }

    private fun detail(entry: Entry): String {
        itemStack(entry)?.let { stack ->
            return listOfNotNull(ItemFacts.summary(stack), entry.detail.takeIf { it.isNotBlank() }).joinToString(" · ")
        }
        val cmd = command(entry.id)
        return cmd?.let(::unavailable) ?: if (flow.state.stage == PaletteStage.QUANTITY) {
            if (quantityValue() == null) "Enter a whole number from 1 to ${quantityLimit()}"
            else "${flow.state.itemId} × ${input.value.ifBlank { "1" }}${flow.state.give?.let { " · Target: ${it.target}" }.orEmpty()} · Enter to run"
        } else if (input.value.trim() == "/seed") "Custom seed copies known full seed · singleplayer only"
        else entry.detail.ifBlank { "Enter to choose" }
    }


    private fun rebuildRows() {
        val hadRowFocus = rows.any { it.isFocused }
        rows.forEach(::removeWidget)
        rows.clear()
        results.drop(offset).take(visibleCapacity).forEachIndexed { index, entry ->
            if (listTop + (index / columns + 1) * rowHeight > footerTop - 4) return@forEachIndexed
            val absolute = offset + index
            val reason = entryReason(entry)
            val caption = if (flow.state.stage == PaletteStage.QUANTITY) "Run ${entry.title}" else entry.title
            val isRecommended = entry.id.removePrefix("spotlight:") in recommended
            val detailText = detail(entry)
            val suggestion = suggestions[entry.id]
            val itemId = if (suggestion?.kind == SelectionKind.ITEMS) suggestion.iconId ?: suggestion.value
                else if (entry.id.startsWith("item:") || flow.state.stage == PaletteStage.QUANTITY) entry.itemId ?: flow.state.itemId else null
            val toolItemId = if (flow.state.stage == PaletteStage.BLOCK && entry.id.startsWith("block:")) requiredBlockToolId(entry.itemId) else null
            val entityIcon: LivingEntity? = if (entry.id.startsWith("entity:")) {
                val key = entry.itemId
                if (key?.startsWith("uuid:") == true) {
                    val uuid = key.removePrefix("uuid:")
                    minecraft?.level?.entitiesForRendering()?.firstOrNull { it is LivingEntity && it.uuid.toString() == uuid } as? LivingEntity
                } else key?.let { EntityIcons.dummy(it) }
            } else null
            val textRoom = cardWidth - 20
            val titleWide = clipped(caption, (textRoom - 28).coerceAtLeast(0))
            val detailWide = clipped(detailText, (textRoom - 28).coerceAtLeast(0))
            val titleNarrow = clipped(caption, (textRoom - 8).coerceAtLeast(0))
            val detailNarrow = clipped(detailText, (textRoom - 8).coerceAtLeast(0))
            val gridTextWidth = (cardWidth - 48).coerceAtLeast(1)
            val gridTitles = if (columns == 3) font.split(Component.literal(caption), gridTextWidth).take(2) else emptyList()
            val gridDetailCount = ((rowHeight - 12) / font.lineHeight - gridTitles.size).coerceAtLeast(0)
            val gridDetails = if (columns == 3) font.split(Component.literal(detailText), gridTextWidth).take(gridDetailCount) else emptyList()
            val narration = Component.literal("$caption. $detailText" + (if (isRecommended) ". Recommendation" else "") + if (entry.id in preferences?.favorites.orEmpty()) ". Favorite" else "")
            val button = object : Button(left + 10 + index % columns * (cardWidth + 6), listTop + index / columns * rowHeight, cardWidth, rowHeight - 2,
                narration, OnPress { activateRow(entry.id) }, CreateNarration { supplier -> supplier.get() }) {
                override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                    val chosen = absolute == selected
                    val pulse = if (animationsEnabled) (sin(pulseTicks * 0.15f) * 0.5f + 0.5f) else 1f
                    val rowA = entrance.rowAlpha(index / columns)
                    val rowDy = entrance.rowOffset(index / columns).toInt()
                    val bg = when {
                        isHoveredOrFocused -> Anim.lerpColor(SpotlightTheme.color(0xFF161D29), SpotlightTheme.color(0xFF2B3F59), Anim.easeOutCubic(if (isHoveredOrFocused) 1f else 0f))
                        chosen -> Anim.lerpColor(SpotlightTheme.color(0xFF161D29), SpotlightTheme.color(0xFF22334B), Anim.easeOutCubic(1f))
                        else -> SpotlightTheme.color(0xFF161D29)
                    }
                    graphics.fill(x, y + rowDy, right, bottom + rowDy, Anim.lerpColor(bg and 0x00FFFFFF, bg, rowA))
                    if (chosen) {
                        val accent = Anim.lerpColor(SpotlightTheme.color(0xFF5A8FD4), SpotlightTheme.color(0xFF81B8FF), pulse)
                        graphics.fill(x, y + rowDy, x + 2, bottom + rowDy, Anim.lerpColor(accent and 0x00FFFFFF, accent, rowA))
                    }
                    graphics.enableScissor(x + 3, y + rowDy, right - 3, bottom + rowDy)
                    val iconX = x + 6
                    val iconY = y + rowDy + (height - 16) / 2
                    val pose = graphics.pose()
                    pose.pushPose()
                    pose.translate(iconX + 8f, iconY + 8f, 0f)
                    pose.scale(rowA, rowA, 1f)
                    pose.translate(-(iconX + 8f), -(iconY + 8f), 0f)
                    val hasIcon = suggestion?.let { renderSuggestionIcon(graphics, it, iconX, iconY) } == true
                    if (toolItemId != null) {
                        try {
                            val stack = stacks.getOrPut(toolItemId) { Spotlight.stack(toolItemId) }
                            graphics.renderItem(stack, iconX, iconY)
                        } catch (failure: Exception) { error = "Cannot render tool icon: ${failure.message ?: failure.javaClass.simpleName}" }
                    }
                    if (itemId != null) {
                        try {
                            val stack = stacks.getOrPut(itemId) { Spotlight.stack(itemId) }
                            graphics.renderItem(stack, iconX, iconY)
                        } catch (failure: Exception) {
                            error = "Cannot render item: ${failure.message ?: failure.javaClass.simpleName}"
                        }
                    }
                    if (entityIcon != null && entityIcon.isAlive) EntityIcons.render(graphics, entityIcon, iconX, iconY, 16)
                    pose.popPose()
                    val wide = itemId != null || toolItemId != null || hasIcon || entityIcon != null
                    val textX = x + if (wide) 28 else 8
                    val titleColor = if (active) SpotlightTheme.color(0xFFF2F5FC) else SpotlightTheme.color(0xFF999FA9)
                    if (columns == 3) {
                        gridTitles.forEachIndexed { line, text ->
                            graphics.themeText(font, text, textX, y + rowDy + 5 + line * font.lineHeight, Anim.lerpColor(titleColor and 0x00FFFFFF, titleColor, rowA))
                        }
                        val detailColor = if (reason == null) SpotlightTheme.color(0xFF9DADC3) else SpotlightTheme.color(0xFFE0AA85)
                        gridDetails.forEachIndexed { line, text ->
                            graphics.themeText(font, text, textX, y + rowDy + 8 + (gridTitles.size + line) * font.lineHeight, Anim.lerpColor(detailColor and 0x00FFFFFF, detailColor, rowA))
                        }
                    } else {
                        graphics.themeText(font, if (wide) titleWide else titleNarrow, textX, y + rowDy + 4, Anim.lerpColor(titleColor and 0x00FFFFFF, titleColor, rowA))
                    }
                    if (columns == 1 && height >= 22) {
                        val detailColor = if (reason == null) SpotlightTheme.color(0xFF9DADC3) else SpotlightTheme.color(0xFFE0AA85)
                        graphics.themeText(font, if (wide) detailWide else detailNarrow, textX, y + rowDy + 15, Anim.lerpColor(detailColor and 0x00FFFFFF, detailColor, rowA))
                    }
                    if (isRecommended) {
                        val label = "Recommendation"
                        val color = SpotlightTheme.color(0xFF81B8FF)
                        graphics.fill(x + 3, y + rowDy + 2, x + 6, bottom + rowDy - 2, Anim.lerpColor(color and 0x00FFFFFF, color, rowA))
                        val labelX = right - font.width(label) - if (entry.id in preferences?.favorites.orEmpty()) 22 else 8
                        if (columns == 1 && labelX > textX + 40) {
                            graphics.fill(labelX - 3, y + rowDy + 3, right - 5, y + rowDy + 14, Anim.lerpColor(bg and 0x00FFFFFF, bg, rowA))
                            graphics.themeText(font, label, labelX, y + rowDy + 4, Anim.lerpColor(color and 0x00FFFFFF, color, rowA))
                        } else if (columns == 3 && height >= 22) {
                            graphics.fill(textX, bottom + rowDy - font.lineHeight - 2, right - 4, bottom + rowDy - 1, Anim.lerpColor(bg and 0x00FFFFFF, bg, rowA))
                            graphics.themeText(font, clipped(label, (right - textX - 4).coerceAtLeast(0)), textX, bottom + rowDy - font.lineHeight - 2, Anim.lerpColor(color and 0x00FFFFFF, color, rowA))
                        }
                    }
                    if (entry.id in preferences?.favorites.orEmpty()) graphics.themeText(font, "★", right - 14, y + rowDy + 5, Anim.lerpColor(0x00FFD27D, SpotlightTheme.color(0xFFFFD27D), rowA))
                    graphics.disableScissor()
                }
            }
            button.active = reason == null && (flow.state.stage != PaletteStage.QUANTITY || quantityValue() != null)
            button.setTooltip(Tooltip.create(narration))
            rows.add(addRenderableWidget(button))
        }
        if (hadRowFocus) setFocused(input)
    }

    private fun updateSelection() {
        val entry = currentEntry()
        selectedDetail = entry?.let(::detail)
        input.message = Component.literal((when (flow.state.stage) {
            PaletteStage.QUANTITY -> "Quantity, blank = 1, up to ${quantityLimit()}"
            PaletteStage.NUMBER -> "Enter a number"
            else -> argumentHint() ?: "Search commands and items"
        }) +
            (entry?.let { ". Selected ${it.title}. ${selectedDetail.orEmpty()}. ${selected + 1} of ${results.size}" } ?: ". No results") +
            (error?.let { ". $it" } ?: "") + ". ${footerHints()}")
    }

    private fun activateRow(id: String) {
        if (searchPending) return
        if (flow.state.stage == PaletteStage.ROOT && input.value.startsWith('/') && !slashCurrent(input.value)) {
            refresh()
            return
        }
        selected = results.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return
        setFocused(input)
        updateSelection()
        routePaletteRowClick(id, id in suggestions,
            complete = { completeSlash(suggestions[it]) },
            activate = { activate(it) })
    }

    private fun quantityLimit(): Int = if (flow.state.give != null || flow.state.commandId == "spotlight:command_give") 6400 else 2304
    private fun quantityValue(): Int? = parseQuantity(input.value.ifBlank { "1" }, quantityLimit())

    private fun activate(clickedId: String? = null) {
        if (searchPending) return
        val state = flow.state
        if (clickedId == null && state.stage == PaletteStage.ROOT) {
            val aliasId = Spotlight.resolveAlias(state.query)
            val aliased = aliasId?.let(::command)
            if (aliased != null) { startCommand(aliased); return }
        }
        if (clickedId == null && state.stage == PaletteStage.ROOT && state.query.startsWith('/')) {
            if (validSlash(state.query)) runSlash(state.query) else completeSlash()
            return
        }
        if (state.stage == PaletteStage.NUMBER) {
            if (state.query.toDoubleOrNull()?.isFinite() != true) { showError("Enter a finite number"); return }
            command(state.commandId)?.let { execute(it, text = state.query) }
            return
        }
        val entry = (if (clickedId == null) currentEntry() else results.firstOrNull { it.id == clickedId }) ?: return
        if (state.stage == PaletteStage.ROOT && entry.id.startsWith("setting:")) {
            val setting = entry.id.removePrefix("setting:")
            if (setting == "hotkey") {
                minecraft!!.setScreen(object : net.minecraft.client.gui.screens.options.controls.KeyBindsScreen(this, minecraft!!.options) {
                    override fun init() {
                        super.init()
                        val mapping = minecraft!!.options.keyMappings.firstOrNull { it.name == "key.spotlight.open" } ?: return
                        val list = children().filterIsInstance<net.minecraft.client.gui.screens.options.controls.KeyBindsList>().firstOrNull() ?: return
                        val entry = list.children().filterIsInstance<net.minecraft.client.gui.screens.options.controls.KeyBindsList.KeyEntry>()
                            .firstOrNull { it.children().filterIsInstance<Button>().firstOrNull()?.message == mapping.translatedKeyMessage } ?: return
                        list.setScrollAmount((list.children().indexOf(entry) * 20).toDouble())
                        setFocused(list)
                        list.setFocused(entry)
                        entry.setFocused(entry.children().first())
                    }
                })
            } else minecraft!!.setScreen(SpotlightSettingsScreen(this, setting))
            return
        }
        if (entry.id == "calculator:copy") {
            dev.spotlight.platform.SpotlightClipboard.copy(entry.title)
            error = "Copied ${entry.title}"
            updateSelection()
            return
        }
        if (state.stage == PaletteStage.QUANTITY) {
            val quantity = quantityValue()
            if (quantity == null) { showError("Quantity must be a whole number from 1 to ${quantityLimit()}"); return }
            if (state.give != null) runSlash("/give ${state.give.target} ${state.itemId} $quantity")
            else command(state.commandId)?.let { execute(it, quantity) }
            return
        }
        if (state.stage == PaletteStage.LOCATIONS) {
            openLocationMenu(entry)
            return
        }
        if (state.stage in listOf(PaletteStage.ENTITY, PaletteStage.BLOCK, PaletteStage.LOCATION) ||
            (state.stage == PaletteStage.ROOT && state.query.startsWith("tp "))) {
            val cmd = command(state.commandId) ?: commands.firstOrNull { it.id == "spotlight:tp" && it.input == CommandInput.LOCATION }
            if (cmd == null) showError("Location teleport command unavailable")
            else execute(cmd, text = entry.itemId ?: entry.id)
            return
        }
        if (itemPicker != null && state.stage == PaletteStage.ITEMS && entry.id.startsWith("item:")) {
            itemPicker.invoke(requireNotNull(entry.itemId))
            minecraft!!.setScreen(parent)
            return
        }
        if (entry.id.startsWith("item:")) {
            val cmd = command(state.commandId)
            flow.chooseItem(requireNotNull(entry.itemId), cmd?.input == CommandInput.ITEM_QUANTITY || state.give != null)
            if (cmd?.input == CommandInput.ITEM) execute(cmd) else enterStage()
        } else command(entry.id)?.let(::startCommand)
    }

    private fun startCommand(cmd: SpotlightCommand) {
        unavailable(cmd)?.let { showError(it); return }
        if (flow.state.stage == PaletteStage.ROOT) namedSubmission = flow.state.query
        when (cmd.input) {
            CommandInput.NONE -> execute(cmd)
            CommandInput.ITEM, CommandInput.ITEM_QUANTITY -> {
                if (flow.state.itemId != null && cmd.input == CommandInput.ITEM) execute(cmd)
                else { flow.chooseCommand(cmd.id, true, cmd.input == CommandInput.ITEM_QUANTITY); enterStage() }
            }
            else -> {
                flow.start(PaletteStage.valueOf(cmd.input.name), cmd.id)
                enterStage()
            }
        }
    }

    private fun runSlash(text: String) = attempt {
        val name = text.drop(1).takeWhile { !it.isWhitespace() }
        val custom = dev.spotlight.platform.CustomCommands.byName(name)
        if (custom != null) {
            dev.spotlight.platform.CustomCommands.run(custom, text.drop(1 + name.length).trim())
        } else {
            Spotlight.executeSlash(text)
        }
        CommandHistory.record(text)
        minecraft!!.setScreen(parent)
    }

    private fun enterStage() {
        if (flow.state.stage == PaletteStage.ROOT) namedSubmission = null
        error = null
        selected = 0
        offset = 0
        rebuildWidgets()
    }

    private fun execute(cmd: SpotlightCommand, quantity: Int = 1, text: String = "") {
        unavailable(cmd)?.let { showError(it); return }
        val itemId = flow.state.itemId
        if (cmd.input in listOf(CommandInput.ITEM, CommandInput.ITEM_QUANTITY) && itemId == null) {
            showError("Choose an item first")
            return
        }
        try {
            minecraft!!.setScreen(parent)
            Spotlight.run(cmd, CommandContext(itemId, quantity, text))
        } catch (failure: Exception) {
            error = "${cmd.title}: ${failure.message ?: failure.javaClass.simpleName}"
            minecraft!!.setScreen(this)
            triggerImmediateNarration(true)
            return
        }
        CommandHistory.record(namedSubmission ?: flow.state.query)
        namedSubmission = null
        try {
            val saved = preferences ?: error("Preferences unavailable")
            if (itemId != null) saved.recordRecent("item:$itemId")
            saved.recordRecent(cmd.id)
        } catch (failure: Exception) {
            error = "Action completed; history not saved: ${failure.message ?: failure.javaClass.simpleName}"

            ToastManager.show("Spotlight", "History not saved: ${error!!}")
        }
    }

    private fun attempt(action: () -> Unit) {
        try { action() } catch (failure: Exception) {
            showError(failure.message ?: failure.javaClass.simpleName)
        }
    }

    private fun editBinding(hotkey: Boolean, selectedCommand: SpotlightCommand? = selectedCommand()) = attempt {
        val cmd = selectedCommand ?: return@attempt
        val settings = Spotlight.settings()
        val current = (if (hotkey) settings.hotkeys else settings.aliases)[cmd.id].orEmpty()
        if (hotkey) {
            minecraft!!.setScreen(HotkeyCaptureScreen(this, "Hotkey: ${cmd.title}", current) { value ->
                settings.setHotkey(cmd.id, value)
            })
            return@attempt
        }
        minecraft!!.setScreen(PromptScreen(this, "Alias: ${cmd.title}", current,
            "One command token; empty clears alias.") { value ->
            settings.setAlias(cmd.id, value)
        })
    }

    private fun selectedLocation(entry: Entry? = currentEntry()): SavedLocation? {
        val id = entry?.itemId ?: return null
        return Spotlight.locations().list(Spotlight.scope()).firstOrNull { it.id == id }
    }

    private fun addLocation() = attempt {
        minecraft!!.setScreen(AddLocationScreen(this))
    }

    private fun editLocation(entry: Entry? = currentEntry()) = attempt {
        val location = selectedLocation(entry) ?: error("Select a location first")
        minecraft!!.setScreen(LocationEditScreen(this, location))
    }

    private fun deleteLocation(entry: Entry? = currentEntry()) = attempt {
        val location = selectedLocation(entry) ?: error("Select a location first")
        minecraft!!.setScreen(ConfirmSpotlightScreen(this,
            "Delete location ${location.name}?",
            "This permanently deletes this saved location. Other worlds are not changed.") {
            attempt { Spotlight.locations().remove(location.scope, location.id); refresh() }
        })
    }

    private fun openLocationMenu(entry: Entry) = attempt {
        val location = selectedLocation(entry) ?: error("Select a location first")
        val teleport = commands.firstOrNull { it.id == "spotlight:tp" && it.input == CommandInput.LOCATION }
        val actions = listOf(
            PaletteMenuAction("Teleport", minecraft!!.player != null && teleport != null && unavailable(teleport) == null,
                "Enter", "Location") {
                if (teleport != null) execute(teleport, text = location.id)
            },
            PaletteMenuAction("Edit location", shortcut = "${primaryModifierLabel}+E", group = "Location") { editLocation(entry) },
            PaletteMenuAction("Copy coordinates", group = "More") {
                dev.spotlight.platform.SpotlightClipboard.copy("${location.x} ${location.y} ${location.z}")
                ToastManager.show("Spotlight", "Coordinates copied: ${location.name}")
            },
            PaletteMenuAction("Delete location (confirm)", shortcut = "${primaryModifierLabel}+Shift+D", group = "More") {
                deleteLocation(entry)
            },
        )
        minecraft!!.setScreen(CommandMenuScreen(this, actions))
    }

    private fun canFavorite(): Boolean = !searchPending && currentEntry()?.let {
        preferences != null && !it.id.startsWith("calculator:") && !it.id.startsWith("slash:")
    } == true

    private fun toggleFavorite() {
        if (!canFavorite()) return
        val entry = currentEntry() ?: return
        try {
            val saved = preferences ?: error("Preferences unavailable")
            saved.toggleFavorite(entry.id)
            restoreSearchSelection = entry.id
            refresh()
        } catch (failure: Exception) {
            showError("Favorite not saved: ${failure.message ?: failure.javaClass.simpleName}")
        }
    }

    private fun showError(message: String) {
        error = message
        updateSelection()
        triggerImmediateNarration(true)
    }

    override fun onClose() {
        if (flow.back()) enterStage() else {
            minecraft!!.setScreen(parent)
        }
    }

    override fun removed() {
        removalGeneration++
        searchGeneration++
        searchPending = false
        search?.close()
        search = null
        catalogGeneration = null
        fuzzyIndex = null
        indexGeneration++
        restoreSearchSelection = null
        suggestionGeneration++
        suggestionText = null
        suggestionSnapshot = null
        suggestions = emptyMap()
        super.removed()
    }

    override fun tick() {
        super.tick()
        if (flow.state.stage == PaletteStage.ROOT && input.value.startsWith('/') && !Spotlight.inMenu() && !slashCurrent(input.value)) refresh()
        fuzzyIndex?.let { index ->
            if (!searchPending && !index.isComplete) try {
                fuzzyIndex = index.step(maxMillis = 2, maxEntries = 64) { indexGeneration }
            } catch (_: java.util.concurrent.CancellationException) {
                if (index.generation == indexGeneration) fuzzyIndex = null
            }
        }
        pollSearch()
        pulseTicks++
        entrance.tick()

        nowPlaying?.tick(font)
        val focusedRow = rows.indexOfFirst { it.isFocused }
        if (focusedRow >= 0 && selected != offset + focusedRow) {
            selected = offset + focusedRow
            updateSelection()
        }
    }

    internal fun openMacroTab(index: Int) {
        if (index == 2) minecraft!!.setScreen(MacroListScreen(this))
        else switchTab(index == 1)
    }

    private fun switchTab(locations: Boolean) {
        flow.start(if (locations) PaletteStage.LOCATIONS else PaletteStage.ROOT)
        enterStage()
    }

    private fun footerHints(): String =
        "${if (flow.state.stage == PaletteStage.ROOT && !flow.state.query.startsWith('/')) "↑ History · ↓ Results" else "↑↓ Navigate"} · Enter ${if (flow.state.stage == PaletteStage.LOCATIONS) "Actions" else "Run"} · " +
            (if (flow.state.query.startsWith('/')) "Tab Complete · " else "") +
            "Esc Back · Right-click / ${primaryModifierLabel}+K Actions"

    private fun handleShortcut(shortcut: PaletteShortcut) {
        if (searchPending && shortcut in setOf(PaletteShortcut.MENU, PaletteShortcut.ALIAS, PaletteShortcut.HOTKEY, PaletteShortcut.FAVORITE, PaletteShortcut.EDIT, PaletteShortcut.DELETE)) return
        when (shortcut) {
            PaletteShortcut.ALL -> switchTab(false)
            PaletteShortcut.LOCATIONS -> switchTab(true)
            PaletteShortcut.MACROS -> openMacroTab(2)
            PaletteShortcut.CYCLE_TABS -> openMacroTab(cyclePaletteTab(if (flow.state.stage == PaletteStage.LOCATIONS) 1 else 0, false))
            PaletteShortcut.MENU -> openMenu()
            PaletteShortcut.ALIAS -> editBinding(false)
            PaletteShortcut.HOTKEY -> editBinding(true)
            PaletteShortcut.FAVORITE -> toggleFavorite()
            PaletteShortcut.CATALOGS -> minecraft!!.setScreen(CatalogScreen(this))
            PaletteShortcut.SELECTOR -> if (!openSelector()) showError("Place cursor on a selector in a /command first")
            PaletteShortcut.ADD -> addLocation()
            PaletteShortcut.EDIT -> editLocation()
            PaletteShortcut.DELETE -> deleteLocation()
            PaletteShortcut.SYNC -> attempt { error = Spotlight.syncLocations(); refresh() }
            PaletteShortcut.CLOSE -> minecraft!!.setScreen(parent)
        }
    }

    private fun openMenu() {
        if (searchPending) return
        val cmd = selectedCommand()
        val entry = currentEntry()
        val actions = mutableListOf(
            PaletteMenuAction("All", shortcut = "${primaryModifierLabel}+1", group = "Navigation") { switchTab(false) },
            PaletteMenuAction("Locations", shortcut = "${primaryModifierLabel}+2", group = "Navigation") { switchTab(true) },
            PaletteMenuAction("Macros", shortcut = "${primaryModifierLabel}+3", group = "Navigation") { openMacroTab(2) },
            PaletteMenuAction("Focus search", group = "Navigation") { setFocused(input) },
            PaletteMenuAction("Back", shortcut = "Esc", group = "Navigation") { onClose() },
            PaletteMenuAction("Close Spotlight", shortcut = "${primaryModifierLabel}+W", group = "Navigation") { minecraft!!.setScreen(parent) },
            PaletteMenuAction(if (currentEntry()?.id in preferences?.favorites.orEmpty()) "Unfavorite" else "Favorite",
                canFavorite(), "${primaryModifierLabel}+F", "Command") { toggleFavorite() },
            PaletteMenuAction("Set alias", cmd != null, "${primaryModifierLabel}+Shift+A", "Command") { editBinding(false, cmd) },
            PaletteMenuAction("Set hotkey", cmd != null, "${primaryModifierLabel}+Shift+H", "Command") { editBinding(true, cmd) },
        )
        if (flow.state.stage == PaletteStage.LOCATIONS) {
            val location = selectedLocation(entry) != null
            actions += listOf(
                PaletteMenuAction("Add location", minecraft!!.player != null, "${primaryModifierLabel}+N", "Locations") { addLocation() },
                PaletteMenuAction("Edit location", location, "${primaryModifierLabel}+E", "Locations") { editLocation(entry) },
                PaletteMenuAction("Delete location (confirm)", location, "${primaryModifierLabel}+Shift+D", "Locations") { deleteLocation(entry) },
                PaletteMenuAction("Sync locations", shortcut = "${primaryModifierLabel}+S", group = "Locations") { handleShortcut(PaletteShortcut.SYNC) },
            )
        } else actions += PaletteMenuAction("Edit selector",
            selectorSpan(input.value, input.cursorPosition) != null && input.value.startsWith('/'), "${primaryModifierLabel}+E", "Command") {
            handleShortcut(PaletteShortcut.SELECTOR)
        }
        actions += PaletteMenuAction("Data lists", shortcut = "${primaryModifierLabel}+L", group = "Tools") { handleShortcut(PaletteShortcut.CATALOGS) }
        minecraft!!.setScreen(CommandMenuScreen(this, actions))
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val event = MouseButtonEvent(mouseX, mouseY, button)

        if (nowPlaying?.button?.let { it.visible && it.isMouseOver(event.x(), event.y()) } == true)
            return super.mouseClicked(event.x(), event.y(), event.button())
        if (opensPaletteMenu(event.button(),
                event.x() >= left && event.x() < left + panelWidth && event.y() >= top && event.y() < bottom,
                input.isMouseOver(event.x(), event.y()))) {
            val index = rows.indexOfFirst { it.isMouseOver(event.x(), event.y()) }
            if (index >= 0) selected = offset + index
            setFocused(input)
            updateSelection()
            openMenu()
            return true
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            val index = rows.indexOfFirst { it.isMouseOver(event.x(), event.y()) }
            if (index >= 0) {
                if (rows[index].active) results.getOrNull(offset + index)?.let { activateRow(it.id) }
                return true
            }
        }
        return super.mouseClicked(event.x(), event.y(), event.button())
    }

    internal fun handlePaletteShortcut(event: KeyEvent): Boolean {
        val shortcut = paletteShortcut(event.key(), primaryModifier(event), event.hasShiftDown(), event.hasAltDown(),
            flow.state.stage == PaletteStage.LOCATIONS) ?: return false
        if (minecraft!!.screen !== this) minecraft!!.setScreen(this)
        handleShortcut(shortcut)
        return true
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        val openKey = dev.spotlight.platform.SpotlightClient.matchesOpenKey(event.key(), event.scancode())
        if (closeOnOpenKeyArmed && openKey && Spotlight.spotlightSettings?.closeOnOpenKey != false) {
            if (openingKeyReleased) minecraft!!.setScreen(parent)
            return true
        }

        if (handlePaletteShortcut(event)) return true
        if (flow.state.stage == PaletteStage.ROOT && !primaryModifier(event) && !event.hasAltDown() &&
            paletteHistoryFocused(columns, input.isFocused, rows.any { it.isFocused })) {
            if (event.isUp) {
                history.up(input.value, CommandHistory::snapshot)?.let {
                    setQuery(it)
                    setFocused(input)
                    return true
                }
            } else if (event.isDown) {
                history.down()?.let {
                    setQuery(it)
                    setFocused(input)
                    return true
                }
            }
        }
        when {
            columns == 3 && !primaryModifier(event) && !event.hasAltDown() &&
                (event.isUp || event.isDown || event.key() == InputConstants.KEY_LEFT || event.key() == InputConstants.KEY_RIGHT) &&
                (input.isFocused || rows.any { it.isFocused }) -> {
                if (results.isNotEmpty()) {
                    val step = when {
                        event.isUp -> -columns
                        event.isDown -> columns
                        event.key() == InputConstants.KEY_LEFT -> -1
                        else -> 1
                    }
                    selected = (selected + step).coerceIn(0, results.lastIndex)
                    keepVisible()
                    rebuildRows()
                    updateSelection()
                    rows.getOrNull(selected - offset)?.let { setFocused(it) }
                    triggerImmediateNarration(true)
                }
                return true
            }
            event.key() == InputConstants.KEY_TAB && !event.hasShiftDown() && !event.hasAltDown() &&
                input.isFocused && input.value.startsWith('/') -> {
                completeSlash(); return true
            }
            event.key() == InputConstants.KEY_TAB && !event.hasAltDown() -> {
                if (results.isNotEmpty()) {
                    val focusedRow = rows.indexOfFirst { it.isFocused }
                    selected = if (focusedRow < 0) selected else
                        Math.floorMod(offset + focusedRow + if (event.hasShiftDown()) -1 else 1, results.size)
                    keepVisible()
                    rebuildRows()
                    updateSelection()
                    rows.getOrNull(selected - offset)?.let { setFocused(it) }
                    triggerImmediateNarration(true)
                }
                return true
            }
            event.isEscape -> { onClose(); return true }

            (event.isUp || event.isDown) && (input.isFocused || rows.any { it.isFocused }) -> {

                if (results.isNotEmpty()) {
                    selected = Math.floorMod(selected + if (event.isDown) columns else -columns, results.size)
                    keepVisible()
                    rebuildRows()
                    updateSelection()
                    setFocused(input)
                    triggerImmediateNarration(true)
                }
                return true
            }

            event.isConfirmation && primaryModifier(event) && input.isFocused && input.value.trim().startsWith('/') -> {
                runSlash(input.value.trim()); return true
            }
            event.isConfirmation && input.isFocused -> { activate(); if (minecraft!!.screen === this) setFocused(input); return true }
            event.isConfirmation && rows.any { it.isFocused } -> {
                selected = offset + rows.indexOfFirst { it.isFocused }
                activate()
                if (minecraft!!.screen === this) setFocused(input)
                return true
            }
        }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }

    override fun keyReleased(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (dev.spotlight.platform.SpotlightClient.matchesOpenKey(event.key(), event.scancode())) openingKeyReleased = true
        return super.keyReleased(keyCode, scanCode, modifiers)
    }

        override fun charTyped(character: Char, modifiers: Int): Boolean {
        val event = CharacterEvent(character.code, modifiers)
        if (closeOnOpenKeyArmed && !openingKeyReleased && Spotlight.spotlightSettings?.closeOnOpenKey != false) return true
        closeOnOpenKeyArmed = false
        if (!input.isFocused) setFocused(input)
        return super.charTyped(event.codepoint().toChar(), event.modifiers())
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {

        if (results.isNotEmpty() && mouseX >= left && mouseX < left + panelWidth && mouseY >= listTop && mouseY < listTop + visibleRows * rowHeight) {
            val next = (offset - if (vertical > 0) columns else if (vertical < 0) -columns else 0)
                .coerceIn(0, maxOffset)
            if (offset != next) {
                offset = next
                selected = selected.coerceIn(offset, minOf(results.lastIndex, offset + visibleCapacity - 1))
                rebuildRows()
                updateSelection()
            }
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
    }

    private fun clipped(text: String, maxWidth: Int): String =
        if (font.width(text) <= maxWidth) text else font.plainSubstrByWidth(text, (maxWidth - font.width("…")).coerceAtLeast(0)) + "…"

    override fun getNarrationMessage(): Component = Component.literal("Spotlight. " +
        if (::input.isInitialized) input.message.string else "Search commands and items")

    private var backgroundRendered = false

    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        if (backgroundRendered) return
        val behind = parent
        if (behind != null) {
            runCatching {
                behind.render(graphics, mouseX, mouseY, delta)
            }
            graphics.flush()
            graphics.fill(0, 0, width, height, SpotlightTheme.color(0x66060A12))
            graphics.flush()
        } else {
            graphics.fill(0, 0, width, height, SpotlightTheme.color(0x99060A12))
        }
    }

    private fun clockTexts(): Pair<String, String> {
        val ticks = ((minecraft!!.level?.dayTime() ?: 0L) % 24000L).toInt()
        val mc = "%02d:%02d".format((ticks / 1000 + 6) % 24, (ticks % 1000) * 60 / 1000)
        val now = java.time.LocalTime.now()
        return mc to "%02d:%02d:%02d".format(now.hour, now.minute, now.second)
    }

    private fun clockReserve(): Int {
        val (mc, real) = clockTexts()
        return (font.width("IRL") + 4 + font.width(real) + 12) + (font.width("MC") + 4 + font.width(mc) + 12) + 12
    }

    private fun renderClocks(graphics: GuiGraphics, rightX: Int, y: Int, contentA: Float) {
        val (mc, real) = clockTexts()
        val x = clockBox(graphics, "IRL", real, rightX, y, contentA, 0xFF7CFC9A.toInt())
        clockBox(graphics, "MC", mc, x - 4, y, contentA, 0xFF81B8FF.toInt())
    }

    private fun clockBox(graphics: GuiGraphics, label: String, time: String, rightX: Int, y: Int, contentA: Float, digit: Int): Int {
        val labelW = font.width(label)
        val w = labelW + 4 + font.width(time) + 12
        val x = rightX - w
        graphics.fill(x, y, rightX, y + 18, Anim.lerpColor(SpotlightTheme.color(0xF20B1220) and 0x00FFFFFF, SpotlightTheme.color(0xF20B1220), contentA))
        graphics.renderOutline(x, y, w, 18, Anim.lerpColor(SpotlightTheme.color(0xFF415877) and 0x00FFFFFF, SpotlightTheme.color(0xFF415877), contentA))
        graphics.themeText(font, label, x + 6, y + 5, Anim.lerpColor(SpotlightTheme.color(0xFF9DADC3) and 0x00FFFFFF, SpotlightTheme.color(0xFF9DADC3), contentA))
        graphics.themeText(font, time, x + 6 + labelW + 4, y + 5, Anim.lerpColor(digit and 0x00FFFFFF, digit, contentA))
        return x
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        renderBackground(graphics, mouseX, mouseY, delta)
        graphics.pose().pushPose()
        graphics.pose().translate(0.0, 0.0, 500.0)
        try {
        val contentA = entrance.contentAlpha
        val dy = entrance.rowOffset(0).toInt()
        val panelColor = Anim.lerpColor(SpotlightTheme.color(0xFA101722) and 0x00FFFFFF, SpotlightTheme.color(0xFA101722), contentA)
        val borderColor = Anim.lerpColor(SpotlightTheme.color(0xFF415877) and 0x00FFFFFF, SpotlightTheme.color(0xFF415877), contentA)
        graphics.fill(left, top + dy, left + panelWidth, bottom + dy, panelColor)
        graphics.renderOutline(left, top + dy, panelWidth, panelHeight, borderColor)
        val wireProgress = entrance.wire
        val wireW = (panelWidth * wireProgress).toInt()
        if (wireW > 0) graphics.fill(left, top + dy, left + wireW, top + dy + 2, Anim.lerpColor(0x0081B8FF, SpotlightTheme.color(0xFF81B8FF), contentA))
        graphics.enableScissor(left + 4, top + dy, left + panelWidth - 4, bottom + dy)
        val heading = when (flow.state.stage) {
            PaletteStage.ROOT -> "Spotlight"
            PaletteStage.ITEMS -> if (itemPicker != null) "Choose fuel" else "${command(flow.state.commandId)?.title.orEmpty()} › Choose item"
            PaletteStage.ACTIONS -> "${items.firstOrNull { it.itemId == flow.state.itemId }?.title ?: flow.state.itemId} › Choose action"
            PaletteStage.QUANTITY -> "${command(flow.state.commandId)?.title ?: "/give ${flow.state.give?.target}"} › Quantity"
            PaletteStage.NUMBER -> "${command(flow.state.commandId)?.title} › Number"
            PaletteStage.ENTITY -> "${command(flow.state.commandId)?.title} › Entity"
            PaletteStage.BLOCK -> "${command(flow.state.commandId)?.title} › Block"
            PaletteStage.LOCATION -> "${command(flow.state.commandId)?.title} › Location"
            PaletteStage.LOCATIONS -> "Locations"
        }
        graphics.themeText(font, clipped(heading, (panelWidth - 24 - clockReserve()).coerceAtLeast(0)), left + 12, top + 12 + dy, Anim.lerpColor(SpotlightTheme.color(0xFFF2F5FC) and 0x00FFFFFF, SpotlightTheme.color(0xFFF2F5FC), contentA))
        renderClocks(graphics, left + panelWidth - 8, top + 5 + dy, contentA)
        graphics.disableScissor()
        if (::input.isInitialized) {
            input.y = top + 29 + dy
            input.visible = contentA >= 0.98f
        }
        tabs.forEachIndexed { i, tab -> tab.animAlpha = entrance.rowAlpha(i); tab.animDy = entrance.rowOffset(i).toInt(); tab.visible = tab.animAlpha > 0.02f }
        nowPlaying?.button?.let { it.animAlpha = contentA; it.animDy = dy; it.visible = it.active && contentA > 0.02f }
        backgroundRendered = true
        try { super.render(graphics, mouseX, mouseY, delta) } finally { backgroundRendered = false }
        graphics.enableScissor(left + 4, top + dy, left + panelWidth - 4, bottom + dy)
        if (!searchPending && results.isEmpty() && listTop + 20 < footerTop) graphics.themeText(font, argumentHint() ?: if (input.value.trim() == "/seed") "Custom seed copies known full seed · singleplayer only" else if (input.value.startsWith('/')) "Enter runs valid command · Tab completes · ${primaryModifierLabel}+Enter forces · ${primaryModifierLabel}+E edits target" else "No matches. Try an item ID or shorter query.", left + 15, listTop + 8 + dy, Anim.lerpColor(SpotlightTheme.color(0xFF9DADC3) and 0x00FFFFFF, SpotlightTheme.color(0xFF9DADC3), contentA))
        val status = (if (searchPending && search?.state()?.searching == true && System.nanoTime() - searchStartedAt >= 150_000_000L) "Searching…" else null) ?: error ?: themeWarning ?: argumentHint() ?: (if (flow.state.stage == PaletteStage.LOCATIONS) Spotlight.locationSyncStatus() else null) ?: selectedDetail ?: "Search commands and every loaded item"
        graphics.fill(left + 8, footerTop - 3 + dy, left + panelWidth - 8, footerTop - 2 + dy, Anim.lerpColor(SpotlightTheme.color(0xFF243146) and 0x00FFFFFF, SpotlightTheme.color(0xFF243146), contentA))
        graphics.enableScissor(left + 12, footerTop + dy, left + 12 + footerTextWidth, bottom + dy)
        val statusColor = if (error != null || themeWarning != null) SpotlightTheme.color(0xFFFFA49A) else SpotlightTheme.color(0xFF9DADC3)
        graphics.themeText(font, clipped(status, footerTextWidth), left + 12, footerTop + dy, Anim.lerpColor(statusColor and 0x00FFFFFF, statusColor, contentA))
        footerLines.forEachIndexed { index, line ->
            graphics.themeText(font, line, left + 12, footerTop + 13 + index * font.lineHeight + dy, Anim.lerpColor(SpotlightTheme.color(0xFF9DADC3) and 0x00FFFFFF, SpotlightTheme.color(0xFF9DADC3), contentA))
        }
        graphics.disableScissor()
        if (results.size > visibleCapacity) {
            val track = minOf(visibleRows * rowHeight - 2, footerTop - listTop - 4).coerceAtLeast(1)
            val thumb = (track * visibleCapacity / results.size).coerceAtLeast(6).coerceAtMost(track)
            val y = listTop + (track - thumb) * offset / maxOffset.coerceAtLeast(1)
            graphics.fill(left + panelWidth - 9, listTop + dy, left + panelWidth - 7, listTop + track + dy, Anim.lerpColor(SpotlightTheme.color(0xFF243146) and 0x00FFFFFF, SpotlightTheme.color(0xFF243146), contentA))
            graphics.fill(left + panelWidth - 9, y + dy, left + panelWidth - 7, y + thumb + dy, Anim.lerpColor(SpotlightTheme.color(0xFF81B8FF) and 0x00FFFFFF, SpotlightTheme.color(0xFF81B8FF), contentA))
        }
        graphics.disableScissor()
        if (error != null && mouseX >= left + 12 && mouseX < left + 12 + footerTextWidth && mouseY >= footerTop && mouseY < footerTop + 12)
            graphics.setTooltipForNextFrame(font, Component.literal(error!!), mouseX, mouseY)
        } finally {
            graphics.flush()
            graphics.pose().popPose()
        }
    }
}
