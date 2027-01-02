package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CreativeText
import zone.hory.spotlight.platform.notifySpotlight

internal fun registerUnbreakable() {
    fun unavailable(): String? = zone.hory.spotlight.platform.worldUnavailable() ?: run {
        val player = requireNotNull(net.minecraft.client.Minecraft.getInstance().player)
        if (!player.abilities.instabuild) "Creative mode required" else itemActionUnavailable(player.mainHandItem, "unbreakable")
    }
    registerCommand("unbreakable", "Toggle unbreakable on held item", "Prevent durability loss on the held item.", unavailable = ::unavailable) {
        unavailable()?.let { error(it) }
        val enabled = CreativeText.toggleUnbreakable()
        notifySpotlight(if (enabled) "Unbreakable added to held item" else "Unbreakable removed from held item")
    }
}
