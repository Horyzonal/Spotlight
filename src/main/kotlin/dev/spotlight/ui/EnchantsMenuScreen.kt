package dev.spotlight.ui

import dev.spotlight.core.ThemeColor
import dev.spotlight.platform.CustomEnchantments
import dev.spotlight.platform.notifySpotlight
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.FittingMultiLineTextWidget
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.components.events.GuiEventListener
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.gui.screens.Screen
import net.minecraft.core.Holder
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.Enchantment

internal data class EnchantmentActionRect(val x: Int, val y: Int, val width: Int)

internal class EnchantsMenuLayout(width: Int, height: Int) {
    val panelWidth = minOf(760, (width - 24).coerceAtLeast(1))
    val left = (width - panelWidth) / 2
    val actions: List<EnchantmentActionRect>
    val listHeight: Int

    init {
        var x = 0
        var row = 0
        val positions = listOf(70, 70, 110, 110, 160).map { preferredWidth ->
            val actionWidth = minOf(preferredWidth, panelWidth)
            if (x > 0 && x + actionWidth > panelWidth) { x = 0; row++ }
            EnchantmentActionRect(left + x, row * 24, actionWidth).also { x += actionWidth + 4 }
        }
        val actionTop = height - 58 - row * 24
        actions = positions.map { it.copy(y = it.y + actionTop) }
        listHeight = (actionTop - 6 - 112).coerceAtLeast(1)
    }
}

internal fun enchantmentScrollAmount(amount: Double, rowCount: Int, viewportHeight: Int, reset: Boolean = false): Double =
    if (reset) 0.0 else amount.coerceIn(0.0, (rowCount * 22 - viewportHeight).coerceAtLeast(0).toDouble())

internal fun shouldFocusEnchantmentLevel(pending: Boolean, catalogOpen: Boolean, validSelection: Boolean) =
    pending && catalogOpen && validSelection

class EnchantsMenuScreen(private val parent: Screen?) : Screen(catalogText("Enchantments")) {
    private var catalogOpen = false
        set(value) {
            field = value
            if (!value) focusLevelPending = false
        }
    private var heldSelection: CustomEnchantments.HeldSelection? = null
    private var query = ""
    private val searchResponder = java.util.function.Consumer<String> { val changed = query != it; query = it; refresh(resetScroll = changed) }
    private var levelText = "1"
    private var selected: Holder.Reference<Enchantment>? = null
    private var focusLevelPending = false
    private var catalog = emptyList<Holder.Reference<Enchantment>>()
    private val rows = mutableListOf<Button>()
    private lateinit var search: SpotlightEditBox
    private lateinit var level: SpotlightEditBox
    private lateinit var maxLevel: Button
    private lateinit var add: Button
    private lateinit var remove: Button
    private lateinit var duplicate: Button
    private lateinit var backToSlots: Button
    private lateinit var close: Button
    private lateinit var heldInfo: FittingMultiLineTextWidget
    private lateinit var selectionInfo: FittingMultiLineTextWidget
    private lateinit var list: SlotList

    override fun isPauseScreen() = false
    override fun onClose() { catalogOpen = false; minecraft!!.setScreen(parent) }

    override fun tick() {
        val focus = shouldFocusEnchantmentLevel(focusLevelPending, catalogOpen, selected != null && selected in catalog)
        focusLevelPending = false
        if (focus) focusLevel()
    }

    override fun init() {
        heldInfo = addRenderableWidget(catalogDetails(0, 0, 100, 30, catalogText("Held item"), font))
        search = addRenderableWidget(SpotlightEditBox(font, 0, 0, 100, 20, catalogText("Search enchantments")))
        search.setMaxLength(256)
        search.value = query
        search.setHint(catalogText("Search enchantments"))
        search.setResponder(searchResponder)
        selectionInfo = addRenderableWidget(catalogDetails(0, 0, 100, 18, catalogText(""), font))
        list = addRenderableWidget(SlotList(0, 0, 100, 100))
        level = addRenderableWidget(SpotlightEditBox(font, 0, 0, 70, 20, catalogText("Level 1..255")))
        level.setMaxLength(32)
        level.value = levelText
        level.setResponder { levelText = it; refresh() }
        maxLevel = addRenderableWidget(catalogButton("Max", 0, 0, 70) { levelText = "255"; level.value = "255"; refresh() })
        add = addRenderableWidget(catalogButton("Add", 0, 0, 110) { applyAndReturn() })
        remove = addRenderableWidget(catalogButton("Remove", 0, 0, 110) { if (removeFromHeldItem()) returnToItemList() })
        duplicate = addRenderableWidget(catalogButton("Duplicate to book", 0, 0, 160) { duplicateToBook() })
        backToSlots = addRenderableWidget(catalogButton("Back to item", 0, 0, 110) { returnToItemList() })
        close = addRenderableWidget(catalogButton("Close", 0, 0, 80) { onClose() })
        repositionElements()
        refresh()
        setInitialFocus(list)
    }

