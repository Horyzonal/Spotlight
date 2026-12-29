package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.ThemesScreen
import net.minecraft.client.Minecraft

internal fun registerThemes() {
    registerCommand("themes", "Themes", "Change, edit or create themes; Default and four Catppuccin presets", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ThemesScreen(client.gui.screen()))
    }
}
