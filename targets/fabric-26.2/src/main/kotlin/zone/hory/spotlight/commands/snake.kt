package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.games.SnakeScreen
import net.minecraft.client.Minecraft

internal fun registerSnake() {
    registerCommand("snake", "Snake", "Arrows/WASD to move; P to pause; R to restart.") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(SnakeScreen(client.gui.screen()))
    }
}
