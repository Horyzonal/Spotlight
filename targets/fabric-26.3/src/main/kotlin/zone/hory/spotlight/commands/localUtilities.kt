package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.LocalUtilitiesScreen
import zone.hory.spotlight.ui.LocalUtilitiesTab
import net.minecraft.client.Minecraft

internal fun registerLocalUtilities() {
    for (tab in LocalUtilitiesTab.entries) {
        registerCommand(tab.command, tab.title, tab.description,
            access = CommandAccess(menuSafe = tab == LocalUtilitiesTab.SCREENSHOTS),
            unavailable = { if (tab == LocalUtilitiesTab.SCREENSHOTS) null else worldUnavailable() }) {
            val client = Minecraft.getInstance()
            client.gui.setScreen(LocalUtilitiesScreen(client.gui.screen(), tab))
        }
    }
}
