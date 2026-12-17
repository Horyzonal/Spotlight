package dev.spotlight.platform

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Properties

internal data class ClipboardEntry(val value: String, val createdMs: Long)

internal class ClipboardHistory(private val path: Path, private val enabled: () -> Boolean) {
    private val entries = mutableListOf<ClipboardEntry>()

    init { load() }

    @Synchronized fun addSpotlightCopy(value: String) {
        if (!enabled() || value.isBlank() || value.length > 16_384) return
        entries.removeAll { it.value == value }
        entries.add(0, ClipboardEntry(value, System.currentTimeMillis()))
        if (entries.size > 50) entries.subList(50, entries.size).clear()
        save()
    }

    @Synchronized fun list(): List<ClipboardEntry> = entries.toList()

    @Synchronized fun clear() {
        entries.clear()
        Files.deleteIfExists(path)
    }

    private fun load() {
        if (!enabled() || !Files.exists(path)) return
        require(Files.size(path) <= 1_048_576) { "Clipboard history file too large" }
        val properties = Properties()
        Files.newInputStream(path).use(properties::load)
        val count = properties.getProperty("count")?.toIntOrNull()?.coerceIn(0, 50) ?: 0
        repeat(count) { i ->
            val value = properties.getProperty("entry.$i.value") ?: return@repeat
            if (value.length <= 16_384) entries += ClipboardEntry(value, properties.getProperty("entry.$i.time")?.toLongOrNull() ?: 0)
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
