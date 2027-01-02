package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.ModsScreen
import net.minecraft.client.Minecraft

internal fun registerMods() {
    registerCommand("mods", "Installed mods", "Browse installed mods and available settings.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ModsScreen(client.gui.screen()))
    }
}
