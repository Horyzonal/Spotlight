package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.AboutScreen
import net.minecraft.client.Minecraft

fun registerAbout() {
    registerCommand("about", "About Spotlight", "Made by Horyzon · website, source and mod homepage", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(AboutScreen(client.gui.screen()))
    }
}
