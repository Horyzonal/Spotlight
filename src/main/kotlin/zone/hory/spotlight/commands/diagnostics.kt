package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.platform.SafeMode
import zone.hory.spotlight.platform.createDiagnosticReport
import zone.hory.spotlight.platform.diagnosticSnapshot
import zone.hory.spotlight.platform.notifySpotlight
import zone.hory.spotlight.platform.performanceSnapshot
import zone.hory.spotlight.ui.DiagnosticsScreen
import net.minecraft.client.Minecraft

internal fun registerDiagnostics() {
    registerCommand("performance", "Performance", "Show FPS, frame time, memory, and available server timings.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(DiagnosticsScreen(client.gui.screen(), "Performance", ::performanceSnapshot))
    }
    registerCommand("diagnostics", "Spotlight diagnostics", "Show search timings, cache sizes, and failures; no query text.", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(DiagnosticsScreen(client.gui.screen(), "Spotlight diagnostics", ::diagnosticSnapshot))
    }
    registerCommand("report", "Create diagnostic report", "Save a privacy-scrubbed local report.", access = CommandAccess(menuSafe = true)) {
        val path = createDiagnosticReport()
        notifySpotlight("Saved ${path.fileName} in config/spotlight/reports")
    }
    registerCommand("safe_mode", "Toggle safe mode", "Temporarily use the default theme and disable macros, custom commands, and option overrides.", access = CommandAccess(menuSafe = true)) {
        val enabled = SafeMode.toggle()
        notifySpotlight(if (enabled) "Safe mode enabled for this session; saved configurations unchanged" else "Safe mode disabled; saved customizations restored")
    }
}
