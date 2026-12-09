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

class EnchantsMenuScreen(private val parent: Screen?) : Screen(catalogText("Enchantments")) {
    private var catalogOpen = false
    private var query = ""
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
    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun tick() {
        if (focusLevelPending) { focusLevelPending = false; focusLevel() }
    }

    override fun init() {
        heldInfo = addRenderableWidget(catalogDetails(0, 0, 100, 30, catalogText("Held item"), font))
        search = addRenderableWidget(SpotlightEditBox(font, 0, 0, 100, 20, catalogText("Search enchantments")))
        search.setMaxLength(256)
        search.value = query
        search.setHint(catalogText("Search enchantments"))
        search.setResponder { query = it; refresh() }
        selectionInfo = addRenderableWidget(catalogDetails(0, 0, 100, 18, catalogText(""), font))
        list = addRenderableWidget(SlotList(0, 0, 100, 100))
        level = addRenderableWidget(SpotlightEditBox(font, 0, 0, 70, 20, catalogText("Level 1..255")))
        level.setMaxLength(32)
        level.value = levelText
        level.setResponder { levelText = it; refresh() }
        maxLevel = addRenderableWidget(catalogButton("Max", 0, 0, 70) { levelText = "255"; level.value = "255"; refresh() })
        add = addRenderableWidget(catalogButton("Add", 0, 0, 110) { applyAndReturn() })
        remove = addRenderableWidget(catalogButton("Remove", 0, 0, 110) { if (removeFromHeldItem()) { catalogOpen = false; selected = null; refresh(); setFocused(list) } })
        duplicate = addRenderableWidget(catalogButton("Duplicate to book", 0, 0, 160) { duplicateToBook() })
        backToSlots = addRenderableWidget(catalogButton("Back to item", 0, 0, 110) { catalogOpen = false; selected = null; refresh() })
        close = addRenderableWidget(catalogButton("Close", 0, 0, 80) { onClose() })
        repositionElements()
        refresh()
        setInitialFocus(list)
    }

    private fun supportOrdinal(holder: Holder.Reference<Enchantment>, held: ItemStack): Int = when {
        held.isEmpty -> 3
        !holder.value().isSupportedItem(held) -> 2
        holder.value().isPrimaryItem(held) -> 0
        else -> 1
    }

    private fun supportLabel(ordinal: Int): String = when (ordinal) {
        0 -> "Primary"; 1 -> "Secondary"; 2 -> "Not supported"; else -> "Hold an item"
    }

    private fun supportColor(ordinal: Int): ThemeColor = when (ordinal) {
        0 -> ThemeColor.FAVORITE; 1 -> ThemeColor.ACCENT; 2 -> ThemeColor.ERROR; else -> ThemeColor.TEXT_MUTED
    }

    private fun addToHeldItem(): Boolean {
        val holder = selected ?: return false
        val value = CustomEnchantments.parseLevel(levelText) ?: return false
        val ok = try {
            val item = CustomEnchantments.apply(holder, value)
            notifySpotlight("Added ${holder.value().description().string} $value to $item (requested; server may reject)")
            true
        } catch (error: Exception) {
            notifySpotlight(error.message ?: error.javaClass.simpleName); false
        }
        refresh()
        return ok
    }

    private fun focusLevel() {
        val held = minecraft!!.player?.mainHandItem ?: ItemStack.EMPTY
        val current = selected?.let { CustomEnchantments.enchantments(held).getLevel(it) } ?: 0
        levelText = if (current > 0) current.toString() else "1"
        level.value = levelText
        setFocused(level)
        level.setHighlightPos(0)
        level.moveCursorToEnd(true)
    }

    private fun applyAndReturn() {
        if (addToHeldItem()) { catalogOpen = false; selected = null; refresh(); setFocused(list) }
    }

    private fun removeFromHeldItem(): Boolean {
        val holder = selected ?: return false
        val ok = try {
            val item = CustomEnchantments.remove(holder)
            notifySpotlight("Removed ${holder.value().description().string} from $item")
            true
        } catch (error: Exception) {
            notifySpotlight(error.message ?: error.javaClass.simpleName); false
        }
        refresh()
        return ok
    }

