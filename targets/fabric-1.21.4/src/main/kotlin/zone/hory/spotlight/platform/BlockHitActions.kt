package zone.hory.spotlight.platform

import com.mojang.brigadier.arguments.StringArgumentType
import zone.hory.spotlight.core.SavedLocation
import zone.hory.spotlight.ui.LocationEditScreen
import zone.hory.spotlight.ui.SpotlightTheme
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Style
import net.minecraft.world.level.chunk.status.ChunkStatus
import java.lang.ref.WeakReference
import java.util.UUID

internal object BlockHitActions {
    private val hits = HitCache()
    private val batches = BatchCache()

    fun initialize() {
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ -> hits.clear(); batches.clear() }
        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            val root = ClientCommandManager.literal("spotlight:hit")
            listOf("highlight", "location", "look", "batch").forEach { action ->
                root.then(ClientCommandManager.literal(action).then(
                    ClientCommandManager.argument("token", StringArgumentType.word()).executes { context ->
                        run(context.source, action, StringArgumentType.getString(context, "token"))
                    }))
            }
            dispatcher.register(root)
        }
    }

    fun message(text: String, pos: BlockPos, lookLabel: String = "[Look at block]"): Component {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level)
        val block = level.getBlockState(pos).block
        val token = hits.put(Hit(Spotlight.scope(), Spotlight.dimension(), WeakReference(level),
            pos.x, pos.y, pos.z, BuiltInRegistries.BLOCK.getKey(block).toString(), block.name.string))
        fun button(label: String, action: String, description: String) = Component.literal(label).setStyle(
            Style.EMPTY.withColor(SpotlightTheme.color(0xFF81B8FF) and 0xFFFFFF).withUnderlined(true)
                .withClickEvent(ClickEvent(ClickEvent.Action.RUN_COMMAND, command(action, token)))
                .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(description))))
        return Component.literal(text).withStyle { it.withColor(SpotlightTheme.color(0xFFF2F5FC) and 0xFFFFFF) }
            .append(" ").append(button("[Highlight again]", "highlight", "Highlight only this block for another 15 seconds"))
            .append(" ").append(button("[Add location]", "location", "Open a prefilled location editor; nothing saves until Save"))
            .append(" ").append(button(lookLabel, "look", "Face this block's center from your eye position"))
    }

    fun batchMessage(text: String, positions: List<BlockPos>): Component {
        val client = Minecraft.getInstance()
        val level = requireNotNull(client.level) { "Join a world first" }
        val scope = Spotlight.scope()
        val dimension = Spotlight.dimension()
        val targets = positions.distinct().mapNotNull { pos ->
            val block = level.chunkSource.getChunk(pos.x shr 4, pos.z shr 4, ChunkStatus.FULL, false)
                ?.getBlockState(pos)?.block ?: return@mapNotNull null
            Hit(scope, dimension, WeakReference(level), pos.x, pos.y, pos.z,
                BuiltInRegistries.BLOCK.getKey(block).toString(), block.name.string)
        }
        val message = Component.literal(text)
        if (targets.isEmpty()) return message
        val token = batches.put(targets)
        return message.append(" ").append(Component.literal("[Highlight all ${targets.size}]").setStyle(
            Style.EMPTY.withColor(SpotlightTheme.color(0xFF81B8FF) and 0xFFFFFF).withUnderlined(true)
                .withClickEvent(ClickEvent(ClickEvent.Action.RUN_COMMAND, command("batch", token)))
                .withHoverEvent(HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Highlight every still-loaded, unchanged block in this result batch for 15 seconds")))))
    }

    internal fun command(action: String, token: UUID): String {
        require(action in listOf("highlight", "location", "look", "batch")) { "Unknown block hit action" }
        return "/spotlight:hit $action $token"
    }

    private fun run(source: FabricClientCommandSource, action: String, token: String): Int {
        try {
            val client = source.client
            val level = requireNotNull(client.level) { "Join a world first" }
            require(client.player != null) { "Join a world first" }
            fun blockAt(target: Hit): String? = level.chunkSource.getChunk(target.x shr 4, target.z shr 4, ChunkStatus.FULL, false)
                ?.getBlockState(BlockPos(target.x, target.y, target.z))?.block
                ?.let { BuiltInRegistries.BLOCK.getKey(it).toString() }
            if (action == "batch") {
                val found = batches.resolve(token, Spotlight.scope(), Spotlight.dimension(), level, ::blockAt)
                FindTargets.highlightBlocks(found.map { BlockPos(it.x, it.y, it.z) })
                source.sendFeedback(Component.literal("Highlighting ${found.size} blocks from this result batch for 15s; changed/unloaded blocks skipped"))
                return 1
            }
            val hit = hits.resolve(token, Spotlight.scope(), Spotlight.dimension(), level, ::blockAt)
            when (action) {
                "highlight" -> {
                    FindTargets.highlightBlock(BlockPos(hit.x, hit.y, hit.z))
                    source.sendFeedback(Component.literal("Highlighting ${hit.name} at ${hit.x}, ${hit.y}, ${hit.z} for 15s"))
                }
                "look" -> LookActions.at(hit.x + 0.5, hit.y + 0.5, hit.z + 0.5)
                "location" -> {
                    val draft = SavedLocation(UUID.randomUUID().toString(), "${hit.name} (${hit.x}, ${hit.y}, ${hit.z})",
                        hit.x.toDouble(), hit.y.toDouble(), hit.z.toDouble(), hit.dimension, hit.scope)
                    
                    client.schedule { client.setScreen(LocationEditScreen(client.screen, draft)) }
                }
                else -> error("Unknown block hit action")
            }
            return 1
        } catch (failure: IllegalArgumentException) {
            val message = failure.message ?: "Invalid block hit"
            notifySpotlight(message)
            source.sendError(Component.literal(message))
            return 0
        }
    }

    internal data class Hit(val scope: String, val dimension: String, val level: WeakReference<out Any>,
        val x: Int, val y: Int, val z: Int, val blockId: String, val name: String)

    internal class BatchCache {
        private val entries = linkedMapOf<UUID, List<Hit>>()

        fun put(hits: List<Hit>): UUID {
            require(hits.size in 1..64) { "Block batch must contain 1–64 hits" }
            val first = hits.first()
            require(hits.all { it.scope == first.scope && it.dimension == first.dimension && it.level.get() === first.level.get() }) {
                "Block batch must belong to one world and dimension"
            }
            val token = UUID.randomUUID()
            entries[token] = hits.toList()
            if (entries.size > 8) entries.remove(entries.keys.first())
            return token
        }

        fun clear() = entries.clear()

        fun resolve(token: String, scope: String, dimension: String, level: Any, blockAt: (Hit) -> String?): List<Hit> {
            val id = try { UUID.fromString(token) } catch (_: IllegalArgumentException) { null }
            val targets = requireNotNull(entries[id]) { "Block batch expired or unknown; search again" }
            require(targets.all { it.scope == scope && it.dimension == dimension && it.level.get() === level }) {
                "Block batch belongs to another world or dimension; search again"
            }
            return targets.filter { blockAt(it) == it.blockId }.also {
                require(it.isNotEmpty()) { "All blocks in this batch are unloaded or changed; search again" }
            }
        }
    }

    internal class HitCache {
        private val entries = linkedMapOf<UUID, Hit>()

        fun put(hit: Hit): UUID {
            val token = UUID.randomUUID()
            entries[token] = hit
            if (entries.size > 32) entries.remove(entries.keys.first())
            return token
        }

        fun clear() = entries.clear()

        fun resolve(token: String, scope: String, dimension: String, level: Any, blockAt: (Hit) -> String?): Hit {
            val id = try { UUID.fromString(token) } catch (_: IllegalArgumentException) { null }
            val hit = requireNotNull(entries[id]) { "Block hit expired or unknown; search again" }
            require(hit.scope == scope && hit.dimension == dimension && hit.level.get() === level) {
                "Block hit belongs to another world or dimension; search again"
            }
            require(blockAt(hit) == hit.blockId) { "Block hit unloaded or changed; search again" }
            return hit
        }
    }
}
