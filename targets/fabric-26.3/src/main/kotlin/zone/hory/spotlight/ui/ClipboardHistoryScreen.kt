package zone.hory.spotlight.ui

import zone.hory.spotlight.platform.SpotlightClipboard

class ClipboardHistoryScreen(parent: net.minecraft.client.gui.screens.Screen? = null) : StorageScreen(parent, "Spotlight clipboard history") {
    override fun build() {
        row("Back", "Clear history") {
            if (it == 0) onClose() else try {
                SpotlightClipboard.history().clear()
                notice = "Clipboard history cleared"
                rebuild()
            } catch (failure: Exception) {
                notice = "Could not clear clipboard history: ${failure.message ?: failure.javaClass.simpleName}"
            }
        }
        SpotlightClipboard.history().error?.let(::text)
        val entries = SpotlightClipboard.history().list()
        if (entries.isEmpty()) {
            text(if (zone.hory.spotlight.platform.Spotlight.spotlightSettings?.retainClipboardHistory == true)
                "No Spotlight copies yet. Copy coordinates, UUIDs, item IDs, or text exports."
            else "History is off. Enable Retain Spotlight clipboard history in Spotlight settings.")
        }
        entries.forEach { entry ->
            text("${java.time.Instant.ofEpochMilli(entry.createdMs)} · ${entry.value.take(200)}")
            row("Copy") {
                zone.hory.spotlight.platform.SpotlightClipboard.copy(entry.value)
                zone.hory.spotlight.platform.notifySpotlight("Copied clipboard history entry")
            }
        }
    }
}