    private fun enchantName(holder: Holder<Enchantment>): String =
        Component.translatable(holder.value().getDescriptionId()).string

    private fun supportOrdinal(holder: Holder.Reference<Enchantment>, held: ItemStack): Int = when {
        held.isEmpty -> 3
        !holder.value().canEnchant(held) -> 2
        holder.value().category.canEnchant(held.item) -> 0
        else -> 1
    }

    private fun supportLabel(ordinal: Int): String = when (ordinal) {
        0 -> "Primary"; 1 -> "Secondary"; 2 -> "Not supported"; else -> "Hold an item"
    }

    private fun supportColor(ordinal: Int): ThemeColor = when (ordinal) {
        0 -> ThemeColor.FAVORITE; 1 -> ThemeColor.ACCENT; 2 -> ThemeColor.ERROR; else -> ThemeColor.TEXT_MUTED
    }

    private fun captureHeldSelection() {
        val player = minecraft!!.player
        heldSelection = player?.let { CustomEnchantments.HeldSelection(it.inventory.selected, it.mainHandItem) }
    }

    private fun confirmedHeldSelection(): CustomEnchantments.HeldSelection? {
        val player = minecraft!!.player
        val selection = heldSelection
        if (player != null && selection != null && selection.matches(player.inventory.selected, player.mainHandItem)) return selection
        captureHeldSelection()
        focusLevelPending = false
        refresh()
        if (catalogOpen && selected != null && selected in catalog) focusLevel()
        notifySpotlight("Held item changed; review refreshed editor and confirm again")
        return null
    }

    private fun addToHeldItem(): Boolean {
        val holder = selected ?: return false
        val value = CustomEnchantments.parseLevel(levelText) ?: return false
        val selection = confirmedHeldSelection() ?: return false
        val ok = try {
            val item = CustomEnchantments.apply(holder, value, selection)
            notifySpotlight("Added ${enchantName(holder)} $value to $item (requested; server may reject)")
            true
        } catch (error: Exception) {
            notifySpotlight(error.message ?: error.javaClass.simpleName); false
        }
        refresh()
        return ok
    }

    private fun focusLevel() {
        val held = minecraft!!.player?.mainHandItem ?: ItemStack.EMPTY
        val current = selected?.let { CustomEnchantments.enchantments(held)[it.value()] ?: 0 } ?: 0
        levelText = if (current > 0) current.toString() else "1"
        level.value = levelText
        setFocused(level)
        level.setHighlightPos(0)
        level.setCursorPosition(level.value.length)
    }

    private fun returnToItemList() {
        catalogOpen = false
        selected = null
        refresh()
        list.setFocused(null)
        setFocused(list)
    }

    private fun applyAndReturn() {
        if (addToHeldItem()) returnToItemList()
    }

    private fun removeFromHeldItem(): Boolean {
        val holder = selected ?: return false
        val selection = confirmedHeldSelection() ?: return false
        val ok = try {
            val item = CustomEnchantments.remove(holder, selection)
            notifySpotlight("Removed ${enchantName(holder)} from $item")
            true
        } catch (error: Exception) {
            notifySpotlight(error.message ?: error.javaClass.simpleName); false
        }
        refresh()
        return ok
    }

    private fun duplicateToBook() {
        val selection = confirmedHeldSelection() ?: return
        try {
            val book = CustomEnchantments.duplicateToBook(selection)
            notifySpotlight("Duplicated enchantments to $book")
        } catch (error: Exception) {
            notifySpotlight(error.message ?: error.javaClass.simpleName)
        }
        refresh()
    }

