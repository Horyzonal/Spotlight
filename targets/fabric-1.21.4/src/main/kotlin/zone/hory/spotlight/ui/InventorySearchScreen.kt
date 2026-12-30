package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants

import zone.hory.spotlight.core.InventorySearch
import zone.hory.spotlight.core.InventorySearchHit
import zone.hory.spotlight.core.InventorySource
import zone.hory.spotlight.platform.InventorySearchIndex
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.AbstractContainerWidget
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.events.GuiEventListener
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import java.util.concurrent.CancellationException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future

private const val INVENTORY_VISIBLE_LIMIT = 1024
private const val INVENTORY_QUERY_LIMIT = 32768

internal fun inventoryResultsHeight(height: Int, listTop: Int) = (height - listTop - 42).coerceAtLeast(1)

internal fun inventoryHistoryLabel(enabled: Boolean) = "History: ${if (enabled) "On" else "Off"}"
internal fun inventoryHistoryStatus(enabled: Boolean) = if (enabled)
    "Persistence on · local history retained" else "Persistence off · retained history searchable"

internal const val INVENTORY_HISTORY_CONSENT = "Remember previously opened containers for this world/server, across all dimensions? Snapshots are persisted locally only. Only containers you open are recorded; live inventory search is always available. Disabling persistence retains searchable history; use Clear… separately to delete it."
internal const val INVENTORY_LEGACY_CONSENT = "Legacy history ownership cannot be verified. A replacement world/server at the same path may be different from the original. Import only if you trust this history. Original files are retained; nothing is executed. Import does not enable history persistence: it stays disabled until you explicitly enable History. Live search remains available."

internal data class InventoryGridLayout(val width: Int) {
    val columns = ((width - 8).coerceAtLeast(1) / 144).coerceIn(1, 4)
    val cellWidth = ((width - 8).coerceAtLeast(1) / columns).coerceAtLeast(1)
    val cardHeight = 88
    val step = cardHeight + 6
    fun x(index: Int) = 4 + index % columns * cellWidth
    fun y(index: Int) = index / columns * step
    fun contentHeight(count: Int) = if (count == 0) 0 else ((count + columns - 1) / columns) * step - 6
    fun move(index: Int, count: Int, delta: Int) = if (count == 0) -1 else
        if (index < 0) 0 else (index + delta).coerceIn(0, count - 1)
}
private fun inventoryToken(token: String) = Regex("(?U)(?<!\\S)${Regex.escape(token)}(?!\\S)", RegexOption.IGNORE_CASE)

internal fun inventoryHasToken(query: String, token: String): Boolean = inventoryToken(token).containsMatchIn(query)

internal fun inventoryToggleToken(query: String, token: String): String =
    if (inventoryHasToken(query, token)) inventoryToken(token).replace(query, "")
    else query + (if (query.isEmpty() || query.last().isWhitespace()) "" else " ") + token

internal fun inventoryFreshness(live: Boolean, observedAt: Long, now: Long): String {
    if (live) return "Live"
    if (observedAt <= 0 || observedAt > now) return "Unknown freshness (not live)"
    val seconds = (now - observedAt) / 1000
    val age = when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60}m"
        seconds < 86400 -> "${seconds / 3600}h"
        else -> "${seconds / 86400}d"
    }
    return "Stale · observed ${age} ago"
}

internal fun inventorySourceLocation(source: InventorySource): String =
    "${source.name} · ${if (source.x != null && source.y != null && source.z != null) "${source.x}, ${source.y}, ${source.z}" else "Unknown coordinates"} · ${source.dimension.ifBlank { "Unknown dimension" }}"

