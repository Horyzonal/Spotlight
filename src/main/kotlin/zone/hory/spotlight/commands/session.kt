package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import net.minecraft.client.Minecraft
import zone.hory.spotlight.ui.ConfirmSpotlightScreen
import net.minecraft.client.gui.screens.TitleScreen
import zone.hory.spotlight.ui.SavedServersScreen

internal fun registerSession() {
    registerCommand("join_server", "Join server", "Browse saved servers and connection status.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(SavedServersScreen(client.gui.screen() ?: TitleScreen()))
    }
    registerCommand("shutdown", "Shutdown Minecraft", "Quit after confirmation.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        val parent = client.gui.screen()
        client.gui.setScreen(ConfirmSpotlightScreen(parent ?: TitleScreen(), "Quit Minecraft?", "Minecraft will close.", "Quit Minecraft") {
            client.stop()
        })
    }
}
