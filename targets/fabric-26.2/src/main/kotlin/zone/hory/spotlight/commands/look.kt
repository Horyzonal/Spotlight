package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.LookScreen
import net.minecraft.client.Minecraft

internal fun registerLook() {
    registerCommand("look", "Look", "Face saved locations, exact coordinates, player heads or exact directions", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(LookScreen(client.gui.screen()))
    }
}
