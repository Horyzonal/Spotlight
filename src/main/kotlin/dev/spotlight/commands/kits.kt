package dev.spotlight.commands

import dev.spotlight.platform.CommandAccess
import dev.spotlight.platform.worldUnavailable
import dev.spotlight.ui.KitScreen
import net.minecraft.client.Minecraft
import net.minecraft.world.level.GameType

fun registerKits() {
    registerCommand("kits", "Saved kits", "Save inventory copies, preview, obtain in Creative; bind kit commands in hotkeys", unavailable = ::worldUnavailable, access = CommandAccess(gamemode = GameType.CREATIVE)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(KitScreen(client.gui.screen()))
    }
}