    private fun duplicateToBook() {
        try {
            val book = CustomEnchantments.duplicateToBook()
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

    private fun refresh() {
        if (!::list.isInitialized) return
        val held = minecraft!!.player?.mainHandItem ?: ItemStack.EMPTY
        val holders = minecraft!!.connection?.let { CustomEnchantments.registered(it.registryAccess()) }.orEmpty()
        val enchantments = CustomEnchantments.enchantments(held)
        rows.clear()
        if (!catalogOpen) {
            enchantments.keySet().sortedBy { it.value().description().string.lowercase() }.forEach { holder ->
                val reference = holders.firstOrNull { it == holder } ?: return@forEach
                val ordinal = supportOrdinal(reference, held)
                val current = enchantments.getLevel(holder)
                rows += row("${reference.value().description().string}  (Lv $current)", ordinal,
                    "Select to edit / add / remove / duplicate") { selected = reference; catalogOpen = true; refresh(); focusLevelPending = true }
            }
            rows += row("+ Add enchantment", null, "Open the enchantment list") { catalogOpen = true; selected = null; refresh() }
        } else {
            val q = query.trim().lowercase()
            catalog = holders.filter { q.isEmpty() || it.value().description().string.lowercase().contains(q) || it.key().location().toString().contains(q) }
                .sortedWith(compareBy({ supportOrdinal(it, held) }, { it.value().description().string.lowercase() }))
            if (selected != null && catalog.none { it == selected }) selected = null
            catalog.forEach { holder ->
                val ordinal = supportOrdinal(holder, held)
                val current = enchantments.getLevel(holder)
                val label = (if (holder == selected) "> " else "") + holder.value().description().string + (if (current > 0) " (Lv $current)" else "")
                rows += row(label, ordinal, "${holder.key().location()} · native max ${holder.value().maxLevel} · up to 255" +
                    (if (current > 0) "\nOn item: $current" else "")) { selected = holder; refresh(); focusLevelPending = true }
            }
        }
        list.layout()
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
                (if (enchantments.keySet().isEmpty()) "no enchantments" else "${enchantments.keySet().size} enchantment(s)"))
        selectionInfo.message = catalogText(selected?.let { holder ->
            val ordinal = supportOrdinal(holder, held)
            val current = enchantments.getLevel(holder)
            "${holder.value().description().string} · ${supportLabel(ordinal)} · native max ${holder.value().maxLevel}" +
                (if (current > 0) " · on item $current" else "")
        } ?: "Select an enchantment")
        val validLevel = CustomEnchantments.parseLevel(levelText) != null
        add.active = selected != null && validLevel
        remove.active = selected != null && enchantments.getLevel(selected!!) > 0
        duplicate.active = !enchantments.isEmpty
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) {
            if (catalogOpen) { catalogOpen = false; selected = null; refresh() } else onClose()
            return true
        }
        if (catalogOpen && event.isConfirmation && level.isFocused) { applyAndReturn(); return true }
        if (!event.hasAltDown() && (event.isDown || event.isUp) && (list.isFocused || rows.any { it.isFocused })) {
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
        val panelWidth = minOf(760, (width - 24).coerceAtLeast(1)).coerceAtLeast(580)
        val left = (width - panelWidth) / 2
        heldInfo.setRectangle(panelWidth - 26, 30, left + 26, 30)
        search.setRectangle(panelWidth, 20, left, 64)
        selectionInfo.setRectangle(panelWidth, 18, left, 88)
        list.setRectangle(panelWidth, (height - 112 - 64).coerceAtLeast(20), left, 112)
        level.setRectangle(70, 20, left, height - 58)
        maxLevel.setRectangle(70, 20, left + 74, height - 58)
        add.setRectangle(110, 20, left + 148, height - 58)
        remove.setRectangle(110, 20, left + 262, height - 58)
        duplicate.setRectangle(160, 20, left + 376, height - 58)
        backToSlots.setRectangle(110, 20, left, height - 32)
        close.setRectangle(80, 20, left + panelWidth - 80, height - 32)
        list.layout()
    }

    override fun renderBackground(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        super.renderBackground(g, mouseX, mouseY, delta)
        menuBegin(g)
    }

    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        super.render(g, mouseX, mouseY, delta)
        g.themeText(font, title.string, 12, 12, -1)
        val held = minecraft!!.player?.mainHandItem ?: ItemStack.EMPTY
        val panelWidth = minOf(760, (width - 24).coerceAtLeast(1)).coerceAtLeast(580)
        val left = (width - panelWidth) / 2
        if (!held.isEmpty) {
            g.renderItem(held, left + 4, 32)
            g.renderItemDecorations(font, held, left + 4, 32)
        }
        menuEnd(g)
    }

    private inner class SlotList(x: Int, y: Int, width: Int, height: Int) :
        UiScrollContainer(x, y, width, height, catalogText("Enchantment slots")) {
        override fun children(): List<AbstractWidget> = rows
        override fun contentHeight() = rows.size * 22
        override fun scrollRate() = 22.0
        fun layout() {
            rows.forEachIndexed { index, button ->
                button.setRectangle((width - 12).coerceAtLeast(1), 20, x, y + index * 22 - scrollAmount().toInt())
            }
        }
        override fun setScrollAmount(amount: Double) { super.setScrollAmount(amount); layout() }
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
        override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean =
            isMouseOver(mouseX, mouseY) && super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
        override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            layout()
            g.enableScissor(x, y, right, bottom)
            val inside = isMouseOver(mouseX.toDouble(), mouseY.toDouble())
            rows.filter { it.bottom > y && it.y < bottom }.forEach {
                it.render(g, if (inside) mouseX else -1, if (inside) mouseY else -1, delta)
            }
            g.disableScissor()
            renderScrollbar(g)
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) {
            (focused as? AbstractWidget)?.updateNarration(output) ?: defaultButtonNarrationText(output)
        }
    }
}
