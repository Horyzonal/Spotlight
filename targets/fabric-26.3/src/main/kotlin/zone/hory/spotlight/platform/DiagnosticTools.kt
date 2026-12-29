package zone.hory.spotlight.platform

import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/** Session-only restrictions; saved settings are never rewritten. */
internal object SafeMode {
    @Volatile var active = false
        private set
    fun toggle(): Boolean {
        active = !active
        ExtendedOptions.store?.cancelPreview()
        return active
    }
    fun blocked(commandId: String): Boolean = active && (commandId.startsWith("macro:") || commandId.startsWith("custom:"))
}

/** No command arguments, IDs, text, exception messages or locations enter these counters. */
internal object DiagnosticCounters {
    private var completed = 0L
    private var failures = 0L
    @Synchronized fun command(success: Boolean) { if (success) completed++ else failures++ }
    @Synchronized fun snapshot() = "Command executions: $completed completed / $failures failed (this session)"
}

internal fun performanceSnapshot(): String {
    val client = Minecraft.getInstance()
    val runtime = Runtime.getRuntime()
    val ticks = client.debugOverlay.tickTimeLogger
    val samples = (0 until ticks.size()).map {
        (ticks.get(it) - ticks.get(it, net.minecraft.util.debugchart.TpsDebugDimensions.IDLE.ordinal)).coerceAtLeast(0) / 1_000_000.0
    }
    val server = client.singleplayerServer
    return buildString {
        appendLine("FPS: ${client.fps}")
        appendLine("Last frame: ${"%.3f".format(java.util.Locale.ROOT, client.frameTimeNs / 1_000_000.0)} ms")
        appendLine("JVM heap: ${(runtime.totalMemory() - runtime.freeMemory()) / 1048576} / ${runtime.maxMemory() / 1048576} MiB used / maximum")
        if (server != null) appendLine("Integrated server average tick: ${server.averageTickTimeNanos / 1_000_000.0} ms")
        else if (samples.isNotEmpty()) appendLine("Server tick samples: ${samples.size}; mean ${samples.average()} ms")
        else appendLine("Server tick duration: unavailable (remote servers need to supply debug samples)")
        append("Read-only snapshot. Frame time is not an average; remote TPS is not inferred from FPS.")
    }
}

internal fun diagnosticSnapshot(): String = buildString {
    appendLine("Spotlight diagnostics · session counters")
    appendLine("Safe mode: ${SafeMode.active}")
    appendLine("Built-in/extension commands: ${Spotlight.commands.size}")
    appendLine(Spotlight.registryCacheSummary())
    appendLine(InventorySearchIndex.diagnosticSummary())
    appendLine(DiagnosticCounters.snapshot())
    appendLine(SearchDiagnostics.summary())
    append("Query text, command arguments and exception messages are not recorded here.")
}

internal fun diagnosticReportLines(modVersion: String, minecraftVersion: String, javaVersion: String,
    os: String, safeMode: Boolean, metrics: String): String {
    fun version(value: String): String = Regex("[0-9]+(?:\\.[0-9]+){0,3}").find(value)?.value ?: "unknown"
    val system = when {
        os.equals("Mac OS X", true) || os.equals("macOS", true) -> "macOS"
        os.startsWith("Windows", true) -> "Windows"
        os.equals("Linux", true) -> "Linux"
        else -> "Other"
    }
    return """Spotlight local diagnostic report
Privacy: no addresses, UUIDs, player/world names, paths, chat, queries, seeds, coordinates, inventories or notes.
Spotlight: ${version(modVersion)}
Minecraft: ${version(minecraftVersion)}
Java: ${version(javaVersion)}
OS: $system
Safe mode: $safeMode
$metrics
"""
}

internal fun writeDiagnosticReport(directory: Path, text: String): Path {
    val root = directory.toAbsolutePath()
    var current = root.root
    for (part in root) {
        current = current.resolve(part)
        require(!Files.isSymbolicLink(current)) { "Report path cannot contain symlinks" }
        if (Files.exists(current, NOFOLLOW_LINKS)) require(Files.isDirectory(current, NOFOLLOW_LINKS)) { "Invalid report directory" }
    }
    Files.createDirectories(root)
    val target = root.resolve("report-${UUID.randomUUID()}.txt")
    val temporary = Files.createTempFile(root, ".spotlight-report-", ".tmp")
    try {
        Files.writeString(temporary, text)
        FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        Files.move(temporary, target, ATOMIC_MOVE)
        FileChannel.open(root, READ, NOFOLLOW_LINKS).use { it.force(true) }
        return target
    } finally { Files.deleteIfExists(temporary) }
}

internal fun createDiagnosticReport(): Path {
    val loader = FabricLoader.getInstance()
    fun version(id: String) = loader.getModContainer(id).map { it.metadata.version.friendlyString }.orElse("unknown")
    val text = diagnosticReportLines(version("spotlight"), version("minecraft"), System.getProperty("java.version", "unknown"),
        System.getProperty("os.name", "unknown"), SafeMode.active, diagnosticSnapshot() + "\n\n" + performanceSnapshot())
    return writeDiagnosticReport(loader.configDir.resolve("spotlight/reports"), text)
}
