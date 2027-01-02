package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.platform.ClientItemStorage
import zone.hory.spotlight.platform.notifySpotlight
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.narration.NarrationElementOutput
import net.minecraft.client.gui.screens.Screen
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack

abstract class StorageScreen(private val parent: Screen?, title: String) : Screen(catalogText(title)) {
    protected var cursorY = 30
    protected var left = 0
    protected var notice = ""
    private var gridTop: Int? = null
    private var scrollOffset = 0
    private var contentBottom = 0
    protected abstract fun build()
    override fun isPauseScreen() = false
    override fun onClose() { minecraft!!.setScreen(parent) }
    override fun init() {
        left = maxOf(4, (width - 360) / 2)
        val savedScroll = scrollOffset
        scrollOffset = 0
        cursorY = 30
        gridTop = null
        attempt { build() }
        if (children().isEmpty()) row("Close") { onClose() }
        contentBottom = cursorY
        scrollBy(savedScroll)
    }
    protected fun contentContains(x: Double, y: Double) = storageContentContains(width, height, x, y)
    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean =
        contentContains(MouseButtonEvent(mouseX, mouseY, button).x(), MouseButtonEvent(mouseX, mouseY, button).y()) && super.mouseClicked(MouseButtonEvent(mouseX, mouseY, button).x(), MouseButtonEvent(mouseX, mouseY, button).y(), MouseButtonEvent(mouseX, mouseY, button).button())
    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val event = MouseButtonEvent(mouseX, mouseY, button)
        if (!contentContains(event.x(), event.y())) { isDragging = false; return false }
        return super.mouseReleased(event.x(), event.y(), event.button())
    }
    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dx: Double, dy: Double): Boolean =
        contentContains(MouseButtonEvent(mouseX, mouseY, button).x(), MouseButtonEvent(mouseX, mouseY, button).y()) && super.mouseDragged(MouseButtonEvent(mouseX, mouseY, button).x(), MouseButtonEvent(mouseX, mouseY, button).y(), MouseButtonEvent(mouseX, mouseY, button).button(), dx, dy)
    override fun mouseMoved(x: Double, y: Double) { if (contentContains(x, y)) super.mouseMoved(x, y) }
    private fun scrollBy(amount: Int) {
        val next = (scrollOffset + amount).coerceIn(0, (contentBottom - height + 24).coerceAtLeast(0))
        val delta = next - scrollOffset
        children().filterIsInstance<AbstractWidget>().forEach { it.y -= delta }
        gridTop = gridTop?.minus(delta)
        scrollOffset = next
    }
    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean {
            if (!contentContains(x, y)) return false
            if (children().any { it.isMouseOver(x, y) && it.mouseScrolled(x, y, horizontal, vertical) }) return true
            scrollBy((-vertical * 24).toInt()); return true
        }
    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        val handled = super.keyPressed(event.key(), event.scancode(), event.modifiers())
        (focused as? AbstractWidget)?.let { if (it.y < 26) scrollBy(it.y - 26) else if (it.bottom > height - 20) scrollBy(it.bottom - height + 20) }
        return handled
    }
    protected fun contentScroll(): Int = scrollOffset
    protected fun restoreContentScroll(offset: Int) { scrollBy(offset - scrollOffset) }
    protected fun revealFocusedControl() {
        (focused as? AbstractWidget)?.let {
            if (it.y < 26) scrollBy(it.y - 26)
            else if (it.bottom > height - 20) scrollBy(it.bottom - height + 20)
        }
    }
    protected fun rebuild() { rebuildWidgets() }
    protected fun attempt(action: () -> Unit) { try { action() } catch (e: Exception) { notice = e.message ?: e.javaClass.simpleName; triggerImmediateNarration(true) } }
    protected fun prompt(title: String, value: String = "", hint: String = "", action: (String) -> Unit) { minecraft!!.setScreen(PromptScreen(this, title, value, hint, action)) }
    protected fun text(value: String) {
        val y = cursorY
        addRenderableWidget(object : net.minecraft.client.gui.components.StringWidget(left, y, 360, 14, catalogText(value), font) {
            override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                g.themeText(font, catalogClip(font, value, width), x, this.y, SpotlightTheme.color(0xFFF2F5FC))
            }
        })
        cursorY += 14
    }
    protected fun row(vararg labels: String, action: (Int) -> Unit) {
        val w = 360 / labels.size
        labels.forEachIndexed { index, label -> addRenderableWidget(catalogButton(label, left + index * w, cursorY, w - 2) { attempt { action(index) } }) }
        cursorY += 24
    }
    protected fun grid(stacks: Map<Int, CompoundTag>, choose: ((Int) -> Unit)? = null) {
        gridTop = cursorY
        repeat(54) { slot ->
            val raw = stacks[slot]
            var error: String? = null
            val stack = if (raw == null) ItemStack.EMPTY else try { ClientItemStorage.decode(raw) } catch (e: Exception) { error = e.message; ItemStack.EMPTY }
            addRenderableWidget(CopySlot(left + slot % 9 * 20, cursorY + slot / 9 * 20, stack, error ?: "Saved slot ${slot + 1}", choose != null) { attempt { choose?.invoke(slot) } })
        }
        cursorY += 124
    }
    protected fun removalSlot(event: MouseButtonEvent): Int? = storageRemovalSlot(width, height, left, gridTop, event)
        protected fun gridSlot(x: Double, y: Double): Int? = storageGridSlot(width, height, left, gridTop, x, y)
    override fun render(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                        g.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(g)
        g.enableScissor(0, 26, width, maxOf(26, height - 20))
        if (contentContains(mouseX.toDouble(), mouseY.toDouble())) super.render(g, mouseX, mouseY, delta)
        else super.render(g, -1, -1, delta)
        g.disableScissor()
        g.themeText(font, title, left, 10, SpotlightTheme.color(0xFFF2F5FC))
        g.themeText(font, catalogClip(font, notice, (width - 20).coerceAtLeast(1)), 10, height - 12, SpotlightTheme.color(0xFFFFB4A9))
        menuEnd(g)
    }
}

