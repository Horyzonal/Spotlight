package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandContext
import zone.hory.spotlight.platform.LocationActions
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.AddLocationScreen
import net.minecraft.client.Minecraft

internal fun registerLocation() {
    registerCommand("add_location", "Add location", "Save your position, targeted block, or entered coordinates.", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(AddLocationScreen(client.gui.screen()))
    }
    registerCommand("spawn_location", "Spawn location", "Teleport to saved world spawn, not your bed or anchor.", unavailable = {
        worldUnavailable() ?: if (LocationActions.spawn() == null) LocationActions.spawnStatus() else null
    }) {
        val teleport = Spotlight.commands.firstOrNull { it.id == "spotlight:tp" } ?: error("Teleport command unavailable")
        teleport.unavailable()?.let { error(it) }
        Spotlight.run(teleport, CommandContext(text = "spawn"))
    }
}
