package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen

/** Small modal over the existing editor; filtering never edits the underlying draft. */
internal class CompletionPopupScreen(
    private val parent: Screen,
    private val options: List<String>,
    private val choose: (String) -> Unit,
) : Screen(catalogText("Autocomplete")) {
    private var query = ""
    private var selected = 0
    private var offset = 0
    private lateinit var search: EditBox
    private var matches = options.distinct()
    private var left = 0
    private var top = 0
    private var panelWidth = 0
    private var rowCount = 1

    override fun isPauseScreen() = false
    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {}
    override fun init() {
        panelWidth = minOf(420, (width - 20).coerceAtLeast(1))
        rowCount = ((height - 100) / 22).coerceIn(1, 7)
        left = (width - panelWidth) / 2
        top = ((height - (rowCount * 22 + 72)) / 2).coerceAtLeast(0)
        search = addRenderableWidget(SpotlightEditBox(font, left + 8, top + 22, panelWidth - 16, 20, catalogText("Filter suggestions")))
        search.setMaxLength(256)
        search.value = query
        search.setHint(catalogText("Search all matches…"))
        search.setResponder { query = it; selected = 0; offset = 0; rebuildWidgets() }
        matches = CompletionPopupFilter.filter(options, query)
        selected = selected.coerceIn(0, (matches.size - 1).coerceAtLeast(0))
        offset = offset.coerceIn(0, (matches.size - rowCount).coerceAtLeast(0))
        matches.drop(offset).take(rowCount).forEachIndexed { row, text ->
            addRenderableWidget(catalogButton(if (offset + row == selected) "> $text" else text,
                left + 8, top + 46 + row * 22, panelWidth - 16) { accept(text) })
        }
        setInitialFocus(search)
        search.moveCursorToEnd(false)
    }
    private fun accept(text: String) { minecraft!!.setScreen(parent); choose(text) }
    private fun move(delta: Int) {
        selected = (selected + delta).coerceIn(0, (matches.size - 1).coerceAtLeast(0))
        if (selected < offset) offset = selected
        if (selected >= offset + rowCount) offset = selected - rowCount + 1
        rebuildWidgets()
    }
    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) { onClose(); return true }
        if (event.isUp || event.isDown) { move(if (event.isUp) -1 else 1); return true }
        if (event.key() == InputConstants.KEY_TAB) { move(if (event.hasShiftDown()) -1 else 1); return true }
        if (event.isConfirmation || event.key() == InputConstants.KEY_SPACE) {
            matches.getOrNull(selected)?.let(::accept); return true
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }
    override fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean {
        if (vertical != 0.0) move(if (vertical > 0) -1 else 1)
        return true
    }
    override fun onClose() { minecraft!!.setScreen(parent) }
    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        parent.render(graphics, mouseX, mouseY, delta)
        graphics.fill(left, top, left + panelWidth, top + 70 + rowCount * 22, SpotlightTheme.color(0xFF161D29))
        graphics.renderOutline(left, top, panelWidth, 70 + rowCount * 22, SpotlightTheme.color(0xFF81B8FF))
        graphics.themeText(font, catalogText("Autocomplete · ${matches.size}/${options.distinct().size}"), left + 8, top + 7, SpotlightTheme.color(0xFFF2F5FC))
        super.render(graphics, mouseX, mouseY, delta)
        graphics.themeText(font, catalogText("Tab/Shift+Tab / ↑↓ / Scroll · Space/Enter Select · Esc Cancel"), left + 8, top + 50 + rowCount * 22, SpotlightTheme.color(0xFF9DADC3))
    }
}

internal object CompletionPopupFilter {
    fun filter(options: List<String>, query: String): List<String> {
        val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return options.distinct().filter { value -> terms.all { value.contains(it, ignoreCase = true) } }
    }
    @JvmStatic fun main(args: Array<String>) {
        NbtSuggestionsDropdown.checkNavigation()
        check(filter(listOf("minecraft:stone", "mod:stone", "minecraft:dirt", "mod:stone"), "STONE mod") == listOf("mod:stone"))
        check(filter(listOf("a", "b"), "").size == 2)
        check(filter(listOf("a"), "missing").isEmpty())
        check(filter((0..500).map { "item:$it" }, "").size == 501)
    }
}
