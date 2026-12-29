package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.CloneScreen
import net.minecraft.client.Minecraft

internal fun registerClone() {
    registerCommand("clone", "clone", "Choose clone mask and behavior, then select source corners and destination",
        unavailable = { regionCommandUnavailable("clone") }, access = CommandAccess(minPermission = 2)) {
        regionCommandUnavailable("clone")?.let { error(it) }
        val client = Minecraft.getInstance()
        client.gui.setScreen(CloneScreen(client.gui.screen()))
    }
}
