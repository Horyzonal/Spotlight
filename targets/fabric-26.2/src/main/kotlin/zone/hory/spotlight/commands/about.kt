package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.AboutScreen
import net.minecraft.client.Minecraft

fun registerAbout() {
    registerCommand("about", "About Spotlight", "View credits, website, and source code.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(AboutScreen(client.gui.screen()))
    }
}
