package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal data class PaletteMenuAction(
    val label: String,
    val enabled: Boolean = true,
    val shortcut: String = "",
    val group: String = "",
    val run: () -> Unit,
)

internal fun commandMenuRows(actions: List<PaletteMenuAction>, query: String): List<MenuRow> {
    val text = query.trim()
    val indices = actions.indices.filter { index ->
        val action = actions[index]
        listOf(action.label, action.group, action.shortcut).any { it.contains(text, ignoreCase = true) }
    }
    return menuRows(indices.map { actions[it].group }).map { row ->
        if (row.actionIndex < 0) row else row.copy(actionIndex = indices[row.actionIndex])
    }
}

internal fun commandMenuSelection(actions: List<PaletteMenuAction>, rows: List<MenuRow>, selected: Int, direction: Int = 0): Int {
    val enabled = rows.map { it.actionIndex }.filter { actions.getOrNull(it)?.enabled == true }
    if (enabled.isEmpty()) return -1
    val current = enabled.indexOf(selected)
    if (current < 0) return if (direction < 0) enabled.last() else enabled.first()
    return enabled[Math.floorMod(current + direction, enabled.size)]
}

internal fun commandMenuTextEdit(event: KeyEvent): Boolean =
    event.isSelectAll || event.isCopy || event.isPaste || event.isCut || event.key() in listOf(
        InputConstants.KEY_LEFT, InputConstants.KEY_RIGHT, InputConstants.KEY_HOME, InputConstants.KEY_END,
        InputConstants.KEY_BACKSPACE, InputConstants.KEY_DELETE,
    )

