package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.core.Entry
import zone.hory.spotlight.core.Fuzzy
import zone.hory.spotlight.platform.ChestTemplate
import zone.hory.spotlight.platform.ClientChestLibrary
import zone.hory.spotlight.platform.ClientItemStorage
import zone.hory.spotlight.platform.SpotlightClipboard
import zone.hory.spotlight.platform.notifySpotlight
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.AbstractContainerWidget
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.components.events.GuiEventListener
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.GameType

internal data class TemplateGridLayout(val width: Int) {
    val columns = ((width - 8).coerceAtLeast(1) / 160).coerceIn(1, 4)
    val cellWidth = ((width - 8).coerceAtLeast(1) / columns).coerceAtLeast(1)
    val cardHeight = 60
    val step = 66
    fun x(index: Int) = 4 + index % columns * cellWidth
    fun y(index: Int) = index / columns * step
    fun contentHeight(count: Int) = if (count == 0) 0 else ((count + columns - 1) / columns) * step - 6
}

internal fun inventoryCopyPosition(slot: Int): Pair<Int, Int> {
    require(slot in 0..40)
    return when {
        slot < 9 -> slot * 18 to 76
        slot < 36 -> (slot - 9) % 9 * 18 to 18 + (slot - 9) / 9 * 18
        else -> (slot - 36) * 18 to 114
    }
}

internal enum class ChestShortcut { SEARCH, SAVE_HELD, INVENTORY, NEW_COLLECTION, MORE, REMOVE }

internal fun chestShortcut(key: Int, primary: Boolean, shift: Boolean, alt: Boolean, editing: Boolean, selected: Boolean): ChestShortcut? {
    if (alt || shift) return null
    if (!primary) return if (key == InputConstants.KEY_DELETE && !editing && selected) ChestShortcut.REMOVE else null
    return when (key) {
        InputConstants.KEY_F -> ChestShortcut.SEARCH
        InputConstants.KEY_S -> ChestShortcut.SAVE_HELD
        InputConstants.KEY_I -> ChestShortcut.INVENTORY
        InputConstants.KEY_N -> ChestShortcut.NEW_COLLECTION
        InputConstants.KEY_K -> if (selected) ChestShortcut.MORE else null
        else -> null
    }
}

/** Templates only. Real items change exclusively through the explicit Creative obtain action. */
class ClientChestScreen(private val parent: Screen? = null) : Screen(catalogText("Client chest · Item library")) {
    private data class Template(val saved: ChestTemplate, val stack: ItemStack, val error: String?) {
        val id: String get() = saved.raw.getString("id").ifEmpty { "Unknown item" }
        val name: String get() = if (stack.isEmpty) id else stack.hoverName.string
        val searchEntry by lazy { Entry(saved.key, name, "${saved.collection} $id ${saved.raw}") }
    }
    private var collection: Int? = null
    private var saveCollection: Int? = null
    private lateinit var collectionButton: Button
    private lateinit var saveHeldButton: Button
    private var query = ""
    private var notice = "Templates are copies. Saving never removes real items."
    private var error = false
    private var loadedRevision = -1L
    private var selectedKey: String? = null
    private var savedScroll = 0.0
    private var restoreGridFocus = false
    private var ticks = 0
    private var collections = emptyList<Pair<Int, String>>()
    private var templates = emptyList<Template>()
    private var matches = emptyList<Template>()
    private var left = 0
    private var panelWidth = 1
    private lateinit var search: SpotlightEditBox
    private lateinit var grid: TemplateGrid

