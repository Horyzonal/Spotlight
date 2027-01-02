package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.CustomCommandsScreen
import zone.hory.spotlight.ui.SpotlightSettingsScreen
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.gui.screens.options.OptionsScreen

internal fun registerSettings() {
    registerCommand("settings", "Settings", "Configure Spotlight.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(SpotlightSettingsScreen(client.gui.screen()))
    }
    registerCommand("custom_commands", "Custom command bundles", "Enable, reload, or remove installed command bundles.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(CustomCommandsScreen(client.gui.screen()))
    }
    registerCommand("minecraft_settings", "Minecraft settings", "Open Minecraft settings.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        val parent = client.gui.screen() ?: if (client.level == null) TitleScreen() else PauseScreen(false)
        client.gui.setScreen(OptionsScreen(parent, client.options, client.level != null))
    }
}
