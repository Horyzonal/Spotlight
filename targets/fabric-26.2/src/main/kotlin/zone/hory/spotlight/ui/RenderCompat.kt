package zone.hory.spotlight.ui

import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack

/** Native rendering entry points; no GL state or replacement tooltip renderer. */
internal object RenderCompat {
    inline fun <T> scissor(g: GuiGraphicsExtractor, left: Int, top: Int, right: Int, bottom: Int, draw: () -> T): T {
        g.enableScissor(left, top, maxOf(left, right), maxOf(top, bottom))
        try { return draw() } finally { g.disableScissor() }
    }

    inline fun <T> pose(g: GuiGraphicsExtractor, x: Float = 0f, y: Float = 0f, draw: () -> T): T {
        g.pose().pushMatrix()
        try {
            g.pose().translate(x, y)
            return draw()
        } finally { g.pose().popMatrix() }
    }

    inline fun <T> transparency(widget: AbstractWidget, alpha: Float, previousAlpha: Float, draw: () -> T): T {
        require(alpha.isFinite() && alpha in 0f..1f && previousAlpha.isFinite() && previousAlpha in 0f..1f)
        widget.setAlpha(alpha)
        try { return draw() } finally { widget.setAlpha(previousAlpha) }
    }

    fun outline(g: GuiGraphicsExtractor, x: Int, y: Int, width: Int, height: Int, color: Int) =
        g.outline(x, y, width, height, color)

    fun tooltip(g: GuiGraphicsExtractor, font: Font, text: Component, x: Int, y: Int) =
        g.setTooltipForNextFrame(font, text, x, y)

    fun tooltip(g: GuiGraphicsExtractor, font: Font, stack: ItemStack, x: Int, y: Int) =
        g.setTooltipForNextFrame(font, stack, x, y)

    fun init(screen: Screen, width: Int, height: Int) = screen.init(width, height)

    @Suppress("UNUSED_PARAMETER")
    fun render(screen: Screen, g: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) =
        screen.extractRenderState(g, mouseX, mouseY, delta)
}

/** Keep MenuEntrance's recursive depth guard, including loader-specific pose behavior. */
internal inline fun <T> Screen.menuFrame(g: GuiGraphicsExtractor, draw: () -> T): T {
    menuBegin(g)
    try { return draw() } finally { menuEnd(g) }
}
