package zone.hory.spotlight.commands

import net.minecraft.client.Minecraft
import zone.hory.spotlight.ui.confirmSpotlightLink
import java.net.URI

internal fun registerCatalog() {
    registerCommand("extensions_catalog", "Browse NeoForge extensions", "Open the Modrinth NeoForge catalog in your browser.") {
        val client = Minecraft.getInstance()
        confirmSpotlightLink(client.screen ?: net.minecraft.client.gui.screens.TitleScreen(), URI.create("https://modrinth.com/mods?g=categories:neoforge"))
    }
}
