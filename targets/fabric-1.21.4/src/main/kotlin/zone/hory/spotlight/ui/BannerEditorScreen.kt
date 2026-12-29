package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.platform.BannerStore
import zone.hory.spotlight.platform.CreativeBanner
import zone.hory.spotlight.platform.formatChatTime
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.AbstractContainerWidget
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.FittingMultiLineTextWidget
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.components.events.GuiEventListener
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.model.geom.ModelLayers
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.core.Holder
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.world.item.DyeColor
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.entity.BannerPattern
import net.minecraft.world.level.block.entity.BannerPatternLayers

class BannerEditorScreen(private val parent: Screen?) : Screen(catalogText("Banner editor")) {
    private var loaded = false
    private var failure: String? = null
    private var patterns = emptyList<Holder.Reference<BannerPattern>>()
    private val layers = mutableListOf<BannerPatternLayers.Layer>()
    private var base = DyeColor.WHITE
    private var dye = DyeColor.WHITE
    private var notice = "Click a pattern to add · first layer bottom, last top."
    private var importOpen = false
    private var historyOpen = false
    private val storeResult by lazy { runCatching { BannerStore(FabricLoader.getInstance().configDir.resolve("spotlight-banners.dat")) } }
    private val store get() = storeResult.getOrThrow()
    private val baseIcons by lazy { DyeColor.entries.associateWith { CreativeBanner.createBanner(it, emptyList()) } }

    private val dyeIcons by lazy {
        DyeColor.entries.associateWith { ItemStack(net.minecraft.world.item.DyeItem.byColor(it)) }
    }
    private val rows = mutableListOf<List<AbstractWidget>>()
    private lateinit var patternGrid: BannerPatternGrid
    private lateinit var layerList: BannerLayersWidget
    private lateinit var status: FittingMultiLineTextWidget
    private lateinit var giveBanner: Button
    private lateinit var giveShield: Button
    private lateinit var form: Form
    private lateinit var dyePicker: ColorPicker
    private var editingLayer = -1
    private var focusDyePending = false
    private var focusLayersPending = false

