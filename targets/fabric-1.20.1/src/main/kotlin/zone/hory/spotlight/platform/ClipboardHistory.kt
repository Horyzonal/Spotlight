package zone.hory.spotlight.platform

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Properties
import org.slf4j.LoggerFactory

internal data class ClipboardEntry(val value: String, val createdMs: Long)

internal class ClipboardHistory(private val path: Path, private val enabled: () -> Boolean) {
    private val entries = mutableListOf<ClipboardEntry>()
    @Volatile var error: String? = null
        private set
    private val logger = LoggerFactory.getLogger("spotlight.clipboard-history")
    private var persistenceAvailable = true

    init { load() }

    @Synchronized fun addSpotlightCopy(value: String) {
        if (!enabled() || value.isBlank() || value.length > 16_384) return
        entries.removeAll { it.value == value }
        entries.add(0, ClipboardEntry(value, System.currentTimeMillis()))
        if (entries.size > 50) entries.subList(50, entries.size).clear()
        if (!persistenceAvailable) return
        try {
            save()
            error = null
        } catch (failure: Exception) {
            error = "History not saved: ${failure.message ?: failure.javaClass.simpleName}"
            logger.warn("Cannot save Spotlight clipboard history; clipboard copy still succeeded", failure)
        }
    }

    @Synchronized fun list(): List<ClipboardEntry> = entries.toList()

    @Synchronized fun clear() {
        Files.deleteIfExists(path)
        entries.clear()
        persistenceAvailable = true
        error = null
    }

    private fun load() {
        if (!enabled() || !Files.exists(path)) return
        try {
            require(Files.size(path) <= 1_048_576) { "Clipboard history file too large" }
            val properties = Properties()
            Files.newInputStream(path).use(properties::load)
            val count = properties.getProperty("count")?.toIntOrNull()
                ?: throw IllegalArgumentException("Clipboard history count is invalid")
            require(count in 0..50) { "Clipboard history count outside 0..50" }
            repeat(count) { i ->
                val value = properties.getProperty("entry.$i.value")
                    ?: throw IllegalArgumentException("Clipboard history entry $i is missing")
                require(value.length <= 16_384) { "Clipboard history entry $i too large" }
                entries += ClipboardEntry(value, properties.getProperty("entry.$i.time")?.toLongOrNull() ?: 0)
            }
        } catch (failure: Exception) {
            entries.clear()
            persistenceAvailable = false
            error = "History could not be loaded; original file preserved: ${failure.message ?: failure.javaClass.simpleName}"
            logger.warn("Cannot load Spotlight clipboard history; preserving original file", failure)
        }
    }

    private fun save() {
        val properties = Properties()
        properties.setProperty("count", entries.size.toString())
        entries.forEachIndexed { i, entry ->
            properties.setProperty("entry.$i.value", entry.value)
            properties.setProperty("entry.$i.time", entry.createdMs.toString())
        }
        val directory = path.toAbsolutePath().parent
        Files.createDirectories(directory)
        val temporary = Files.createTempFile(directory, "clipboard-history-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { properties.store(it, "Spotlight local clipboard history") }
            Files.move(temporary, path.toAbsolutePath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temporary) }
    }
}

internal object SpotlightClipboard {
    private val history by lazy {
        val directory = net.fabricmc.loader.api.FabricLoader.getInstance().configDir.resolve("spotlight")
        ClipboardHistory(directory.resolve("clipboard-history.properties")) {
            Spotlight.spotlightSettings?.retainClipboardHistory == true
        }
    }

    fun copy(value: String) {
        net.minecraft.client.Minecraft.getInstance().keyboardHandler.clipboard = value
        history.addSpotlightCopy(value)
    }

    fun history() = history
}
