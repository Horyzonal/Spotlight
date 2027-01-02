package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.SoundManagerScreen
import net.minecraft.client.Minecraft

internal fun registerSounds() {
    registerCommand("sound_manager", "Sounds", "Browse, preview, and stop sounds.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(SoundManagerScreen(client.gui.screen()))
    }
}
