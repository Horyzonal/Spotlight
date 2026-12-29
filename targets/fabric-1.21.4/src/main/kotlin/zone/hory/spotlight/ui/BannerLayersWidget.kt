package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.AbstractContainerWidget
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.components.events.GuiEventListener
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.world.item.DyeColor
import net.minecraft.world.level.block.entity.BannerPatternLayers

internal fun <T> moveBannerLayer(layers: MutableList<T>, index: Int, target: Int): Int {
    if (index !in layers.indices || target !in layers.indices) return index
    layers.add(target, layers.removeAt(index))
    return target
}

internal class BannerLayersWidget(
    private val flag: ModelPart,
    private val layers: MutableList<BannerPatternLayers.Layer>,
    private val changed: () -> Unit,
    private val onSelect: (Int) -> Unit = {},
) : AbstractContainerWidget(0, 0, 100, 180, catalogText("Layers: first bottom, last top. Arrows select; $primaryModifierLabel+arrows reorder; Delete removes. Drag handles reorder.")) {
    private var base = DyeColor.WHITE
    private var snapshot = emptyList<BannerPatternLayers.Layer>()
    private val rows = mutableListOf<Row>()
    private var selected = -1
    private var draggingHandle = false

    fun configure(color: DyeColor) {
        base = color
        if (snapshot == layers) return
        snapshot = layers.toList()
        rows.clear()
        layers.forEachIndexed { index, layer -> rows += Row(index, BannerPatternLayers(layers.take(index + 1)), layer.description().string) }
        selected = selected.coerceAtMost(layers.lastIndex)
        super.setFocused(rows.getOrNull(selected))
        setScrollAmount(scrollAmount())
    }

    fun focusSelected() { setFocused(rows.getOrNull(selected)) }

    override fun children(): List<AbstractWidget> = rows
    override fun contentHeight() = rows.size * 32
    override fun scrollRate() = 32.0
    override fun setScrollAmount(amount: Double) { super.setScrollAmount(amount); layoutRows() }
    private fun layoutRows() {
        rows.forEachIndexed { index, row -> row.setRectangle((width - 8).coerceAtLeast(1), 32, x, y + index * 32 - scrollAmount().toInt()) }
    }
    override fun setFocused(listener: GuiEventListener?) {
        super.setFocused(listener)
        val index = rows.indexOf(listener)
        if (index < 0) return
        selected = index
        val top = index * 32
        if (top < scrollAmount()) setScrollAmount(top.toDouble())
        else if (top + 32 > scrollAmount() + height) setScrollAmount((top + 32 - height).toDouble())
    }
    private fun remove(index: Int) {
        if (index !in layers.indices) return
        layers.removeAt(index)
        selected = index.coerceAtMost(layers.lastIndex)
        changed()
        setFocused(rows.getOrNull(selected))
    }
    private fun move(target: Int) {
        selected = moveBannerLayer(layers, selected, target)
        changed()
        setFocused(rows.getOrNull(selected))
    }
    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.key() == InputConstants.KEY_DELETE || event.key() == InputConstants.KEY_BACKSPACE) { remove(selected); return true }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_SPACE) && selected in rows.indices) { onSelect(selected); return true }
        val offset = when (event.key()) {
            InputConstants.KEY_UP -> -1
            InputConstants.KEY_DOWN -> 1
            else -> return super.keyPressed(event.key(), event.scancode(), event.modifiers())
        }
        if (rows.isEmpty()) return true
        val target = (selected.coerceAtLeast(0) + offset).coerceIn(0, rows.lastIndex)
        if (primaryModifier(event)) move(target) else setFocused(rows[target])
        return true
    }
    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val event = MouseButtonEvent(mouseX, mouseY, button)

        layoutRows()
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT || !isMouseOver(event.x(), event.y())) return false
        val row = rows.firstOrNull { it.isMouseOver(event.x(), event.y()) }
        if (row != null) {
            setFocused(row)
            if (event.x() >= row.right - 20) { remove(row.index); return true }
            draggingHandle = event.x() < row.x + 14
            if (!draggingHandle) onSelect(row.index)
            return true
        }
        return super.mouseClicked(event.x(), event.y(), event.button())
    }
    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dx: Double, dy: Double): Boolean {
        val event = MouseButtonEvent(mouseX, mouseY, button)
        if (!draggingHandle || rows.isEmpty()) return super.mouseDragged(event.x(), event.y(), event.button(), dx, dy)
        val target = ((event.y() - y + scrollAmount()) / 32).toInt().coerceIn(0, rows.lastIndex)
        if (target != selected) move(target)
        return true
    }
    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val event = MouseButtonEvent(mouseX, mouseY, button)
        draggingHandle = false
        return super.mouseReleased(event.x(), event.y(), event.button())
    }
    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double) =
        isMouseOver(mouseX, mouseY) && super.mouseScrolled(mouseX, mouseY, horizontal, vertical)
    override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        layoutRows()
        graphics.enableScissor(x, y, right, bottom)
        if (rows.isEmpty()) graphics.themeText(Minecraft.getInstance().font, "No layers · click a pattern", x + 4, y + 6, SpotlightTheme.color(0xFFF2F5FC))
        val inside = isMouseOver(mouseX.toDouble(), mouseY.toDouble())
        rows.filter { it.bottom > y && it.y < bottom }.forEach { it.render(graphics, if (inside) mouseX else -1, if (inside) mouseY else -1, delta) }
        graphics.disableScissor()
        renderScrollbar(graphics)
    }
    override fun updateWidgetNarration(output: NarrationElementOutput) {
        if (focused is AbstractWidget) (focused as AbstractWidget).updateNarration(output) else defaultButtonNarrationText(output)
    }
    private inner class Row(val index: Int, val cumulative: BannerPatternLayers, label: String) :
        AbstractWidget(0, 0, 100, 32, catalogText("Layer ${index + 1}: $label. $primaryModifierLabel+Up/Down moves; Delete removes.")) {
        init { setTooltip(Tooltip.create(message)) }
        override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
            val font = Minecraft.getInstance().font
            if (selected == index) graphics.renderOutline(x, y, width, height, SpotlightTheme.color(0xFF81B8FF))
            graphics.themeText(font, "↕", x + 3, y + 11, SpotlightTheme.color(0xFFF2F5FC))
            graphics.enableScissor(x + 14, y - 6, x + 32, bottom)
            graphics.renderBanner(flag, base, cumulative, x + 16, y + 6, x + 30, y + 30)
            graphics.disableScissor()
            graphics.themeText(font, catalogClip(font, "${index + 1}. ${layers[index].description().string}", (width - 58).coerceAtLeast(1)), x + 34, y + 11, SpotlightTheme.color(0xFFF2F5FC))
            graphics.themeText(font, "×", right - 14, y + 11, SpotlightTheme.color(0xFFF2F5FC))
            if (isHovered && mouseX >= right - 20) graphics.setTooltipForNextFrame(catalogText("Remove layer ${index + 1}"), mouseX, mouseY)
        }
        override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
    }
}
