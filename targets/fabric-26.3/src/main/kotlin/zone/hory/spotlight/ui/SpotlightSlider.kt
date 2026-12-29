package zone.hory.spotlight.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractSliderButton
import net.minecraft.network.chat.Component

internal fun spotlightSliderHandleOffset(width: Int, value: Double): Int =
    ((width - 8).coerceAtLeast(0) * value.coerceIn(0.0, 1.0)).toInt()

abstract class SpotlightSlider(x: Int, y: Int, width: Int, height: Int, label: Component, initialValue: Double) :
    AbstractSliderButton(x, y, width.coerceAtLeast(1), height.coerceAtLeast(1), label, initialValue) {
    private val hover = AnimFloat(120f)

    override fun extractWidgetRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        hover.animate(if (active && (isHovered || isFocused)) 1f else 0f)
        hover.tick()
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0f || width <= 0 || height <= 0) return
        fun fade(color: Int) = Anim.lerpColor(color and 0x00FFFFFF, color, a)
        fun color(base: Long, highlighted: Long) =
            fade(Anim.lerpColor(SpotlightTheme.color(base), SpotlightTheme.color(highlighted), hover.value))

        graphics.enableScissor(x, y, right, bottom)
        graphics.fill(x, y, right, bottom,
            if (active) color(0xFF161D29, 0xFF293F5B) else fade(SpotlightTheme.color(0xFF19202B)))
        graphics.outline(x, y, width, height, color(0xFF415877, 0xFF81B8FF))

        val inset = minOf(4, width / 2)
        val trackHeight = minOf(3, height)
        val trackY = y + (height - trackHeight) / 2
        val handleWidth = minOf(8, width)
        val handleX = x + spotlightSliderHandleOffset(width, value)
        graphics.fill(x + inset, trackY, right - inset, trackY + trackHeight, fade(SpotlightTheme.color(0xFF243146)))
        graphics.fill(x + inset, trackY, handleX + handleWidth / 2, trackY + trackHeight,
            if (active) color(0xFF415877, 0xFF81B8FF) else fade(SpotlightTheme.color(0xFF415877)))
        val handleInset = minOf(2, height / 2)
        graphics.fill(handleX, y + handleInset, handleX + handleWidth, bottom - handleInset,
            if (active) color(0xFF9DADC3, 0xFF81B8FF) else fade(SpotlightTheme.color(0xFF415877)))

        val font = Minecraft.getInstance().font
        val textWidth = (width - 8).coerceAtLeast(0)
        if (textWidth > 0) {
            val label = font.split(font.substrByWidth(catalogText(message), textWidth), Int.MAX_VALUE).firstOrNull()
            if (label != null) graphics.themeText(font, label, x + (width - font.width(label)) / 2,
                y + (height - font.lineHeight) / 2, fade(SpotlightTheme.color(if (active) 0xFFF2F5FC else 0xFF91A0B5)))
        }
        graphics.disableScissor()
    }
}
