package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.games.DinoScreen
import net.minecraft.client.Minecraft

internal fun registerDino() {
    registerCommand("dino", "Dino", "Offline-style runner minigame · Space jump · Down duck · R restart") {
        val client = Minecraft.getInstance()
        client.setScreen(DinoScreen(client.screen))
    }
}
