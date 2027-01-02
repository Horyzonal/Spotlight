package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.WikiScreen
import net.minecraft.client.Minecraft

internal fun registerWiki() {
    registerCommand("wiki", "Minecraft Wiki", "Search Minecraft Wiki online; sends your search terms to minecraft.wiki.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(WikiScreen(client.gui.screen()))
    }
}
