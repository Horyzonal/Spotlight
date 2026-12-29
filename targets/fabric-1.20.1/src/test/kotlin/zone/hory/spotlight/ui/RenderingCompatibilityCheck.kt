package zone.hory.spotlight.ui

import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

object RenderingCompatibilityCheck {
    @JvmStatic fun main(args: Array<String>) {
        ScreenSmokeCheck.fixture {
            val g = RecordingGraphics.create()
            val original = org.joml.Matrix4f(g.pose().last().pose())
            val failure = IllegalStateException("draw failure")
            check(runCatching {
                RenderCompat.pose(g, 4f, 7f) {
                    RenderCompat.pose(g, -2f, 3f) { throw failure }
                }
            }.exceptionOrNull() === failure)
            check(g.pose().last().pose() == original)
            check(runCatching {
                RenderCompat.scissor(g, 0, 0, 100, 100) {
                    RenderCompat.scissor(g, 10, 10, 40, 40) { throw failure }
                }
            }.exceptionOrNull() === failure)
            check(g.clipDepth == 0 && g.maxClipDepth == 2)
            val widget = catalogButton("alpha", 0, 0, 40) {}
            check(runCatching {
                RenderCompat.transparency(widget, .25f, 1f) {
                    RenderCompat.transparency(widget, .5f, .25f) { throw failure }
                }
            }.exceptionOrNull() === failure)
            val alpha = net.minecraft.client.gui.components.AbstractWidget::class.java.getDeclaredField("alpha")
                .apply { isAccessible = true }
            check(alpha.getFloat(widget) == 1f)
            check(runCatching { RenderCompat.transparency(widget, Float.NaN, 1f) {} }.isFailure)
            val screen = object : Screen(Component.literal("recursive menu")) {}
            check(runCatching {
                screen.menuFrame(g) { screen.menuFrame(g) { throw failure } }
            }.exceptionOrNull() === failure)
            check(g.pose().last().pose() == original)
            check(SpotlightTheme.color(0xFFFFFFFF) == -1)
            screen.menuFrame(g) {}
            check(g.pose().last().pose() == original)
            RenderCompat.outline(g, 1, 2, 30, 40, -1)
            check(g.outlines == 1)
            val font = net.minecraft.client.Minecraft.getInstance().font
            RenderCompat.tooltip(g, font, Component.literal("tooltip"), 1, 2)
            RenderCompat.tooltip(g, font, net.minecraft.world.item.ItemStack.EMPTY, 1, 2)
            check(g.tooltips == 2)
            RenderCompat.scissor(g, 20, 30, 10, 5) { check(g.clipDepth == 1) }
            check(g.clipDepth == 0)
        }
        println("Rendering compatibility checks passed (headless recording; no GPU)")
    }
}
