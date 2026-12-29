package zone.hory.spotlight.ui

import zone.hory.spotlight.commands.Smelter
import zone.hory.spotlight.commands.smeltTicks
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal data class FurnaceCalculatorLayout(
    val left: Int,
    val top: Int,
    val controlWidth: Int,
    val panelHeight: Int,
) {
    companion object {
        fun calculate(width: Int, height: Int): FurnaceCalculatorLayout {
            val margin = 12
            return FurnaceCalculatorLayout(margin, margin, (width - margin * 2).coerceAtLeast(1), (height - margin * 2).coerceAtLeast(1))
        }
    }
}

class FurnaceCalculatorScreen(private val parent: Screen?) : Screen(Component.literal("Smelting time")) {
    private lateinit var amount: EditBox
    private var furnace = Smelter.FURNACE

    override fun isPauseScreen() = false

    override fun init() {
        val layout = FurnaceCalculatorLayout.calculate(width, height)
        val x = layout.left
        val y = layout.top
        val w = layout.controlWidth
        amount = addRenderableWidget(SpotlightEditBox(font, x, y + 28, w, 20, Component.literal("Quantity"))).also { it.setMaxLength(16); it.value = "1" }
        addRenderableWidget(catalogButton("Smelt with: ${furnace.label}", x, y + 54, w) {
            furnace = Smelter.entries[(furnace.ordinal + 1) % Smelter.entries.size]
            rebuildWidgets()
        })
        addRenderableWidget(catalogButton("Calculate time", x, y + 84, w) { estimate() })
        addRenderableWidget(catalogButton("Back", x, y + 110, w) { onClose() })
    }

    private fun estimate() {
        val count = amount.value.toIntOrNull()?.coerceIn(0, 1_000_000) ?: return
        val ticks = smeltTicks(count, furnace)
        val seconds = ticks / 20
        zone.hory.spotlight.platform.reportDebug("Smelting time", "$count items in ${furnace.label}: $ticks ticks (${seconds / 60}m ${seconds % 60}s)")
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, delta: Float) {
        graphics.fill(0, 0, width, height, 0xF0101722.toInt())
        val layout = FurnaceCalculatorLayout.calculate(width, height)
        val x = layout.left
        val y = layout.top
        val w = layout.controlWidth
        graphics.fill(x, y, x + w, y + layout.panelHeight, 0xFF202A39.toInt())
        super.extractRenderState(graphics, mouseX, mouseY, delta)
        graphics.text(font, Component.literal("FURNACE · PROCESSING"), x + 8, y + 8, 0xFFF2F5FC.toInt(), false)
        val count = amount.value.toIntOrNull()?.coerceIn(0, 1_000_000) ?: 0
        val summary = "${furnace.label}: ${smeltTicks(count, furnace)} ticks · ${count * furnace.ticks / 20}s"
        font.split(Component.literal(summary), (w - 16).coerceAtLeast(1)).forEachIndexed { line, text ->
            graphics.text(font, text, x + 8, y + 146 + line * 11, 0xFF9DADC3.toInt(), false)
        }
    }

    override fun onClose() { minecraft.gui.setScreen(parent) }
}