    override fun isPauseScreen() = false
    override fun onClose() {
        val container = parent as? net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<*>
        minecraft!!.setScreen(if (container == null || container.menu === minecraft!!.player?.containerMenu) parent else null)
    }
    override fun setInitialFocus() {
        if (restoreGridFocus && ::grid.isInitialized) { setFocused(grid); grid.selected?.let { grid.setFocused(it) } }
        else if (::search.isInitialized) setFocused(search) else super.setInitialFocus()
    }
    private fun rememberGrid() {
        if (!::grid.isInitialized) return
        selectedKey = grid.selected?.template?.saved?.key
        savedScroll = grid.scrollAmount()
        restoreGridFocus = focused === grid
    }
    override fun removed() {
        rememberGrid()
        super.removed()
    }
    override fun repositionElements() {
        rememberGrid()
        rebuildWidgets()
    }
    override fun init() {
        panelWidth = minOf(720, (width - 16).coerceAtLeast(1))
        left = (width - panelWidth) / 2
        search = addRenderableWidget(SpotlightEditBox(font, left, 36, panelWidth, 20, catalogText("Search templates")))
        search.setMaxLength(200)
        search.setHint(catalogText("Search names, IDs, collections, components"))
        search.setTooltip(Tooltip.create(catalogText("Search names, IDs, collections, components · $primaryModifierLabel+F")))
        search.value = query
        search.setResponder { query = it; filter() }
        val quarter = panelWidth / 4
        listOf<Pair<String, () -> Unit>>(
            "Collections…" to { chooseCollection() },
            "Save held" to { save(requireNotNull(minecraft!!.player) { "Join a world first" }.mainHandItem) },
            "From inventory…" to { minecraft!!.setScreen(SaveInventoryScreen()) },
            "Library…" to { libraryMenu() },
        ).forEachIndexed { index, (label, action) ->
            val button = addRenderableWidget(catalogButton(label, left + index * quarter, 60,
                (if (index == 3) panelWidth - index * quarter else quarter - 2).coerceAtLeast(1)) { attempt { action() } })
            if (index == 0) collectionButton = button
            if (index == 1) saveHeldButton = button
            if (index == 2) button.setTooltip(Tooltip.create(catalogText("$primaryModifierLabel+I · Pick an inventory item to save a copy; real item unchanged")))
            if (index == 3) button.setTooltip(Tooltip.create(catalogText("Manage the library · $primaryModifierLabel+N New collection")))
        }
        grid = addRenderableWidget(TemplateGrid((height - 126).coerceAtLeast(1), 86))
        attempt { reload() }
        grid.setScrollAmount(savedScroll)
    }
    private fun attempt(action: () -> Unit) {
        try { action() } catch (failure: Exception) {
            val message = failure.message ?: failure.javaClass.simpleName
            val announce = !error || notice != message
            notice = message
            error = true
            if (announce) triggerImmediateNarration(true)
        }
    }
    private fun changed(message: String, action: () -> Unit) {
        action()
        notice = message
        error = false
        reload()
    }
    private fun reload() {
        val revision = ClientChestLibrary.revision()
        collections = ClientChestLibrary.collections()
        if (collections.none { it.first == collection }) collection = null
        if (loadedRevision != revision) {
            templates = ClientChestLibrary.entries().map { saved ->
                try { Template(saved, ClientItemStorage.decode(saved.raw.copy()), null) }
                catch (failure: Exception) { Template(saved, ItemStack.EMPTY, failure.message ?: "Unavailable item") }
            }
            loadedRevision = revision
        }
        filter()
        updateSaveButtons()
    }
    private fun updateSaveButtons() {
        val target = collections.firstOrNull { it.first == (collection ?: saveCollection) } ?: collections.firstOrNull()
        val destination = target?.second ?: "Saved items (created automatically)"
        saveHeldButton.active = minecraft!!.player?.mainHandItem?.isEmpty == false
        saveHeldButton.setTooltip(Tooltip.create(catalogText("$primaryModifierLabel+S · Save held copy to $destination · real item unchanged")))
        collectionButton.message = catalogText("${collections.firstOrNull { it.first == collection }?.second ?: "All collections"} ▾")
        collectionButton.setTooltip(Tooltip.create(catalogText("Choose a collection to browse and save into · $primaryModifierLabel+N New collection")))
    }
    private fun filter() {
        val scoped = templates.filter { collection == null || it.saved.page == collection }
        val indexed = scoped.associateBy { it.saved.key }
        matches = if (query.isBlank()) scoped else Fuzzy.search(query, scoped.map { it.searchEntry }, limit = scoped.size)
            .map { indexed.getValue(it.id) }
        if (::grid.isInitialized) grid.show(matches)
    }
    private fun menu(actions: List<PaletteMenuAction>, heading: String) { minecraft!!.setScreen(CommandMenuScreen(this, actions, heading)) }
    private fun chooseCollection() {
        menu(listOf(PaletteMenuAction("All collections · ${templates.size} templates") { collection = null; filter(); updateSaveButtons() }) +
            collections.map { (page, name) ->
                PaletteMenuAction("$name · ${templates.count { it.saved.page == page }}/54") { collection = page; filter(); updateSaveButtons() }
            } + PaletteMenuAction("New collection…") { newCollection() }, "Collections")
    }
    private fun newCollection() {
        minecraft!!.setScreen(PromptScreen(this, "New collection", "", "1–128 characters") { name ->
            changed("Collection created") { collection = ClientChestLibrary.create(name) }
        })
    }
    private fun save(stack: ItemStack) {
        if (loadedRevision != ClientChestLibrary.revision()) reload()
        require(!stack.isEmpty) { "Choose a non-empty item" }
        val copy = stack.copy()
        val target = collections.firstOrNull { it.first == (collection ?: saveCollection) } ?: collections.firstOrNull()
        val destination = target?.second ?: "Saved items"
        changed("Saved ${copy.hoverName.string} to $destination; real item unchanged") {
            saveCollection = if (target == null) ClientChestLibrary.create(destination, copy)
                else target.first.also { ClientChestLibrary.save(it, copy) }
        }
    }
    private inner class SaveInventoryScreen : StorageScreen(this@ClientChestScreen, "Save from inventory") {
        override fun build() {
            val target = collections.firstOrNull { it.first == (collection ?: saveCollection) } ?: collections.firstOrNull()
            text("Click to save into ${target?.second ?: "Saved items"}. Real items unchanged.")
            val inventory = requireNotNull(minecraft!!.player) { "Join a world first" }.inventory
            val top = cursorY
            text("Inventory")

            cursorY = top + 100
            text("Armor / Offhand")
            for (slot in 0 until inventory.containerSize) {
                val stack = inventory.getItem(slot).copy()
                val (x, y) = inventoryCopyPosition(slot)
                addRenderableWidget(CopySlot(left + x, top + y, stack,
                    "Save slot $slot", !stack.isEmpty, size = 18) {
                    attempt {
                        this@ClientChestScreen.save(stack)
                        minecraft!!.setScreen(this@ClientChestScreen)
                    }
                })
            }
            cursorY = top + 140
            row("Back") { onClose() }
        }
    }
    private fun libraryMenu() {
        val selected = collections.firstOrNull { it.first == collection }
        val page = selected?.first
        val name = selected?.second.orEmpty()
        menu(listOf(
            PaletteMenuAction("New collection…", group = "Library") { newCollection() },
            PaletteMenuAction("Import collection…", group = "Library") {
                minecraft!!.setScreen(PromptScreen(this, "Import collection", "collection.nbt", "Local exports folder · creates a new collection") { filename ->
                    changed("Collection imported; existing collections unchanged") { collection = ClientChestLibrary.importCollection(filename) }
                })
            },
            PaletteMenuAction("Recover legacy cursor / inventory", ClientChestLibrary.hasLegacy(), group = "Library") {
                attempt { changed("Legacy copies recovered; original metadata preserved") { ClientChestLibrary.recoverLegacy() } }
            },
            PaletteMenuAction("Revision history…", group = "Library") { minecraft!!.setScreen(RevisionScreen(this)) },
            PaletteMenuAction("Rename $name…", page != null, group = "Selected collection") {
                minecraft!!.setScreen(PromptScreen(this, "Rename collection", name, "1–128 characters") { value ->
                    changed("Collection renamed") { ClientChestLibrary.rename(requireNotNull(page), value) }
                })
            },
            PaletteMenuAction("Export $name…", page != null, group = "Selected collection") {
                minecraft!!.setScreen(PromptScreen(this, "Export collection", "collection-$page.nbt", "Local exports folder · never overwrites") { filename ->
                    changed("Collection exported") { ClientChestLibrary.export(requireNotNull(page), filename) }
                })
            },
            PaletteMenuAction("Delete empty collection…", page != null && templates.none { it.saved.page == page }, group = "Selected collection") {
                minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Delete $name?", "Only an empty collection can be deleted. Recovery backups are protected.") {
                    attempt { changed("Collection deleted") { ClientChestLibrary.removeCollection(requireNotNull(page)) } }
                })
            },
            PaletteMenuAction("Back", group = "Library") { },
        ), "Library")
    }
    private fun actions(template: Template) {
        val saved = template.saved
        menu(listOf(
            PaletteMenuAction("Inspect ${template.name}", group = saved.collection) {
                inspect(template)
            },

            PaletteMenuAction("Copy item ID", group = "Template") { attempt { SpotlightClipboard.copy(template.id) } },
            PaletteMenuAction("Copy item data", group = "Template") { attempt { SpotlightClipboard.copy(saved.raw.toString()) } },
            PaletteMenuAction("Move to collection…", group = "Template") { attempt { transfer(saved, true) } },
            PaletteMenuAction("Duplicate to collection…", group = "Template") { attempt { transfer(saved, false) } },
            PaletteMenuAction("Remove template…", group = "Template") { confirmRemoval(template) },
        ), template.name)
    }
    private fun confirmRemoval(template: Template) {
        minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Remove ${template.name}?", "Removes this saved template only. Real items stay unchanged; revision history retains prior copies.") {
            attempt { changed("Template removed") { ClientChestLibrary.remove(template.saved) } }
        })
    }
    private fun inspect(template: Template) { minecraft!!.setScreen(TemplateDetailsScreen(template)) }
    private inner class TemplateDetailsScreen(private val template: Template) : Screen(catalogText(if (template.stack.isEmpty) Component.literal(template.name) else template.stack.styledHoverName)) {
        private var quantity = template.stack.count.coerceAtLeast(1).toString()
        private var status = ""
        override fun isPauseScreen() = false
        override fun onClose() { minecraft!!.setScreen(this@ClientChestScreen) }
        override fun init() {
            val panelWidth = minOf(560, (width - 16).coerceAtLeast(1))
            val left = (width - panelWidth) / 2
            val detail = "Saved in ${template.saved.collection}\n${template.error.orEmpty()}"
            val text = paletteDetailsText(template.searchEntry, template.stack, detail,
                minecraft!!.player?.inventory, minecraft!!.connection?.registryAccess())
            addRenderableWidget(catalogDetails(left, 28, panelWidth, (height - 116).coerceAtLeast(1), catalogText(text), font))
            val count = addRenderableWidget(SpotlightEditBox(font, left, height - 80, minOf(76, panelWidth), 20, catalogText("Quantity")))
            count.setMaxLength(3)
            count.value = quantity
            count.setResponder { quantity = it }
            count.setTooltip(Tooltip.create(catalogText("Quantity: 1–${template.stack.maxStackSize}")))
            val quarter = panelWidth / 4
            val obtain = addRenderableWidget(catalogButton("Obtain", left, height - 28, (quarter - 2).coerceAtLeast(1)) {
                try {
                    val number = quantity.trim().toIntOrNull() ?: throw IllegalArgumentException("Enter a whole number")
                    ClientChestLibrary.obtain(template.saved, number)
                    status = "Requested $number × ${template.name}; template unchanged"
                    notifySpotlight(status)
                } catch (failure: Exception) {
                    status = failure.message ?: failure.javaClass.simpleName
                    notifySpotlight("Could not obtain item: $status")
                    triggerImmediateNarration(true)
                }
            })
            obtain.active = !template.stack.isEmpty && minecraft!!.gameMode?.playerMode == GameType.CREATIVE && minecraft!!.player?.abilities?.instabuild == true
            obtain.setTooltip(Tooltip.create(catalogText("Creative only · adds a copy to real inventory · server may reject")))
            addRenderableWidget(catalogButton("Copy ID", left + quarter, height - 28, (quarter - 2).coerceAtLeast(1)) {
                SpotlightClipboard.copy(template.id)
                status = "Item ID copied"
            })
            addRenderableWidget(catalogButton("More…", left + quarter * 2, height - 28, (quarter - 2).coerceAtLeast(1)) {
                this@ClientChestScreen.attempt { actions(template) }
            })
            addRenderableWidget(catalogButton("Back", left + quarter * 3, height - 28, (panelWidth - quarter * 3).coerceAtLeast(1)) { onClose() })
        }
        override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            g.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
            menuBegin(g)
            super.render(g, mouseX, mouseY, delta)
            val panelWidth = minOf(560, (width - 16).coerceAtLeast(1))
            val left = (width - panelWidth) / 2
            val inset = if (template.stack.isEmpty) 0 else 24
            if (!template.stack.isEmpty) {
                g.renderItem(template.stack, left, 4)
                g.renderItemDecorations(font, template.stack, left, 4)
                if (mouseX in left until left + 20 && mouseY in 2..22)
                    g.setTooltipForNextFrame(font, template.stack, mouseX, mouseY)
            }
            g.themeText(font, catalogClip(font, title, (panelWidth - inset).coerceAtLeast(0)), left + inset, 10, SpotlightTheme.color(0xFFF2F5FC))
            g.themeText(font, catalogClip(font, "Quantity · Creative only", (panelWidth - 84).coerceAtLeast(0)), left + 84, height - 74, SpotlightTheme.color(0xFF9DADC3))
            g.themeText(font, catalogClip(font, status, panelWidth), left, height - 48, SpotlightTheme.color(0xFF9DADC3))
            menuEnd(g)
        }
    }
    private fun transfer(saved: ChestTemplate, move: Boolean) {
        val destinations = collections.filter { !move || it.first != saved.page }
        require(destinations.isNotEmpty()) { "Create another collection first" }
        menu(destinations.map { (page, name) -> PaletteMenuAction("${if (move) "Move" else "Duplicate"} to $name") {
            attempt { changed(if (move) "Template moved" else "Template duplicated") {
                if (move) ClientChestLibrary.move(saved, page) else ClientChestLibrary.duplicate(saved, page)
            } }
        } }, if (move) "Move template" else "Duplicate template")
    }
    override fun tick() {
        super.tick()
        saveHeldButton.active = minecraft!!.player?.mainHandItem?.isEmpty == false
        if (!error || ++ticks % 20 == 0) attempt { if (loadedRevision != ClientChestLibrary.revision()) reload() }
    }
    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        val selected = grid.selected?.template
        val shortcut = chestShortcut(event.key(), primaryModifier(event), event.hasShiftDown(), event.hasAltDown(),
            focused is net.minecraft.client.gui.components.EditBox, selected != null)
        if (shortcut != null) {
            attempt {
                when (shortcut) {
                    ChestShortcut.SEARCH -> setFocused(search)
                    ChestShortcut.SAVE_HELD -> if (saveHeldButton.active) save(requireNotNull(minecraft!!.player).mainHandItem)
                    ChestShortcut.INVENTORY -> minecraft!!.setScreen(SaveInventoryScreen())
                    ChestShortcut.NEW_COLLECTION -> newCollection()
                    ChestShortcut.MORE -> actions(requireNotNull(selected))
                    ChestShortcut.REMOVE -> confirmRemoval(requireNotNull(selected))
                }
            }
            return true
        }
        if ((search.isFocused || focused === grid) && !primaryModifier(event) && !event.hasAltDown()) {
            val delta = when {
                event.isUp -> -grid.columns
                event.isDown -> grid.columns
                focused === grid && event.key() == InputConstants.KEY_LEFT -> -1
                focused === grid && event.key() == InputConstants.KEY_RIGHT -> 1
                event.key() == InputConstants.KEY_PAGEUP -> -grid.columns * (grid.height / 66).coerceAtLeast(1)
                event.key() == InputConstants.KEY_PAGEDOWN -> grid.columns * (grid.height / 66).coerceAtLeast(1)
                else -> 0
            }
            if (delta != 0) {
                val navigating = focused === grid
                setFocused(grid)
                if (navigating) grid.move(delta) else grid.selected?.let { grid.setFocused(it) }
                return true
            }
            if (event.isConfirmation && (focused === grid || event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER)) {
                grid.selected?.let { inspect(it.template) }
                return true
            }
        }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }
    override fun getNarrationMessage(): Component = catalogText("Client chest item library. ${matches.size} templates. $notice")
    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        g.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(g)
        super.render(g, mouseX, mouseY, delta)
        fun line(text: String, y: Int, color: Long = 0xFF9DADC3, tooltip: String = text) {
            g.themeText(font, catalogClip(font, text, panelWidth), left, y, SpotlightTheme.color(color))
            if (mouseX in left until left + panelWidth && mouseY in y until y + font.lineHeight)
                g.setTooltipForNextFrame(catalogText(tooltip), mouseX, mouseY)
        }
        line("Client chest · Item library", 8, 0xFFF2F5FC)
        line("${collections.firstOrNull { it.first == collection }?.second ?: "All collections"} · ${matches.size} templates · copies, not storage", 22)
        if (matches.isEmpty()) {
            g.enableScissor(left, grid.y, left + panelWidth, grid.bottom)
            line(if (templates.isEmpty()) "Save a held or inventory item to start your library." else "No matching templates. Try another collection or search.", grid.y + 12)
            g.disableScissor()
        }
        line(notice, height - 30, if (error) 0xFFFFB4A9 else 0xFF9DADC3)
        val hints = "Click / Enter Details · Right-click / $primaryModifierLabel+K More · Delete Remove (confirmation; outside text fields) · Arrows Navigate · $primaryModifierLabel+F Search · $primaryModifierLabel+S Save held · $primaryModifierLabel+I Inventory · $primaryModifierLabel+N New collection · Esc Back"
        val footer = listOf(
            "Enter Details · $primaryModifierLabel+K More · Del Remove… · $primaryModifierLabel+F Search · Hover for all shortcuts",
            "$primaryModifierLabel+F Search · $primaryModifierLabel+K More · Hover for shortcuts",
            "Hover for shortcuts",
        ).firstOrNull { font.width(it) <= panelWidth } ?: "Shortcuts"
        line(footer, height - 16, tooltip = hints)
        menuEnd(g)
        grid.showTooltip(g, mouseX, mouseY)
    }

    private inner class TemplateGrid(height: Int, top: Int) : AbstractContainerWidget(
        left, top, panelWidth, height, catalogText("Templates; arrows navigate, Enter opens details")) {
        private val cards = mutableListOf<Card>()
        private val layout get() = TemplateGridLayout(width)
        val columns get() = layout.columns
        var selected: Card? = null
            private set
        override fun children(): List<AbstractWidget> = cards
        override fun contentHeight() = layout.contentHeight(cards.size)
        override fun scrollRate() = layout.step.toDouble()
        fun show(entries: List<Template>) {
            val key = selected?.template?.saved?.key ?: selectedKey
            val scroll = scrollAmount()
            val hadFocus = focused != null
            super.setFocused(null as GuiEventListener?)
            cards.clear()
            cards += entries.map { Card(it) }
            val surviving = cards.firstOrNull { it.template.saved.key == key }
            selected = surviving ?: cards.firstOrNull()
            selectedKey = selected?.template?.saved?.key
            setScrollAmount(if (surviving == null) 0.0 else scroll)
            if (hadFocus && selected != null) setFocused(selected)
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
            else if (top + layout.cardHeight > scrollAmount() + height) setScrollAmount((top + layout.cardHeight - height).toDouble())
        }
        fun move(delta: Int) {
            if (cards.isEmpty()) return
            val index = cards.indexOf(selected)
            setFocused(cards[if (index < 0) 0 else (index + delta).coerceIn(0, cards.lastIndex)])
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
            cards.filter { it.bottom > y && it.y < bottom }.forEach { card ->
                card.render(g, if (inside) mouseX else -1, if (inside) mouseY else -1, delta)
            }
            g.disableScissor()
            renderScrollbar(g)
        }
        // Submit at screen level, after all grid/card scissors have been restored.
        fun showTooltip(g: GuiGraphics, mouseX: Int, mouseY: Int) {
            val card = if (isMouseOver(mouseX.toDouble(), mouseY.toDouble()))
                cards.firstOrNull { it.isMouseOver(mouseX.toDouble(), mouseY.toDouble()) }
            else selected?.takeIf { it.isFocused && it.bottom > y && it.y < bottom }
            if (card == null) return
            val hovered = card.isMouseOver(mouseX.toDouble(), mouseY.toDouble())
            val tooltipX = if (hovered) mouseX else card.right
            val tooltipY = if (hovered) mouseY else maxOf(y, card.y)
            if (card.template.stack.isEmpty) g.setTooltipForNextFrame(card.message, tooltipX, tooltipY)
            else g.setTooltipForNextFrame(font, card.template.stack, tooltipX, tooltipY)
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) { selected?.updateNarration(output) }
        inner class Card(val template: Template) : AbstractWidget(0, 0, 1, 60, catalogText(template.name)) {
            init {
                message = catalogText("${template.name} ×${template.saved.raw.getInt("count")} · ${template.id} · ${template.saved.collection}. ${template.error.orEmpty()}. Enter opens details; right-click / $primaryModifierLabel+K more options; Delete asks to remove outside text fields")
            }
            override fun isValidClickButton(button: Int): Boolean =
                button == InputConstants.MOUSE_BUTTON_LEFT || button == InputConstants.MOUSE_BUTTON_RIGHT
            override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
                if (!active || !visible || !isValidClickButton(button) || !isMouseOver(mouseX, mouseY)) return false
                selected = this
                if (button == InputConstants.MOUSE_BUTTON_RIGHT) attempt { actions(template) } else inspect(template)
                return true
            }
            override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
                if (!KeyEvent(keyCode, scanCode, modifiers).isConfirmation) return false
                selected = this
                inspect(template)
                return true
            }
            override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                g.fill(x, y, right, bottom, SpotlightTheme.color(if ((isHovered || isFocused)) 0xFF293F5B else 0xFF161D29))
                g.renderOutline(x, y, width, height, SpotlightTheme.color(if (selected === this || isFocused) 0xFF81B8FF else 0xFF415877))
                g.enableScissor(x + 3, y + 2, right - 3, bottom - 2)
                if (template.stack.isEmpty) g.themeText(font, "?", x + 10, y + 10, SpotlightTheme.color(0xFFFFB4A9))
                else { g.renderItem(template.stack, x + 6, y + 8); g.renderItemDecorations(font, template.stack, x + 6, y + 8) }
                fun line(text: String, dx: Int, dy: Int, color: Long = 0xFF9DADC3) {
                    g.themeText(font, catalogClip(font, text, (width - dx - 6).coerceAtLeast(0)), x + dx, y + dy, SpotlightTheme.color(color))
                }
                val name = if (template.stack.isEmpty) Component.literal(template.name) else template.stack.styledHoverName
                g.themeText(font, catalogClip(font, name, (width - 34).coerceAtLeast(0)), x + 28, y + 8, SpotlightTheme.color(0xFFF2F5FC))
                line(template.id, 28, 20)
                line(template.saved.collection, 6, 36)
                if (template.error != null) line("Unavailable · original data preserved", 6, 48, 0xFFFFB4A9)
                g.disableScissor()

            }
            override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
        }
    }
}