class InventorySearchScreen(
    private val parent: Screen?,
    initialQuery: String = "",
) : Screen(catalogText("Inventory search")) {
    private var query = initialQuery.take(INVENTORY_QUERY_LIMIT)
    private var notice = if (initialQuery.length > INVENTORY_QUERY_LIMIT) "Query limited to $INVENTORY_QUERY_LIMIT characters" else ""
    private var error = ""
    private var platformStatus = ""
    private var sources = emptyList<InventorySource>()
    private var input = emptyList<InventorySource>()
    private var hits = emptyList<InventorySearchHit>()
    private var total = 0
    private var bounded = false

    private var scopeToken: Any? = null
    private var ticks = 0
    private var dirty = true
    private var searching = false
    private var adaptive = false

    @Volatile private var generation = 0
    private var pending: Future<*>? = null
    private var worker: ThreadPoolExecutor? = null
    private var left = 0
    private var panelWidth = 1
    private lateinit var search: SpotlightEditBox
    private lateinit var list: HitList
    private lateinit var duplicates: Button
    private lateinit var history: Button
    private lateinit var importLegacy: Button
    private var historyEnabled = false
    private var legacyAvailable = false

    private lateinit var open: Button

    override fun isPauseScreen() = false
    override fun onClose() {
        val container = parent as? net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<*>
        minecraft!!.setScreen(if (container == null || container.menu === minecraft!!.player?.containerMenu) parent else null)
    }
    override fun setInitialFocus() {
        if (::search.isInitialized) setFocused(search) else super.setInitialFocus()
    }
    override fun removed() {
        cancelSearch()
        worker?.shutdownNow()
        worker = null
        super.removed()
    }

    override fun init() {
        panelWidth = minOf(900, (width - 16).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        val searchY = 34
        search = addRenderableWidget(SpotlightEditBox(font, left, searchY, panelWidth, 20, catalogText("Search local inventory items")))
        search.setMaxLength(INVENTORY_QUERY_LIMIT)
        search.value = query
        search.setHint(catalogText("Item name / ID · qty:>=16 · ench: · component:"))
        search.setTooltip(Tooltip.create(catalogText("Item name or ID; qty:>=N; ench:substring; component:substring")))
        search.setResponder { query = it; dirty = true; cancelSearch(); updateButtons() }
        val quarter = panelWidth / 4
        duplicates = addRenderableWidget(catalogButton("Duplicates", left, searchY + 24, quarter - 2) { toggle("is:duplicate") })
        duplicates.setTooltip(Tooltip.create(catalogText("Toggle is:duplicate; live slots only, matching item and variant")))
        addRenderableWidget(catalogButton("Clear…", left + quarter, searchY + 24, quarter - 2) {
            val scope = InventorySearchIndex.scopeToken()
            val recover = InventorySearchIndex.needsRecovery()
            val title = if (recover) "Set unreadable history aside?" else "Clear remembered inventories?"
            val details = if (recover) "Move this world/server's entire unreadable cache to a recovery folder. Recording will be off. The backup stays on disk until you remove it manually."
                else "Deletes remembered snapshots across all dimensions in this world/server only. Keeps your history persistence choice. Does not remove items or change containers; live search remains available."
            minecraft!!.setScreen(ConfirmScreen({ confirmed ->
                minecraft!!.setScreen(this)
                if (confirmed) action(if (recover) "Set aside unreadable history" else "Clear remembered inventories") {
                    check(InventorySearchIndex.scopeToken() == scope) { "World/server changed; confirm again" }
                    InventorySearchIndex.clear(recover)
                }
            }, catalogText(title), catalogText(details)))
        })
        open = addRenderableWidget(catalogButton("Result actions", left + quarter * 2, searchY + 24, quarter - 2) { openSelected() })
        open.setTooltip(Tooltip.create(catalogText("Find / glow containers with the selected item; highlight, look, save/copy location, or open an already-live source.")))
        addRenderableWidget(catalogButton("Back", left + quarter * 3, searchY + 24, panelWidth - quarter * 3) { onClose() })
        val third = panelWidth / 3
        history = addRenderableWidget(catalogButton(inventoryHistoryLabel(historyEnabled), left, searchY + 48, third - 2) { toggleHistory() })
        importLegacy = addRenderableWidget(catalogButton("Import legacy…", left + third, searchY + 48, third - 2) { confirmLegacyImport() })
        addRenderableWidget(catalogButton("Compare kits", left + third * 2, searchY + 48, panelWidth - third * 2) {
            openInventoryKitComparison(this)
        }).setTooltip(Tooltip.create(catalogText("Read only: compare a saved kit with your player inventory, including components.")))
        importLegacy.setTooltip(Tooltip.create(catalogText("Import legacy history only while persistence is off. Ownership cannot be verified; original files are retained. Import does not enable persistence or execute anything.")))
        val listY = searchY + 72
        list = addRenderableWidget(HitList(inventoryResultsHeight(height, listY), listY).also { it.x = left })
        list.show(hits)
        refresh(true)
        updateButtons()
        setInitialFocus(search)
    }

    private fun toggle(token: String) {
        val next = inventoryToggleToken(query, token)
        if (next.length > INVENTORY_QUERY_LIMIT) { notice = "Query too long to add $token"; return }
        search.value = next
    }

    private fun updateButtons() {
        if (!::open.isInitialized || !::list.isInitialized) return
        duplicates.message = catalogText("Duplicates: ${if (inventoryHasToken(query, "is:duplicate")) "On" else "Off"}")
        open.active = !searching && !dirty && list.selected != null
        history.message = catalogText(inventoryHistoryLabel(historyEnabled))
        history.setTooltip(Tooltip.create(catalogText("${inventoryHistoryStatus(historyEnabled)}. ${if (historyEnabled) "Disable immediately; history stays searchable. Clear… deletes it separately." else INVENTORY_HISTORY_CONSENT}")))
        importLegacy.active = !historyEnabled && legacyAvailable
    }

    private fun toggleHistory() {
        if (historyEnabled) {
            action("Disable history persistence; retained history stays searchable") { InventorySearchIndex.setHistoryEnabled(false) }
            return
        }
        val scope = InventorySearchIndex.scopeToken()
        minecraft!!.setScreen(ConfirmScreen({ confirmed ->
            minecraft!!.setScreen(this)
            if (confirmed) action("Enable history persistence") {
                check(InventorySearchIndex.scopeToken() == scope) { "World/server changed; confirm again" }
                InventorySearchIndex.setHistoryEnabled(true)
            }
        }, catalogText("Enable local inventory history?"), catalogText(INVENTORY_HISTORY_CONSENT)))
    }

    private fun confirmLegacyImport() {
        val scope = InventorySearchIndex.scopeToken()
        minecraft!!.setScreen(ConfirmScreen({ confirmed ->
            minecraft!!.setScreen(this)
            if (confirmed) action("Import legacy history; persistence stays off") {
                check(InventorySearchIndex.scopeToken() == scope) { "World/server changed; confirm again" }
                check(!InventorySearchIndex.historyEnabled()) { "Disable history persistence before importing" }
                InventorySearchIndex.importLegacy()
            }
        }, catalogText("Import legacy inventory history?"), catalogText(INVENTORY_LEGACY_CONSENT)))
    }

    private fun action(label: String, operation: () -> Unit) {
        try {
            operation()
            cancelSearch()
            sources = emptyList()
            input = emptyList()
            hits = emptyList()
            total = 0
            list.show(hits)
            notice = "$label: done"
            refresh(true)
        } catch (failure: Exception) { fail(label, failure) }
    }

    private fun fail(label: String, failure: Exception) {
        error = "$label: ${failure.message ?: failure.javaClass.simpleName}"
        triggerImmediateNarration(true)
    }


    private fun refresh(force: Boolean = false) {
        try {
            val token = InventorySearchIndex.scopeToken()
            if (scopeToken != token) {
                scopeToken = token
                cancelSearch()
                hits = emptyList()
                sources = emptyList()
                input = emptyList()
                total = 0

                list.show(hits)
                dirty = true
            }
            historyEnabled = InventorySearchIndex.historyEnabled()
            legacyAvailable = !historyEnabled && InventorySearchIndex.legacyAvailable()
            platformStatus = InventorySearchIndex.status.orEmpty()
            val all = InventorySearchIndex.sources()
            bounded = all.any { it.items.size > InventorySearchIndex.SLOT_LIMIT }
            sources = if (bounded) all.map { it.copy(items = it.items.take(InventorySearchIndex.SLOT_LIMIT)) } else all
            if (force || input != sources) {
                input = sources
                dirty = true
                cancelSearch()
            }
            if (dirty) filter()
        } catch (failure: Exception) {
            cancelSearch()
            dirty = false
            hits = emptyList()
            total = 0
            list.show(hits)
            fail("Inventory refresh", failure)
        }
        updateButtons()
    }

    private fun cancelSearch() {
        generation++
        pending?.cancel(true)
        worker?.queue?.clear()
        pending = null
        searching = false
    }

    private fun filter() {
        dirty = false
        cancelSearch()
        val token = generation
        val snapshot = input
        val text = query
        if (!adaptive) {
            val deadline = System.nanoTime() + 5_000_000
            try {
                accept(InventorySearch.search(text, snapshot) { System.nanoTime() >= deadline })
                return
            } catch (_: CancellationException) { adaptive = true }
            catch (failure: Exception) { searchFailed(failure); return }
        }
        searching = true
        val connection = minecraft!!.connection
        val level = minecraft!!.level
        val executor = worker ?: ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
            java.util.concurrent.ThreadFactory { task -> Thread(task, "spotlight-inventory-search").apply { isDaemon = true } }).also { worker = it }
        pending = executor.submit {
            val outcome = runCatching { InventorySearch.search(text, snapshot) { generation != token || Thread.currentThread().isInterrupted } }
            if (generation == token) minecraft!!.execute {
                if (generation != token || minecraft!!.screen !== this || minecraft!!.connection !== connection || minecraft!!.level !== level) return@execute
                searching = false
                pending = null
                outcome.onSuccess(::accept).onFailure { if (it is Exception) searchFailed(it) }
                updateButtons()
            }
        }
    }

    private fun accept(results: List<InventorySearchHit>) {
        error = ""
        total = results.size
        hits = results.take(INVENTORY_VISIBLE_LIMIT)
        list.show(hits)
        updateButtons()
    }

    private fun searchFailed(failure: Exception) {
        hits = emptyList()
        total = 0
        list.show(hits)
        fail("Search", failure)
        updateButtons()
    }

    private fun openSelected() {
        if (!open.active) return
        val selected = list.selected?.hit ?: return
        try {
            check(scopeToken == InventorySearchIndex.scopeToken()) { "World/server changed; search again" }
            val current = InventorySearchIndex.sources().firstOrNull { it.key == selected.source.key && it.dimension == selected.source.dimension }
            if (current == null) { notice = "Source no longer indexed; search again"; refresh(true); return }
            val actionScope = InventorySearchIndex.scopeToken()
            val located = zone.hory.spotlight.platform.inventoryTargetBlockId(current) != null
            val sameDimension = current.dimension == minecraft!!.level?.dimension()?.location()?.toString()
            fun perform(label: String, task: () -> Unit) {
                try {
                    check(InventorySearchIndex.scopeToken() == actionScope) { "World/server changed; search again" }
                    task()
                } catch (failure: Exception) { fail(label, failure) }
            }
            minecraft!!.setScreen(CommandMenuScreen(this, listOf(
                PaletteMenuAction("Find / glow containers with this item", group = "Container") {
                    perform("Find containers") {
                        zone.hory.spotlight.platform.InventoryContainerActions.findItem(selected.item.id)
                        minecraft!!.player?.closeContainer()
                        minecraft!!.setScreen(null)
                    }
                },
                PaletteMenuAction("Open nearby container (access not guaranteed)", !current.live && located && sameDimension, group = "Container") {
                    perform("Open nearby container") {
                        zone.hory.spotlight.platform.InventoryContainerActions.openNearby(current, selected.item.id)
                    }
                },
                PaletteMenuAction("Open live source", current.live, group = "Inventory") {
                    perform("Open live source") { InventorySearchIndex.open(current, this) }
                },
                PaletteMenuAction("Highlight container block", located && sameDimension, group = "Container") {
                    perform("Highlight") {
                        zone.hory.spotlight.platform.InventoryContainerActions.highlight(current)
                        minecraft!!.player?.closeContainer()
                        minecraft!!.setScreen(null)
                    }
                },
                PaletteMenuAction("Look at container", located && sameDimension, group = "Container") {
                    perform("Look") {
                        zone.hory.spotlight.platform.InventoryContainerActions.look(current)
                        minecraft!!.player?.closeContainer()
                        minecraft!!.setScreen(null)
                    }
                },
                PaletteMenuAction("Save container location", located, group = "Container") {
                    perform("Save location") { zone.hory.spotlight.platform.InventoryContainerActions.location(current, this) }
                },
                PaletteMenuAction("Copy coordinates and dimension", located, group = "Container") {
                    perform("Copy coordinates") { zone.hory.spotlight.platform.InventoryContainerActions.copyLocation(current) }
                },
                PaletteMenuAction("Copy item ID", group = "Inventory") { zone.hory.spotlight.platform.SpotlightClipboard.copy(selected.item.id) },
            )))
        } catch (failure: Exception) { fail("Result actions", failure) }
    }

    override fun tick() {
        super.tick()
        if (++ticks % 10 == 0) refresh()
        else if (dirty) filter()
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if ((search.isFocused || focused === list) && !primaryModifier(event) && !event.hasAltDown()) {
            val step = when {
                event.isUp -> -list.columns
                event.isDown -> list.columns
                !search.isFocused && event.key() == InputConstants.KEY_LEFT -> -1
                !search.isFocused && event.key() == InputConstants.KEY_RIGHT -> 1
                event.key() == InputConstants.KEY_PAGEUP -> -list.columns * (list.height / 94).coerceAtLeast(1)
                event.key() == InputConstants.KEY_PAGEDOWN -> list.columns * (list.height / 94).coerceAtLeast(1)
                else -> 0
            }
            if (step != 0) { setFocused(list); list.move(step); return true }
            if (event.isConfirmation) { openSelected(); return true }
        }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }

    override fun getNarrationMessage(): Component = catalogText("Inventory search. ${inventoryHistoryStatus(historyEnabled)}. $SCOPE. $total matches. $platformStatus $error $notice")

    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        g.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(g)
        super.render(g, mouseX, mouseY, delta)
        g.themeText(font, catalogClip(font, "Inventory search · Click or Enter for actions", panelWidth), left, 8, SpotlightTheme.color(0xFFF2F5FC))
        g.themeText(font, catalogClip(font, inventoryHistoryStatus(historyEnabled), panelWidth), left, 22, SpotlightTheme.color(0xFF9DADC3))
        if (mouseX in left until left + panelWidth && mouseY in 20..32)
            g.setTooltipForNextFrame(catalogText("${inventoryHistoryStatus(historyEnabled)}. $SCOPE"), mouseX, mouseY)
        val now = System.currentTimeMillis()
        val live = sources.count { it.live }
        val unknown = sources.count { !it.live && (it.observedAt <= 0 || it.observedAt > now) }
        val summary = "${hits.size}/$total hits${if (total > INVENTORY_VISIBLE_LIMIT) " · capped at $INVENTORY_VISIBLE_LIMIT" else ""} · $live live / ${sources.size - live - unknown} stale / $unknown unknown sources${if (searching) " · Filtering… Back stops filtering only" else ""}"
        footer(g, summary, height - 38, false, mouseX, mouseY)
        footer(g, error.ifEmpty { notice }, height - 26, error.isNotEmpty(), mouseX, mouseY)
        footer(g, platformStatus.ifEmpty { "${sources.size} sources · ${InventorySearchIndex.SLOT_LIMIT} slots per container · refresh 10 ticks${if (bounded) " · slot input capped" else ""}" }, height - 14, false, mouseX, mouseY)
        menuEnd(g)
    }

    private fun footer(g: GuiGraphics, text: String, y: Int, failure: Boolean, mouseX: Int, mouseY: Int) {
        g.themeText(font, catalogClip(font, text, panelWidth), left, y, SpotlightTheme.color(if (failure) 0xFFFFB4A9 else 0xFFF2F5FC))
        if (mouseX in left until left + panelWidth && mouseY in y until y + font.lineHeight)
            g.setTooltipForNextFrame(catalogText(text), mouseX, mouseY)
    }

    private inner class HitList(height: Int, top: Int) : AbstractContainerWidget(
        left, top, panelWidth, height, catalogText("Inventory results; arrows navigate; click or Enter for actions")) {
        private val cards = mutableListOf<Card>()
        private val layout get() = InventoryGridLayout(width)
        val columns get() = layout.columns
        var selected: Card? = null
            private set

        override fun children(): List<AbstractWidget> = cards
        override fun contentHeight() = layout.contentHeight(cards.size)
        override fun scrollRate() = layout.step.toDouble()

        fun show(entries: List<InventorySearchHit>) {
            val previous = selected?.hit
            val scroll = scrollAmount()
            val hadFocus = focused != null
            super.setFocused(null as GuiEventListener?)
            cards.clear()
            cards += entries.map { Card(it) }
            selected = cards.firstOrNull { previous != null && it.hit.source.key == previous.source.key &&
                it.hit.item.slot == previous.item.slot && it.hit.item.id == previous.item.id && it.hit.item.variant == previous.item.variant }
            setScrollAmount(scroll)
            if (hadFocus && selected != null) setFocused(selected)
            updateButtons()
        }

        private fun layoutCards() {
            val grid = layout
            cards.forEachIndexed { index, card ->
                card.setRectangle((grid.cellWidth - 6).coerceAtLeast(1), grid.cardHeight,
                    x + grid.x(index), y + grid.y(index) - scrollAmount().toInt())
            }
        }

        override fun setScrollAmount(amount: Double) { super.setScrollAmount(amount); layoutCards() }
        override fun setFocused(listener: GuiEventListener?) {
            super.setFocused(listener)
            val index = cards.indexOf(listener)
            if (index < 0) return
            selected = cards[index]
            val top = layout.y(index)
            if (top < scrollAmount()) setScrollAmount(top.toDouble())
            else if (top + layout.cardHeight > scrollAmount() + height)
                setScrollAmount((top + layout.cardHeight - height).toDouble())
            updateButtons()
        }

        fun move(delta: Int) {
            val index = layout.move(cards.indexOf(selected), cards.size, delta)
            cards.getOrNull(index)?.let { setFocused(it) }
        }

        override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
            val event = MouseButtonEvent(mouseX, mouseY, button)
            layoutCards()
            return isMouseOver(event.x(), event.y()) && super.mouseClicked(event.x(), event.y(), event.button())
        }
        override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean =
            isMouseOver(mouseX, mouseY) && super.mouseScrolled(mouseX, mouseY, horizontal, vertical)

        override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            layoutCards()
            g.enableScissor(x, y, right, bottom)
            val inside = isMouseOver(mouseX.toDouble(), mouseY.toDouble())
            cards.filter { it.bottom > y && it.y < bottom }.forEach {
                it.render(g, if (inside) mouseX else -1, if (inside) mouseY else -1, delta)
            }
            g.disableScissor()
            renderScrollbar(g)
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) { selected?.updateNarration(output) }

        inner class Card(val hit: InventorySearchHit) : AbstractWidget(0, 0, 1, 88, Component.empty()) {
            private val icon by lazy {
                val item = ResourceLocation.tryParse(hit.item.id)?.let { BuiltInRegistries.ITEM.getOptional(it).orElse(null) } ?: Items.BARRIER
                ItemStack(item)
            }
            private fun label() = "${hit.item.count} × ${hit.item.name}"
            private fun description() = "${label()}\n${inventorySourceLocation(hit.source)}\n${inventoryFreshness(hit.source.live, hit.source.observedAt, System.currentTimeMillis())} · ${hit.item.id} · slot ${hit.item.slot}" +
                (if (hit.item.maxDamage > 0) "\nDurability: ${(hit.item.maxDamage.toLong() - hit.item.damage).coerceAtLeast(0)}/${hit.item.maxDamage}" else "") +
                (if (hit.item.enchantments.isNotEmpty()) "\nEnchantments: ${hit.item.enchantments.joinToString()}" else "") +
                (if (hit.item.components.isNotEmpty()) "\nComponents: ${hit.item.components.joinToString()}" else "")
            init { message = catalogText(description()); setTooltip(Tooltip.create(message)) }
            override fun isValidClickButton(button: Int): Boolean =
                button == InputConstants.MOUSE_BUTTON_LEFT || button == InputConstants.MOUSE_BUTTON_RIGHT
            override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
                if (!active || !visible || !isValidClickButton(button) || !isMouseOver(mouseX, mouseY)) return false
                selected = this
                updateButtons()
                openSelected()
                return true
            }
            override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
                if (!KeyEvent(keyCode, scanCode, modifiers).isConfirmation) return false
                selected = this
                updateButtons()
                openSelected()
                return true
            }
            override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                g.fill(x, y, right, bottom, SpotlightTheme.color(when {
                    (isHovered || isFocused) -> 0xFF293F5B
                    selected === this -> 0xFF22334B
                    else -> 0xFF161D29
                }))
                g.renderOutline(x, y, width, height, SpotlightTheme.color(if (selected === this || isFocused) 0xFF81B8FF else 0xFF415877))
                g.enableScissor(x + 3, y + 2, right - 3, bottom - 2)
                g.renderFakeItem(icon, x + 6, y + 8)
                fun line(text: String, dx: Int, dy: Int, color: Long = 0xFF9DADC3) {
                    g.themeText(font, catalogClip(font, text, (width - dx - 6).coerceAtLeast(0)), x + dx, y + dy, SpotlightTheme.color(color))
                }
                line(label(), 28, 7, 0xFFF2F5FC)
                line(hit.item.id, 28, 19)
                line(hit.source.name, 6, 34)
                val source = hit.source
                line(if (source.x != null && source.y != null && source.z != null) "${source.x}, ${source.y}, ${source.z}" else "Unknown coordinates", 6, 46)
                line(source.dimension, 6, 58)
                line("${inventoryFreshness(source.live, source.observedAt, System.currentTimeMillis())} · slot ${hit.item.slot}", 6, 70)
                g.disableScissor()
            }
            override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
        }
    }

    private companion object {
        const val SCOPE = "This world/server, all dimensions: live player inventory and open containers are always searchable. Optional local persistence remembers containers when opened. Disabling retains searchable history; Clear… deletes history without changing your persistence choice. No chunk loading. Click or Enter shows actions; only Open nearby container attempts interaction. Back cancels result filtering, not recording. No restore / give operations."
    }
}
