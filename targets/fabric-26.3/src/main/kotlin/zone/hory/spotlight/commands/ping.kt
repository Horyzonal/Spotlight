package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.VisualPingScreen
import net.minecraft.client.Minecraft

internal fun registerPing() {
    registerCommand("ping", "Ping", "Show latency for online players.", unavailable = ::worldUnavailable) {
        worldUnavailable()?.let { error(it) }
        val client = Minecraft.getInstance()
        client.gui.setScreen(VisualPingScreen(client.gui.screen()))
    }
}
