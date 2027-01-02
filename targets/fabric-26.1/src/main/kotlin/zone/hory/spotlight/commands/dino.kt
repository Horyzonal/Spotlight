package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.games.DinoScreen
import net.minecraft.client.Minecraft

internal fun registerDino() {
    registerCommand("dino", "Dino", "Space to jump; Down to duck; R to restart.") {
        val client = Minecraft.getInstance()
        client.setScreen(DinoScreen(client.screen))
    }
}
