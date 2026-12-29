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
    registerCommand("performance", "Performance", "Read-only FPS, frame time, JVM heap and available server tick samples", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(DiagnosticsScreen(client.gui.screen(), "Performance", ::performanceSnapshot))
    }
    registerCommand("diagnostics", "Spotlight diagnostics", "Session search latency, cache counts and command failures; no query text", access = CommandAccess(menuSafe = true)) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(DiagnosticsScreen(client.gui.screen(), "Spotlight diagnostics", ::diagnosticSnapshot))
    }
    registerCommand("report", "Create diagnostic report", "Save a privacy-scrubbed local report under config/spotlight/reports; no upload", access = CommandAccess(menuSafe = true)) {
        val path = createDiagnosticReport()
        notifySpotlight("Saved ${path.fileName} in config/spotlight/reports; nothing uploaded")
    }
    registerCommand("safe_mode", "Toggle safe mode", "Session-only default theme; disable macros, custom commands and extended option overrides", access = CommandAccess(menuSafe = true)) {
        val enabled = SafeMode.toggle()
        notifySpotlight(if (enabled) "Safe mode enabled for this session; saved configurations unchanged" else "Safe mode disabled; saved customizations restored")
    }
}
