package zone.hory.spotlight.ui.games

import com.mojang.blaze3d.platform.InputConstants
import zone.hory.spotlight.core.games.Game2048
import zone.hory.spotlight.ui.themeText
import zone.hory.spotlight.ui.SpotlightTheme
import zone.hory.spotlight.ui.spotlightButton
import zone.hory.spotlight.ui.catalogText
import zone.hory.spotlight.ui.menuBegin
import zone.hory.spotlight.ui.menuEnd
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import zone.hory.spotlight.ui.KeyEvent


class Game2048Screen(private val parent: Screen?) : Screen(catalogText("2048")) {
    private val game = Game2048(System.nanoTime())
    private val restartLabel = "Restart [R]"
    private val backLabel = "Back [Esc]"
    private val controls = "Arrows / WASD: slide · $restartLabel · $backLabel"
    private var controlLines = emptyList<net.minecraft.util.FormattedCharSequence>()
    private var headerKey = ""
    private var headerLines = emptyList<net.minecraft.util.FormattedCharSequence>()

    override fun isPauseScreen() = false

    override fun init() {
        controlLines = font.split(catalogText(controls), (width - 16).coerceAtLeast(1))
        val buttonWidth = minOf(140, ((width - 24) / 2).coerceAtLeast(1))
        val left = (width - buttonWidth * 2 - 8) / 2
        addRenderableWidget(spotlightButton(restartLabel, left, height - 28, buttonWidth) { game.restart() })
        addRenderableWidget(spotlightButton(backLabel, left + buttonWidth + 8, height - 28, buttonWidth) { onClose() })
    }

    override fun onClose() { minecraft!!.setScreen(parent) }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        val event = KeyEvent(keyCode, scanCode, modifiers)
        if (event.isEscape) { onClose(); return true }
        if (event.key() == InputConstants.KEY_R) { game.restart(); return true }
        val direction = when (event.key()) {
            InputConstants.KEY_LEFT, InputConstants.KEY_A -> Game2048.Direction.LEFT
            InputConstants.KEY_RIGHT, InputConstants.KEY_D -> Game2048.Direction.RIGHT
            InputConstants.KEY_UP, InputConstants.KEY_W -> Game2048.Direction.UP
            InputConstants.KEY_DOWN, InputConstants.KEY_S -> Game2048.Direction.DOWN
            else -> null
        }
        if (direction != null) { game.move(direction); return true }
        return super.keyPressed(event.key(), event.scancode(), event.modifiers())
    }

    override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        super.renderBackground(graphics, mouseX, mouseY, delta)
        graphics.fill(0, 0, width, height, SpotlightTheme.color(0xF0101722))
        menuBegin(graphics)
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        super.render(graphics, mouseX, mouseY, delta)
        graphics.enableScissor(0, 0, width.coerceAtLeast(1), (height - 32).coerceAtLeast(1))
        val status = when {
            game.gameOver -> if (game.won) "2048 reached · Game over" else "Game over"
            game.won -> "2048 reached · Keep playing!"
            else -> "Merge matching tiles to reach 2048"
        }
        val headerText = "2048 · Score: ${game.score}\n$status"
        val key = "$headerText|$width"
        if (key != headerKey) {
            headerKey = key
            headerLines = font.split(catalogText(headerText), (width - 16).coerceAtLeast(1))
        }
        val header = headerLines
        header.forEachIndexed { i, line -> graphics.themeText(font, line, 8, 8 + i * font.lineHeight, SpotlightTheme.color(0xFFF2F5FC)) }
        val top = 16 + header.size * font.lineHeight
        val hintHeight = controlLines.size * font.lineHeight
        val bottom = height - 40 - hintHeight
        val cell = minOf((width - 16) / 4, (bottom - top) / 4, 76)
        if (cell >= 28) {
            val left = (width - cell * 4) / 2
            val board = game.board
            board.forEachIndexed { index, value ->
                val x = left + index % 4 * cell
                val y = top + index / 4 * cell
                val background = when {
                    value == 0 -> 0xFF19202B
                    value < 16 -> 0xFF22334B
                    value < 128 -> 0xFF293F5B
                    else -> 0xFF415877
                }
                graphics.fill(x + 1, y + 1, x + cell - 1, y + cell - 1, SpotlightTheme.color(background))
                if (value != 0) {
                    val text = value.toString()
                    graphics.themeText(font, catalogText(text), x + (cell - font.width(catalogText(text))) / 2, y + (cell - font.lineHeight) / 2,
                        SpotlightTheme.color(if (value >= 2048) 0xFFFFD27D else 0xFFF2F5FC))
                }
            }
        } else graphics.themeText(font, catalogText("Enlarge window to show board"), 8, top, SpotlightTheme.color(0xFF9DADC3))
        graphics.disableScissor()
        val hints = controlLines
                hints.forEachIndexed { i, line ->
                    graphics.themeText(font, line, 8, height - 36 - (hints.size - i) * font.lineHeight, SpotlightTheme.color(0xFF9DADC3))
                }
        menuEnd(graphics)
    }
}
