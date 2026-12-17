package dev.spotlight.ui

import dev.spotlight.platform.SpotlightClipboard

class ClipboardHistoryScreen(parent: net.minecraft.client.gui.screens.Screen? = null) : StorageScreen(parent, "Spotlight clipboard history") {
    override fun build() {
        row("Back", "Clear history") { if (it == 0) onClose() else { SpotlightClipboard.history().clear(); rebuild() } }
        val entries = SpotlightClipboard.history().list()
        if (entries.isEmpty()) {
            text(if (dev.spotlight.platform.Spotlight.spotlightSettings?.retainClipboardHistory == true)
                "No Spotlight copies yet. Copy coordinates, UUIDs, item IDs, or text exports."
            else "History is off. Enable Retain Spotlight clipboard history in Spotlight settings.")
        }
        entries.forEach { entry ->
            text("${java.time.Instant.ofEpochMilli(entry.createdMs)} · ${entry.value.take(200)}")
            row("Copy") {
                dev.spotlight.platform.SpotlightClipboard.copy(entry.value)
                dev.spotlight.platform.notifySpotlight("Copied clipboard history entry")
            }
        }
    }
}
