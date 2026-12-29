package dev.spotlight.commands

import dev.spotlight.platform.CreativeText
import dev.spotlight.platform.notifySpotlight

internal fun registerUnbreakable() {
    registerCommand("unbreakable", "Toggle unbreakable on held item", "Requires Creative; preserves other item data") {
        val enabled = CreativeText.toggleUnbreakable()
        notifySpotlight(if (enabled) "Unbreakable added to held item" else "Unbreakable removed from held item")
    }
}
