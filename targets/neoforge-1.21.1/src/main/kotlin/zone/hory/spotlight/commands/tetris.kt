package zone.hory.spotlight.commands

import zone.hory.spotlight.ui.games.TetrisScreen
import net.minecraft.client.Minecraft

internal fun registerTetris() {
    registerCommand("tetris", "Tetris", "Arrows to move/rotate; Space to drop; P to pause.") {
        val client = Minecraft.getInstance()
        client.setScreen(TetrisScreen(client.screen))
    }
}
