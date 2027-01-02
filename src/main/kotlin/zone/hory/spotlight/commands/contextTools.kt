package zone.hory.spotlight.commands

import net.minecraft.client.Minecraft
import zone.hory.spotlight.platform.ContextTools
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.ContextToolsScreen

internal fun registerContextTools() {
    registerCommand("compare_items", "Compare items", "Compare held, inventory, or default items without changing them.",
        unavailable = { worldUnavailable() }) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(ContextToolsScreen(client.gui.screen()))
    }
    registerCommand("measure", "Measure two blocks", "Select two blocks; copy distance and dimensions automatically.",
        unavailable = { worldUnavailable() }) {
        ContextTools.startMeasurement()
    }
    registerCommand("measure_swap", "Swap measurement A/B", "Reverse the measured direction; keep distance and bounds.",
        unavailable = { worldUnavailable() ?: ContextTools.resultUnavailable() }) { ContextTools.swap() }
    registerCommand("measure_change_a", "Change measurement A", "Replace the first point; keep the second.",
        unavailable = { worldUnavailable() ?: ContextTools.resultUnavailable() }) { ContextTools.changeA() }
    registerCommand("measure_change_b", "Change measurement B", "Replace the second point; keep the first.",
        unavailable = { worldUnavailable() ?: ContextTools.resultUnavailable() }) { ContextTools.changeB() }
    registerCommand("measure_copy", "Copy measurement", "Copy both points, distances, dimensions, and volume.",
        unavailable = { worldUnavailable() ?: ContextTools.resultUnavailable() }) { ContextTools.copy() }
}
