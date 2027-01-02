package zone.hory.spotlight.ui

import zone.hory.spotlight.core.AdaptiveSearch
import zone.hory.spotlight.platform.SearchDiagnostics
import zone.hory.spotlight.core.PaletteCalculations
import zone.hory.spotlight.platform.UtilityData
import zone.hory.spotlight.core.SavedLocation

import zone.hory.spotlight.core.Entry
import zone.hory.spotlight.core.SearchOperators
import net.minecraft.core.registries.BuiltInRegistries
import zone.hory.spotlight.core.FuzzyIndex
import zone.hory.spotlight.core.Preferences
import zone.hory.spotlight.core.parseQuantity
import com.mojang.brigadier.StringReader
import zone.hory.spotlight.platform.CommandSuggestion
import zone.hory.spotlight.platform.CommandSuggestions
import zone.hory.spotlight.platform.commandDispatcher
import zone.hory.spotlight.platform.SelectionKind
import zone.hory.spotlight.platform.ItemFacts
import net.minecraft.client.Minecraft
import net.minecraft.world.entity.LivingEntity
import net.minecraft.client.gui.components.PlayerFaceExtractor
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.resources.Identifier
import zone.hory.spotlight.platform.CommandContext
import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.SpotlightCommand
import zone.hory.spotlight.platform.aliasesForCommand
import zone.hory.spotlight.platform.promoteBlock
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.Tooltip

import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.CharacterEvent
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.BannerItem

import net.minecraft.world.phys.HitResult
import zone.hory.spotlight.platform.BackgroundTasks
import net.minecraft.core.component.DataComponents
import com.mojang.blaze3d.platform.InputConstants
import kotlin.math.sin


internal fun completeSearchOperator(text: String, cursor: Int, values: Map<String, List<String>>): Pair<String, Int>? {
    if (!text.startsWith('!') || cursor !in 1..text.length) return null
    val start = (1 until cursor).lastOrNull { text[it].isWhitespace() }?.plus(1) ?: 1
    val end = (cursor until text.length).firstOrNull { text[it].isWhitespace() } ?: text.length
    val raw = text.substring(start, cursor)
    val token = raw.removePrefix("-").lowercase()
    val field = token.substringBefore(':')
    val completion = if (':' !in token) {
        listOf("mod", "tool", "tier", "light", "stack", "durability", "tag", "color", "is")
            .firstOrNull { it.startsWith(token) && (it in values || it in listOf("light", "stack", "durability")) }?.plus(":")
    } else {
        val prefix = token.substringAfter(':')
        val value = values[field]?.firstOrNull { it.startsWith(prefix) || field == "tag" && it.substringAfter(':').startsWith(prefix) }
        value?.let { "$field:$it" }
    } ?: return null
    val replacement = (if (raw.startsWith('-')) "-" else "") + completion
    val space = !completion.endsWith(':')
    val result = text.replaceRange(start, end, replacement + if (space && end == text.length) " " else "")
    return result to (start + replacement.length + if (space) 1 else 0)
}


