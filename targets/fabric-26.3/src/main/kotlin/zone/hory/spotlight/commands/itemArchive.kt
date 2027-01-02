package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.ui.ArchiveScreen
import net.minecraft.client.Minecraft
import net.minecraft.world.level.GameType

fun registerItemArchive() {
    registerCommand("item_archive", "Item archive", "Browse saved copies of modified items.", access = CommandAccess(gamemode = GameType.CREATIVE)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ArchiveScreen(client.gui.screen()))
    }
}
