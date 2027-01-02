package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.UuidScreen
import net.minecraft.client.Minecraft

internal fun registerUuid() {
    registerCommand("uuid", "uuid", "Copy an online player’s or loaded entity’s UUID.", unavailable = ::worldUnavailable) {
        worldUnavailable()?.let { error(it) }
        val client = Minecraft.getInstance()
        client.gui.setScreen(UuidScreen(client.gui.screen()))
    }
}
