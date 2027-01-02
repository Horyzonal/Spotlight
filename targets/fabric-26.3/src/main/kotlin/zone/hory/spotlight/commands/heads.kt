package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.HeadDatabaseScreen
import zone.hory.spotlight.ui.PlayerSkullScreen
import net.minecraft.client.Minecraft

fun registerHeads() {
    registerCommand("head_database", "Head database", "Search the Minecraft Heads online catalog.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(HeadDatabaseScreen(client.gui.screen()))
    }
    registerCommand("server_heads", "Server heads", "Browse heads from player data visible to your client.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(HeadDatabaseScreen(client.gui.screen(), online = false))
    }
    registerCommand("player_skull", "Get player skull", "Get a player head by name or UUID; offline lookups contact Mojang.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(PlayerSkullScreen(client.gui.screen()))
    }
}