internal class CommandMenuScreen(
    private val parent: Screen,
    private val actions: List<PaletteMenuAction>,
    private val heading: String = "Actions",
) : Screen(Component.literal(heading)) {
    private var entries = commandMenuRows(actions, "")
    private var selected = actions.indexOfFirst { it.enabled }
    private lateinit var search: EditBox
    private val buttons = mutableListOf<Button>()
    private var offset = 0
    private var count = 1
    private var left = 0
    private var top = 0
    private var menuWidth = 1
    private var menuHeight = 1

    override fun isPauseScreen() = false

    override fun setInitialFocus() {
        if (::search.isInitialized) setInitialFocus(search) else super.setInitialFocus()
    }

    override fun init() {
        menuWidth = minOf(SpotlightTheme.metric("layout.menuWidth", 360, 160), (width - 8).coerceAtLeast(1))
        count = ((height - 72) / 22).coerceIn(1, menuRows(actions.map { it.group }).size.coerceAtLeast(1))
        menuHeight = count * 22 + 60
        left = ((width - menuWidth) / 2).coerceAtLeast(0)
        top = ((height - menuHeight) / 2).coerceAtLeast(0)
        val query = if (::search.isInitialized) search.value else ""
        buttons.clear()
        search = addRenderableWidget(EditBox(font, left + 4, top + 17, (menuWidth - 8).coerceAtLeast(1), 20,
            Component.literal("Search actions")))
        search.setMaxLength(256)
        search.setHint(Component.literal("Search actions"))
        search.value = query
        search.setResponder {
            entries = commandMenuRows(actions, it)
            selected = commandMenuSelection(actions, entries, selected)
            offset = 0
            rebuildMenu()
        }
        rebuildMenu()
        setInitialFocus(search)
    }

    private fun rebuildMenu(focusSelection: Boolean = false) {
        val hadRowFocus = buttons.any { it.isFocused }
        buttons.forEach(::removeWidget)
        buttons.clear()
        if (hadRowFocus && !focusSelection) setFocused(search)
        offset = menuOffset(entries, selected, offset, count)
        entries.drop(offset).take(count).forEachIndexed { index, row ->
            val action = actions.getOrNull(row.actionIndex) ?: return@forEachIndexed
            val narration = listOf(action.group, action.label, action.shortcut).filter { it.isNotEmpty() }.joinToString(". ")
            val button = object : Button(left + 4, top + 41 + index * 22, (menuWidth - 8).coerceAtLeast(1), 20,
                Component.literal(narration), OnPress { choose(row.actionIndex) }, CreateNarration { it.get() }) {
                override fun renderWidget(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
                    val highlighted = active && (isHovered || isFocused || row.actionIndex == selected)
                    graphics.fill(x, y, right, bottom, SpotlightTheme.color(when {
                        !active -> 0xFF19202B
                        highlighted -> 0xFF293F5B
                        else -> 0xFF161D29
                    }))
                    graphics.renderOutline(x, y, this.width, this.height,
                        SpotlightTheme.color(if (highlighted) 0xFF81B8FF else 0xFF415877))
                    val shortcut = font.plainSubstrByWidth(action.shortcut, ((this.width - 18) * 2 / 3).coerceAtLeast(0))
                    val shortcutX = right - 6 - font.width(shortcut)
                    val labelWidth = (if (shortcut.isEmpty()) this.width - 12 else shortcutX - x - 14).coerceAtLeast(0)
                    val textY = y + (this.height - font.lineHeight) / 2
                    graphics.themeText(font, font.plainSubstrByWidth(action.label, labelWidth), x + 6, textY,
                        SpotlightTheme.color(if (active) 0xFFF2F5FC else 0xFF91A0B5))
                    graphics.themeText(font, shortcut, shortcutX, textY,
                        SpotlightTheme.color(if (active) 0xFF9DADC3 else 0xFF91A0B5))
                }
            }
            button.active = action.enabled
            buttons += addRenderableWidget(button)
            if (focusSelection && row.actionIndex == selected && button.active) setFocused(button)
        }
    }

    private fun choose(index: Int) {
        val action = actions.getOrNull(index)?.takeIf { it.enabled } ?: return
        minecraft!!.setScreen(parent)
        action.run()
    }

    override fun onClose() { minecraft!!.setScreen(parent) }

    private fun moveSelection(direction: Int) {
        selected = commandMenuSelection(actions, entries, selected, direction)
        if (selected < 0) return
        rebuildMenu(focusSelection = true)
        triggerImmediateNarration(true)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) {
            if (search.value.isNotEmpty()) { search.value = ""; setFocused(search) } else onClose()
            return true
        }
        if (commandMenuTextEdit(event)) {
            setFocused(search)
            search.keyPressed(event.key(), event.scancode(), event.modifiers())
            return true
        }
        if ((parent as? SpotlightScreen)?.handlePaletteShortcut(event) == true) return true
        if (event.isUp || event.isDown || event.key() == InputConstants.KEY_TAB) {
            moveSelection(if (event.isUp || (event.key() == InputConstants.KEY_TAB && event.hasShiftDown())) -1 else 1)
            return true
        }
        if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
            choose(selected)
            return true
        }
        return search.keyPressed(event.key(), event.scancode(), event.modifiers())
    }

    override fun charTyped(character: Char, modifiers: Int): Boolean {
        val event = CharacterEvent(character.code, modifiers)
        setFocused(search)
        return search.charTyped(event.codepoint().toChar(), event.modifiers())
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val event = MouseButtonEvent(mouseX, mouseY, button)
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT &&
            (event.x() < left || event.x() >= left + menuWidth || event.y() < top || event.y() >= top + menuHeight)) {
            onClose()
            return true
        }
        return super.mouseClicked(event.x(), event.y(), event.button())
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, horizontal: Double, vertical: Double): Boolean {
        if (vertical != 0.0) moveSelection(if (vertical > 0) -1 else 1)
        return true
    }

    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0x99060A12))
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        menuBegin(graphics)
        graphics.fill(left, top, left + menuWidth, top + menuHeight, SpotlightTheme.color(0xFA101722))
        graphics.renderOutline(left, top, menuWidth, menuHeight, SpotlightTheme.color(0xFF415877))
        graphics.enableScissor(left + 2, top, left + menuWidth - 2, top + menuHeight)
        graphics.themeText(font, catalogClip(font, heading, menuWidth - 10), left + 5, top + 5, SpotlightTheme.color(0xFFF2F5FC))
        entries.drop(offset).take(count).forEachIndexed { index, row ->
            if (row.actionIndex < 0) graphics.themeText(font, row.heading, left + 10, top + 47 + index * 22,
                SpotlightTheme.color(0xFF9DADC3))
        }
        if (entries.isEmpty()) graphics.themeText(font, "No matching actions", left + 10, top + 47,
            SpotlightTheme.color(0xFF9DADC3))
        super.render(graphics, mouseX, mouseY, delta)
        graphics.themeText(font, catalogClip(font, "↑↓ / Tab Navigate · Enter Run · Esc Clear / Back", (menuWidth - 10).coerceAtLeast(0)), left + 5, top + menuHeight - 12, SpotlightTheme.color(0xFF9DADC3))
        graphics.disableScissor()
        menuEnd(graphics)
    }
}
