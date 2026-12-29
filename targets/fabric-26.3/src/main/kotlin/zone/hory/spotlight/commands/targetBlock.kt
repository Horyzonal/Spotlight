package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.MacroTargeting

import zone.hory.spotlight.ui.TargetBlockScreen
import zone.hory.spotlight.platform.worldUnavailable
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.phys.Vec3

internal fun registerTargetBlock() {
    registerCommand("targeted_block", "Targeted block details", "F3 looked-at block ID, state properties, coordinates and distance; loaded only, 256-block range", unavailable = ::worldUnavailable) {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level) { "Join a world first" }
        val player = requireNotNull(client.player) { "Join a world first" }
        val pos = MacroTargeting.capture(client, false).block
        if (pos == null) {
            error("No block target in loaded chunks within ${MacroTargeting.MAX_DISTANCE} blocks")
        } else {
            val chunk = requireNotNull(level.chunkSource.getChunk(pos.x shr 4, pos.z shr 4, ChunkStatus.FULL, false)) { "Target chunk is no longer loaded" }
            val state = chunk.getBlockState(pos)
            val id = BuiltInRegistries.BLOCK.getKey(state.block).toString()
            val properties = state.values.toList().sortedBy { it.property().name }.joinToString(", ") { "${it.property().name}=${it.valueName()}" }.ifEmpty { "none" }
            val biome = level.getBiome(pos).unwrapKey().map { it.identifier().toString() }.orElse("Unregistered biome")
            val light = level.getMaxLocalRawBrightness(pos)
            val distance = (client.cameraEntity ?: player).eyePosition.distanceTo(Vec3.atCenterOf(pos))
            client.gui.setScreen(TargetBlockScreen(client.gui.screen(), id, pos.x, pos.y, pos.z, debugNumber(distance), properties, biome, light))
        }
    }
}