internal fun storageContentContains(width: Int, height: Int, x: Double, y: Double) =
    x >= 0 && x < width && y >= 26 && y < height - 20

internal fun storageGridSlot(width: Int, height: Int, left: Int, top: Int?, x: Double, y: Double): Int? =
    if (storageContentContains(width, height, x, y) && top != null && x >= left && x < left + 180 && y >= top && y < top + 120)
        ((y - top).toInt() / 20) * 9 + (x - left).toInt() / 20 else null

internal fun storageRemovalSlot(width: Int, height: Int, left: Int, top: Int?, event: MouseButtonEvent): Int? =
    if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) storageGridSlot(width, height, left, top, event.x(), event.y()) else null

internal class CopySlot(x: Int, y: Int, private val stack: ItemStack, label: String, private val interactive: Boolean = true, size: Int = 20, private val choose: () -> Unit) : AbstractWidget(x, y, size, size, catalogText(if (stack.isEmpty) label else "$label: ${stack.hoverName.string} ×${stack.count}")) {
    override fun renderWidget(g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                        val client = net.minecraft.client.Minecraft.getInstance()
        val slotX = x + (width - 18) / 2
        val slotY = y + (height - 18) / 2
        g.blitSprite(RenderType::guiTextured, net.minecraft.resources.ResourceLocation.withDefaultNamespace("container/slot"), slotX, slotY, 18, 18)
        if ((isHovered || isFocused)) g.fill(slotX + 1, slotY + 1, slotX + 17, slotY + 17, 0x80FFFFFF.toInt())
        if (!stack.isEmpty) { g.renderFakeItem(stack, slotX + 1, slotY + 1); g.renderItemDecorations(client.font, stack, slotX + 1, slotY + 1) }
        if ((isHovered || isFocused)) {
            if (stack.isEmpty) g.setTooltipForNextFrame(message, mouseX, mouseY)
            else g.setTooltipForNextFrame(client.font, stack, mouseX, mouseY)
        }
    }
    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val event = MouseButtonEvent(mouseX, mouseY, button)
        if (interactive && active && visible && event.button() == InputConstants.MOUSE_BUTTON_LEFT && isMouseOver(event.x(), event.y())) { choose(); return true }
        return false
    }
    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
            val event = KeyEvent(keyCode, scanCode, modifiers)
            if (interactive && active && visible && isFocused && (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER || event.key() == InputConstants.KEY_SPACE)) { choose(); return true }
            return false
        }
    override fun updateWidgetNarration(output: NarrationElementOutput) { defaultButtonNarrationText(output) }
}

internal class PageMatchesScreen(parent: Screen, private val matches: List<Pair<Int, String>>, private val choose: (Int) -> Unit) : StorageScreen(parent, "Matching pages") {
    private var offset = 0
    override fun build() {
        matches.drop(offset).take(8).forEach { (page, name) -> row("$page · $name") { choose(page); onClose() } }
        row("Previous", "Next", "Back") { when (it) { 0 -> offset = (offset - 8).coerceAtLeast(0); 1 -> if (offset + 8 < matches.size) offset += 8; 2 -> onClose() }; rebuild() }
    }
}
internal class RevisionScreen(parent: Screen) : StorageScreen(parent, "Vault revisions · restore saved copies only") {
    private var offset = 0
    override fun build() {
        val history = ClientItemStorage.history().reversed()
        history.drop(offset).take(8).forEach { name -> row(name) { minecraft!!.setScreen(StorageConfirmationScreen(this) { attempt { ClientItemStorage.restoreRevision(name); notifySpotlight("Revision restored"); rebuild() } }) } }
        row("Previous", "Next", "Back") { when (it) { 0 -> offset = (offset - 8).coerceAtLeast(0); 1 -> if (offset + 8 < history.size) offset += 8; 2 -> onClose() }; rebuild() }
    }
}
