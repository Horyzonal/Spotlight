package zone.hory.spotlight.ui

import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import java.util.WeakHashMap

internal class MenuEntrance {
    private val entrance = ScreenEntrance()
    private var pushed = false
    private var depth = 0

    fun begin(g: GuiGraphics) {
        depth++
        if (depth > 1) return
        entrance.tick()
        if (entrance.alpha >= 1f && entrance.offsetY == 0f) return
        pushed = true
        SpotlightTheme.setEntranceAlpha(entrance.alpha)
        g.pose().pushPose()
        g.pose().translate(0f, entrance.offsetY, 0f)
    }

    fun end(g: GuiGraphics) {
        if (depth > 1) { depth--; return }
        depth = 0
        if (!pushed) return
        pushed = false
        g.pose().popPose()
        SpotlightTheme.setEntranceAlpha(1f)
    }
}

private val menuEntrances = WeakHashMap<Screen, MenuEntrance>()

internal fun Screen.menuBegin(g: GuiGraphics) = menuEntrances.getOrPut(this) { MenuEntrance() }.begin(g)

internal fun Screen.menuEnd(g: GuiGraphics) { menuEntrances[this]?.end(g) }