internal fun liveOperatorEntry(slot: Int, stack: ItemStack): Entry? {
    if (stack.isEmpty) return null
    val facts = ItemFacts.searchMetadata(stack)
    if ("is:enchanted" !in facts) return null
    val id = BuiltInRegistries.ITEM.getKey(stack.item).toString()
    val block = (stack.item as? net.minecraft.world.item.BlockItem)?.block
    val color = block?.let { zone.hory.spotlight.platform.BlockPalette.operatorColors?.get(BuiltInRegistries.BLOCK.getKey(it).toString()) }
    return Entry("item:live/$slot:$id", "${stack.hoverName.string} · Inventory slot $slot", "$id · Live, inspect only", id,
        ItemFacts.operatorMetadata(facts, BuiltInRegistries.ITEM.get(Identifier.parse(id)).orElseThrow(), color))
}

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
    suppressOpeningCharacter: Boolean = false,
) : Screen(Component.literal("Spotlight")) {
    private var closeOnOpenKeyArmed = openedByKey
    private var openingKeyReleased = !suppressOpeningCharacter && !zone.hory.spotlight.platform.SpotlightClient.isOpenKeyDown()
    private var openingCharacterPending = suppressOpeningCharacter
    private val flow = PaletteFlow()
    private val options = PaletteOptions()
    private val pins = mutableSetOf<String>()
    private val showPreview get() = Spotlight.spotlightSettings?.sidePreview == true
    private var previewWidth = 0
    private var previewLines = emptyList<net.minecraft.util.FormattedCharSequence>()
    private var previewStack: ItemStack? = null

    private val history = HistoryNavigation()
    private var changingInput = false
    private var namedSubmission: String? = null
    private var commands = emptyList<SpotlightCommand>()
    private var customCommandGeneration = -1L
    private var items = emptyList<Entry>()
    private val candidates = PaletteCandidates()
    private var operatorToken: Any? = null
    private var liveStacks = emptyList<ItemStack>()
    private var liveEntries = emptyMap<String, Entry>()
    private var watchInventory = false
    private var activeFilters = false

    private fun inventoryChanged(): Boolean {
        val inventory = minecraft.player?.inventory ?: return liveStacks.isNotEmpty()
        return inventory.containerSize != liveStacks.size || liveStacks.indices.any { !ItemStack.matches(liveStacks[it], inventory.getItem(it)) }
    }

    private fun updateLiveEntries() {
        val inventory = minecraft.player?.inventory
        liveStacks = if (inventory == null) emptyList() else List(inventory.containerSize) { inventory.getItem(it).copy() }
        liveEntries = liveStacks.mapIndexedNotNull(::liveOperatorEntry).associateBy { it.id }
    }
    private data class SearchInput(val query: String, val index: FuzzyIndex, val favorites: Set<String>, val recent: List<String>, val limit: Int, val filters: List<zone.hory.spotlight.core.SearchOperator>)
    private data class SearchCatalog(val stage: PaletteStage, val entries: List<Entry>, val connection: Any?, val language: Any, val resources: Any)
    private var search: AdaptiveSearch<SearchInput, Pair<PaletteStage, String>, Long, List<Entry>>? = null
    private var catalogGeneration: SearchCatalog? = null
    private var restoreSearchSelection: String? = null
    private var searchGeneration = 0L
    private var indexGeneration = 0L
    private var fuzzyIndex: FuzzyIndex? = null
    private var searchPending = false
    private var searchStartedAt = 0L
    private var searchBlock: String? = null
    private var searchCalculation: Entry? = null
    private var calculationAnswer: PaletteCalculations.Answer? = null
    @Volatile private var calculationGeneration = 0L
    private data class NativeCalculation(val query: String, val connection: Any?, val resources: Any, val answer: PaletteCalculations.Answer)
    private var completedCalculation: NativeCalculation? = null
    private var results = emptyList<Entry>()
    private var recommended = emptySet<String>()
    private val rows = mutableListOf<Button>()
    private val inlineSliders = mutableListOf<net.minecraft.client.gui.components.AbstractSliderButton>()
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
    private var itemFactsPanel: ItemFactsPanel? = null
    private var paletteScale = 1f
    private var actionRowBudget = -1
    private var actionRelayoutPending = false
    private var footerLines = emptyList<net.minecraft.util.FormattedCharSequence>()
    private val entrance = CurtainEntrance()
    private val tabs = mutableListOf<SpotlightButton>()



    override fun isPauseScreen() = false

    override fun setInitialFocus() {
        if (::input.isInitialized) setFocused(input) else super.setInitialFocus()
    }

    override fun init() {
        if (itemPicker != null && flow.state.stage == PaletteStage.ROOT) flow.start(PaletteStage.ITEMS)
        val selectedId = flow.state.selectedId
        restoreSearchSelection = selectedId
        themeWarning = SpotlightTheme.open().warnings.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        val window = minecraft.window
        val viewport = paletteViewport(width, height, window.guiScale, window.screenWidth, window.width, Spotlight.spotlightSettings?.paletteSize ?: 100)
        paletteScale = viewport.scale
        val width = viewport.width
        val height = viewport.height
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
        val actionStage = flow.state.stage == PaletteStage.ACTIONS && flow.state.itemId != null
        val selectedItem = if (actionStage) flow.state.itemId?.let { id -> runCatching { Spotlight.stack(id) }.getOrNull() } else null
        val (actionRows, factsHeight) = if (selectedItem != null) {
            val visibleActions = if (actionRowBudget >= 0) actionRowBudget else 4
            paletteActionLayout(height, footerHeight, rowHeight, (visibleActions + columns - 1) / columns,
                itemFactsPreferredHeight(selectedItem, (panelWidth - 20).coerceAtLeast(1)))
        } else 0 to 0
        visibleRows = if (actionStage) actionRows.coerceAtLeast(1) else paletteListRows(height, footerHeight, rowHeight)
        panelHeight = minOf(height, 86 + visibleRows * rowHeight + factsHeight + footerHeight)
        if (columns == 3 && !actionStage) {
            val listHeight = visibleRows * rowHeight
            visibleRows = paletteGridRows(listHeight, rowHeight)
            rowHeight = listHeight / visibleRows
        }
        previewWidth = if (showPreview) sidePreviewWidth(width, panelWidth) else 0
        left = (width - panelWidth - if (previewWidth > 0) previewWidth + 8 else 0) / 2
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
            PaletteStage.NUMBER -> if (flow.state.commandId == "spotlight:find_blocks") "Nearest block count: 1–64" else "Enter a number"
            else -> if (flow.state.within != null) "Narrow current results…" else "Search or ask: 4 level beacon · 1395 xp · calculators"
        }))
        customCommandGeneration = zone.hory.spotlight.platform.CustomCommands.generation
        input.value = flow.state.query
        if (flow.state.stage == PaletteStage.NUMBER && flow.state.commandId == "spotlight:find_blocks") input.setHighlightPos(0)
        input.setResponder { text ->
            if (!changingInput) {
                history.edited()
                val cursor = input.cursorPosition
                val expanded = if (flow.state.rootSearch && text.startsWith('/') &&
                    cursor > 0 && text[cursor - 1] == ' ' && slashCurrent(text.removeRange(cursor - 1, cursor)))
                    CommandSuggestions.completeOnSpace(text, cursor, suggestions.values.toList()) else null
                if (expanded != null) {
                    setQuery(expanded.first, expanded.second)
                } else {
                    queryChanged(text)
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
        itemFactsPanel = if (factsHeight > 0) {
            val stack = selectedItem ?: ItemStack.EMPTY
            addRenderableWidget(ItemFactsPanel(font, left + 10, listTop + visibleRows * rowHeight,
                (panelWidth - 20).coerceAtLeast(1), factsHeight)).also { it.select(stack) }
        } else null
        nowPlaying = NowPlayingWidget(font, left + panelWidth - 12 - footerLayout.widgetWidth,
            footerTop, footerLayout.widgetWidth) { minecraft.gui.setScreen(CurrentSongScreen(this)) }.also {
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
        queryChanged(input.value)
    }

    private fun queryChanged(text: String) {
        val themePreview = options.previewId == "spotlight:themes"
        options.cancel()
        flow.edit(text)
        restoreSearchSelection = null
        input.setSuggestion(null)
        selected = 0
        offset = 0
        if (themePreview) {
            val cursor = input.cursorPosition
            rebuildWidgets()
            input.setCursorPosition(cursor)
            input.setHighlightPos(cursor)
        } else refresh()
    }

    private var operatorExamples = emptyList<Pair<String, String>>()

    private fun operatorGuide(): List<Pair<String, String>> {
        val values = Spotlight.operatorSuggestions()
        return buildList {
            add("mod:<namespace>" to "!mod:minecraft food")
            values["tool"]?.firstOrNull()?.let { add("Mining tag, not held tool" to "!tool:$it") }
            values["tier"]?.firstOrNull()?.let { add("Minimum harvest tier" to "!tier:$it") }
            add("light:0–15" to "!light:>=12 torch")
            add("stack:0–99" to "!stack:>=16")
            add("Max durability" to "!durability:>1000")
            values["tag"]?.firstOrNull()?.let { add("tag:<namespace:path>" to "!tag:$it") }
            values["color"]?.firstOrNull()?.let { add("Nearest texture dye" to "!color:$it") }
            add("Food / live enchantments" to "!is:food · !is:enchanted")
        }
    }

    private fun renderOperatorGuide(graphics: GuiGraphicsExtractor, alpha: Float) {
        val x = left + 15
        val y = listTop + 6
        val line = font.lineHeight + 3
        graphics.themeText(font, "Search operators · Tab completes", x, y,
            Anim.lerpColor(0x0081B8FF, SpotlightTheme.color(0xFF81B8FF), alpha))
        operatorExamples.forEachIndexed { index, (operator, example) ->
            val yy = y + 17 + index * line
            if (yy + font.lineHeight >= footerTop - 2) return@forEachIndexed
            graphics.themeText(font, operator, x, yy,
                Anim.lerpColor(0x00F2F5FC, SpotlightTheme.color(0xFFF2F5FC), alpha))
            graphics.themeText(font, example, x + 150, yy,
                Anim.lerpColor(0x009DADC3, SpotlightTheme.color(0xFF9DADC3), alpha))
        }
    }

    private fun completeOperator(): Boolean {
        val (text, cursor) = completeSearchOperator(input.value, input.cursorPosition, Spotlight.operatorSuggestions()) ?: return false
        if (text.length > 32768) return false
        setQuery(text, cursor)
        setFocused(input)
        return true
    }

    private var hintKey: String? = null
    private var hintConnection: Any? = null
    private var cachedHint: String? = null
    private fun argumentHint(): String? {
        if (!flow.state.rootSearch || !input.value.startsWith('/')) return null
        val connection = Minecraft.getInstance()?.connection
        val key = input.value
        if (key != hintKey || connection !== hintConnection) {
            hintKey = key
            hintConnection = connection
            cachedHint = CommandSuggestions.argumentHint(key)
        }
        return cachedHint
    }

    private var indexedCommands: List<SpotlightCommand>? = null
    private var commandsById = emptyMap<String, SpotlightCommand>()
    private fun command(id: String?): SpotlightCommand? {
        if (indexedCommands !== commands) {
            commandsById = buildMap {
                for (command in commands) putIfAbsent(command.id, command)
            }
            indexedCommands = commands
        }
        return commandsById[id]
    }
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
        if (flow.state.rootSearch && input.value.startsWith('/')) {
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
            return zone.hory.spotlight.platform.worldUnavailable()
        }
        return null
    }

    private fun pollSearch() {
        if (!searchPending || minecraft.gui.screen() !== this) return
        val state = search?.state() ?: return
        if (state.generation != searchGeneration) return
        val catalog = catalogGeneration ?: return
        if (catalog.connection !== minecraft.connection || catalog.language !== net.minecraft.locale.Language.getInstance() ||
            catalog.resources !== minecraft.resourceManager || operatorToken !== Spotlight.operatorGeneration() ||
            (watchInventory && inventoryChanged())) {
            if (refreshing) return
            search?.reset()
            searchPending = false
            refresh()
            return
        }
        val outcome = state.result ?: return
        searchPending = false
        outcome.fold(onSuccess = ::acceptSearchResults, onFailure = { failure ->
            results = emptyList()
            restoreSearchSelection = null
            error = failure.message ?: failure.javaClass.simpleName
            rebuildRows()
            updateSelection()
        })
    }

    private fun acceptSearchResults(found: List<Entry>) {
        val catalog = catalogGeneration ?: return
        searchPending = false
        results = found
        searchBlock?.let { results = promoteBlock(results, flow.state.query, it) }
        if (flow.state.rootSearch && flow.state.query.isBlank()) {
            results = rankRecommendations(results, { it.id.removePrefix("spotlight:") in recommended }, { entryReason(it) != null })
        }
        val firstMatch = results.firstOrNull()?.id
        if (!activeFilters && canPin() && pins.isNotEmpty()) {
            results = withPins(results, catalog.entries, pins)
            if (flow.state.query.isNotBlank() && restoreSearchSelection == null) restoreSearchSelection = firstMatch
        }
        results = listOfNotNull(searchCalculation) + results
        selected = restoreSearchSelection?.let { id -> results.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
            ?: selected.coerceIn(0, (results.size - 1).coerceAtLeast(0))
        restoreSearchSelection = null
        if (flow.state.stage == PaletteStage.ACTIONS && actionRowBudget != results.size) {
            actionRowBudget = results.size
            actionRelayoutPending = true
        }
        offset = offset.coerceIn(0, maxOffset)
        keepVisible()
        val started = SearchDiagnostics.start()
        rebuildRows()
        SearchDiagnostics.record(SearchDiagnostics.Stage.PALETTE_ROWS, started, input = results.size)
        updateSelection()
    }

    private fun refresh() {
        if (!::input.isInitialized || refreshing) return
        refreshing = true
        try {
            val state = flow.state
            val token = Spotlight.operatorGeneration()
            if (operatorToken !== token) {
                val loadedItems = Spotlight.items()
                operatorToken = token
                stacks.clear()
                catalogGeneration = null
                items = loadedItems
                liveStacks = emptyList()
                liveEntries = emptyMap()
            }
            activeFilters = false
            watchInventory = false
            calculationGeneration++
            calculationAnswer = null
            searchCalculation = null
            if (!state.rootSearch || completedCalculation?.let {
                    it.query != state.query || it.connection !== minecraft.connection || it.resources !== minecraft.resourceManager
                } == true) completedCalculation = null
            if (state.query.startsWith('!') && (state.query.trim() == "!" || state.query.contains("color:", ignoreCase = true)))
                Spotlight.requestOperatorColors()
            if (state.stage == PaletteStage.ROOT && state.query.trim() == "!") {
                operatorExamples = operatorGuide()
                error = null
                suggestionGeneration++
                suggestionText = null
                suggestionSnapshot = null
                suggestions = emptyMap()
                search?.reset()
                searchPending = false
                searchGeneration++
                results = emptyList()
                selected = 0
                rebuildRows()
                updateSelection()
                return
            }
            if (state.rootSearch && state.query.startsWith('/') && !Spotlight.inMenu()) {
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
            val naturalTp = state.rootSearch && state.query.startsWith("tp ")
            val directBlocks = if (state.rootSearch) directBlockSearch(state.query) else null
            val blockQuery = when {
                state.stage == PaletteStage.BLOCK && state.commandId == "spotlight:find_blocks" -> blockSearchArguments(state.query).block
                state.rootSearch -> directBlocks?.block
                else -> null
            }
            val parsed = if (naturalTp) zone.hory.spotlight.core.ParsedSearch(state.query.removePrefix("tp "), emptyList())
                else SearchOperators.parse(blockQuery ?: state.query)
            activeFilters = parsed.operators.isNotEmpty()
            val colors = parsed.operators.filter { it.field == "color" }
            val unavailable = when {
                parsed.error != null -> parsed.error
                colors.isEmpty() -> null
                else -> {
                    Spotlight.requestOperatorColors()
                    Spotlight.operatorColorStatus() ?: colors.firstOrNull { it.value !in Spotlight.operatorSuggestions()["color"].orEmpty() }
                        ?.let { "Unknown texture color '${it.value.take(32)}'. Use Tab for loaded colors." }
                }
            }
            if (unavailable != null) {
                search?.reset()
                searchPending = false
                searchGeneration++
                error = unavailable
                results = emptyList()
                rebuildRows()
                updateSelection()
                return
            }
            watchInventory = state.stage == PaletteStage.ROOT && (parsed.operators.any { it.field == "is" && it.value == "enchanted" && !it.excluded } ||
                state.within?.any { it.id.startsWith("item:live/") } == true)
            if (watchInventory && inventoryChanged()) updateLiveEntries()
            val settings = Spotlight.settings()
            val aliases = settings.aliases
            val hotkeys = settings.hotkeys
            candidates.update(commands, if (activeFilters && state.stage == PaletteStage.ITEMS) Spotlight.operatorItems() else items,
                aliases, hotkeys, if (itemPicker != null) pickerItemIds else null,
                minecraft.connection, net.minecraft.locale.Language.getInstance(), minecraft.resourceManager)
            val commandEntry = { command: SpotlightCommand -> commandEntry(command, aliases, hotkeys) }
            val entries = when (state.stage) {
                PaletteStage.ROOT -> if (activeFilters) Spotlight.operatorEntries() else
                    candidates.root(state.query.isNotBlank() || state.within != null || pins.any { it.startsWith("setting:") }, commandEntry)
                PaletteStage.ITEMS -> candidates.items()
                PaletteStage.ACTIONS -> candidates.actions(commandEntry)
                PaletteStage.QUANTITY -> listOf(command(state.commandId)?.let(commandEntry) ?: Entry("give:run", "Give ${state.itemId}", "Target: ${state.give?.target}"))
                PaletteStage.NUMBER -> listOfNotNull(command(state.commandId)?.let(commandEntry))
                PaletteStage.ENTITY -> Spotlight.entities()
                PaletteStage.BLOCK -> if (activeFilters) Spotlight.operatorBlocks() else Spotlight.blocks()
                PaletteStage.LOCATION, PaletteStage.LOCATIONS -> Spotlight.locationEntries()
            }

            val recognizedCalculation = if (state.rootSearch && directBlocks == null && !state.query.startsWith('!') && !state.query.startsWith('/')) PaletteCalculations.evaluate(state.query) else null
            if (recognizedCalculation?.native == null) completedCalculation = null
            val calculation = completedCalculation?.answer ?: recognizedCalculation
            val searchEntries = if (naturalTp) Spotlight.locationEntries().toList() else if (state.within != null) {
                state.within.mapNotNull { row -> when {
                    row.id.startsWith("custom:") -> command(row.id)?.takeUnless { activeFilters }?.let(commandEntry)
                    row.id.startsWith("item:live/") -> liveEntries[row.id]
                    row.id.startsWith("item:") || row.id.startsWith("block:") -> Spotlight.catalogEntry(row.id, activeFilters)
                    else -> row.takeUnless { activeFilters }
                } }
            } else when (state.stage) {
                PaletteStage.ROOT -> when {
                    directBlocks != null -> if (activeFilters) Spotlight.operatorBlocks() else Spotlight.blocks()
                    watchInventory -> liveEntries.values.toList() + entries
                    activeFilters -> entries
                    pins.any { it.startsWith("block:") } -> entries + Spotlight.blocks()
                    else -> entries
                }
                PaletteStage.ITEMS, PaletteStage.ACTIONS -> entries
                else -> entries.toList()
            }
            SearchDiagnostics.record(SearchDiagnostics.Stage.PALETTE_CATALOG, catalogStarted, state.query.length, output = searchEntries.size)
            val recommendedBlock = if (state.stage == PaletteStage.BLOCK && state.query.isBlank() &&
                Spotlight.spotlightSettings?.recommendations != false) Spotlight.targetedBlockId() else null

            val held = minecraft.player?.mainHandItem
            val equipment = held != null && !held.isEmpty && (held.maxDamage > 0 || held.has(DataComponents.EQUIPPABLE) || held.has(DataComponents.ENCHANTABLE))
            recommended = if (Spotlight.spotlightSettings?.recommendations != false) recommendations(state.stage, state.query, held != null && !held.isEmpty, equipment,
                held != null && !held.isEmpty && (held.item is BannerItem || held.`is`(Items.SHIELD)),
                minecraft.hitResult?.type == HitResult.Type.BLOCK, minecraft.hitResult?.type == HitResult.Type.ENTITY,
                BackgroundTasks.snapshot().isNotEmpty()) else emptySet()
            if (recommendedBlock != null) recommended = recommended + "block:$recommendedBlock"
            searchBlock = recommendedBlock
            calculationAnswer = calculation
            searchCalculation = calculation?.let { Entry("calculator:copy", it.title, it.detail) }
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
                val catalog = SearchCatalog(state.stage, searchEntries, minecraft.connection, net.minecraft.locale.Language.getInstance(), minecraft.resourceManager)
                if (catalogGeneration != catalog) {
                    search?.reset()
                    catalogGeneration = catalog
                    fuzzyIndex = FuzzyIndex.create(searchEntries, ++indexGeneration)
                }
                val index = fuzzyIndex ?: FuzzyIndex.create(searchEntries, ++indexGeneration).also { fuzzyIndex = it }
                error = if (watchInventory && minecraft.player == null) "Join a world to search enchanted inventory stacks" else null
                val snapshot = SearchInput(parsed.text, index,
                    if (naturalTp) emptySet() else preferences?.favorites.orEmpty().toSet(),
                    if (naturalTp) emptyList() else preferences?.recent.orEmpty().toList(), if (naturalTp) 4096 else searchEntries.size, parsed.operators)
                blankPaletteResults(parsed.text, parsed.operators.isNotEmpty(), searchEntries, snapshot.favorites, snapshot.recent)?.let { initial ->
                    search?.reset()
                    searchGeneration++
                    acceptSearchResults(initial)
                    return
                }
                val scheduler = search ?: AdaptiveSearch<SearchInput, Pair<PaletteStage, String>, Long, List<Entry>>(2_000_000L, { request, cancelled ->
                    val started = SearchDiagnostics.start()
                    val found = request.index.search(request.query, request.favorites, request.recent, request.limit, cancelled,
                        include = { entry ->
                            if (cancelled()) throw java.util.concurrent.CancellationException()
                            SearchOperators.matches(entry, request.filters)
                        })
                    SearchDiagnostics.record(SearchDiagnostics.Stage.PALETTE_RANK, started, request.query.length, request.index.entries.size, found.size)
                    found
                }).also { search = it }
                searchPending = true
                searchStartedAt = System.nanoTime()
                scheduler.submit(AdaptiveSearch.Request(++searchGeneration, snapshot, state.stage to state.query, index.generation))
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
        val connection = minecraft.connection
        return suggestionSnapshot?.matches(text, connection, connection?.commandDispatcher()) == true
    }

    private fun refreshSlash(text: String) {
        if (!slashCurrent(text)) {
            suggestionText = text
            val connection = minecraft.connection
            val snapshot = SlashSnapshot(text, connection, connection?.commandDispatcher())
            suggestionSnapshot = snapshot
            val generation = ++suggestionGeneration
            suggestions = emptyMap()
            results = emptyList()
            CommandSuggestions.request(text) { values ->
                if (generation != suggestionGeneration || minecraft.gui.screen() !== this || input.value != text ||
                                    flow.state.stage != PaletteStage.ROOT || !slashCurrent(text)) return@request
                val selectedId = restoreSearchSelection ?: currentEntry()?.id
                suggestions = values.associateBy { "slash:${it.start}:${it.end}:${it.value}" }
                results = suggestions.map { (id, value) -> Entry(id, value.title, value.detail.ifBlank { value.value }) }
                selected = results.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
                if (results.any { it.id == restoreSearchSelection }) restoreSearchSelection = null
                keepVisible()
                rebuildRows()
                updateSelection()
            }
        }
        rebuildRows()
        updateSelection()
    }

    private fun validSlash(text: String): Boolean {
        val normalized = CommandSuggestions.executionText(text)
        val name = normalized.drop(1).takeWhile { !it.isWhitespace() }
        if (zone.hory.spotlight.platform.CustomCommands.byName(name) != null) return true
        val connection = minecraft.connection ?: return false
        val parsed = connection.commands.parse(StringReader(normalized).also { it.cursor = 1 }, connection.suggestionsProvider)
        return !parsed.reader.canRead() && parsed.context.lastChild.command != null
    }

    private fun openSelector(text: String = input.value, cursor: Int = input.cursorPosition): Boolean {
        if (input.value != text || flow.state.stage != PaletteStage.ROOT || !text.startsWith('/')) return false
        val selector = selectorSpan(text, cursor) ?: return false
        val connection = minecraft.connection
        val snapshot = SlashSnapshot(text, connection, connection?.commandDispatcher())
        var expectedRemoval = removalGeneration
        minecraft.gui.setScreen(SelectorScreen(this, text.substring(selector.first, selector.last + 1)) { value ->
            val currentConnection = minecraft.connection
            if (minecraft.gui.screen() !== this || removalGeneration != expectedRemoval ||
                flow.state.stage != PaletteStage.ROOT || input.value != text ||
                !snapshot.matches(text, currentConnection, currentConnection?.commandDispatcher())) return@SelectorScreen
            setQuery(text.replaceRange(selector.first, selector.last + 1, value), selector.first + value.length)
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

    private fun renderSuggestionIcon(graphics: GuiGraphicsExtractor, suggestion: CommandSuggestion, x: Int, y: Int): Boolean {
        return try {
            when (suggestion.kind) {
                SelectionKind.PLAYERS -> {
                    val player = minecraft.connection?.onlinePlayers?.firstOrNull { it.profile.id().toString() == suggestion.iconId } ?: return false
                    PlayerFaceExtractor.extractRenderState(graphics, player.skin, x, y, 16)
                    true
                }
                SelectionKind.EFFECTS -> {
                    val id = Identifier.tryParse(suggestion.iconId ?: suggestion.value) ?: return false
                    val sprite = Identifier.fromNamespaceAndPath(id.namespace, "mob_effect/${id.path}")
                    if (minecraft.resourceManager.getResource(Identifier.fromNamespaceAndPath(id.namespace, "textures/gui/sprites/mob_effect/${id.path}.png")).isEmpty) return false
                    graphics.blitSprite(RenderPipelines.GUI_TEXTURED, sprite, x, y, 16, 16)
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
        if (entry.id.startsWith("item:live/")) {
            val slot = entry.id.substringAfter("item:live/").substringBefore(':').toIntOrNull() ?: return null
            return liveStacks.getOrNull(slot)?.takeIf { liveEntries[entry.id] == entry }
        }
        val suggestion = suggestions[entry.id]
        val id = if (suggestion?.kind == SelectionKind.ITEMS) suggestion.iconId ?: suggestion.value
            else if (entry.id.startsWith("item:")) entry.itemId else null
        if (id == null || !Spotlight.itemComponentsReady(id)) return null
        return try {
            stacks.getOrPut(id) { Spotlight.stack(id) }.takeUnless { it.isEmpty }
        } catch (failure: Exception) {
            error = "Cannot load item: ${failure.message ?: failure.javaClass.simpleName}"
            null
        }
    }


    private fun detail(entry: Entry): String {
        options.label(entry.id)?.let { return "$it · Alt+↑/↓ Adjust · ${if (options.previewId == entry.id) "Enter Apply · Esc Restore" else "Enter Select"}" }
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
        inlineSliders.forEach(::removeWidget)
        inlineSliders.clear()
        results.subList(offset.coerceAtMost(results.size), (offset + visibleCapacity).coerceAtMost(results.size)).forEachIndexed { index, entry ->
            if (listTop + (index / columns + 1) * rowHeight > footerTop - 4) return@forEachIndexed
            val absolute = offset + index
            val reason = entryReason(entry)
            val caption = (if (entry.id in pins) "[Pinned] " else "") +
                if (flow.state.stage == PaletteStage.QUANTITY) "Run ${entry.title}" else entry.title
            val isRecommended = entry.id.removePrefix("spotlight:") in recommended
            val detailText = detail(entry)
            val suggestion = suggestions[entry.id]
            val itemId = (if (suggestion?.kind == SelectionKind.ITEMS) suggestion.iconId ?: suggestion.value
                else if (entry.id.startsWith("item:") || flow.state.stage == PaletteStage.QUANTITY) entry.itemId ?: flow.state.itemId else null)
                ?.takeIf(Spotlight::itemComponentsReady)
            val blockIcon = when {
                suggestion?.kind == SelectionKind.BLOCKS -> BlockIcon(suggestion.iconId ?: suggestion.value)
                entry.id.startsWith("block:") -> BlockIcon(entry.itemId ?: entry.id.removePrefix("block:"))
                itemId != null -> itemBlockIcon(itemStack(entry))
                else -> null
            }
            val entityIcon: LivingEntity? = if (entry.id.startsWith("entity:")) {
                val key = entry.itemId
                if (key?.startsWith("uuid:") == true) {
                    val uuid = key.removePrefix("uuid:")
                    minecraft.level?.entitiesForRendering()?.firstOrNull { it is LivingEntity && it.uuid.toString() == uuid } as? LivingEntity
                } else key?.let { EntityIcons.dummy(it) }
            } else null
            val sliderSetting = entry.id in setOf("setting:palette_size", "setting:animation_speed") && cardWidth >= 230
            val entryWidth = cardWidth - if (sliderSetting) 126 else 0
            val textRoom = entryWidth - 20
            val titleWide = clipped(caption, (textRoom - 28).coerceAtLeast(0))
            val detailWide = clipped(detailText, (textRoom - 28).coerceAtLeast(0))
            val titleNarrow = clipped(caption, (textRoom - 8).coerceAtLeast(0))
            val detailNarrow = clipped(detailText, (textRoom - 8).coerceAtLeast(0))
            val gridTextWidth = (entryWidth - 48).coerceAtLeast(1)
            val gridTitles = if (columns == 3) font.split(Component.literal(caption), gridTextWidth).take(2) else emptyList()
            val gridDetailCount = ((rowHeight - 12) / font.lineHeight - gridTitles.size).coerceAtLeast(0)
            val gridDetails = if (columns == 3) font.split(Component.literal(detailText), gridTextWidth).take(gridDetailCount) else emptyList()
            val narration = Component.literal("$caption. $detailText" + (if (isRecommended) ". Recommendation" else "") + if (entry.id in preferences?.favorites.orEmpty()) ". Favorite" else "")
            val button = object : Button(left + 10 + index % columns * (cardWidth + 6), listTop + index / columns * rowHeight, entryWidth, rowHeight - 2,
                narration, OnPress { activateRow(entry.id) }, CreateNarration { supplier -> supplier.get() }) {
                override fun extractContents(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
                    val chosen = absolute == selected
                    val pulse = if (animationsEnabled) (sin(entrance.elapsed * 0.003f) * 0.5f + 0.5f) else 1f
                    val rowA = entrance.rowAlpha(index / columns)
                    if (rowA <= 0f) return
                    val pose = graphics.pose()
                    pose.pushMatrix()
                    pose.translate(0f, entrance.rowOffset(index / columns) - entrance.rowOffset(0))
                    val bg = when {
                        isHoveredOrFocused -> SpotlightTheme.color(0xFF2B3F59)
                        chosen -> Anim.lerpColor(SpotlightTheme.color(0xFF161D29), SpotlightTheme.color(0xFF22334B), Anim.easeOutCubic(1f))
                        else -> SpotlightTheme.color(0xFF161D29)
                    }
                    graphics.fill(x, y, right, bottom, Anim.lerpColor(bg and 0x00FFFFFF, bg, rowA))
                    if (chosen) {
                        val accent = Anim.lerpColor(SpotlightTheme.color(0xFF5A8FD4), SpotlightTheme.color(0xFF81B8FF), pulse)
                        graphics.fill(x, y, x + 2, bottom, Anim.lerpColor(accent and 0x00FFFFFF, accent, rowA))
                    }
                    graphics.enableScissor(x + 3, y, right - 3, bottom)
                    val iconX = x + 6
                    val iconY = y + (height - 16) / 2
                    pose.pushMatrix()
                    pose.translate(iconX + 8f, iconY + 8f)
                    pose.scale(rowA, rowA)
                    pose.translate(-(iconX + 8f), -(iconY + 8f))
                    val hasIcon = suggestion?.let { renderSuggestionIcon(graphics, it, iconX, iconY) } == true
                    blockIcon?.render(graphics, iconX, iconY)
                    if (itemId != null && blockIcon == null) {
                        try {
                            val stack = itemStack(entry) ?: stacks.getOrPut(itemId) { Spotlight.stack(itemId) }
                            graphics.item(stack, iconX, iconY)
                        } catch (failure: Exception) {
                            error = "Cannot render item: ${failure.message ?: failure.javaClass.simpleName}"
                        }
                    }
                    if (entityIcon != null && entityIcon.isAlive) EntityIcons.render(graphics, entityIcon, iconX, iconY, 16)
                    pose.popMatrix()
                    val wide = itemId != null || blockIcon?.visible == true || hasIcon || entityIcon != null
                    val textX = x + if (wide) 28 else 8
                    val titleColor = if (active) SpotlightTheme.color(0xFFF2F5FC) else SpotlightTheme.color(0xFF999FA9)
                    if (columns == 3) {
                        gridTitles.forEachIndexed { line, text ->
                            graphics.themeText(font, text, textX, y + 5 + line * font.lineHeight, Anim.lerpColor(titleColor and 0x00FFFFFF, titleColor, rowA))
                        }
                        val detailColor = if (reason == null) SpotlightTheme.color(0xFF9DADC3) else SpotlightTheme.color(0xFFE0AA85)
                        gridDetails.forEachIndexed { line, text ->
                            graphics.themeText(font, text, textX, y + 8 + (gridTitles.size + line) * font.lineHeight, Anim.lerpColor(detailColor and 0x00FFFFFF, detailColor, rowA))
                        }
                    } else {
                        graphics.themeText(font, if (wide) titleWide else titleNarrow, textX, y + 4, Anim.lerpColor(titleColor and 0x00FFFFFF, titleColor, rowA))
                    }
                    if (columns == 1 && height >= 22) {
                        val detailColor = if (reason == null) SpotlightTheme.color(0xFF9DADC3) else SpotlightTheme.color(0xFFE0AA85)
                        graphics.themeText(font, if (wide) detailWide else detailNarrow, textX, y + 15, Anim.lerpColor(detailColor and 0x00FFFFFF, detailColor, rowA))
                    }
                    if (isRecommended) {
                        val label = "Recommendation"
                        val color = SpotlightTheme.color(0xFF81B8FF)
                        graphics.fill(x + 3, y + 2, x + 6, bottom - 2, Anim.lerpColor(color and 0x00FFFFFF, color, rowA))
                        val labelX = right - font.width(label) - if (entry.id in preferences?.favorites.orEmpty()) 22 else 8
                        if (columns == 1 && labelX > textX + 40) {
                            graphics.fill(labelX - 3, y + 3, right - 5, y + 14, Anim.lerpColor(bg and 0x00FFFFFF, bg, rowA))
                            graphics.themeText(font, label, labelX, y + 4, Anim.lerpColor(color and 0x00FFFFFF, color, rowA))
                        } else if (columns == 3 && height >= 22) {
                            graphics.fill(textX, bottom - font.lineHeight - 2, right - 4, bottom - 1, Anim.lerpColor(bg and 0x00FFFFFF, bg, rowA))
                            graphics.themeText(font, clipped(label, (right - textX - 4).coerceAtLeast(0)), textX, bottom - font.lineHeight - 2, Anim.lerpColor(color and 0x00FFFFFF, color, rowA))
                        }
                    }

                    if (entry.id in preferences?.favorites.orEmpty()) graphics.themeText(font, "★", right - 14, y + 5, Anim.lerpColor(0x00FFD27D, SpotlightTheme.color(0xFFFFD27D), rowA))
                    graphics.disableScissor()
                    pose.popMatrix()
                }
            }
            button.active = reason == null && (flow.state.stage != PaletteStage.QUANTITY || quantityValue() != null)
            button.setTooltip(Tooltip.create(narration))
            rows.add(addRenderableWidget(button))
            if (sliderSetting) addInlineSlider(entry.id, button.right + 4, button.y, 122, button.height)
        }
        if (hadRowFocus) setFocused(input)
    }

    private fun addInlineSlider(id: String, x: Int, y: Int, width: Int, height: Int) {
        val settings = Spotlight.spotlightSettings ?: return
        val initial = if (id == "setting:palette_size") settings.paletteSize else settings.animationSpeed
        val slider = object : SpotlightSlider(x, y, width, height,
            Component.literal("$initial%"), (initial - 50) / 150.0) {
            private var saved = initial
            private val percent get() = 50 + kotlin.math.round(value * 150).toInt()
            override fun updateMessage() { message = Component.literal("$percent%") }
            override fun applyValue() {}
            private fun commit() {
                if (saved == percent) return
                attempt {
                    if (id == "setting:palette_size") settings.setPaletteSize(percent) else settings.setAnimationSpeed(percent)
                    saved = percent
                    flow.state.selectedId = id
                    actionRelayoutPending = true
                }
                value = (saved - 50) / 150.0
                updateMessage()
            }
            override fun onRelease(event: MouseButtonEvent) {
                super.onRelease(event)
                commit()
            }
            override fun keyPressed(event: KeyEvent): Boolean = super.keyPressed(event).also { commit() }
        }
        slider.setTooltip(Tooltip.create(Component.literal(if (id == "setting:palette_size") "Palette size" else "Animation speed")))
        inlineSliders += addRenderableWidget(slider)
    }

    private fun updateSelection() {
        val entry = currentEntry()
        val preview = options.previewId
        if (!searchPending && preview != null && preview != entry?.id) {
            options.cancel()
            if (preview == "spotlight:themes") actionRelayoutPending = true
        }
        selectedDetail = entry?.let(::detail)
        if (!searchPending && entry != null) flow.state.selectedId = entry.id
        updateGhost()
        if (previewWidth > 0) {
            previewStack = itemStack(entry)
            val text = entry?.let { selected ->
                val stack = previewStack
                if (stack != null) itemFactsText(stack, selected.itemId?.let(ItemFacts::block), selected.itemId).string
                else "${selected.title}\n${selected.id}\n${selectedDetail.orEmpty()}"
            }.orEmpty()
            previewLines = font.split(Component.literal(text), (previewWidth - 24).coerceAtLeast(1))
        }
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
        if (flow.state.rootSearch && input.value.startsWith('/') && !slashCurrent(input.value)) {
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

    private fun quantityLimit(): Int = if (flow.state.give != null || flow.state.commandId == "spotlight:command_give") {
        flow.state.itemId?.let { id -> runCatching { Spotlight.stack(id).maxStackSize * 100 }.getOrNull() } ?: 0
    } else 2304
    private fun quantityValue(): Int? = parseQuantity(input.value.ifBlank { "1" }, quantityLimit())

    private fun activate(clickedId: String? = null) {
        if (searchPending) return
        val state = flow.state
        if (options.previewId != null && options.previewId == currentEntry()?.id) {
            options.confirm()
            rebuildWidgets()
            return
        }
        if (clickedId == null && state.rootSearch) {
            val aliasId = Spotlight.resolveAlias(state.query)
            val aliased = aliasId?.let(::command)
            if (aliased != null) { startCommand(aliased); return }
        }
        if (clickedId == null && state.rootSearch && state.query.startsWith('/')) {
            if (validSlash(state.query)) runSlash(state.query) else completeSlash()
            return
        }
        if (state.rootSearch) {
            try {
                val request = directBlockSearch(state.query)
                if (request != null) {
                    val blockId = currentEntry()?.takeIf { it.id.startsWith("block:") }?.itemId
                    if (blockId == null) { showError("Choose a matching block"); return }
                    val cmd = command("spotlight:find_blocks") ?: return
                    execute(cmd, text = "$blockId ${request.count ?: 1}")
                    return
                }
            } catch (failure: IllegalArgumentException) { showError(failure.message.orEmpty()); return }
        }
        if (state.stage == PaletteStage.NUMBER) {
            if (state.commandId == "spotlight:find_blocks") {
                val count = state.query.trim().ifEmpty { "1" }.toIntOrNull()
                if (count == null || count !in 1..64) { showError("Block count must be a whole number from 1 to 64"); return }
                command(state.commandId)?.let { execute(it, text = "${state.itemId} $count") }
                return
            }
            if (state.query.toDoubleOrNull()?.isFinite() != true) { showError("Enter a finite number"); return }
            command(state.commandId)?.let { execute(it, text = state.query) }
            return
        }
        val entry = (if (clickedId == null) currentEntry() else results.firstOrNull { it.id == clickedId }) ?: return
        if (entry.id.startsWith("item:live/")) { quickLook(entry); return }
        if (state.stage == PaletteStage.ROOT && entry.id.startsWith("setting:")) {
            val setting = entry.id.removePrefix("setting:")
            if (setting == "hotkey") {
                minecraft.gui.setScreen(object : net.minecraft.client.gui.screens.options.controls.KeyBindsScreen(this, minecraft.options) {
                    override fun init() {
                        super.init()
                        val mapping = net.minecraft.client.KeyMapping.get("key.spotlight.open") ?: return
                        val list = children().filterIsInstance<net.minecraft.client.gui.screens.options.controls.KeyBindsList>().firstOrNull() ?: return
                        val entry = list.children().filterIsInstance<net.minecraft.client.gui.screens.options.controls.KeyBindsList.KeyEntry>()
                            .firstOrNull { it.children().filterIsInstance<Button>().firstOrNull()?.message == mapping.translatedKeyMessage } ?: return
                        list.setScrollAmount((list.getRowTop(list.children().indexOf(entry)) - list.y).toDouble())
                        setFocused(list)
                        list.setFocused(entry)
                        entry.setFocused(entry.children().first())
                    }
                })
            } else if (entry.id !in setOf("setting:palette_size", "setting:animation_speed")) {
                adjustOption(entry.id, 1)
            } else minecraft.gui.setScreen(SpotlightSettingsScreen(this, setting))
            return
        }
        if (entry.id == "calculator:copy") {
            val answer = calculationAnswer ?: return
            answer.example?.let { setQuery(it); return }
            answer.native?.let { request ->
                val ticket = ++calculationGeneration
                val query = state.query
                val connection = minecraft.connection
                val resources = minecraft.resourceManager
                val client = minecraft
                // workers only read the volatile ticket, leave screen/world state on the client thread
                val cancelled = {
                    ticket != calculationGeneration || (client.isSameThread &&
                        (client.gui.screen() !== this || !flow.state.rootSearch || flow.state.query != query ||
                            client.connection !== connection || client.resourceManager !== resources))
                }
                calculationAnswer = null
                error = "Calculating…"
                updateSelection()
                UtilityData.calculate(request.id, request.text, cancelled = cancelled) result@{ output ->
                    if (cancelled()) return@result
                    calculationAnswer = output.fold(
                        { PaletteCalculations.Answer(it.lineSequence().first(), "Enter to copy", copy = it) },
                        { PaletteCalculations.Answer("Calculation unavailable", "${it.message ?: it.javaClass.simpleName} · Enter to retry", native = request) })
                    val updated = requireNotNull(calculationAnswer)
                    if (output.isSuccess) completedCalculation = NativeCalculation(query, connection, resources, updated)
                    searchCalculation = Entry("calculator:copy", updated.title, updated.detail)
                    results = listOf(requireNotNull(searchCalculation)) + results.filterNot { it.id == "calculator:copy" }
                    error = null
                    rebuildRows()
                    updateSelection()
                }
                return
            }
            answer.copy?.let {
                zone.hory.spotlight.platform.SpotlightClipboard.copy(it)
                error = "Copied answer"
                updateSelection()
            }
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
        if (state.stage == PaletteStage.BLOCK && state.commandId == "spotlight:find_blocks") {
            try {
                val request = blockSearchArguments(state.query)
                val id = requireNotNull(entry.itemId) { "Choose a block" }
                if (request.count != null) command(state.commandId)?.let { execute(it, text = "$id ${request.count}") }
                else { flow.blockCount(id); enterStage() }
            } catch (failure: IllegalArgumentException) { showError(failure.message.orEmpty()) }
            return
        }
        if (state.stage in listOf(PaletteStage.ENTITY, PaletteStage.BLOCK, PaletteStage.LOCATION) ||
            (state.rootSearch && state.query.startsWith("tp "))) {
            val cmd = command(state.commandId) ?: commands.firstOrNull { it.id == "spotlight:tp" && it.input == CommandInput.LOCATION }
            if (cmd == null) showError("Location teleport command unavailable")
            else execute(cmd, text = entry.itemId ?: entry.id)
            return
        }
        if (itemPicker != null && state.stage == PaletteStage.ITEMS && entry.id.startsWith("item:")) {
            itemPicker.invoke(requireNotNull(entry.itemId))
            minecraft.gui.setScreen(parent)
            return
        }
        if (entry.id.startsWith("item:")) {
            chooseItem(requireNotNull(entry.itemId))
        } else if (entry.id.startsWith("block:") && state.stage == PaletteStage.ROOT) {
            val id = entry.itemId ?: return
            if (runCatching { Spotlight.stack(id) }.isSuccess) {
                flow.chooseItem(id, false)
                enterStage()
            } else quickLook(entry)
        } else command(entry.id)?.let(::startCommand)
    }

    private fun chooseItem(id: String) {
        val cmd = command(flow.state.commandId)
        flow.chooseItem(id, cmd?.input == CommandInput.ITEM_QUANTITY || flow.state.give != null)
        if (cmd?.input == CommandInput.ITEM) execute(cmd) else enterStage()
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
        require(validSlash(text)) { "Incomplete command · complete argument or correct syntax" }
        val name = text.drop(1).trimStart(' ').takeWhile { !it.isWhitespace() }
        val custom = zone.hory.spotlight.platform.CustomCommands.byName(name)
        if (custom != null) {
            zone.hory.spotlight.platform.CustomCommands.run(custom, text.drop(1).trimStart(' ').drop(name.length).trim())
        } else {
            Spotlight.executeSlash(text)
        }
        CommandHistory.record(text)
        minecraft.gui.setScreen(parent)
    }

    private fun enterStage() {
        actionRowBudget = -1
        actionRelayoutPending = false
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
            minecraft.gui.setScreen(parent)
            Spotlight.run(cmd, CommandContext(itemId, quantity, text))
        } catch (failure: Exception) {
            error = "${cmd.title}: ${failure.message ?: failure.javaClass.simpleName}"
            minecraft.gui.setScreen(this)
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
            minecraft.gui.setScreen(HotkeyCaptureScreen(this, "Hotkey: ${cmd.title}", current, settings.hotkeySettings(cmd.id)) { value, options ->
                settings.setHotkey(cmd.id, value, options)
            })
            return@attempt
        }
        minecraft.gui.setScreen(PromptScreen(this, "Alias: ${cmd.title}", current,
            "One command token; empty clears alias.") { value ->
            settings.setAlias(cmd.id, value)
        })
    }

    private fun selectedLocation(entry: Entry? = currentEntry()): SavedLocation? {
        val id = entry?.itemId ?: return null
        return Spotlight.locations().list(Spotlight.scope()).firstOrNull { it.id == id }
    }

    private fun addLocation() = attempt {
        minecraft.gui.setScreen(AddLocationScreen(this))
    }

    private fun editLocation(entry: Entry? = currentEntry()) = attempt {
        val location = selectedLocation(entry) ?: error("Select a location first")
        minecraft.gui.setScreen(LocationEditScreen(this, location))
    }

    private fun deleteLocation(entry: Entry? = currentEntry()) = attempt {
        val location = selectedLocation(entry) ?: error("Select a location first")
        minecraft.gui.setScreen(ConfirmSpotlightScreen(this,
            "Delete location ${location.name}?",
            "This permanently deletes this saved location. Other worlds are not changed.") {
            attempt { Spotlight.locations().remove(location.scope, location.id); refresh() }
        })
    }

    private fun openLocationMenu(entry: Entry) = attempt {
        val location = selectedLocation(entry) ?: error("Select a location first")
        val teleport = commands.firstOrNull { it.id == "spotlight:tp" && it.input == CommandInput.LOCATION }
        val actions = listOf(
            PaletteMenuAction("Teleport", minecraft.player != null && teleport != null && unavailable(teleport) == null,
                "Enter", "Location") {
                if (teleport != null) execute(teleport, text = location.id)
            },
            PaletteMenuAction("Edit location", shortcut = "${primaryModifierLabel}+E", group = "Location") { editLocation(entry) },
            PaletteMenuAction("Copy coordinates", group = "More") {
                zone.hory.spotlight.platform.SpotlightClipboard.copy("${location.x} ${location.y} ${location.z}")
                ToastManager.show("Spotlight", "Coordinates copied: ${location.name}")
            },
            PaletteMenuAction("Delete location (confirm)", shortcut = "${primaryModifierLabel}+Shift+D", group = "More") {
                deleteLocation(entry)
            },
        )
        minecraft.gui.setScreen(CommandMenuScreen(this, actions))
    }

    private fun canFavorite(): Boolean = !searchPending && currentEntry()?.let {
        preferences != null && !it.id.startsWith("calculator:") && !it.id.startsWith("slash:") && !it.id.startsWith("item:live/")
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

    private fun ghostCompletion(): String? {
        if (searchPending || flow.state.within != null ||
            (flow.state.rootSearch && runCatching { directBlockSearch(input.value) != null }.getOrDefault(false))) return null
        val entry = currentEntry() ?: return null
        return suggestions[entry.id]?.let { CommandSuggestions.apply(input.value, it) }
            ?: if (flow.state.stage in setOf(PaletteStage.ROOT, PaletteStage.ITEMS, PaletteStage.ENTITY, PaletteStage.BLOCK)) {
                listOfNotNull(entry.title, entry.itemId).firstOrNull { ghostSuffix(input.value, it) != null }
            } else null
    }

    private fun updateGhost() {
        if (!::input.isInitialized) return
        input.setSuggestion(if (input.isFocused && input.cursorPosition == input.value.length && input.highlighted.isEmpty())
            ghostSuffix(input.value, ghostCompletion()) else null)
    }

    private fun canPin(): Boolean = flow.state.stage in setOf(PaletteStage.ROOT, PaletteStage.ITEMS, PaletteStage.BLOCK,
        PaletteStage.ENTITY, PaletteStage.LOCATION, PaletteStage.LOCATIONS) &&
        !(flow.state.rootSearch && (flow.state.query.startsWith('/') || flow.state.query.startsWith("tp ") ||
                    runCatching { directBlockSearch(flow.state.query) != null }.getOrDefault(false)))

    private fun quickLook(entry: Entry? = currentEntry()) {
        if (entry == null) return
        if (entry.id.startsWith("item:live/") && (inventoryChanged() || liveEntries[entry.id] != entry || operatorToken !== Spotlight.operatorGeneration())) {
            refresh()
            showError("Inventory changed; select the stack again")
            return
        }
        minecraft.gui.setScreen(PaletteDetails(this, entry, itemStack(entry), detail(entry)))
    }

    private fun adjustOption(id: String, direction: Int): Boolean {
        var handled = false
        attempt {
            handled = options.adjust(id, direction)
            if (handled) {
                flow.state.selectedId = id
                rebuildWidgets()
            }
        }
        return handled
    }

    private fun navigate(forward: Boolean) {
        options.cancel()
        if (if (forward) flow.forward() else flow.back()) enterStage()
    }

    private fun showError(message: String) {
        error = message
        updateSelection()
        triggerImmediateNarration(true)
    }

    override fun onClose() {
        if (options.previewId != null) {
            options.cancel()
            rebuildWidgets()
            return
        }
        if (flow.back()) enterStage() else {
            minecraft.gui.setScreen(parent)
        }
    }

    override fun removed() {
        calculationGeneration++
        options.cancel()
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
        val generation = zone.hory.spotlight.platform.CustomCommands.generation
        if (customCommandGeneration != generation) {
            commands = (commands.filterNot { it.id.startsWith("custom:") } +
                if (zone.hory.spotlight.platform.SafeMode.active) emptyList() else zone.hory.spotlight.platform.CustomCommands.commands()).distinctBy { it.id }
            customCommandGeneration = generation
            refresh()
        }
        if (actionRelayoutPending) {
            actionRelayoutPending = false
            rebuildWidgets()
        }
        if (operatorToken !== Spotlight.operatorGeneration() || watchInventory && inventoryChanged() ||
            flow.state.rootSearch && input.value.startsWith('/') && !Spotlight.inMenu() && !slashCurrent(input.value)) refresh()
        fuzzyIndex?.let { index ->
            if (!searchPending && !index.isComplete) try {
                fuzzyIndex = index.step(maxMillis = 2, maxEntries = 64) { indexGeneration }
            } catch (_: java.util.concurrent.CancellationException) {
                if (index.generation == indexGeneration) fuzzyIndex = null
            }
        }
        pollSearch()

        updateGhost()
        nowPlaying?.tick(font)
        val focusedRow = rows.indexOfFirst { it.isFocused }
        if (focusedRow >= 0 && selected != offset + focusedRow) {
            selected = offset + focusedRow
            updateSelection()
        }
    }

    internal fun openMacroTab(index: Int) {
        if (index == 2) minecraft.gui.setScreen(MacroListScreen(this))
        else switchTab(index == 1)
    }

    private fun switchTab(locations: Boolean) {
        options.cancel()
        flow.start(if (locations) PaletteStage.LOCATIONS else PaletteStage.ROOT)
        enterStage()
    }

    private fun footerHints(): String =
        "${if (flow.state.stage == PaletteStage.ROOT && !flow.state.query.startsWith('/')) "↑ History · ↓ Results" else "↑↓ Navigate"} · Enter ${if (flow.state.stage == PaletteStage.LOCATIONS) "Actions" else "Run"} · ! Filters · " +
            (if (flow.state.query.startsWith('/')) "Tab Complete · " else "") +
            "Esc Back · Alt+←/→ History · Space Details · Alt+↑/↓ Adjust · ${primaryModifierLabel}+K Actions"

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
            PaletteShortcut.CATALOGS -> minecraft.gui.setScreen(CatalogScreen(this))
            PaletteShortcut.SELECTOR -> if (!openSelector()) showError("Place cursor on a selector in a /command first")
            PaletteShortcut.ADD -> addLocation()
            PaletteShortcut.EDIT -> editLocation()
            PaletteShortcut.DELETE -> deleteLocation()
            PaletteShortcut.SYNC -> attempt { error = Spotlight.syncLocations(); refresh() }
            PaletteShortcut.CLOSE -> minecraft.gui.setScreen(parent)
        }
    }

    private fun openMenu() {
        val selectorText = input.value
        val selectorCursor = input.cursorPosition
        if (searchPending) return
        val cmd = selectedCommand()
        val entry = currentEntry()
        val matches = results.filterNot { it.id.startsWith("calculator:") }
        val stack = entry?.id?.takeIf { it.startsWith("block:") }?.removePrefix("block:")?.let(::fillBlockIcon) ?: itemStack(entry) ?: flow.state.itemId?.let { stacks[it] ?: Spotlight.stack(it) }
        val itemId = stack?.let { net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(it.item).toString() }
        val actions = mutableListOf<PaletteMenuAction>()
        actions += PaletteMenuAction("Pick map-art color", group = "Colors") {
            minecraft.gui.setScreen(ColorPickerScreen(this, 0x80A060) { rgb ->
                if (!flow.state.rootSearch) {
                    flow.start(PaletteStage.ROOT)
                    enterStage()
                }
                setQuery("map ${zone.hory.spotlight.core.BlockPaletteMath.hex(rgb)} 10 base")
            })
        }

        if (input.value.startsWith('!') && (activeFilters || SearchOperators.parse(input.value).error != null)) {
            val plain = SearchOperators.withoutFilters(input.value)
            actions += PaletteMenuAction("Remove filters · keep text", group = "Navigation") { setQuery(plain); setFocused(input) }
        }
        val blockId = entry?.id?.takeIf { it.startsWith("block:") }?.removePrefix("block:")
            ?: (stack?.item as? net.minecraft.world.item.BlockItem)?.takeUnless { entry?.id?.startsWith("item:live/") == true }
                ?.let { BuiltInRegistries.BLOCK.getKey(it.block).toString() }
        if (stack != null) actions += PaletteMenuAction("Item / block details", group = "Inspect") { minecraft.gui.setScreen(ItemDetailsScreen(this, stack.copy(), blockId)) }
        if (blockId != null) {
            actions += PaletteMenuAction("Preview drops · Normal / Silk Touch / Fortune", group = "Block") { minecraft.gui.setScreen(BlockDropsScreen(this, blockId)) }
            actions += PaletteMenuAction("Browse block family", group = "Block") { minecraft.gui.setScreen(BlockPaletteScreen(this, blockId, "family")) }
            actions += PaletteMenuAction("Similar texture colors", group = "Block") { minecraft.gui.setScreen(BlockPaletteScreen(this, blockId, "similar")) }
            actions += PaletteMenuAction("Block gradient between colors", group = "Block") { minecraft.gui.setScreen(BlockPaletteScreen(this, blockId, "gradient")) }
            actions += PaletteMenuAction("Fill with this block", minecraft.player != null, group = "Block") { minecraft.gui.setScreen(FillScreen(this, blockId)) }
            actions += PaletteMenuAction("Copy block ID", group = "Block") { zone.hory.spotlight.platform.SpotlightClipboard.copy(blockId) }
        }
        if (entry != null) {
            actions += PaletteMenuAction("Quick Look / Inspect components", shortcut = "Space", group = "Selected result") { quickLook(entry) }
            if (entry.id.startsWith("item:live/")) {
                actions += PaletteMenuAction("Copy item ID", group = "Selected result") { zone.hory.spotlight.platform.SpotlightClipboard.copy(requireNotNull(entry.itemId)) }
            } else if (itemId != null) {
                actions += PaletteMenuAction("Choose item", group = "Selected result", enabled = entryReason(entry) == null) {
                    if (itemPicker != null) {
                        itemPicker.invoke(itemId)
                        minecraft.gui.setScreen(parent)
                    } else {
                        chooseItem(itemId)
                    }
                }
                commands.filter { it.input == CommandInput.ITEM_QUANTITY }.forEach { give ->
                    actions += PaletteMenuAction("Set quantity · ${give.title}", unavailable(give) == null, group = "Selected result") {
                        flow.quantity(give.id, itemId)
                        enterStage()
                    }
                }
                actions += PaletteMenuAction("View recipes", group = "Selected result") { attempt { minecraft.gui.setScreen(itemRecipes(this, itemId)) } }
                actions += PaletteMenuAction("Compatible enchantments", minecraft.connection != null, group = "Selected result") { attempt { minecraft.gui.setScreen(itemEnchantments(this, itemId)) } }
                actions += PaletteMenuAction("Find in inventory and containers", minecraft.player != null, group = "Selected result") {
                    minecraft.gui.setScreen(InventorySearchScreen(this, itemId))
                }
                actions += PaletteMenuAction("Find / glow containers with this item", minecraft.player != null, group = "Selected result") {
                    attempt {
                        zone.hory.spotlight.platform.InventoryContainerActions.findItem(itemId)
                        minecraft.player?.closeContainer()
                        minecraft.gui.setScreen(null)
                    }
                }
                actions += PaletteMenuAction("Copy item ID", group = "Selected result") { zone.hory.spotlight.platform.SpotlightClipboard.copy(itemId) }
            } else {
                val value = suggestions[entry.id]?.let { CommandSuggestions.apply(input.value, it) }
                    ?: if (entry.id.startsWith("server:")) "/${entry.id.removePrefix("server:")}" else entry.id
                actions += PaletteMenuAction(if (value.startsWith('/')) "Copy command" else "Copy ID", group = "Selected result") {
                    zone.hory.spotlight.platform.SpotlightClipboard.copy(value)
                }
            }
            if (canFavorite()) actions += PaletteMenuAction(if (entry.id in preferences?.favorites.orEmpty()) "Unfavorite" else "Favorite", group = "Selected result") {
                attempt {
                    requireNotNull(preferences).toggleFavorite(entry.id)
                    restoreSearchSelection = entry.id
                    refresh()
                }
            }
            if (canPin() && !entry.id.startsWith("calculator:") && !entry.id.startsWith("item:live/")) actions += PaletteMenuAction(if (entry.id in pins) "Unpin result" else "Pin across searches", group = "Selected result") {
                if (!pins.remove(entry.id)) pins.add(entry.id)
                restoreSearchSelection = entry.id
                refresh()
            }
        }
        actions += listOf(
            PaletteMenuAction("Narrow current results", matches.isNotEmpty() && suggestions.isEmpty() && flow.state.stage !in setOf(PaletteStage.NUMBER, PaletteStage.QUANTITY), group = "Navigation") {
                flow.narrow(matches)
                enterStage()
            },
            PaletteMenuAction(if (showPreview) "Hide side preview" else "Show side preview (wide screens)", group = "Navigation") {
                attempt {
                    requireNotNull(Spotlight.spotlightSettings) { "Spotlight settings unavailable" }.setSidePreview(!showPreview)
                    rebuildWidgets()
                }
            },
            PaletteMenuAction("History back", flow.canBack, "Alt+←", "Navigation") { navigate(false) },
            PaletteMenuAction("History forward", flow.canForward, "Alt+→", "Navigation") { navigate(true) },
            PaletteMenuAction("All", shortcut = "${primaryModifierLabel}+1", group = "Navigation") { switchTab(false) },
            PaletteMenuAction("Locations", shortcut = "${primaryModifierLabel}+2", group = "Navigation") { switchTab(true) },
            PaletteMenuAction("Macros", shortcut = "${primaryModifierLabel}+3", group = "Navigation") { openMacroTab(2) },
            PaletteMenuAction("Focus search", group = "Navigation") { setFocused(input) },
            PaletteMenuAction("Back", shortcut = "Esc", group = "Navigation") { onClose() },
            PaletteMenuAction("Close Spotlight", shortcut = "${primaryModifierLabel}+W", group = "Navigation") { minecraft.gui.setScreen(parent) },

            PaletteMenuAction("Set alias", cmd != null, "${primaryModifierLabel}+Shift+A", "Command") { editBinding(false, cmd) },
            PaletteMenuAction("Set hotkey", cmd != null, "${primaryModifierLabel}+Shift+H", "Command") { editBinding(true, cmd) },
        )
        if (entry != null && options.label(entry.id) != null && entry.id != "setting:hotkey") {
            actions += PaletteMenuAction("Decrease / Toggle", shortcut = "Alt+↓", group = "Setting") { adjustOption(entry.id, -1) }
            actions += PaletteMenuAction("Increase / Toggle", shortcut = "Alt+↑", group = "Setting") { adjustOption(entry.id, 1) }
        }

        if (flow.state.stage == PaletteStage.LOCATIONS) {
            val location = selectedLocation(entry) != null
            actions += listOf(
                PaletteMenuAction("Add location", minecraft.player != null, "${primaryModifierLabel}+N", "Locations") { addLocation() },
                PaletteMenuAction("Edit location", location, "${primaryModifierLabel}+E", "Locations") { editLocation(entry) },
                PaletteMenuAction("Delete location (confirm)", location, "${primaryModifierLabel}+Shift+D", "Locations") { deleteLocation(entry) },
                PaletteMenuAction("Sync locations", shortcut = "${primaryModifierLabel}+S", group = "Locations") { handleShortcut(PaletteShortcut.SYNC) },
            )
        } else actions += PaletteMenuAction("Edit selector",
            selectorSpan(selectorText, selectorCursor) != null && selectorText.startsWith('/'), "${primaryModifierLabel}+E", "Command") {
            if (!openSelector(selectorText, selectorCursor)) showError("Command changed; select the selector again")
        }
        actions += PaletteMenuAction("Data lists", shortcut = "${primaryModifierLabel}+L", group = "Tools") { handleShortcut(PaletteShortcut.CATALOGS) }
        minecraft.gui.setScreen(CommandMenuScreen(this, actions))
    }

    private fun paletteMouse(event: MouseButtonEvent) = MouseButtonEvent(event.x() / paletteScale, event.y() / paletteScale, event.buttonInfo())

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean =
        mouseClickedPalette(paletteMouse(event), doubleClick)

    override fun mouseReleased(event: MouseButtonEvent): Boolean = super.mouseReleased(paletteMouse(event))

    override fun mouseDragged(event: MouseButtonEvent, deltaX: Double, deltaY: Double): Boolean =
        super.mouseDragged(paletteMouse(event), deltaX / paletteScale, deltaY / paletteScale)

    private fun mouseClickedPalette(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (nowPlaying?.button?.let { it.visible && it.isMouseOver(event.x(), event.y()) } == true)
            return super.mouseClicked(event, doubleClick)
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
            if (inlineSliders.any { it.isMouseOver(event.x(), event.y()) }) return super.mouseClicked(event, doubleClick)
            val index = rows.indexOfFirst { it.isMouseOver(event.x(), event.y()) }
            if (index >= 0) {
                if (rows[index].active) results.getOrNull(offset + index)?.let { activateRow(it.id) }
                return true
            }
        }
        return super.mouseClicked(event, doubleClick)
    }

    internal fun handlePaletteShortcut(event: KeyEvent): Boolean {
        val shortcut = paletteShortcut(event.key(), primaryModifier(event), event.hasShiftDown(), event.hasAltDown(),
            flow.state.stage == PaletteStage.LOCATIONS) ?: return false
        if (minecraft.gui.screen() !== this) minecraft.gui.setScreen(this)
        handleShortcut(shortcut)
        return true
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        val openKey = zone.hory.spotlight.platform.SpotlightClient.matchesOpenKey(event)
        if (!openKey) openingCharacterPending = false
        if (closeOnOpenKeyArmed && openKey && Spotlight.spotlightSettings?.closeOnOpenKey != false) {
            openingCharacterPending = true
            if (openingKeyReleased) minecraft.gui.setScreen(parent)
            return true
        }

        if (event.hasAltDown() && !primaryModifier(event)) {
            when {
                event.key() == InputConstants.KEY_LEFT -> { navigate(false); return true }
                event.key() == InputConstants.KEY_RIGHT -> { navigate(true); return true }
                (event.isUp || event.isDown) && !searchPending -> {
                    val id = currentEntry()?.id
                    if (id != null && adjustOption(id, if (event.isUp) 1 else -1)) return true
                }
            }
        }
        if (handlePaletteShortcut(event)) return true
        if (flow.state.rootSearch && !primaryModifier(event) && !event.hasAltDown() &&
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
            event.key() == InputConstants.KEY_SPACE && !input.isFocused && !primaryModifier(event) && !event.hasAltDown() && !searchPending -> {
                quickLook(); return true
            }
            event.key() == InputConstants.KEY_TAB && input.isFocused && !event.hasShiftDown() && !event.hasAltDown() &&
                !input.value.startsWith('!') && input.cursorPosition == input.value.length && input.highlighted.isEmpty() &&
                ghostSuffix(input.value, ghostCompletion()) != null -> {
                if (flow.state.rootSearch && input.value.startsWith('/')) completeSlash() else setQuery(requireNotNull(ghostCompletion()))
                return true
            }
            !input.isFocused && !primaryModifier(event) && !event.hasAltDown() && columns == 1 &&
                event.key() in setOf(InputConstants.KEY_LEFT, InputConstants.KEY_RIGHT) && !searchPending &&
                currentEntry()?.id?.let { adjustOption(it, if (event.key() == InputConstants.KEY_LEFT) -1 else 1) } == true -> return true
            columns == 3 && !primaryModifier(event) && !event.hasAltDown() &&
                (event.isUp || event.isDown ||
                    ((event.key() == InputConstants.KEY_LEFT || event.key() == InputConstants.KEY_RIGHT) &&
                        (rows.any { it.isFocused } || input.value.isEmpty()))) &&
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
                input.isFocused && flow.state.rootSearch && input.value.startsWith('/') -> {
                completeSlash(); return true
            }
            event.key() == InputConstants.KEY_TAB && input.isFocused && !event.hasShiftDown() && !event.hasAltDown() &&
                input.value.startsWith('!') && completeOperator() -> return true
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

            event.isConfirmation && primaryModifier(event) && input.isFocused && flow.state.rootSearch && input.value.trim().startsWith('/') -> {
                runSlash(input.value.trim()); return true
            }
            event.isConfirmation && input.isFocused -> { activate(); if (minecraft.gui.screen() === this) setFocused(input); return true }
            event.isConfirmation && rows.any { it.isFocused } -> {
                selected = offset + rows.indexOfFirst { it.isFocused }
                activate()
                if (minecraft.gui.screen() === this) setFocused(input)
                return true
            }
        }
        return super.keyPressed(event)
    }

    override fun keyReleased(event: KeyEvent): Boolean {
        if (zone.hory.spotlight.platform.SpotlightClient.matchesOpenKey(event)) { openingKeyReleased = true; openingCharacterPending = false }
        return super.keyReleased(event)
    }

    override fun charTyped(event: CharacterEvent): Boolean {
        if (closeOnOpenKeyArmed && openingCharacterPending && Spotlight.spotlightSettings?.closeOnOpenKey != false) return true
        closeOnOpenKeyArmed = false
        if (!input.isFocused) setFocused(input)
        return super.charTyped(event)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean =
        scrollPalette(mouseX / paletteScale, mouseY / paletteScale, horizontal, vertical)

    private fun scrollPalette(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
        itemFactsPanel?.let { panel ->
            if (panel.isMouseOver(mouseX, mouseY)) return panel.mouseScrolled(mouseX, mouseY, horizontal, vertical)
        }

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

    override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        val behind = parent
        if (behind != null) {
            runCatching {
                behind.extractBackground(graphics, mouseX, mouseY, delta)
                behind.extractRenderState(graphics, mouseX, mouseY, delta)
            }
            graphics.fill(0, 0, width, height, SpotlightTheme.color(0x66060A12))
        } else {
            graphics.fill(0, 0, width, height, SpotlightTheme.color(0x99060A12))
        }
    }

    private fun clockTexts(): Pair<String, String> {
        val ticks = ((minecraft.level?.overworldClockTime ?: 0L) % 24000L).toInt()
        val mc = "%02d:%02d".format((ticks / 1000 + 6) % 24, (ticks % 1000) * 60 / 1000)
        val now = java.time.LocalTime.now()
        return mc to "%02d:%02d:%02d".format(now.hour, now.minute, now.second)
    }

    private fun clockReserve(): Int {
        val (mc, real) = clockTexts()
        return (font.width("IRL") + 4 + font.width(real) + 12) + (font.width("MC") + 4 + font.width(mc) + 12) + 12
    }

    private fun renderClocks(graphics: GuiGraphicsExtractor, rightX: Int, y: Int, contentA: Float) {
        val (mc, real) = clockTexts()
        val x = clockBox(graphics, "IRL", real, rightX, y, contentA, SpotlightTheme.color(0xFF81B8FF))
        clockBox(graphics, "MC", mc, x - 4, y, contentA, SpotlightTheme.color(0xFFF2F5FC))
    }

    private fun clockBox(graphics: GuiGraphicsExtractor, label: String, time: String, rightX: Int, y: Int, contentA: Float, digit: Int): Int {
        val labelW = font.width(label)
        val w = labelW + 4 + font.width(time) + 12
        val x = rightX - w
        graphics.fill(x, y, rightX, y + 18, Anim.lerpColor(SpotlightTheme.color(0xFF161D29) and 0x00FFFFFF, SpotlightTheme.color(0xFF161D29), contentA))
        graphics.outline(x, y, w, 18, Anim.lerpColor(SpotlightTheme.color(0xFF415877) and 0x00FFFFFF, SpotlightTheme.color(0xFF415877), contentA))
        graphics.themeText(font, label, x + 6, y + 5, Anim.lerpColor(SpotlightTheme.color(0xFF9DADC3) and 0x00FFFFFF, SpotlightTheme.color(0xFF9DADC3), contentA))
        graphics.themeText(font, time, x + 6 + labelW + 4, y + 5, Anim.lerpColor(digit and 0x00FFFFFF, digit, contentA))
        return x
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        val pose = graphics.pose()
        pose.pushMatrix()
        entrance.tick()
        pose.scale(paletteScale, paletteScale)
        val access = graphics as? zone.hory.spotlight.GuiGraphicsAccessor
        val physicalX = access?.`spotlight$mouseX`()
        val physicalY = access?.`spotlight$mouseY`()
        val scaledX = kotlin.math.floor(mouseX / paletteScale).toInt()
        val scaledY = kotlin.math.floor(mouseY / paletteScale).toInt()
        access?.`spotlight$mouseX`(scaledX)
        access?.`spotlight$mouseY`(scaledY)
        access?.`spotlight$viewport`(paletteScale, (width / paletteScale).toInt(), (height / paletteScale).toInt())
        try {
            pose.pushMatrix()
            try { extractPalette(graphics, scaledX, scaledY, delta) } finally { pose.popMatrix() }
            graphics.extractDeferredElements(scaledX, scaledY, delta)
        } finally {
            pose.popMatrix()
            access?.`spotlight$viewport`(0f, 0, 0)
            if (physicalX != null) access.`spotlight$mouseX`(physicalX)
            if (physicalY != null) access.`spotlight$mouseY`(physicalY)
        }
    }

    private fun extractPalette(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        val contentA = entrance.contentAlpha
        graphics.pose().translate(0f, entrance.rowOffset(0))
        val panelColor = Anim.lerpColor(SpotlightTheme.color(0xFA101722) and 0x00FFFFFF, SpotlightTheme.color(0xFA101722), contentA)
        val borderColor = Anim.lerpColor(SpotlightTheme.color(0xFF415877) and 0x00FFFFFF, SpotlightTheme.color(0xFF415877), contentA)
        graphics.fill(left, top, left + panelWidth, bottom, panelColor)
        graphics.outline(left, top, panelWidth, panelHeight, borderColor)
        val wireProgress = entrance.wire
        val wireW = (panelWidth * wireProgress).toInt()
        if (wireW > 0) graphics.fill(left, top, left + wireW, top + 2, Anim.lerpColor(0x0081B8FF, SpotlightTheme.color(0xFF81B8FF), contentA))
        graphics.enableScissor(left + 4, top, left + panelWidth - 4, bottom)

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
        graphics.themeText(font, clipped(heading, (panelWidth - 24 - clockReserve()).coerceAtLeast(0)), left + 12, top + 12, Anim.lerpColor(SpotlightTheme.color(0xFFF2F5FC) and 0x00FFFFFF, SpotlightTheme.color(0xFFF2F5FC), contentA))
        renderClocks(graphics, left + panelWidth - 8, top + 5, contentA)

        graphics.disableScissor()
        if (::input.isInitialized) {
            input.y = top + 29
        }
        itemFactsPanel?.y = listTop + visibleRows * rowHeight
        tabs.forEachIndexed { i, tab -> tab.animAlpha = entrance.rowAlpha(i); tab.animDy = entrance.rowOffset(i) - entrance.rowOffset(0); tab.visible = tab.animAlpha > 0.02f }
        nowPlaying?.button?.let { it.animAlpha = contentA; it.visible = it.active && contentA > 0.02f }
        inlineSliders.forEach { it.alpha = contentA; it.visible = contentA > 0.02f }
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        graphics.enableScissor(left + 4, top, left + panelWidth - 4, bottom)
        if (!searchPending && results.isEmpty() && listTop + 20 < footerTop) {
            if (flow.state.stage == PaletteStage.ROOT && input.value.trim() == "!") renderOperatorGuide(graphics, contentA)
            else graphics.themeText(font, argumentHint() ?: if (input.value.trim() == "/seed") "Custom seed copies known full seed · singleplayer only" else if (input.value.startsWith('/')) "Enter runs valid command · Tab completes · ${primaryModifierLabel}+Enter forces · ${primaryModifierLabel}+E edits target" else "No matches. Try an item ID or shorter query.", left + 15, listTop + 8, Anim.lerpColor(SpotlightTheme.color(0xFF9DADC3) and 0x00FFFFFF, SpotlightTheme.color(0xFF9DADC3), contentA))
        }
        val status = (if (searchPending && search?.state()?.searching == true && System.nanoTime() - searchStartedAt >= 150_000_000L) "Searching…" else null) ?: error ?: themeWarning ?: argumentHint() ?: (if (flow.state.stage == PaletteStage.LOCATIONS) Spotlight.locationSyncStatus() else null) ?: selectedDetail ?: "Search commands and every loaded item"
        graphics.fill(left + 8, footerTop - 3, left + panelWidth - 8, footerTop - 2, Anim.lerpColor(SpotlightTheme.color(0xFF243146) and 0x00FFFFFF, SpotlightTheme.color(0xFF243146), contentA))
        graphics.enableScissor(left + 12, footerTop, left + 12 + footerTextWidth, bottom)
                val statusColor = if (error != null || themeWarning != null) SpotlightTheme.color(0xFFFFA49A) else SpotlightTheme.color(0xFF9DADC3)
                graphics.themeText(font, clipped(status, footerTextWidth), left + 12, footerTop, Anim.lerpColor(statusColor and 0x00FFFFFF, statusColor, contentA))
        footerLines.forEachIndexed { index, line ->
            graphics.themeText(font, line, left + 12, footerTop + 13 + index * font.lineHeight, Anim.lerpColor(SpotlightTheme.color(0xFF9DADC3) and 0x00FFFFFF, SpotlightTheme.color(0xFF9DADC3), contentA))
        }
        graphics.disableScissor()
        if (results.size > visibleCapacity) {
            val track = minOf(visibleRows * rowHeight - 2, footerTop - listTop - 4).coerceAtLeast(1)
            val thumb = (track * visibleCapacity / results.size).coerceAtLeast(6).coerceAtMost(track)
            val y = listTop + (track - thumb) * offset / maxOffset.coerceAtLeast(1)
            graphics.fill(left + panelWidth - 9, listTop, left + panelWidth - 7, listTop + track, Anim.lerpColor(SpotlightTheme.color(0xFF243146) and 0x00FFFFFF, SpotlightTheme.color(0xFF243146), contentA))
            graphics.fill(left + panelWidth - 9, y, left + panelWidth - 7, y + thumb, Anim.lerpColor(SpotlightTheme.color(0xFF81B8FF) and 0x00FFFFFF, SpotlightTheme.color(0xFF81B8FF), contentA))
        }
        graphics.disableScissor()
        if (previewWidth > 0) {
            val x = left + panelWidth + 8
            graphics.fill(x, top, x + previewWidth, bottom, panelColor)
            graphics.outline(x, top, previewWidth, panelHeight, borderColor)
            graphics.enableScissor(x + 8, top + 8, x + previewWidth - 8, bottom - 8)
            graphics.themeText(font, "Quick Look", x + 12, top + 12, Anim.lerpColor(0x00F2F5FC, SpotlightTheme.color(0xFFF2F5FC), contentA))
            previewStack?.let { graphics.item(it, x + previewWidth - 28, top + 8) }
            previewLines.take(((panelHeight - 44) / font.lineHeight).coerceAtLeast(0)).forEachIndexed { index, line ->
                graphics.themeText(font, line, x + 12, top + 36 + index * font.lineHeight, Anim.lerpColor(0x009DADC3, SpotlightTheme.color(0xFF9DADC3), contentA))
            }
            graphics.disableScissor()
        }
        if (error != null && mouseX >= left + 12 && mouseX < left + 12 + footerTextWidth && mouseY >= footerTop && mouseY < footerTop + 12)
            graphics.setTooltipForNextFrame(font, Component.literal(error!!), mouseX, mouseY)
    }
}
