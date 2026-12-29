package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.CurrentSongScreen
import net.minecraft.client.Minecraft

internal fun registerCurrentSong() {
    registerCommand("current_song", "Current song", "Now playing with generated artwork; pause, resume or stop current music", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(CurrentSongScreen(client.gui.screen()))
    }
}
