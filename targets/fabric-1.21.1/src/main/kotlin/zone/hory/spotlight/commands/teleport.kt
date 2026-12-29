package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandInput
import zone.hory.spotlight.platform.Spotlight
import zone.hory.spotlight.platform.worldUnavailable


internal fun registerTeleport() {
    registerCommand("tp", "tp", "Teleport to preset; server permissions required", CommandInput.LOCATION, ::worldUnavailable) { context ->
        val level = requireNotNull(net.minecraft.client.Minecraft.getInstance().level) { "Join a world first" }
        val location = Spotlight.locations().list(Spotlight.scope()).firstOrNull { it.id == context.text }
            ?: error("Choose a location from this world/server")
        require(location.dimension == Spotlight.dimension()) { "Location belongs to ${location.dimension}; change dimension first" }
        require(location.x in -30_000_000.0..30_000_000.0 && location.z in -30_000_000.0..30_000_000.0 &&
            location.y in -20_000_000.0..20_000_000.0) { "Location outside vanilla teleport bounds" }
        require(location.y >= level.minBuildHeight && location.y < level.maxBuildHeight) { "Location outside this dimension's build height" }
        require(net.minecraft.client.Minecraft.getInstance().level === level) { "World changed; run the command again" }
        Spotlight.executeSlash("/tp @s ${location.x} ${location.y} ${location.z}")
    }
}
