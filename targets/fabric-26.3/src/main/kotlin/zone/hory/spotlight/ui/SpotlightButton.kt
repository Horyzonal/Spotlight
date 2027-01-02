package zone.hory.spotlight.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.components.Button
import net.minecraft.network.chat.Component

class SpotlightButton(x: Int, y: Int, width: Int, height: Int, label: Component, onPress: () -> Unit) :
    Button(x, y, width.coerceAtLeast(1), height.coerceAtLeast(1), label, OnPress { onPress() }, CreateNarration { it.get() }) {
    var animAlpha = 1f
    var animDy = 0f
    /** Persistent selection highlight, independent of hover/focus, so list screens
     *  always show which row an action targets. */
    var selected = false
    var subdued = false
    private val hover = AnimFloat(120f)
    override fun extractContents(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        val highlighted = active && (isHovered || isFocused)
        hover.animate(if (highlighted) 1f else 0f); hover.tick()
        val a = animAlpha
        if (a <= 0f) return
        if (animDy != 0f) graphics.pose().translate(0f, animDy)
        fun fade(c: Int) = Anim.lerpColor(c and 0x00FFFFFF, c, a)
        val baseBg = if (selected) SpotlightTheme.color(0xFF22334B) else SpotlightTheme.color(0xFF161D29)
        val bg = Anim.lerpColor(baseBg, SpotlightTheme.color(0xFF293F5B), hover.value)
        graphics.fill(this.x, this.y, right, bottom, fade(if (active) bg else SpotlightTheme.color(0xFF19202B)))
        val baseBorder = if (selected) SpotlightTheme.color(0xFF81B8FF) else SpotlightTheme.color(0xFF415877)
        val border = Anim.lerpColor(baseBorder, SpotlightTheme.color(0xFF81B8FF), hover.value)
        graphics.outline(this.x, this.y, this.width, this.height, fade(border))
        if (selected) graphics.fill(this.x, this.y, this.x + 2, bottom, fade(SpotlightTheme.color(0xFF81B8FF)))
        val font = Minecraft.getInstance().font
        graphics.enableScissor(this.x, this.y, right, bottom)
        val maxTextWidth = (this.width - 8).coerceAtLeast(0)
        val label = if (font.width(message) <= maxTextWidth) message else {
            val raw = message.string
            val clipped = if (maxTextWidth <= font.width("…")) "" else
                font.plainSubstrByWidth(raw, (maxTextWidth - font.width("…")).coerceAtLeast(0)) + "…"
            catalogText(clipped)
        }
        graphics.themeText(font, label, this.x + (this.width - font.width(label)) / 2,
            this.y + (this.height - font.lineHeight) / 2,
            fade(if (active && !subdued) SpotlightTheme.color(0xFFF2F5FC) else SpotlightTheme.color(0xFF91A0B5)))
        graphics.disableScissor()
        if (animDy != 0f) graphics.pose().translate(0f, -animDy)
    }
}

fun spotlightButton(label: String, x: Int, y: Int, width: Int, height: Int = 20, onPress: () -> Unit): SpotlightButton =
    SpotlightButton(x, y, width, height, Component.literal(label), onPress)

/** Highlight the selected row in a list so actions always show their target,
 *  even when focus is on the search box or an action button. */
internal fun markSelected(rows: List<net.minecraft.client.gui.components.Button>, offset: Int, selected: Int) {
    rows.forEachIndexed { index, button -> (button as? SpotlightButton)?.selected = offset + index == selected }
}

internal fun spotlightHints(graphics: GuiGraphicsExtractor, font: Font, width: Int, height: Int, text: String) {
    val lines = font.split(Component.literal(text), (width - 16).coerceAtLeast(1))
    graphics.enableScissor(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
    lines.forEachIndexed { index, line ->
        graphics.themeText(font, line, 8, height - 4 - (lines.size - index) * font.lineHeight, SpotlightTheme.color(0xFF9DADC3))
    }
    graphics.disableScissor()
}
