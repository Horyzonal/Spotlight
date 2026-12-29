package zone.hory.spotlight.ui

import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack

/** Native rendering entry points; no GL state or replacement tooltip renderer. */
internal object RenderCompat {
    inline fun <T> scissor(g: GuiGraphics, left: Int, top: Int, right: Int, bottom: Int, draw: () -> T): T {
        g.enableScissor(left, top, maxOf(left, right), maxOf(top, bottom))
        try { return draw() } finally { g.disableScissor() }
    }

    inline fun <T> pose(g: GuiGraphics, x: Float = 0f, y: Float = 0f, draw: () -> T): T {
        g.pose().pushPose()
        try {
            g.pose().translate(x, y, 0f)
            return draw()
        } finally { g.pose().popPose() }
    }

    inline fun <T> transparency(widget: AbstractWidget, alpha: Float, previousAlpha: Float, draw: () -> T): T {
        require(alpha.isFinite() && alpha in 0f..1f && previousAlpha.isFinite() && previousAlpha in 0f..1f)
        widget.setAlpha(alpha)
        try { return draw() } finally { widget.setAlpha(previousAlpha) }
    }

    fun outline(g: GuiGraphics, x: Int, y: Int, width: Int, height: Int, color: Int) =
        g.renderOutline(x, y, width, height, color)

    fun tooltip(g: GuiGraphics, font: Font, text: Component, x: Int, y: Int) =
        g.renderTooltip(font, text, x, y)

    fun tooltip(g: GuiGraphics, font: Font, stack: ItemStack, x: Int, y: Int) =
        g.renderTooltip(font, stack, x, y)

    fun init(screen: Screen, width: Int, height: Int) = screen.init(net.minecraft.client.Minecraft.getInstance(), width, height)

    @Suppress("UNUSED_PARAMETER")
    fun render(screen: Screen, g: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) =
        screen.render(g, mouseX, mouseY, delta)
}

/** Keep MenuEntrance's recursive depth guard, including loader-specific pose behavior. */
internal inline fun <T> Screen.menuFrame(g: GuiGraphics, draw: () -> T): T {
    menuBegin(g)
    try { return draw() } finally { menuEnd(g) }
}