    override fun isPauseScreen() = false
    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun init() {
        if (!loaded) {
            loaded = true
            try {
                base = store.draft.base
                layers += store.draft.layers
                val registry = minecraft!!.connection?.registryAccess()?.lookup(Registries.BANNER_PATTERN)?.orElse(null)
                    ?: error("Banner pattern registry unavailable; join a world and reopen editor")
                patterns = registry.listElements().toList().sortedBy { it.key().location().toString() }
                check(patterns.isNotEmpty()) { "Banner pattern registry unavailable or empty" }
            } catch (error: Exception) {
                failure = error.message ?: error.javaClass.simpleName
            }
        }
        rows.clear()
        val flag = minecraft!!.entityModels.bakeLayer(ModelLayers.STANDING_BANNER_FLAG).getChild("flag")
        dyePicker = ColorPicker("Layer", dyeIcons, { dye }, { dye = it; refresh() }) { confirmDye(it) }
        rows += listOf(
            ColorPicker("Base", baseIcons, { base }, choose = { base = it; saveDraft(); refresh() }),
            dyePicker,
        )
        rows += listOf(
            catalogButton(if (importOpen) "Hide import" else "Import", 0, 0, 100) {
                importOpen = !importOpen; historyOpen = false; rebuildWidgets()
            },
            catalogButton("Reset", 0, 0, 100) {
                if (layers.isNotEmpty()) {
                    minecraft!!.setScreen(ConfirmSpotlightScreen(this, "Reset banner draft?", "Removes all draft layers and resets colors. This cannot be undone.", "Reset") { resetDraft() })
                } else resetDraft()
            },
            catalogButton(if (historyOpen) "Hide history" else "History", 0, 0, 100) {
                historyOpen = !historyOpen; importOpen = false; rebuildWidgets()
            }.also { it.active = failure == null },
        )
        if (historyOpen && failure == null) {
            val entries = store.history.reversed()
            if (entries.isEmpty()) {
                rows += listOf(catalogDetails(0, 0, 100, 20, catalogText("No saved banners yet"), font))
            } else {
                entries.forEach { entry ->
                    val preview = object : AbstractWidget(0, 0, 28, 36, catalogText("History preview")) {
                        override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                            g.enableScissor(x, y - 6, right, bottom)
                            g.renderBanner(flag, entry.base, BannerPatternLayers(entry.layers), x + 2, y + 6, x + 26, y + 34)
                            g.disableScissor()
                        }
                        override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
                    }
                    rows += listOf(preview, catalogButton("${if (entry.shield) "Shield" else "Banner"} · ${entry.layers.size}L · ${formatChatTime(entry.timestamp)}", 0, 0, 100) {
                        base = entry.base; layers.clear(); layers += entry.layers; editingLayer = -1
                        notice = "Loaded from history"; saveDraft(); refresh()
                    })
                }
                rows += listOf(catalogButton("Clear history", 0, 0, 100) {
                    try { store.clearHistory(); notice = "History cleared" } catch (error: Exception) { notice = "Cannot clear history: ${error.message}" }
                    rebuildWidgets()
                })
            }
        }
        if (importOpen) {
            val items = CreativeBanner.inventoryBanners()
            if (items.isEmpty()) {
                rows += listOf(catalogDetails(0, 0, 100, 20, catalogText("No banners or shields in inventory"), font))
            } else {
                val icons = items.map { stack ->
                    object : AbstractWidget(0, 0, 20, 20, stack.hoverName) {
                        init { setTooltip(Tooltip.create(stack.hoverName)) }
                        override fun onClick(mouseX: Double, mouseY: Double) { import(stack) }
                        override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                            g.renderItem(stack, x + 2, y + 2)
                            if (isHoveredOrFocused) g.renderOutline(x, y, width, height, SpotlightTheme.color(0xFFF2F5FC))
                        }
                        override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
                    }
                }
                rows += listOf(InventoryRow(icons))
            }
        }
        patternGrid = BannerPatternGrid(flag) { pattern ->
            if (failure == null && layers.size < CreativeBanner.MAX_LAYERS) {
                layers += BannerPatternLayers.Layer(pattern, dye)
                notice = ""; saveDraft(); refresh()
            }
        }
        val preview = object : AbstractWidget(0, 0, 100, 120, catalogText("Current banner draft")) {
            override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                graphics.enableScissor(x, y - 8, right, bottom)
                graphics.themeText(font, catalogClip(font, "Draft", width), x + 4, y + 2, SpotlightTheme.color(0xFFF2F5FC))
                val bw = minOf(48, (width - 8).coerceAtLeast(0), ((height - 16) / 2).coerceAtLeast(0))
                if (bw > 0) graphics.renderBanner(flag, base, BannerPatternLayers(layers.toList()),
                    x + (width - bw) / 2, y + 14, x + (width + bw) / 2, y + 14 + bw * 2)
                graphics.disableScissor()
            }
            override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
        }
        rows += listOf(patternGrid, preview)
        layerList = BannerLayersWidget(flag, layers, { editingLayer = -1; notice = ""; saveDraft(); refresh() }) { index ->
            editingLayer = index; dye = layers[index].color(); focusDyePending = true
        }
        rows += listOf(layerList)
        status = catalogDetails(0, 0, 100, 28, catalogText(notice), font)
        giveBanner = catalogButton("Give banner", 0, 0, 100) { give(false) }
        giveShield = catalogButton("Give shield", 0, 0, 100) { give(true) }
        rows += listOf(status, giveBanner, giveShield)
        rows += listOf(catalogButton("Close", 0, 0, 100) { onClose() })
        form = addRenderableWidget(Form())
        repositionElements()
        refresh()
        setInitialFocus(form)
    }

    override fun repositionElements() {
        if (!::form.isInitialized) return
        val panelWidth = minOf(SpotlightTheme.metric("editorWidth", 620, 160, 4096), (width - 24).coerceAtLeast(1))
        form.setRectangle(panelWidth, (height - 42).coerceAtLeast(1), (width - panelWidth) / 2, 34)
        form.layout()
    }

    private fun unavailableReason(): String? = when {
        failure != null -> failure
        minecraft!!.player == null || minecraft!!.level == null -> "Join a world first"
        minecraft!!.connection?.connection?.isConnected != true -> "Server connection unavailable"
        minecraft!!.gameMode?.playerMode != GameType.CREATIVE || minecraft!!.player?.abilities?.instabuild != true -> "Creative mode required to give"
        minecraft!!.player?.containerMenu !== minecraft!!.player?.inventoryMenu -> "Close the open container first"
        else -> null
    }

    private fun give(shield: Boolean) {
        try {
            check(unavailableReason() == null) { unavailableReason().orEmpty() }
            if (shield) CreativeBanner.giveShield(base, layers.toList()) else CreativeBanner.giveBanner(base, layers.toList())
            store.addHistory(base, layers.toList(), shield)
            notice = if (shield) "Shield give requested" else "Banner give requested"
            zone.hory.spotlight.platform.notifySpotlight(notice)
        } catch (error: Exception) {
            notice = "Give failed: ${error.message ?: error.javaClass.simpleName}"
        }
        refresh()
    }

    private fun resetDraft() {
        try {
            store.saveDraft(DyeColor.WHITE, emptyList())
            base = DyeColor.WHITE; dye = DyeColor.WHITE; layers.clear(); editingLayer = -1
            notice = "Draft reset"
        } catch (error: Exception) {
            notice = "Cannot save banner draft: ${error.message ?: error.javaClass.simpleName}"
        }
        refresh()
    }

    private fun confirmDye(color: DyeColor) {
        dye = color
        val index = editingLayer
        editingLayer = -1
        if (index in layers.indices) {
            layers[index] = BannerPatternLayers.Layer(layers[index].pattern(), color)
            notice = ""; saveDraft(); refresh()
            focusLayersPending = true
        } else refresh()
    }

    private fun import(stack: ItemStack) {
        try {
            val importedBase = CreativeBanner.baseColor(stack)
            val importedLayers = CreativeBanner.patterns(stack)
            BannerStore.validateLayers(importedLayers)
            base = importedBase
            layers.clear()
            layers += importedLayers
            editingLayer = -1
            notice = "Imported ${stack.hoverName.string}: ${layers.size} layers"
            saveDraft()
        } catch (error: Exception) {
            notice = "Import failed: ${error.message ?: error.javaClass.simpleName}"
        }
        refresh()
    }

    private fun saveDraft() {
        try { store.saveDraft(base, layers.toList()) }
        catch (error: Exception) { notice = "Cannot save banner draft: ${error.message}" }
    }

    private fun refresh() {
        if (!::status.isInitialized) return
        patternGrid.configure(patterns, base, dye, layers.toList(), failure == null && layers.size < CreativeBanner.MAX_LAYERS)
        layerList.configure(base)
        val reason = unavailableReason()
        giveBanner.active = reason == null
        giveShield.active = reason == null
        val message = listOfNotNull(reason, "${layers.size}/${CreativeBanner.MAX_LAYERS} layers", notice.takeIf { it.isNotEmpty() }).joinToString("\n")
        if (status.message.string != message) status.message = catalogText(message)
    }

    override fun tick() {
        if (focusDyePending) { focusDyePending = false; form.setFocused(dyePicker); dyePicker.focusCurrent() }
        if (focusLayersPending) { focusLayersPending = false; form.setFocused(layerList); layerList.focusSelected() }
        refresh()
    }
    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        super.renderBackground(graphics, mouseX, mouseY, delta)
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(graphics)
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        super.render(graphics, mouseX, mouseY, delta)
        graphics.themeText(font, catalogClip(font, failure ?: title.string, (width - 24).coerceAtLeast(1)), 12, 12, SpotlightTheme.color(0xFFF2F5FC))
        menuEnd(graphics)
    }

    private inner class InventoryRow(private val icons: List<AbstractWidget>) : AbstractContainerWidget(0, 0, 100, 24, catalogText("Inventory banners and shields; click to import")) {
        override fun children(): List<AbstractWidget> = icons
        override fun contentHeight() = height
        override fun scrollRate() = 0.0
        private fun layout() {
            val cell = 22
            icons.forEachIndexed { index, icon -> icon.setRectangle(cell, cell, x + index * cell, y + 2) }
        }
        override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
            layout()
            return button == InputConstants.MOUSE_BUTTON_LEFT && isMouseOver(mouseX, mouseY) && super.mouseClicked(mouseX, mouseY, button)
        }
        override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            layout()
            g.enableScissor(x, y, right, bottom)
            val inside = isMouseOver(mouseX.toDouble(), mouseY.toDouble())
            icons.filter { it.right > x && it.x < right }.forEach { it.render(g, if (inside) mouseX else -1, if (inside) mouseY else -1, delta) }
            g.disableScissor()
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) {
            (focused as? AbstractWidget)?.updateNarration(output) ?: defaultButtonNarrationText(output)
        }
    }

    private inner class ColorPicker(
        label: String,
        icons: Map<DyeColor, ItemStack>,
        private val current: () -> DyeColor,
        private val choose: (DyeColor) -> Unit,
        private val confirm: (DyeColor) -> Unit = choose,
    ) : AbstractContainerWidget(0, 0, 100, 40, catalogText("$label color; arrows choose")) {
        private val swatches = DyeColor.entries.map { color -> Swatch(color, icons.getValue(color)) }
        fun focusCurrent() { setFocused(swatches[DyeColor.entries.indexOf(current())]) }
        private fun columns() = if (width >= 16 * 18) 16 else 8
        private fun layoutSwatches() {
            val columns = columns()
            swatches.forEachIndexed { index, swatch -> swatch.setRectangle(18, 18, x + index % columns * 18, y + 12 + index / columns * 18) }
        }
        override fun children(): List<AbstractWidget> = swatches
        override fun contentHeight() = height
        override fun scrollRate() = 0.0
        override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
            val event = KeyEvent(keyCode, scanCode, modifiers)
            val offset = when (event.key()) {
                InputConstants.KEY_LEFT -> -1
                InputConstants.KEY_RIGHT -> 1
                InputConstants.KEY_UP -> -columns()
                InputConstants.KEY_DOWN -> columns()
                else -> return super.keyPressed(event.key(), event.scancode(), event.modifiers())
            }
            val index = (DyeColor.entries.indexOf(current()) + offset).coerceIn(0, swatches.lastIndex)
            setFocused(swatches[index])
            choose(swatches[index].color)
            return true
        }
        override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
            val event = MouseButtonEvent(mouseX, mouseY, button)

            layoutSwatches()
            return event.button() == InputConstants.MOUSE_BUTTON_LEFT && isMouseOver(event.x(), event.y()) && super.mouseClicked(event.x(), event.y(), event.button())
        }
        override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            layoutSwatches()
            graphics.enableScissor(x, y, right, bottom)
            graphics.themeText(font, message.string.substringBefore(';'), x, y + 1, SpotlightTheme.color(0xFFF2F5FC))
            swatches.forEach { it.render(graphics, mouseX, mouseY, delta) }
            graphics.disableScissor()
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) {
            (focused as? AbstractWidget)?.updateNarration(output) ?: defaultButtonNarrationText(output)
        }
        private inner class Swatch(val color: DyeColor, private val stack: ItemStack) : AbstractWidget(0, 0, 18, 18, stack.hoverName) {
            init { setTooltip(Tooltip.create(message)) }
            override fun onClick(mouseX: Double, mouseY: Double) { confirm(color) }
            override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
                val event = KeyEvent(keyCode, scanCode, modifiers)
                if (!event.isConfirmation && event.key() != InputConstants.KEY_SPACE) return false
                confirm(color)
                return true
            }
            override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                graphics.renderItem(stack, x + 1, y + 1)
                if (current() == color || isHoveredOrFocused) graphics.renderOutline(x, y, width, height,
                    SpotlightTheme.color(if (current() == color) 0xFF81B8FF else 0xFFF2F5FC))
            }
            override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
        }
    }

    private inner class Form : AbstractContainerWidget(0, 34, 100, 100, catalogText("Banner editor controls")) {
        private val offsets = mutableMapOf<AbstractWidget, Int>()
        private var totalHeight = 0
        override fun children(): List<AbstractWidget> = rows.flatten()
        override fun contentHeight() = totalHeight
        override fun scrollRate() = 24.0
        fun layout() {
            offsets.clear()
            var top = 0
            val usable = (width - 12).coerceAtLeast(1)
            rows.forEach { row ->
                val columns = if (usable < 200) 1 else row.size
                val cell = ((usable - (columns - 1) * 4) / columns).coerceAtLeast(1)
                row.forEachIndexed { index, widget ->
                    widget.x = x + (index % columns) * (cell + 4)
                    widget.width = cell
                    offsets[widget] = top + (index / columns) * (widget.height + 4)
                }
                top += ((row.size + columns - 1) / columns) * (row.first().height + 4)
            }
            totalHeight = top
            setScrollAmount(scrollAmount())
        }
        override fun setScrollAmount(amount: Double) {
            super.setScrollAmount(amount)
            offsets.forEach { (widget, offset) -> widget.y = y + offset - scrollAmount().toInt() }
        }
        override fun setFocused(listener: GuiEventListener?) {
            super.setFocused(listener)
            val widget = listener as? AbstractWidget ?: return
            val top = offsets[widget] ?: return
            if (top < scrollAmount()) setScrollAmount(top.toDouble())
            else if (top + widget.height > scrollAmount() + height) setScrollAmount((top + widget.height - height).toDouble())
        }
        override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean =
            isMouseOver(mouseX, mouseY) && super.mouseClicked(mouseX, mouseY, button)
        override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
            if (!isMouseOver(mouseX, mouseY)) return false
            if (patternGrid.isMouseOver(mouseX, mouseY) && patternGrid.mouseScrolled(mouseX, mouseY, horizontal, vertical)) return true
            if (layerList.isMouseOver(mouseX, mouseY) && layerList.mouseScrolled(mouseX, mouseY, horizontal, vertical)) return true
            return super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
        }
        override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            graphics.enableScissor(x, y - 10, right, bottom)
            val inside = isMouseOver(mouseX.toDouble(), mouseY.toDouble())
            children().filter { it.bottom > y - 10 && it.y < bottom }.forEach {
                it.render(graphics, if (inside) mouseX else -1, if (inside) mouseY else -1, delta)
            }
            graphics.disableScissor()
            renderScrollbar(graphics)
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) { (focused as? AbstractWidget)?.updateNarration(output) }
    }
}
