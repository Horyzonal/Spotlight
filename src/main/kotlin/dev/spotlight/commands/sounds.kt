package dev.spotlight.commands

import dev.spotlight.platform.CommandAccess
import dev.spotlight.ui.SoundManagerScreen
import net.minecraft.client.Minecraft

internal fun registerSounds() {
    registerCommand("sound_manager", "Sounds", "Manage playing sounds stop instance or manually play", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(SoundManagerScreen(client.gui.screen()))
    }
}
