package zone.hory.spotlight.ui

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent

/** Non-modal completion: the owning text field keeps focus and receives ordinary typing. */
internal class NbtSuggestionsDropdown {
    private var token: Any? = null
    private var rows = emptyList<String>()
    private var selected = 0
    private var offset = 0
    private var dismissed = false
    private var cycled = false
    private var accept: (String) -> Unit = {}
    private var x = 0
    private var y = 0
    private var width = 1
    private var count = 0

    fun update(key: Any?, options: List<String>, choose: (String) -> Unit) {
        if (key != token || options.isEmpty() != rows.isEmpty()) {
            token = key; rows = options.distinct(); selected = 0; offset = 0; dismissed = false; cycled = false; count = 0
        } else if (!cycled && rows != options.distinct()) {
            rows = options.distinct()
            selected = selected.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
            count = 0
            clampOffset()
        }
        // Cycling must keep the original replacement range, not the completed token's range.
        if (!cycled) accept = choose
    }
    fun key(event: KeyEvent): Boolean {
        if (rows.isEmpty()) return false
        if (event.isEscape && visible()) { dismiss(); return true }
        if (dismissed && event.key() != InputConstants.KEY_TAB) return false
        if ((event.isUp || event.isDown) && visible()) { move(if (event.isUp) -1 else 1); return true }
        if (event.key() == InputConstants.KEY_TAB && !event.hasControlDown() && !event.hasAltDown()) {
            return cycle(event.hasShiftDown())
        }
        if (event.isConfirmation) return confirm()
        return false
    }
    fun preserveCycle(key: Any?) { if (cycled) token = key }
    companion object {
        fun checkNavigation() {
            val dropdown = NbtSuggestionsDropdown()
            val accepted = mutableListOf<String>()
            val options = (0..9).map { it.toString() }
            dropdown.update("first", options + options.last()) { accepted += "stale:$it" }
            check(dropdown.rows == options)
            check(!dropdown.confirm())
            dropdown.update("first", options) { accepted += "original:$it" }
            dropdown.count = 7
            dropdown.move(-1)
            check(dropdown.selected == 9 && dropdown.offset == 3)
            check(dropdown.rows.drop(dropdown.offset).take(dropdown.count).size == 7)
            dropdown.move(1)
            check(dropdown.selected == 0 && dropdown.offset == 0)
            check(dropdown.cycle(true))
            check(accepted.last() == "original:9")
            dropdown.preserveCycle("completed")
            dropdown.update("completed", listOf("replacement")) { error("Cycle callback replaced") }
            check(dropdown.rows == options && dropdown.cycle(false))
            check(accepted.last() == "original:0")
            check(dropdown.confirm() && dropdown.dismissed && !dropdown.confirm())
            check(dropdown.cycle(false) && !dropdown.dismissed)
            check(accepted.last() == "original:1")
            check(!dropdown.confirm()) // Reopened, not rendered yet.
            dropdown.update("completed", emptyList()) { error("Unfocused callback") }
            check(dropdown.rows.isEmpty() && !dropdown.cycle(false) && !dropdown.confirm())
            dropdown.move(-1)
            dropdown.update("completed", listOf("new")) { accepted += "focused:$it" }
            check(!dropdown.cycled && dropdown.selected == 0)
            dropdown.count = 1
            check(dropdown.confirm() && accepted.last() == "focused:new")
            dropdown.update("next", listOf("c")) { accepted += "next:$it" }
            check(dropdown.selected == 0 && dropdown.offset == 0 && !dropdown.dismissed)
            check(!dropdown.confirm())
            dropdown.preserveCycle("ignored")
            check(dropdown.token == "next")
            dropdown.update("next", listOf("d", "e")) { accepted += "updated:$it" }
            check(dropdown.rows == listOf("d", "e") && dropdown.cycle(false))
            check(accepted.last() == "updated:d")
        }
    }

    private fun visible() = !dismissed && rows.isNotEmpty() && count > 0
    private fun dismiss() { dismissed = true; count = 0 }
    private fun cycle(reverse: Boolean): Boolean {
        if (rows.isEmpty()) return false
        dismissed = false
        if (cycled || reverse) move(if (reverse) -1 else 1)
        cycled = true
        accept(rows[selected])
        return true
    }
    private fun confirm(): Boolean {
        if (!visible()) return false
        accept(rows[selected])
        dismiss()
        return true
    }
    private fun clampOffset() {
        offset = offset.coerceIn(0, (rows.size - count.coerceAtLeast(1)).coerceAtLeast(0))
    }
    private fun move(delta: Int) {
        if (rows.isEmpty()) return
        selected = Math.floorMod(selected + delta, rows.size)
        if (selected < offset) offset = selected
        if (selected >= offset + count.coerceAtLeast(1)) offset = selected - count.coerceAtLeast(1) + 1
        clampOffset()
    }
    fun click(event: MouseButtonEvent): Boolean {
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT || !visible()) return false
        if (event.x() >= x && event.x() < x + width && event.y() >= y && event.y() < y + count * 12) {
            selected = offset + ((event.y() - y) / 12).toInt()
            return confirm()
        }
        dismiss()
        return false
    }
    fun scroll(mx: Double, my: Double, amount: Double): Boolean {
        if (!visible() || mx < x || mx >= x + width || my < y || my >= y + count * 12) return false
        if (amount != 0.0) move(if (amount > 0) -1 else 1)
        return true
    }
    fun render(graphics: GuiGraphicsExtractor, font: Font, anchorX: Int, anchorY: Int, screenWidth: Int, screenHeight: Int) {
        count = 0
        if (dismissed || rows.isEmpty() || screenWidth < 9 || screenHeight < 32) return
        count = minOf(7, rows.size, (screenHeight - 20) / 12)
        move(0)
        width = minOf(360, screenWidth - 8, rows.maxOf { font.width(it) } + 14).coerceAtLeast(1)
        x = anchorX.coerceIn(4, (screenWidth - width - 4).coerceAtLeast(4))
        y = (if (anchorY + count * 12 + 14 <= screenHeight) anchorY else anchorY - count * 12 - 24)
            .coerceIn(4, screenHeight - count * 12 - 16)
        graphics.fill(x, y, x + width, y + count * 12 + 12, SpotlightTheme.color(0xFF101010))
        rows.drop(offset).take(count).forEachIndexed { index, text ->
            if (offset + index == selected) graphics.fill(x, y + index * 12, x + width, y + (index + 1) * 12, SpotlightTheme.color(0xFF353535))
            graphics.themeText(font, catalogClip(font, text, width - 8), x + 4, y + index * 12 + 2,
                SpotlightTheme.color(if (offset + index == selected) 0xFFFFFF00 else 0xFFAAAAAA))
        }
        graphics.themeText(font, "${selected + 1}/${rows.size}", x + 4, y + count * 12 + 1, SpotlightTheme.color(0xFFAAAAAA))
    }
}
