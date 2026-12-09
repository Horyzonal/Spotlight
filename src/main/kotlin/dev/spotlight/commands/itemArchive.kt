package dev.spotlight.commands

import dev.spotlight.platform.CommandAccess
import dev.spotlight.ui.ArchiveScreen
import net.minecraft.client.Minecraft
import net.minecraft.world.level.GameType

fun registerItemArchive() {
    registerCommand("item_archive", "Item archive", "Observed stacks with modified components; raw registry data preserved", access = CommandAccess(gamemode = GameType.CREATIVE)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ArchiveScreen(client.gui.screen()))
    }
}
