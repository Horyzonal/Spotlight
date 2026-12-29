package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.games.SnakeScreen
import net.minecraft.client.Minecraft

internal fun registerSnake() {
    registerCommand("snake", "Snake", "Minigame · arrows/WASD · R restart · P pause") {
        val client = Minecraft.getInstance()
        client.gui.setScreen(SnakeScreen(client.gui.screen()))
    }
}
