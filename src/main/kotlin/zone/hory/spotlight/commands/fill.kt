package zone.hory.spotlight.commands

import zone.hory.spotlight.platform.CommandAccess
import zone.hory.spotlight.platform.worldUnavailable
import zone.hory.spotlight.ui.FillScreen
import zone.hory.spotlight.platform.commandDispatcher
import net.minecraft.client.Minecraft
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult

internal fun registerFill() {
    registerCommand("fill", "fill", "Choose a block and mode, then select two corners.",
        unavailable = { regionCommandUnavailable("fill") }, access = CommandAccess(minPermission = 2)) {
        regionCommandUnavailable("fill")?.let { error(it) }
        val client = Minecraft.getInstance()
        val level = client.level
        val initialBlock = (client.hitResult as? BlockHitResult)?.takeIf { it.type == HitResult.Type.BLOCK }?.let { hit ->
            val pos = hit.blockPos.immutable()
            level?.getChunk(pos.x shr 4, pos.z shr 4, ChunkStatus.FULL, false)?.let { chunk ->
                BuiltInRegistries.BLOCK.getKey(chunk.getBlockState(pos).block).toString()
            }
        }
        client.gui.setScreen(FillScreen(client.gui.screen(), initialBlock = initialBlock))
    }
}

internal fun regionCommandUnavailable(command: String): String? = worldUnavailable() ?:
    if (Minecraft.getInstance().connection?.commandDispatcher()?.root?.getChild(command) == null) {
        "/$command unavailable: server command not advertised (permission required or command absent)"
    } else null
