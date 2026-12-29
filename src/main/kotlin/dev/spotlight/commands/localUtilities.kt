package dev.spotlight.commands

import dev.spotlight.platform.CommandAccess
import dev.spotlight.platform.worldUnavailable
import dev.spotlight.ui.LocalUtilitiesScreen
import dev.spotlight.ui.LocalUtilitiesTab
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
