package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CreativeText
import zone.hory.spotlight.platform.notifySpotlight

internal fun registerUnbreakable() {
    registerCommand("unbreakable", "Toggle unbreakable on held item", "Requires Creative; preserves other item data") {
        val enabled = CreativeText.toggleUnbreakable()
        notifySpotlight(if (enabled) "Unbreakable added to held item" else "Unbreakable removed from held item")
    }
}
