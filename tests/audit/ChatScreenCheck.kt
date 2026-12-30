// Standalone fixture for chat-screen-check.py; no Minecraft launch or transport.
import java.util.UUID
import kotlin.math.sign

class MouseButtonEvent(private val mx: Double, private val my: Double, private val b: Int) {
    fun x() = mx
    fun y() = my
    fun button() = b
}
open class Widget {
    var isFocused = false
    var moves = 0
    var clicks = 0
    open fun isMouseOver(x: Double, y: Double) = false
    open fun mouseClicked(x: Double, y: Double, button: Int): Boolean { clicks++; return true }
    fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean) = mouseClicked(event.x(), event.y(), event.button())
    open fun mouseReleased(x: Double, y: Double, button: Int) = false
    fun mouseReleased(event: MouseButtonEvent) = mouseReleased(event.x(), event.y(), event.button())
    open fun mouseDragged(x: Double, y: Double, button: Int, dx: Double, dy: Double) = false
    fun mouseDragged(event: MouseButtonEvent, dx: Double, dy: Double) = mouseDragged(event.x(), event.y(), event.button(), dx, dy)
    open fun mouseMoved(x: Double, y: Double) { moves++ }
}
class EditBox(val x: Int = 0, val y: Int = 0, val width: Int = 0, val height: Int = 0) : Widget() {
    var cursor = 0
    var anchor = 0
    private var limit = 256
    private var responder: (String) -> Unit = {}
    var value = ""
        set(text) {
            field = text.take(limit)
            moveCursorToEnd(false)
            responder(text) // Native setValue reports the untruncated argument.
        }
    fun setMaxLength(length: Int) { limit = length }
    fun setHint(hint: String) {}
    fun setResponder(callback: (String) -> Unit) { responder = callback }
    fun setCursorPosition(position: Int) { cursor = position.coerceIn(0, value.length) }
    fun moveCursorToEnd(selecting: Boolean) { cursor = value.length; if (!selecting) anchor = cursor }
    fun moveCursorToEnd() { cursor = value.length }
    fun setHighlightPos(position: Int) { anchor = position.coerceIn(0, value.length) }
    fun insertText(text: String) {
        val start = minOf(cursor, anchor)
        val end = maxOf(cursor, anchor)
        val accepted = text.take((limit - value.length + end - start).coerceAtLeast(0))
        value = value.take(start) + accepted + value.drop(end)
        cursor = start + accepted.length
        anchor = cursor
    }
    override fun isMouseOver(x: Double, y: Double) = x >= this.x && x < this.x + width && y >= this.y && y < this.y + height
    override fun mouseClicked(x: Double, y: Double, button: Int): Boolean {
        clicks++
        if (button != 0) return false
        cursor = (x.toInt() - this.x).coerceIn(0, value.length)
        anchor = cursor
        return true
    }
    override fun mouseDragged(x: Double, y: Double, button: Int, dx: Double, dy: Double): Boolean {
        if (button != 0) return false
        cursor = (x.toInt() - this.x).coerceIn(0, value.length)
        return true
    }
    var message = ""
}
fun SpotlightEditBox(font: Int, x: Int, y: Int, width: Int, height: Int, title: String) = EditBox(x, y, width, height)
fun catalogText(text: String) = text
class Entry(val id: String, val detail: String)
fun emojiEntries() = listOf(Entry("bang", "‼"), Entry("fire", "🔥"))
object ChatHistory { fun conversations() = emptyList<Int>() }
class Row(val height: Int)
open class FixtureScreen {
    var underlying = 0
    var isDragging = false
    var focus: Widget? = null
    fun setFocused(widget: Widget) { focus?.isFocused = false; focus = widget; widget.isFocused = true }
    fun <T : Widget> addRenderableWidget(widget: T) = widget
    fun removeWidget(widget: Widget) { if (focus === widget) focus = null }
    open fun mouseClicked(x: Double, y: Double, button: Int): Boolean { underlying++; return false }
    open fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean { underlying++; return false }
    open fun mouseReleased(x: Double, y: Double, button: Int): Boolean { underlying++; return false }
    open fun mouseReleased(event: MouseButtonEvent): Boolean { underlying++; return false }
    open fun mouseDragged(x: Double, y: Double, button: Int, dx: Double, dy: Double): Boolean { underlying++; return false }
    open fun mouseDragged(event: MouseButtonEvent, dx: Double, dy: Double): Boolean { underlying++; return false }
    open fun mouseMoved(x: Double, y: Double) { underlying++ }
    open fun mouseScrolled(x: Double, y: Double, horizontal: Double, vertical: Double): Boolean { underlying++; return false }
    open fun mouseScrolled(x: Double, y: Double, vertical: Double): Boolean { underlying++; return false }
}

