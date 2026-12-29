package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.MusicPlayerScreen
import net.minecraft.client.Minecraft

internal fun registerMusic() {
    registerCommand("music_player", "Music player", "Search loaded Minecraft music and loop selected track client-side", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(MusicPlayerScreen(client.gui.screen()))
    }
}
