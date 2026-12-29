package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.TitleScreen
import zone.hory.spotlight.ui.SavedServersScreen
import net.minecraft.network.chat.Component

internal fun registerSession() {
    registerCommand("join_server", "Join server", "Browse saved servers and their status", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.setScreen(SavedServersScreen(client.screen ?: TitleScreen()))
    }
    registerCommand("shutdown", "Shutdown Minecraft", "Quit Minecraft after confirmation", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        val parent = client.screen
        client.setScreen(ConfirmScreen({ confirmed ->
            if (confirmed) client.stop() else client.setScreen(parent)
        }, Component.literal("Quit Minecraft?"), Component.literal("Minecraft will close.")))
    }
}