fun main() {
    val s = ChatHarness()
    // Cancel preserves directed selections; subsequent typing replaces exactly that interval.
    for ((cursor, anchor) in listOf(0 to 0, 2 to 2, 4 to 4, 0 to 2, 2 to 0, 1 to 3, 3 to 1, 2 to 4, 4 to 2)) {
        s.input.value = "keep"
        s.input.cursor = cursor
        s.input.anchor = anchor
        s.openEmojiPopup()
        s.closeEmojiPopup()
        check(s.input.cursor == cursor && s.input.anchor == anchor)
        s.input.insertText("X")
        check(s.input.value == "keep".take(minOf(cursor, anchor)) + "X" + "keep".drop(maxOf(cursor, anchor)))
        check(s.drafts.value == s.input.value)
    }
    // Exact UTF-16 fit, one unit over, full field, existing supplementary suffix.
    for ((id, symbol) in listOf("bang" to "‼", "fire" to "🔥")) {
        for (base in listOf("a".repeat(256 - symbol.length), "a".repeat(257 - symbol.length), "a".repeat(256), "a".repeat(254) + "🔥")) {
            s.input.value = base
            s.input.cursor = 1
            s.input.anchor = 0
            s.openEmojiPopup()
            s.insertEmoji(id)
            val fits = base.length + symbol.length <= 256
            val expected = if (fits) base + symbol else base
            check(s.input.value == expected && s.drafts.value == expected)
            check(s.input.value.codePoints().noneMatch { it in 0xD800..0xDFFF })
            check(s.emojiOpen != fits)
            if (fits) check(s.input.cursor == expected.length && s.input.anchor == expected.length)
            else check(s.input.cursor == 1 && s.input.anchor == 0)
            s.closeEmojiPopup()
            val other = UUID.randomUUID()
            s.drafts.select(other)
            s.restoreInput()
            s.input.value = "other"
            s.drafts.select(null)
            s.restoreInput()
            check(s.input.value == expected && s.drafts.value == expected)
            s.checkSendValue()
        }
    }
    s.input.value = "a".repeat(300)
    check(s.input.value.length == 256 && s.drafts.value == s.input.value)
    s.drafts.edit("b".repeat(300))
    s.restoreInput()
    check(s.drafts.value == s.input.value && s.input.value.length == 256)
    s.checkSendValue()
    // Replaced widgets cannot publish stale responder values.
    val old = s.input
    s.input = EditBox()
    old.value = "stale"
    check(s.drafts.value == "b".repeat(256))

    val p = ChatHarness()
    p.input.value = "keep"
    p.input.cursor = 0
    p.input.anchor = 0
    p.openEmojiPopup()
    p.emojiSearch.value = "fire search"
    check(p.click(180.0, 66.0, 0)) // Search overlaps Font at 480 x 340.
    check(p.emojiSearch.clicks == 1 && p.underlying == 0)
    check(p.emojiSearch.cursor == 4)
    check(p.drag(183.0, 66.0, 0))
    check(p.emojiSearch.cursor == 7 && p.emojiSearch.anchor == 4)
    check(p.release(183.0, 66.0, 0))
    for (button in 0..2) {
        check(p.click(180.0, 310.0, button)) // Underlying input.
        check(p.drag(180.0, 310.0, button))
        check(p.release(180.0, 310.0, button))
    }
    for (button in 1..2) check(p.click(180.0, 66.0, button))
    p.mouseMoved(180.0, 310.0)
    check(p.scroll(20.0, 150.0)) // Underlying conversation tabs.
    check(p.scroll(200.0, 280.0)) // Underlying messages.
    check(p.scroll(200.0, 100.0)) // Popup results.
    check(p.tabRebuilds == 0 && p.underlying == 0)
    check(p.input.value == "keep" && p.input.cursor == 0 && p.input.anchor == 0)
    p.emojiCells += object : Widget() {
        override fun isMouseOver(x: Double, y: Double) = x == 200.0 && y == 100.0
        override fun mouseClicked(x: Double, y: Double, button: Int): Boolean {
            if (button == 0) p.insertEmoji("fire")
            return true
        }
    }
    for (button in 1..2) {
        check(p.click(200.0, 100.0, button))
        check(p.emojiOpen && p.input.value == "keep")
    }
    check(p.click(200.0, 100.0, 0))
    check(!p.emojiOpen && p.input.value == "keep🔥" && p.underlying == 0)
    p.click(300.0, 66.0, 0) // Font dispatch restored after dismissal.
    check(p.underlying == 1)
    p.openEmojiPopup()
    p.closeEmojiPopup()
    p.click(180.0, 310.0, 0)
    check(p.underlying == 2)
    println("caret/selection, UTF-16 limits, accepted drafts, conversation restore/send validation, modal pointers: PASS")
}