    private fun row(label: String, badgeOrdinal: Int?, tooltip: String?, onClick: () -> Unit): Button {
        val button = catalogButton("", 0, 0, 100) { onClick() }
        var message = catalogText(label)
        if (badgeOrdinal != null) {
            message = message.append(catalogText(Component.literal(" [${supportLabel(badgeOrdinal)}]")
                .withStyle { it.withColor(SpotlightTheme.color(supportColor(badgeOrdinal).defaultArgb)) }))
        }
        button.message = message
        button.setTooltip(tooltip?.let { Tooltip.create(catalogText(it)) })
        return button
    }

    private fun refresh(resetScroll: Boolean = false) {
        if (!::list.isInitialized) return
        val held = minecraft!!.player?.mainHandItem ?: ItemStack.EMPTY
        val holders = minecraft!!.connection?.let { CustomEnchantments.registered(it.registryAccess()) }.orEmpty()
        val enchantments = CustomEnchantments.enchantments(held)
        val focusedRow = rows.indexOf(list.focused)
        list.setFocused(null)
        rows.clear()
        if (!catalogOpen) {
            holders.filter { enchantments.containsKey(it.value()) }.sortedBy { enchantName(it).lowercase() }.forEach { holder ->
                val reference = holders.firstOrNull { it == holder } ?: return@forEach
                val ordinal = supportOrdinal(reference, held)
                val current = (enchantments[holder.value()] ?: 0)
                rows += row("${enchantName(reference)}  (Lv $current)", ordinal,
                    "Select to edit / add / remove / duplicate") {
                    search.setResponder { }
                    query = ""
                    search.value = query
                    search.setResponder(searchResponder)
                    selected = reference
                    captureHeldSelection()
                    catalogOpen = true
                    refresh(resetScroll = true)
                    focusLevelPending = true
                }
            }
            rows += row("+ Add enchantment", null, "Open the enchantment list") { captureHeldSelection(); catalogOpen = true; selected = null; refresh() }
        } else {
            val q = query.trim().lowercase()
            catalog = holders.filter { q.isEmpty() || enchantName(it).lowercase().contains(q) || it.key().location().toString().contains(q) }
                .sortedWith(compareBy({ supportOrdinal(it, held) }, { enchantName(it).lowercase() }))
            if (selected != null && catalog.none { it == selected }) selected = null
            catalog.forEach { holder ->
                val ordinal = supportOrdinal(holder, held)
                val current = (enchantments[holder.value()] ?: 0)
                val label = (if (holder == selected) "> " else "") + enchantName(holder) + (if (current > 0) " (Lv $current)" else "")
                rows += row(label, ordinal, "${holder.key().location()} · native max ${holder.value().maxLevel} · up to 255" +
                    (if (current > 0) "\nOn item: $current" else "")) { selected = holder; captureHeldSelection(); refresh(); focusLevelPending = true }
            }
        }
        list.setScrollAmount(enchantmentScrollAmount(list.scrollAmount(), rows.size, list.height, resetScroll))
        if (focusedRow >= 0 && rows.isNotEmpty()) list.setFocused(rows[focusedRow.coerceAtMost(rows.lastIndex)])
        val catalogVisible = catalogOpen
        search.visible = catalogVisible
        level.visible = catalogVisible
        maxLevel.visible = catalogVisible
        add.visible = catalogVisible
        remove.visible = catalogVisible
        duplicate.visible = catalogVisible
        backToSlots.visible = catalogVisible
        selectionInfo.visible = catalogVisible
        heldInfo.message = catalogText(
            (if (held.isEmpty) "Hold an item to enchant" else held.hoverName.string) + " · " +
                (if (enchantments.isEmpty()) "no enchantments" else "${enchantments.size} enchantment(s)"))
        selectionInfo.message = catalogText(selected?.let { holder ->
            val ordinal = supportOrdinal(holder, held)
            val current = enchantments[holder.value()] ?: 0
            "${enchantName(holder)} · ${supportLabel(ordinal)} · native max ${holder.value().maxLevel}" +
                (if (current > 0) " · on item $current" else "")
        } ?: "Select an enchantment")
        val validLevel = CustomEnchantments.parseLevel(levelText) != null
        add.active = selected != null && validLevel
        remove.active = selected != null && (enchantments[selected!!.value()] ?: 0) > 0
        duplicate.active = enchantments.isNotEmpty()
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) {
            if (catalogOpen) returnToItemList() else onClose()
            return true
        }
        if (catalogOpen && event.isConfirmation && level.isFocused) { applyAndReturn(); return true }
        if (!event.hasAltDown() && (event.isDown || event.isUp) && (focused === list || rows.any { it.isFocused })) {
            if (rows.isNotEmpty()) {
                val current = rows.indexOfFirst { it.isFocused }
                val target = (if (current < 0) 0 else current + if (event.isDown) 1 else -1).coerceIn(0, rows.lastIndex)
                list.setFocused(rows[target])
            }
            return true
        }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }

    override fun repositionElements() {
        if (!::list.isInitialized) return
        val layout = EnchantsMenuLayout(width, height)
        val left = layout.left
        val panelWidth = layout.panelWidth
        heldInfo.setRectangle((panelWidth - 26).coerceAtLeast(1), 30, left + 26, 30)
        search.setRectangle(panelWidth, 20, left, 64)
        selectionInfo.setRectangle(panelWidth, 18, left, 88)
        list.setRectangle(panelWidth, layout.listHeight, left, 112)
        listOf(level, maxLevel, add, remove, duplicate).zip(layout.actions).forEach { (widget, rect) ->
            widget.setRectangle(rect.width, 20, rect.x, rect.y)
        }
        val backWidth = minOf(110, (panelWidth - 4) / 2).coerceAtLeast(1)
        val closeWidth = minOf(80, (panelWidth - 4) / 2).coerceAtLeast(1)
        backToSlots.setRectangle(backWidth, 20, left, height - 32)
        close.setRectangle(closeWidth, 20, left + panelWidth - closeWidth, height - 32)
        list.setScrollAmount(list.scrollAmount())
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        menuBegin(graphics)
        super.render(graphics, mouseX, mouseY, delta)
        graphics.themeText(font, title.string, 12, 12, SpotlightTheme.color(0xFFF2F5FC))
        val held = minecraft!!.player?.mainHandItem ?: ItemStack.EMPTY
        val left = EnchantsMenuLayout(width, height).left
        if (!held.isEmpty) {
            graphics.renderItem(held, left + 4, 32)
            graphics.renderItemDecorations(font, held, left + 4, 32)
        }
        menuEnd(graphics)
    }

    private inner class SlotList(x: Int, y: Int, width: Int, height: Int) : UiScrollContainer(
        x, y, width, height, catalogText("Enchantment slots")) {
        override fun children(): List<AbstractWidget> = rows
        override fun contentHeight() = rows.size * 22
        override fun scrollRate() = 22.0
        fun layout() {
            rows.forEachIndexed { index, button ->
                button.setRectangle((width - 12).coerceAtLeast(1), 20, x, y + index * 22 - scrollAmount().toInt())
            }
        }
        override fun setScrollAmount(amount: Double) {
            super.setScrollAmount(enchantmentScrollAmount(amount, rows.size, height))
            layout()
        }
        override fun setFocused(listener: GuiEventListener?) {
            super.setFocused(listener)
            val index = rows.indexOf(listener)
            if (index < 0) return
            val top = index * 22
            if (top < scrollAmount()) setScrollAmount(top.toDouble())
            else if (top + 20 > scrollAmount() + height) setScrollAmount((top + 20 - height).toDouble())
        }
        override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean =
            isMouseOver(mouseX, mouseY) && super.mouseClicked(mouseX, mouseY, button)
        override fun mouseScrolled(mouseX: Double, mouseY: Double, vertical: Double): Boolean =
            isMouseOver(mouseX, mouseY) && super.mouseScrolled(mouseX, mouseY, vertical)
        override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            layout()
            graphics.enableScissor(x, y, right, bottom)
            val inside = isMouseOver(mouseX.toDouble(), mouseY.toDouble())
            rows.filter { it.bottom > y && it.y < bottom }.forEach {
                it.render(graphics, if (inside) mouseX else -1, if (inside) mouseY else -1, delta)
            }
            graphics.disableScissor()
            renderScrollbar(graphics)
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) {
            (focused as? AbstractWidget)?.updateNarration(output) ?: defaultButtonNarrationText(output)
        }
    }
}
