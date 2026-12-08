package dev.spotlight.commands

import dev.spotlight.platform.CommandContext
import dev.spotlight.platform.LocationActions
import dev.spotlight.platform.Spotlight
import dev.spotlight.platform.worldUnavailable
import dev.spotlight.ui.AddLocationScreen
import net.minecraft.client.Minecraft

internal fun registerLocation() {
    registerCommand("add_location", "Add location", "Save current, looked-at, or entered coordinates", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        client.gui.setScreen(AddLocationScreen(client.gui.screen()))
    }
    registerCommand("spawn_location", "Spawn location", "Teleport to saved world spawn; not a bed or respawn anchor", unavailable = {
        worldUnavailable() ?: if (LocationActions.spawn() == null) LocationActions.spawnStatus() else null
    }) {
        val teleport = Spotlight.commands.firstOrNull { it.id == "spotlight:tp" } ?: error("Teleport command unavailable")
        teleport.unavailable()?.let { error(it) }
        Spotlight.run(teleport, CommandContext(text = "spawn"))
    }
}
