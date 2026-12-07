package dev.spotlight.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.components.Button
import net.minecraft.network.chat.Component

class SpotlightButton(x: Int, y: Int, width: Int, height: Int, label: Component, onPress: () -> Unit) :
    Button(x, y, width.coerceAtLeast(1), height.coerceAtLeast(1), label, OnPress { onPress() }, CreateNarration { it.get() }) {
    var animAlpha = 1f
    var animDy = 0
    private val hover = AnimFloat(120f)
    override fun extractContents(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        val highlighted = active && (isHovered || isFocused)
        hover.animate(if (highlighted) 1f else 0f); hover.tick()
        val a = animAlpha
        val dy = animDy
        if (a <= 0f) return
        fun fade(c: Int) = Anim.lerpColor(c and 0x00FFFFFF, c, a)
        val bg = Anim.lerpColor(SpotlightTheme.color(0xFF161D29), SpotlightTheme.color(0xFF293F5B), hover.value)
        graphics.fill(this.x, this.y + dy, right, bottom + dy, fade(if (active) bg else SpotlightTheme.color(0xFF19202B)))
        val border = Anim.lerpColor(SpotlightTheme.color(0xFF415877), SpotlightTheme.color(0xFF81B8FF), hover.value)
        graphics.outline(this.x, this.y + dy, this.width, this.height, fade(border))
        val font = Minecraft.getInstance().font
        graphics.enableScissor(this.x, this.y + dy, right, bottom + dy)
        graphics.themeText(font, message, this.x + (this.width - font.width(message)) / 2,
            this.y + dy + (this.height - font.lineHeight) / 2,
            fade(if (active) SpotlightTheme.color(0xFFF2F5FC) else SpotlightTheme.color(0xFF91A0B5)))
        graphics.disableScissor()
    }
}

fun spotlightButton(label: String, x: Int, y: Int, width: Int, height: Int = 20, onPress: () -> Unit): SpotlightButton =
    SpotlightButton(x, y, width, height, Component.literal(label), onPress)

internal fun spotlightHints(graphics: GuiGraphicsExtractor, font: Font, width: Int, height: Int, text: String) {
    val lines = font.split(Component.literal(text), (width - 16).coerceAtLeast(1))
    graphics.enableScissor(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
    lines.forEachIndexed { index, line ->
        graphics.themeText(font, line, 8, height - 4 - (lines.size - index) * font.lineHeight, SpotlightTheme.color(0xFF9DADC3))
    }
    graphics.disableScissor()
}
