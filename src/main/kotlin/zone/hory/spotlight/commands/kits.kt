package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.KitScreen
import net.minecraft.client.Minecraft
import net.minecraft.world.level.GameType

fun registerKits() {
    registerCommand("kits", "Saved kits", "Save inventory copies, preview, obtain in Creative; bind kit commands in hotkeys", unavailable = ::worldUnavailable, access = CommandAccess(gamemode = GameType.CREATIVE)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(KitScreen(client.gui.screen()))
    }
}
